package com.vplayer.client.media;

import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVCodecParameters;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avcodec.AVPacketSideData;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVIOInterruptCB;
import org.bytedeco.ffmpeg.avformat.AVInputFormat;
import org.bytedeco.ffmpeg.avformat.AVStream;
import org.bytedeco.ffmpeg.avutil.AVChannelLayout;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.bytedeco.ffmpeg.swresample.SwrContext;
import org.bytedeco.ffmpeg.swscale.SwsContext;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.DoublePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.PointerPointer;
import org.bytedeco.javacpp.ShortPointer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avformat.*;
import static org.bytedeco.ffmpeg.global.avutil.*;
import static org.bytedeco.ffmpeg.global.swresample.*;
import static org.bytedeco.ffmpeg.global.swscale.*;

/**
 * 一次播放。读取、画面解码、声音输出各占一个线程，互相之间用压缩数据包队列缓冲。
 * <p>
 * <b>对外的所有方法都不会阻塞</b>：不等网络、不等解码、不等声卡，所以可以放心在游戏线程 / 渲染线程调用。
 * 1.0.0 的卡顿和"退出后还在响"，根源都是游戏线程去等了这些慢操作。
 * <p>
 * 音画同步以声音为准：时钟跟着声卡实际播出的位置走，没有声音时按系统时间走。
 * 一个对象只用一次，停止后要重新播放就新建一个，旧线程的残留不会影响新的播放。
 */
public final class MediaPlayer {

    public enum Phase {LOADING, PLAYING, ENDED, FAILED, CLOSED}

    /** 大家共同遵守的播放进度（由服务器决定）。 */
    @FunctionalInterface
    public interface Timeline {
        /**
         * 此刻应该播到的位置（秒）。
         *
         * @param duration 视频长度，未知或直播为 0
         * @return NaN 表示没法对齐（直播），正无穷表示已经播完了
         */
        double positionAt(double duration);
    }

    private static final Logger LOGGER = LoggerFactory.getLogger("VPlayer");

    /** 追赶时间线最多花多久：解码或网速实在跟不上就先播起来，不能一直黑着。 */
    private static final long CHASE_NANOS = 10_000_000_000L;
    /** 转换好的画面最多缓存几帧（1080p 每帧约 8 MB）。 */
    private static final int FRAME_POOL = 4;
    /** 预读的压缩数据：时长与体积上限。 */
    private static final double READ_AHEAD_SECONDS = 12.0;
    private static final long READ_AHEAD_BYTES = 48L << 20;
    private static final long READ_AHEAD_BYTES_MAX = 96L << 20;
    /** 网络跟不上导致断流后，攒够多少秒再继续，避免一顿一顿。 */
    private static final double REBUFFER_SECONDS = 1.0;
    /** 断线后连续重连的次数与总时长上限。 */
    private static final int MAX_RECONNECTS = 5;
    private static final long MAX_RECONNECT_NANOS = 30_000_000_000L;
    /** 一路已经没有数据、另一路却还攒着这么多秒：说明它提前结束或中间有空白，不能再等它。 */
    private static final double GAP_SECONDS = 3.0;
    /** 画面刷新率上限：倍速或高帧率视频没必要转换肉眼看不到的帧。 */
    private static final double MAX_PRESENT_RATE = 125.0;

    /** FFmpeg 在等待网络时会不断询问是否该放弃；opaque 指向一个 int 标志，非 0 表示放弃。 */
    private static final class Interrupt extends AVIOInterruptCB.Callback_Pointer {
        @Override
        public int call(Pointer opaque) {
            return opaque != null && new IntPointer(opaque).get() != 0 ? 1 : 0;
        }

        /** 等 FFmpeg 加载好之后才能创建，全局只要一个。 */
        private static final class Holder {
            static final Interrupt INSTANCE = new Interrupt();
        }
    }

    /** 播放失败：key 是语言文件里的键，detail 是具体原因。 */
    private static final class MediaException extends Exception {
        final String key;

        MediaException(String key, String detail) {
            super(detail);
            this.key = key;
        }
    }

    /** 队列里的一个压缩数据包；data 为 null 表示文件已读完。 */
    private record Packet(AVPacket data, int serial, double time, int size) {
        void free() {
            if (data != null) {
                av_packet_free(data);
            }
        }
    }

    private static final class PacketQueue {
        private final ArrayDeque<Packet> packets = new ArrayDeque<>();
        private long bytes = 0;

        void add(Packet p) {
            packets.add(p);
            bytes += p.size;
        }

        Packet poll() {
            Packet p = packets.poll();
            if (p != null) {
                bytes -= p.size;
            }
            return p;
        }

        boolean isEmpty() {
            return packets.isEmpty();
        }

        double seconds() {
            if (packets.size() < 2) {
                return 0;
            }
            double d = packets.getLast().time - packets.getFirst().time;
            return Double.isNaN(d) ? packets.size() / 50.0 : d;
        }

        void clear() {
            for (Packet p : packets) {
                p.free();
            }
            packets.clear();
            bytes = 0;
        }
    }

    private final String url;
    private final boolean network;
    private final Supplier<String> nativesLoader;
    private final int maxWidth;
    private final int maxHeight;

    private volatile boolean loop;
    private volatile float volume;
    private volatile Phase phase = Phase.LOADING;
    private volatile boolean closed = false;
    private volatile String errorKey = null;
    private volatile String errorDetail = null;
    private volatile double duration = 0;
    private volatile int rotation = 0;

    /** 保护下面所有字段。持有期间只做队列 / 时钟这类瞬间完成的操作，绝不做解码、网络、声卡读写。 */
    private final Object lock = new Object();
    private final PacketQueue videoPackets = new PacketQueue();
    private final PacketQueue audioPackets = new PacketQueue();
    private final ArrayDeque<VideoFrame> ready = new ArrayDeque<>();
    private final ArrayDeque<VideoFrame> spare = new ArrayDeque<>();
    private int framesAllocated = 0;
    private boolean framePoolClosed = false;
    private IntPointer interruptFlag;

    private volatile boolean stopping = false;
    private boolean paused = false;
    private double speed = 1.0;
    /** 起播 / 跳转 / 断流后的缓冲阶段：时钟停住，等画面和声音都就绪再一起开始。 */
    private boolean priming = true;
    private boolean rebuffering = false;
    /** 每次跳转加一：属于旧编号的数据包和画面一律作废。 */
    private int serial = 0;
    private double seekTarget = Double.NaN;
    private double skipUntil = Double.NEGATIVE_INFINITY;
    /** 起播前正在追赶的时间线：打开、解码花掉的时间也要算进去，出画面时正好和别人一致。 */
    private Timeline chase = null;
    private long chaseUntil = 0;
    private boolean chaseFailed = false;
    private boolean showNextFrame = true;
    private boolean readEnd = false;
    private boolean videoEnd = false;
    private boolean audioEnd = false;
    private double audioReadyPts = Double.NaN;
    private double decodedEnd = 0;
    private long lastShownNanos = 0;
    private double clockPts = 0;
    /** 时钟实际的快慢。切换倍速后，要等声卡里旧速度的声音放完才跟着变，否则画面会往回跳。 */
    private double clockSpeed = 1.0;
    private long clockNanos = System.nanoTime();

    private boolean hasVideo = false;
    private boolean hasAudio = false;
    /** 音频文件的封面图：只有一帧，不能拿它判断"画面断流"。 */
    private boolean stillPicture = false;
    /** 声音 / 画面这一路目前是空白（比另一路短，或中间有一段没有）。 */
    private boolean audioGap = false;
    private boolean videoGap = false;
    /** 声卡或音频编码不可用，已放弃声音；重新打开连接后也不再尝试。 */
    private boolean audioGivenUp = false;

    // ---- 以下只在读取线程使用（解码线程启动前写好的除外）
    private AVFormatContext input;
    private int videoIndex = -1;
    private int audioIndex = -1;
    private double videoTimeBase;
    private double audioTimeBase;
    private double videoFrameSeconds = 1.0 / 25.0;
    private volatile double startTime = 0;
    private long startTimeUs = 0;
    private long lastVideoTs = Long.MIN_VALUE;
    private long lastAudioTs = Long.MIN_VALUE;
    private double lastVideoTime = 0;
    private double lastAudioTime = 0;
    private boolean skipDuplicates = false;
    /** 时长是按码率估算的（常见于没有索引的 mp3 / aac），不能用来判断有没有读完。 */
    private boolean durationGuessed = false;
    /** 刚打开、还没有读过数据：本来就在开头，不需要跳转。 */
    private boolean untouched = true;
    /** 时间戳中途跳变时的修正量（秒），画面与声音各一个。 */
    private boolean mayJump = false;
    private double videoOffset = 0;
    private double audioOffset = 0;
    /** 连接已断且重连失败；缓冲内容放完后再报告。 */
    private MediaException lostConnection = null;
    private int reconnects = 0;
    private long packetsSinceReconnect = 0;
    private double reconnectedAt = 0;

    /**
     * @param nativesLoader 加载 FFmpeg 原生库，成功返回 null，失败返回原因（会在后台线程调用）
     */
    public MediaPlayer(String url, boolean loop, float volume, double speed, int maxWidth, int maxHeight,
                       Supplier<String> nativesLoader) {
        this.url = url;
        this.network = url.contains("://");
        this.loop = loop;
        this.volume = volume;
        this.speed = speed;
        this.clockSpeed = speed;
        this.maxWidth = maxWidth;
        this.maxHeight = maxHeight;
        this.nativesLoader = nativesLoader;
    }

    // ------------------------------------------------------------------ 对外控制（任意线程，不阻塞）

    public void start() {
        thread("read", this::readThread).start();
    }

    public void pause() {
        synchronized (lock) {
            rebaseClock();
            paused = true;
            lock.notifyAll();
        }
    }

    public void resume() {
        synchronized (lock) {
            rebaseClock();
            paused = false;
            lock.notifyAll();
        }
    }

    public void seek(double seconds) {
        if (!Double.isFinite(seconds)) {
            return;
        }
        double target = Math.max(0, seconds);
        if (duration > 0) {
            target = Math.min(target, Math.max(0, duration - 0.2));
        }
        synchronized (lock) {
            chase = null;
            seekTarget = target;
            lock.notifyAll();
        }
    }

    /** 跳到时间线此刻所在的位置，并在起播前一直追着它走。可以在 {@link #start()} 之前调用。 */
    public void follow(Timeline timeline) {
        double at = timeline.positionAt(duration);
        synchronized (lock) {
            chase = timeline;
            chaseUntil = 0;
            chaseFailed = false;
            seekTarget = Double.isFinite(at) ? Math.max(0, at) : 0;
            lock.notifyAll();
        }
    }

    public void setSpeed(double value) {
        synchronized (lock) {
            speed = value;
            if (!needAudio() || audioEnd || priming) {
                rebaseClock();
                clockSpeed = value; // 没有声音可以对照，立即生效
            }
            lock.notifyAll();
        }
    }

    public void setVolume(float value) {
        volume = value;
    }

    public void setLoop(boolean value) {
        loop = value;
    }

    /** 停止并释放。立刻返回，线程会在后台自行收尾；声音最多再响一两个数据块（约 20 毫秒）。 */
    public void close() {
        synchronized (lock) {
            rebaseClock();
            closed = true;
            stopping = true;
            if (phase != Phase.FAILED && phase != Phase.ENDED) {
                phase = Phase.CLOSED;
            }
            if (interruptFlag != null) {
                interruptFlag.put(1);
            }
            lock.notifyAll();
        }
    }

    // ------------------------------------------------------------------ 对外状态

    /** 上一次 {@link #follow} 没能追上时间线（网速或解码跟不上）；读取后清除。 */
    public boolean takeChaseFailed() {
        synchronized (lock) {
            boolean failed = chaseFailed;
            chaseFailed = false;
            return failed;
        }
    }

    public Phase phase() {
        return phase;
    }

    public boolean isPaused() {
        synchronized (lock) {
            return paused;
        }
    }

    /** 正在缓冲（刚打开、跳转后、或网络断流）。 */
    public boolean isBuffering() {
        synchronized (lock) {
            return priming || !Double.isNaN(seekTarget);
        }
    }

    public double position() {
        synchronized (lock) {
            double p = Double.isNaN(seekTarget) ? now() : seekTarget;
            return Math.max(0, duration > 0 ? Math.min(p, duration) : p);
        }
    }

    public double duration() {
        return duration;
    }

    /** 画面需要顺时针旋转的角度（0 / 90 / 180 / 270），手机竖拍的视频会带这个标记。 */
    public int rotation() {
        return rotation;
    }

    public String url() {
        return url;
    }

    public String errorKey() {
        return errorKey;
    }

    public String errorDetail() {
        return errorDetail;
    }

    /**
     * 取出当前该显示的画面（没有新画面返回 null）。渲染线程每帧调用一次。
     * 用完必须交给 {@link #recycle(VideoFrame)}。
     */
    public VideoFrame poll() {
        synchronized (lock) {
            if (ready.isEmpty()) {
                return null;
            }
            double due = now() + 0.004;
            VideoFrame picked = null;
            while (!ready.isEmpty() && (showNextFrame || ready.peek().pts <= due)) {
                showNextFrame = false;
                if (picked != null) {
                    spare.add(picked);
                }
                picked = ready.poll();
            }
            if (picked != null) {
                lastShownNanos = System.nanoTime();
                lock.notifyAll();
            }
            return picked;
        }
    }

    public void recycle(VideoFrame frame) {
        synchronized (lock) {
            if (framePoolClosed) {
                frame.free();
            } else {
                spare.add(frame);
                lock.notifyAll();
            }
        }
    }

    // ------------------------------------------------------------------ 时钟与起播（调用者必须持有 lock）

    private boolean clockRunning() {
        return !priming && !paused && !stopping;
    }

    private double now() {
        return clockRunning() ? clockPts + (System.nanoTime() - clockNanos) * 1e-9 * clockSpeed : clockPts;
    }

    /** 改变"时钟是否在走 / 倍速"之前必须先调用，把已经走过的时间结算掉。 */
    private void rebaseClock() {
        clockPts = now();
        clockNanos = System.nanoTime();
    }

    private void setClock(double pts) {
        clockPts = pts;
        clockNanos = System.nanoTime();
    }

    /** 让时钟贴合声卡实际播到的位置：小误差慢慢修正（画面不抖），大误差直接对齐。 */
    private void syncClock(double heard, double heardSpeed) {
        rebaseClock();
        clockSpeed = heardSpeed;
        double now = now();
        double diff = heard - now;
        setClock(Math.abs(diff) > 0.15 ? heard : now + diff * 0.05);
    }

    private boolean needVideo() {
        return hasVideo && !stillPicture && !videoGap;
    }

    private boolean needAudio() {
        return hasAudio && !audioGap;
    }

    /** 画面和声音都就绪（且断流后攒够数据）时，结束缓冲、时钟开始走。 */
    private void tryStart() {
        if (!priming || stopping) {
            return;
        }
        double target = chaseTarget();
        while (!ready.isEmpty() && ready.peek().pts < target - 0.25) {
            spare.add(ready.poll()); // 等声音的时候时间线又往前走了，这些画面已经过时
            lock.notifyAll();
        }
        if (needVideo() && !videoEnd && ready.isEmpty()
                || needAudio() && !audioEnd && Double.isNaN(audioReadyPts)) {
            return;
        }
        double videoPts = ready.isEmpty() ? Double.NaN : ready.peek().pts;
        if (Double.isNaN(videoPts) && Double.isNaN(audioReadyPts)) {
            return;
        }
        if (rebuffering && !readEnd && !queuesFull() && bufferedSeconds() < REBUFFER_SECONDS) {
            return;
        }
        double at;
        if (Double.isNaN(videoPts)) {
            at = audioReadyPts;
        } else if (Double.isNaN(audioReadyPts)) {
            at = videoPts;
        } else {
            at = rebuffering ? audioReadyPts : Math.min(videoPts, audioReadyPts);
        }
        if (target > at) {
            at = target;
            skipUntil = target; // 声音线程据此跳过已经过时的部分
        }
        chase = null;
        priming = false;
        rebuffering = false;
        clockSpeed = speed;
        setClock(at);
        if (phase == Phase.LOADING) {
            phase = Phase.PLAYING;
        }
        lock.notifyAll();
    }

    /** 正在追赶的时间线此刻的位置；没有在追赶返回 NaN（与任何数比较都不成立）。 */
    private double chaseTarget() {
        if (chase == null || !priming || chaseUntil == 0) {
            return Double.NaN;
        }
        if (System.nanoTime() > chaseUntil) {
            LOGGER.info("[VPlayer] 追不上当前进度，先从 {}s 附近播放", String.format(Locale.ROOT, "%.1f", clockPts));
            chase = null;
            chaseFailed = true;
            return Double.NaN;
        }
        double at = chase.positionAt(duration);
        return Double.isInfinite(at) ? Double.NaN : at;
    }

    /** 早于这个位置的画面和声音不用播。 */
    private double skipPoint() {
        double target = chaseTarget();
        return target > skipUntil ? target : skipUntil;
    }

    /** 网络断流：停住时钟，攒够数据再继续。 */
    private void enterRebuffer() {
        if (priming || paused || readEnd || stopping) {
            return;
        }
        rebaseClock();
        priming = true;
        rebuffering = true;
        audioReadyPts = Double.NaN;
        LOGGER.info("[VPlayer] 数据跟不上，正在缓冲… 位置={}", String.format(Locale.ROOT, "%.1f", clockPts));
    }

    private double bufferedSeconds() {
        if (needVideo() && needAudio()) {
            return Math.min(videoPackets.seconds(), audioPackets.seconds());
        }
        return needVideo() ? videoPackets.seconds() : audioPackets.seconds();
    }

    private boolean queuesFull() {
        long bytes = videoPackets.bytes + audioPackets.bytes;
        if (bytes > READ_AHEAD_BYTES_MAX) {
            return true;
        }
        // 有一路已经见底：文件里画面和声音可能隔得很远，要继续往后读
        if ((needVideo() && videoPackets.isEmpty()) || (needAudio() && audioPackets.isEmpty())) {
            return false;
        }
        return bytes > READ_AHEAD_BYTES || bufferedSeconds() > READ_AHEAD_SECONDS;
    }

    // ------------------------------------------------------------------ 读取线程

    private Thread thread(String name, Runnable body) {
        Thread t = new Thread(body, "VPlayer-" + name);
        t.setDaemon(true);
        t.setUncaughtExceptionHandler((x, e) -> LOGGER.error("[VPlayer] 播放线程异常", e));
        return t;
    }

    private void readThread() {
        Thread video = null;
        Thread audio = null;
        try {
            String nativeError = nativesLoader.get();
            if (nativeError != null) {
                throw new MediaException("screen.vplayer.error.natives", nativeError);
            }
            if (closed) {
                return; // 第一次播放要先解压 FFmpeg，期间可能已经点了停止
            }
            av_log_set_level(AV_LOG_FATAL); // 中断读取时 FFmpeg 会刷一堆无害的报错，真正的错误由下面自己处理
            synchronized (lock) {
                interruptFlag = new IntPointer(1).put(closed ? 1 : 0);
            }
            LOGGER.info("[VPlayer] 开始打开视频: {}", url);
            openInput();
            if (hasVideo) {
                AVCodecParameters par = copyParameters(videoIndex);
                video = thread("video", () -> videoThread(par));
                video.start();
            }
            if (hasAudio) {
                AVCodecParameters par = copyParameters(audioIndex);
                audio = thread("audio", () -> audioThread(par));
                audio.start();
            }
            readLoop();
        } catch (Throwable t) {
            fail(t);
        } finally {
            synchronized (lock) {
                rebaseClock();
                stopping = true;
                lock.notifyAll();
            }
            joinQuietly(video);
            joinQuietly(audio);
            if (input != null) {
                avformat_close_input(input);
                input = null;
            }
            synchronized (lock) {
                videoPackets.clear();
                audioPackets.clear();
                if (interruptFlag != null) {
                    interruptFlag.deallocate();
                    interruptFlag = null;
                }
            }
            LOGGER.info("[VPlayer] 播放结束: 状态={} 位置={}{}", phase,
                    String.format(Locale.ROOT, "%.1f", position()), errorKey == null ? "" : " 原因=" + errorDetail);
        }
    }

    private static void joinQuietly(Thread t) {
        while (t != null && t.isAlive()) {
            try {
                t.join();
            } catch (InterruptedException ignored) {
                // 必须等解码线程退出才能释放它们还在用的数据
            }
        }
    }

    private void fail(Throwable t) {
        synchronized (lock) {
            if (stopping && (closed || phase == Phase.FAILED)) {
                return; // 主动停止时网络读取会以"被中断"告终，不算错误
            }
            rebaseClock();
            if (t instanceof MediaException m) {
                errorKey = m.key;
            } else {
                errorKey = "screen.vplayer.error.unknown";
            }
            String detail = t.getMessage();
            errorDetail = detail == null ? t.getClass().getSimpleName() : detail;
            phase = Phase.FAILED;
            stopping = true;
            if (interruptFlag != null) {
                interruptFlag.put(1);
            }
            lock.notifyAll();
        }
        if (t instanceof MediaException) {
            LOGGER.warn("[VPlayer] 无法播放 {}: {}", url, t.getMessage());
        } else {
            LOGGER.error("[VPlayer] 播放出错: {}", url, t);
        }
    }

    private Map<String, String> inputOptions() {
        Map<String, String> o = new LinkedHashMap<>();
        if (!network) {
            // 本地文件（含本地播放列表）用不到 FFmpeg 的 subfile、concat 等特殊协议
            o.put("protocol_whitelist", "file,crypto,data,http,https,tls,tcp");
            return o;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains("bilibili") || lower.contains("bilivideo") || lower.contains("akamaized")
                || lower.contains("upos")) {
            // B 站 CDN 直链需要浏览器 UA 与 Referer
            o.put("referer", "https://www.bilibili.com");
            o.put("user_agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        } else {
            o.put("user_agent", "VPlayer/1.2");
        }
        // 网络 15 秒没有任何数据就放弃，不会无限期挂住（RTSP 不认 rw_timeout，要用它自己的 timeout）
        o.put("rw_timeout", "15000000");
        boolean rtsp = lower.startsWith("rtsp");
        if (rtsp) {
            o.put("timeout", "15000000");
        }
        // 暂停太久被服务器断开时自动从断点接着下
        o.put("reconnect", "1");
        o.put("reconnect_streamed", "1");
        o.put("reconnect_delay_max", "4");
        o.put("rtsp_transport", "tcp");
        // 网络内容不允许反过来读取玩家电脑里的文件，网页地址也不允许让电脑打开监听端口
        o.put("protocol_whitelist", lower.startsWith("http") ? "http,https,tls,tcp,crypto,httpproxy,data"
                : "http,https,tls,tcp,udp,rtp,srtp,rtsp,rtsps,rtmp,rtmps,rtmpt,rtmpts,crypto,httpproxy,data");
        return o;
    }

    private void openInput() throws MediaException {
        AVFormatContext ctx = avformat_alloc_context();
        ctx.interrupt_callback().callback(Interrupt.Holder.INSTANCE);
        ctx.interrupt_callback().opaque(interruptFlag);
        AVDictionary options = new AVDictionary(null);
        inputOptions().forEach((k, v) -> av_dict_set(options, k, v, 0));
        int r;
        // FFmpeg 的路径固定是 UTF-8，这里明确指定，不依赖系统编码
        try (BytePointer path = new BytePointer(url, StandardCharsets.UTF_8)) {
            r = avformat_open_input(ctx, path, (AVInputFormat) null, options);
        } finally {
            av_dict_free(options);
        }
        if (r < 0) {
            throw openError(r);
        }
        input = ctx;
        avformat_find_stream_info(ctx, (PointerPointer<?>) null);

        int v = av_find_best_stream(ctx, AVMEDIA_TYPE_VIDEO, -1, -1, (AVCodec) null, 0);
        int a = av_find_best_stream(ctx, AVMEDIA_TYPE_AUDIO, -1, v, (AVCodec) null, 0);
        if (v < 0 && a < 0) {
            throw new MediaException("screen.vplayer.error.no_stream", url);
        }
        videoIndex = v;
        audioIndex = a;
        startTimeUs = ctx.start_time() == AV_NOPTS_VALUE ? 0 : ctx.start_time();
        startTime = startTimeUs / 1e6;
        duration = ctx.duration() > 0 ? ctx.duration() / 1e6 : 0;
        durationGuessed = ctx.duration_estimation_method() == AVFMT_DURATION_FROM_BITRATE;
        mayJump = ctx.iformat() != null && (ctx.iformat().flags() & AVFMT_TS_DISCONT) != 0;
        videoOffset = audioOffset = 0;
        StringBuilder info = new StringBuilder();
        if (v >= 0) {
            AVStream st = ctx.streams(v);
            videoTimeBase = av_q2d(st.time_base());
            AVRational fps = st.avg_frame_rate();
            if (fps.num() > 0 && fps.den() > 0) {
                videoFrameSeconds = Math.max(0.001, Math.min(1.0, (double) fps.den() / fps.num()));
            }
            rotation = readRotation(st.codecpar());
            info.append(st.codecpar().width()).append('x').append(st.codecpar().height())
                    .append(String.format(Locale.ROOT, " %.2ffps", 1.0 / videoFrameSeconds));
            if (rotation != 0) {
                info.append(" 旋转").append(rotation).append('°');
            }
        }
        if (a >= 0) {
            AVStream st = ctx.streams(a);
            audioTimeBase = av_q2d(st.time_base());
            info.append(" 音频=").append(st.codecpar().sample_rate()).append("Hz/")
                    .append(st.codecpar().ch_layout().nb_channels()).append("ch");
        }
        synchronized (lock) {
            hasVideo = v >= 0;
            hasAudio = a >= 0 && !audioGivenUp;
            stillPicture = v >= 0 && (ctx.streams(v).disposition() & AV_DISPOSITION_ATTACHED_PIC) != 0;
        }
        LOGGER.info("[VPlayer] 已打开: {} 时长={}s", info, String.format(Locale.ROOT, "%.1f", duration));
    }

    private AVCodecParameters copyParameters(int stream) {
        AVCodecParameters par = avcodec_parameters_alloc();
        avcodec_parameters_copy(par, input.streams(stream).codecpar());
        return par;
    }

    private static int readRotation(AVCodecParameters par) {
        AVPacketSideData side = par.nb_coded_side_data() <= 0 ? null : av_packet_side_data_get(
                par.coded_side_data(), par.nb_coded_side_data(), AV_PKT_DATA_DISPLAYMATRIX);
        if (side == null || side.isNull()) {
            return 0;
        }
        double ccw = av_display_rotation_get(new IntPointer(side.data()));
        if (Double.isNaN(ccw)) {
            return 0;
        }
        return Math.floorMod((int) Math.round(-ccw / 90.0) * 90, 360);
    }

    private static String errorText(int code) {
        // Windows 的网络错误码 FFmpeg 没有对应文字，只会显示一串数字
        switch (code) {
            case -138:
                return "connection timed out";
            case -107:
                return "connection refused";
            case -108:
                return "connection reset";
            case -110:
            case -118:
                return "host unreachable";
            default:
        }
        byte[] buf = new byte[256];
        av_strerror(code, buf, buf.length);
        int n = 0;
        while (n < buf.length && buf[n] != 0) {
            n++;
        }
        return new String(buf, 0, n, StandardCharsets.UTF_8);
    }

    private MediaException openError(int code) {
        String text = errorText(code);
        if (code == AVERROR_HTTP_FORBIDDEN() || code == AVERROR_HTTP_UNAUTHORIZED()) {
            return new MediaException("screen.vplayer.error.forbidden", text);
        }
        if (code == AVERROR_HTTP_NOT_FOUND()) {
            return new MediaException("screen.vplayer.error.not_found", text);
        }
        if (code == AVERROR_INVALIDDATA()) {
            return new MediaException("screen.vplayer.error.not_media", text);
        }
        return new MediaException(network ? "screen.vplayer.error.network" : "screen.vplayer.error.file", text);
    }

    private void readLoop() throws Exception {
        AVPacket packet = av_packet_alloc();
        try {
            while (true) {
                double target;
                synchronized (lock) {
                    while (!stopping && Double.isNaN(seekTarget) && !readEnd && queuesFull()) {
                        lock.wait(200);
                    }
                    if (stopping) {
                        return;
                    }
                    target = nextSeek();
                    if (Double.isInfinite(target)) {
                        rebaseClock();
                        phase = Phase.ENDED; // 刚打开就发现大家已经看完了
                        return;
                    }
                }
                if (!Double.isNaN(target)) {
                    seekInput(target);
                    continue;
                }
                if (readEnd) {
                    if (!awaitPlayedOut()) {
                        continue; // 等待期间有跳转 / 停止请求
                    }
                    if (lostConnection != null) {
                        throw lostConnection; // 缓冲里剩下的内容已经放完，再告诉用户断线了
                    }
                    if (loop && decodedEnd > 0.5) {
                        seekInput(0);
                        continue;
                    }
                    synchronized (lock) {
                        rebaseClock();
                        phase = Phase.ENDED;
                    }
                    return;
                }
                untouched = false;
                int r = av_read_frame(input, packet);
                if (r >= 0) {
                    packetsSinceReconnect++;
                    if (reconnects > 0 && readTime() > reconnectedAt + 5) {
                        reconnects = 0;
                    }
                    enqueue(packet);
                    continue;
                }
                if (stopping) {
                    return;
                }
                if (r == org.bytedeco.ffmpeg.presets.avutil.AVERROR_EAGAIN()) {
                    Thread.sleep(10);
                    continue;
                }
                if (endedEarly(r) && reconnect(r)) {
                    continue;
                }
                if (durationGuessed && lostConnection == null) {
                    duration = readTime(); // 读到底了，用真实长度替换估算值
                }
                synchronized (lock) {
                    readEnd = true;
                    if (hasVideo) {
                        videoPackets.add(new Packet(null, serial, Double.NaN, 0));
                    }
                    if (hasAudio) {
                        audioPackets.add(new Packet(null, serial, Double.NaN, 0));
                    }
                    tryStart();
                    lock.notifyAll();
                }
            }
        } finally {
            av_packet_free(packet);
        }
    }

    /** 要跳转到哪里；没有跳转请求返回 NaN，时间线已经结束返回正无穷（调用者必须持有 lock）。 */
    private double nextSeek() {
        if (chase == null || Double.isNaN(seekTarget)) {
            return seekTarget;
        }
        chaseUntil = System.nanoTime() + CHASE_NANOS; // 从这里算起：首次播放要先解压 FFmpeg，不能算在内
        double at = chase.positionAt(duration);
        if (Double.isNaN(at)) {
            chase = null; // 直播没有统一的进度，从最新的地方看
            seekTarget = Double.NaN;
        } else if (untouched && at < 0.3) {
            seekTarget = Double.NaN;
        } else {
            seekTarget = at;
        }
        return seekTarget;
    }

    /** 目前读到的位置（秒）。 */
    private double readTime() {
        return Math.max(lastVideoTime, lastAudioTime);
    }

    /** 网络流还没到结尾就读不下去了（连接被重置、服务器中途断开等）。 */
    private boolean endedEarly(int error) {
        if (!network) {
            return false;
        }
        if (error == AVERROR_EOF()) {
            if (reconnects > 0 && packetsSinceReconnect == 0) {
                return false; // 重连后仍然没有更多数据，确实到结尾了
            }
            return duration > 0 && !durationGuessed && readTime() < duration - Math.max(2.0, duration * 0.01);
        }
        return true;
    }

    private void enqueue(AVPacket packet) {
        int stream = packet.stream_index();
        boolean isVideo = stream == videoIndex;
        if (!isVideo && stream != audioIndex) {
            av_packet_unref(packet);
            return;
        }
        double base = isVideo ? videoTimeBase : audioTimeBase;
        long ts = packet.dts() != AV_NOPTS_VALUE ? packet.dts() : packet.pts();
        double time = Double.NaN;
        if (ts != AV_NOPTS_VALUE) {
            long last = isVideo ? lastVideoTs : lastAudioTs;
            if (skipDuplicates && ts <= last) {
                av_packet_unref(packet); // 重连后从前一个关键帧读起，已经读过的不要重复
                return;
            }
            time = ts * base - startTime + smoothJump(isVideo, ts * base - startTime, last != Long.MIN_VALUE);
            if (isVideo) {
                lastVideoTs = ts;
                lastVideoTime = time;
            } else {
                lastAudioTs = ts;
                lastAudioTime = time;
            }
            long shift = Math.round((isVideo ? videoOffset : audioOffset) / base);
            if (shift != 0) {
                if (packet.pts() != AV_NOPTS_VALUE) {
                    packet.pts(packet.pts() + shift);
                }
                if (packet.dts() != AV_NOPTS_VALUE) {
                    packet.dts(packet.dts() + shift);
                }
            }
        }
        AVPacket copy = av_packet_alloc();
        av_packet_move_ref(copy, packet);
        synchronized (lock) {
            if (!isVideo && !hasAudio) { // 声卡打不开时声音已被放弃
                av_packet_free(copy);
                return;
            }
            (isVideo ? videoPackets : audioPackets).add(new Packet(copy, serial, time, copy.size() + 256));
            if (isVideo) {
                videoGap = false;
                if (hasAudio && !audioGap && audioPackets.isEmpty() && videoPackets.seconds() > GAP_SECONDS) {
                    audioGap = true;
                    rebaseClock();
                    clockSpeed = speed;
                }
            } else {
                audioGap = false;
                videoGap |= hasVideo && !stillPicture && videoPackets.isEmpty() && ready.isEmpty()
                        && audioPackets.seconds() > GAP_SECONDS;
            }
            tryStart();
            lock.notifyAll();
        }
    }

    /**
     * 拼接的 ts 文件、直播换段时时间戳会突然跳到别处，这里把它接成连续的，返回当前修正量。
     * 画面和声音跳变的时刻不同，各自修正；两者算出来几乎一样时用同一个值，避免音画错位。
     */
    private double smoothJump(boolean isVideo, double raw, boolean hasLast) {
        double offset = isVideo ? videoOffset : audioOffset;
        if (!mayJump || !hasLast) {
            return offset;
        }
        double last = isVideo ? lastVideoTime : lastAudioTime;
        double delta = raw + offset - last;
        if (delta > -1.0 && delta < 10.0) {
            return offset;
        }
        double fixed = last + (isVideo ? videoFrameSeconds : 0.02) - raw;
        double other = isVideo ? audioOffset : videoOffset;
        if (Math.abs(other - fixed) < 0.5) {
            fixed = other;
        }
        LOGGER.info("[VPlayer] {}时间戳跳变 {}s，已接续", isVideo ? "画面" : "声音",
                String.format(Locale.ROOT, "%.1f", delta));
        if (isVideo) {
            videoOffset = fixed;
        } else {
            audioOffset = fixed;
        }
        return fixed;
    }

    private void seekInput(double target) throws MediaException {
        untouched = false;
        synchronized (lock) {
            resetForSeek(target);
            if (!Double.isNaN(seekTarget) && Math.abs(seekTarget - target) < 1e-9) {
                seekTarget = Double.NaN;
            }
        }
        lostConnection = null;
        reconnects = 0;
        if (input == null) {
            openInput(); // 之前断线后没能连上，借这次操作再试一次
        }
        skipDuplicates = false;
        lastVideoTs = lastAudioTs = Long.MIN_VALUE;
        lastVideoTime = lastAudioTime = target;
        videoOffset = audioOffset = 0;
        int r = avformat_seek_file(input, -1, Long.MIN_VALUE, startTimeUs + (long) (target * 1e6), Long.MAX_VALUE,
                AVSEEK_FLAG_BACKWARD);
        if (r < 0) {
            if (stopping) {
                return;
            }
            LOGGER.warn("[VPlayer] 跳转失败（{}）: {}s", errorText(r), String.format(Locale.ROOT, "%.1f", target));
            if (target <= 0.5) {
                // 不支持跳转的源要回到开头，只能重新打开
                avformat_close_input(input);
                input = null;
                openInput();
            }
            synchronized (lock) {
                skipUntil = Double.NEGATIVE_INFINITY; // 接着当前读到的地方播
            }
        }
    }

    /** 丢弃所有旧数据，进入缓冲阶段（调用者必须持有 lock）。 */
    private void resetForSeek(double target) {
        serial++;
        videoPackets.clear();
        audioPackets.clear();
        spare.addAll(ready);
        ready.clear();
        skipUntil = target;
        readEnd = false;
        videoEnd = false;
        audioEnd = false;
        videoGap = false;
        audioGap = false;
        audioReadyPts = Double.NaN;
        decodedEnd = 0;
        priming = true;
        rebuffering = false;
        showNextFrame = true;
        setClock(target);
        lock.notifyAll();
    }

    /**
     * 连接断了：重新打开并从断开的位置接着读，已经缓冲的内容照常播放，观众基本无感。
     * 返回 true 表示可以继续读（已接上，或者用户要求跳转）；多次失败返回 false，原因记在 lostConnection。
     */
    private boolean reconnect(int error) throws InterruptedException {
        MediaException reason = new MediaException("screen.vplayer.error.network", errorText(error));
        long giveUpAt = System.nanoTime() + MAX_RECONNECT_NANOS;
        while (reconnects < MAX_RECONNECTS && System.nanoTime() < giveUpAt && !stopping) {
            reconnects++;
            LOGGER.warn("[VPlayer] 连接中断（{}），第 {} 次重连… 已读到 {}s", reason.getMessage(),
                    reconnects, String.format(Locale.ROOT, "%.1f", readTime()));
            synchronized (lock) {
                long until = System.nanoTime() + 400_000_000L * reconnects;
                while (!stopping && Double.isNaN(seekTarget) && System.nanoTime() < until) {
                    lock.wait(50);
                }
                if (!Double.isNaN(seekTarget)) {
                    return true;
                }
            }
            reason = reopen();
            if (reason == null) {
                packetsSinceReconnect = 0;
                reconnectedAt = readTime();
                return true;
            }
        }
        lostConnection = reason;
        return false;
    }

    /** 重新打开并定位到断开的地方，成功返回 null。 */
    private MediaException reopen() {
        int oldVideo = videoIndex;
        int oldAudio = audioIndex;
        boolean live = duration <= 0;
        double keepVideoOffset = videoOffset;
        double keepAudioOffset = audioOffset;
        if (input != null) {
            avformat_close_input(input);
            input = null;
        }
        try {
            openInput();
        } catch (MediaException e) {
            videoIndex = oldVideo;
            audioIndex = oldAudio;
            return e;
        }
        if (videoIndex != oldVideo || audioIndex != oldAudio) {
            return new MediaException("screen.vplayer.error.network", "stream layout changed");
        }
        if (live) {
            // 直播没有"断点"，直接从最新的地方继续
            synchronized (lock) {
                resetForSeek(0);
                skipUntil = Double.NEGATIVE_INFINITY;
            }
            lastVideoTs = lastAudioTs = Long.MIN_VALUE;
            lastVideoTime = lastAudioTime = 0;
            return null;
        }
        videoOffset = keepVideoOffset;
        audioOffset = keepAudioOffset;
        skipDuplicates = videoOffset == 0 && audioOffset == 0;
        // 两路读到的位置不完全一样，从较早的一路往前一点开始，重复的部分会被跳过
        double from = Math.max(Math.min(lastVideoTime, lastAudioTime), readTime() - 5) - 1;
        avformat_seek_file(input, -1, Long.MIN_VALUE, startTimeUs + (long) (Math.max(0, from) * 1e6),
                Long.MAX_VALUE, AVSEEK_FLAG_BACKWARD);
        return null;
    }

    /** 文件读完后，等缓冲里的内容播完。返回 false 表示等待期间来了跳转 / 停止请求。 */
    private boolean awaitPlayedOut() throws Exception {
        synchronized (lock) {
            while (!stopping && Double.isNaN(seekTarget)) {
                boolean decoded = (!hasVideo || videoEnd) && (!hasAudio || audioEnd);
                if (decoded) {
                    tryStart();
                    if (priming && ready.isEmpty()) {
                        if (phase == Phase.LOADING) {
                            throw new MediaException("screen.vplayer.error.no_stream", url);
                        }
                        return true;
                    }
                    if (!priming && now() >= decodedEnd - 0.005) {
                        return true;
                    }
                }
                lock.wait(20);
            }
            return false;
        }
    }

    // ------------------------------------------------------------------ 解码公用

    private static AVCodecContext openDecoder(AVCodecParameters par) throws MediaException {
        AVCodec codec = avcodec_find_decoder(par.codec_id());
        if (codec == null) {
            throw new MediaException("screen.vplayer.error.codec", avcodec_get_name(par.codec_id()).getString());
        }
        AVCodecContext ctx = avcodec_alloc_context3(codec);
        avcodec_parameters_to_context(ctx, par);
        ctx.thread_count(0); // 自动多线程
        int r = avcodec_open2(ctx, codec, (AVDictionary) null);
        if (r < 0) {
            avcodec_free_context(ctx);
            throw new MediaException("screen.vplayer.error.codec",
                    avcodec_get_name(par.codec_id()).getString() + ": " + errorText(r));
        }
        return ctx;
    }

    // ------------------------------------------------------------------ 画面线程

    private void videoThread(AVCodecParameters par) {
        AVCodecContext ctx = null;
        AVFrame frame = null;
        FrameConverter converter = null;
        int current = -1;
        double lastPts = Double.NaN;
        try {
            ctx = openDecoder(par);
            frame = av_frame_alloc();
            converter = new FrameConverter();
            while (true) {
                Packet p = takeVideoPacket();
                if (p == null) {
                    break;
                }
                try {
                    if (p.serial != current) {
                        if (current != -1) {
                            avcodec_flush_buffers(ctx);
                        }
                        current = p.serial;
                        lastPts = Double.NaN;
                        converter.lastQueuedPts = Double.NEGATIVE_INFINITY;
                    }
                    avcodec_send_packet(ctx, p.data);
                    boolean valid = true;
                    while (valid && avcodec_receive_frame(ctx, frame) >= 0) {
                        double length = frame.duration() > 0 ? frame.duration() * videoTimeBase : videoFrameSeconds;
                        long ts = frame.best_effort_timestamp();
                        double pts = ts != AV_NOPTS_VALUE ? ts * videoTimeBase - startTime
                                : Double.isNaN(lastPts) ? 0 : lastPts + length;
                        lastPts = pts;
                        valid = presentLater(ctx, converter, frame, pts, length, current);
                    }
                    if (p.data == null) {
                        synchronized (lock) {
                            if (current == serial) {
                                videoEnd = true;
                                tryStart();
                                lock.notifyAll();
                            }
                        }
                    }
                } finally {
                    p.free();
                }
            }
        } catch (Throwable t) {
            fail(t);
        } finally {
            if (converter != null) {
                converter.close();
            }
            if (frame != null) {
                av_frame_free(frame);
            }
            if (ctx != null) {
                avcodec_free_context(ctx);
            }
            avcodec_parameters_free(par);
            synchronized (lock) {
                framePoolClosed = true;
                ready.forEach(VideoFrame::free);
                spare.forEach(VideoFrame::free);
                ready.clear();
                spare.clear();
            }
        }
    }

    private Packet takeVideoPacket() throws InterruptedException {
        synchronized (lock) {
            long emptySince = System.nanoTime();
            while (!stopping) {
                Packet p = videoPackets.poll();
                if (p != null) {
                    lock.notifyAll();
                    return p;
                }
                lock.wait(50);
                if (needAudio() || stillPicture || videoGap || paused || !ready.isEmpty()) {
                    emptySince = System.nanoTime(); // 有声音时由声音线程判断断流
                } else if (System.nanoTime() - emptySince > 200_000_000L) {
                    enterRebuffer();
                }
            }
            return null;
        }
    }

    /** 把一帧画面排进待显示队列；返回 false 表示这一帧所属的进度已经作废。 */
    private boolean presentLater(AVCodecContext ctx, FrameConverter converter, AVFrame frame, double pts,
                                 double length, int current) throws Exception {
        int[] size = converter.targetSize(frame);
        VideoFrame out = null;
        synchronized (lock) {
            if (serial != current || stopping) {
                return false;
            }
            decodedEnd = Math.max(decodedEnd, pts + length);
            double from = skipPoint();
            if (pts + length * 0.5 < from) {
                // 跳转后从关键帧解到目标位置，中间的不显示；离目标还远时连无人引用的帧也不用解
                ctx.skip_frame(from - pts > Math.max(1.0, length * 40) ? AVDISCARD_NONREF : AVDISCARD_DEFAULT);
                return true;
            }
            double late = clockRunning() ? now() - (pts + length) : 0;
            // 解码跟不上时跳过无人引用的帧，追上后恢复
            ctx.skip_frame(late > 0.3 ? AVDISCARD_NONREF : late > 0 ? ctx.skip_frame() : AVDISCARD_DEFAULT);
            boolean recentlyShown = System.nanoTime() - lastShownNanos < 200_000_000L;
            if (late > 0.02 && (recentlyShown || !ready.isEmpty())) {
                return true; // 已经过时，直接丢掉，省下格式转换
            }
            double gap = pts - converter.lastQueuedPts;
            if (gap >= 0 && gap < speed / MAX_PRESENT_RATE) {
                return true;
            }
            while (out == null) {
                if (serial != current || stopping) {
                    return false;
                }
                VideoFrame f = spare.poll();
                if (f != null) {
                    if (f.matches(size[0], size[1])) {
                        out = f;
                    } else {
                        f.free();
                        framesAllocated--;
                    }
                } else if (framesAllocated < FRAME_POOL) {
                    framesAllocated++;
                    break;
                } else {
                    lock.wait(100);
                }
            }
        }
        if (out == null) {
            out = new VideoFrame(size[0], size[1]);
        }
        converter.convert(frame, out);
        out.pts = pts;
        synchronized (lock) {
            if (serial != current || stopping) {
                spare.add(out);
                return false;
            }
            converter.lastQueuedPts = pts;
            ready.add(out);
            tryStart();
        }
        return true;
    }

    /** 解码出来的 YUV → 限定尺寸内的 RGBA。 */
    private final class FrameConverter {
        private SwsContext sws = null;
        private long colorKey = Long.MIN_VALUE;
        private final PointerPointer<BytePointer> dst = new PointerPointer<>(4);
        private final IntPointer dstStride = new IntPointer(4);
        private final int[] size = new int[2];
        double lastQueuedPts = Double.NEGATIVE_INFINITY;

        int[] targetSize(AVFrame frame) {
            int w = frame.width();
            int h = frame.height();
            // 带旋转标记的视频按转正后的方向限制尺寸
            boolean sideways = rotation == 90 || rotation == 270;
            double scale = Math.min(1.0, Math.min((double) (sideways ? maxHeight : maxWidth) / w,
                    (double) (sideways ? maxWidth : maxHeight) / h));
            size[0] = Math.max(2, (int) Math.round(w * scale));
            size[1] = Math.max(2, (int) Math.round(h * scale));
            return size;
        }

        void convert(AVFrame frame, VideoFrame out) throws MediaException {
            int w = frame.width();
            int h = frame.height();
            int format = frame.format();
            long before = sws == null ? 0 : sws.address();
            // RGB0：第四个字节固定写 255，带透明通道的视频也不会变成半透明
            sws = sws_getCachedContext(sws, w, h, format, out.width, out.height, AV_PIX_FMT_RGB0, SWS_BILINEAR,
                    null, null, (DoublePointer) null);
            if (sws == null || sws.isNull()) {
                sws = null;
                throw new MediaException("screen.vplayer.error.codec", "pixel format " + format);
            }
            int space = frame.colorspace();
            if (space == AVCOL_SPC_UNSPECIFIED || space == AVCOL_SPC_RGB) {
                space = h >= 720 ? AVCOL_SPC_BT709 : AVCOL_SPC_SMPTE170M;
            }
            int fullRange = frame.color_range() == AVCOL_RANGE_JPEG || format == AV_PIX_FMT_YUVJ420P
                    || format == AV_PIX_FMT_YUVJ422P || format == AV_PIX_FMT_YUVJ444P ? 1 : 0;
            long key = space * 2L + fullRange;
            if (key != colorKey || before != sws.address()) {
                // 不设置的话高清视频会按标清的颜色标准解释，红绿色明显偏
                colorKey = key;
                sws_setColorspaceDetails(sws, sws_getCoefficients(space), fullRange,
                        sws_getCoefficients(SWS_CS_DEFAULT), 1, 0, 1 << 16, 1 << 16);
            }
            dst.put(0, out.data);
            dstStride.put(0, out.stride());
            sws_scale(sws, frame.data(), frame.linesize(), 0, h, dst, dstStride);
        }

        void close() {
            if (sws != null) {
                sws_freeContext(sws);
                sws = null;
            }
            dst.deallocate();
            dstStride.deallocate();
        }
    }

    // ------------------------------------------------------------------ 声音线程

    private void audioThread(AVCodecParameters par) {
        AVCodecContext ctx = null;
        AVFrame frame = null;
        AudioConverter converter = null;
        AudioWriter writer = new AudioWriter();
        int current = -1;
        try {
            Thread.currentThread().setPriority(Thread.MAX_PRIORITY - 1);
            ctx = openDecoder(par);
            frame = av_frame_alloc();
            converter = new AudioConverter();
            double nextPts = Double.NaN;
            while (true) {
                Packet p = takeAudioPacket();
                if (p == null) {
                    break;
                }
                try {
                    if (p.serial != current) {
                        if (current != -1) {
                            avcodec_flush_buffers(ctx);
                            writer.discard();
                        }
                        current = p.serial;
                        nextPts = Double.NaN;
                    }
                    avcodec_send_packet(ctx, p.data);
                    boolean valid = true;
                    while (valid && avcodec_receive_frame(ctx, frame) >= 0) {
                        int rate = writer.open(frame.sample_rate());
                        int frames = converter.convert(frame, rate);
                        long ts = frame.best_effort_timestamp();
                        double pts = ts != AV_NOPTS_VALUE ? ts * audioTimeBase - startTime
                                : Double.isNaN(nextPts) ? 0 : nextPts;
                        nextPts = pts + (double) frames / rate;
                        valid = writer.play(converter.pcm, frames, pts, current);
                    }
                    if (p.data == null && writer.drain(current)) {
                        synchronized (lock) {
                            if (current == serial) {
                                audioEnd = true;
                                rebaseClock();
                                clockSpeed = speed;
                                tryStart();
                                lock.notifyAll();
                            }
                        }
                    }
                } finally {
                    p.free();
                }
            }
        } catch (Throwable t) {
            // 声音出问题（没有声卡、编码不支持等）不影响看画面
            LOGGER.warn("[VPlayer] 声音不可用，仅播放画面: {}", t.toString());
            boolean onlyAudio;
            synchronized (lock) {
                rebaseClock();
                hasAudio = false;
                audioGivenUp = true;
                clockSpeed = speed;
                audioPackets.clear();
                onlyAudio = !hasVideo;
                tryStart();
                lock.notifyAll();
            }
            if (onlyAudio) {
                fail(new MediaException("screen.vplayer.error.audio", t.toString()));
            }
        } finally {
            writer.close();
            if (converter != null) {
                converter.close();
            }
            if (frame != null) {
                av_frame_free(frame);
            }
            if (ctx != null) {
                avcodec_free_context(ctx);
            }
            avcodec_parameters_free(par);
        }
    }

    private Packet takeAudioPacket() throws InterruptedException {
        synchronized (lock) {
            long emptySince = System.nanoTime();
            while (!stopping) {
                Packet p = audioPackets.poll();
                if (p != null) {
                    lock.notifyAll();
                    return p;
                }
                lock.wait(20);
                if (paused || audioEnd || audioGap) {
                    emptySince = System.nanoTime();
                } else if (System.nanoTime() - emptySince > 150_000_000L) {
                    enterRebuffer(); // 声卡缓冲也快放完了
                }
            }
            return null;
        }
    }

    /** 任意声道 / 采样格式 → 16bit 双声道（5.1 会正确混成立体声）。 */
    private static final class AudioConverter {
        private SwrContext swr = null;
        private int inRate;
        private int inFormat;
        private int inChannels;
        private int outRate;
        private BytePointer buffer = new BytePointer(16384);
        private final PointerPointer<BytePointer> out = new PointerPointer<>(1);
        short[] pcm = new short[8192];

        int convert(AVFrame frame, int rate) throws MediaException {
            int channels = frame.ch_layout().nb_channels();
            if (swr == null || inRate != frame.sample_rate() || inFormat != frame.format()
                    || inChannels != channels || outRate != rate) {
                init(frame, rate, channels);
            }
            int capacity = swr_get_out_samples(swr, frame.nb_samples()) + 32;
            if (buffer.capacity() < capacity * 4L) {
                buffer.deallocate();
                buffer = new BytePointer(capacity * 4L * 2);
            }
            out.put(0, buffer);
            int n = swr_convert(swr, out, capacity, frame.extended_data(), frame.nb_samples());
            if (n <= 0) {
                return 0;
            }
            if (pcm.length < n * 2) {
                pcm = new short[n * 4];
            }
            new ShortPointer(buffer).get(pcm, 0, n * 2);
            return n;
        }

        private void init(AVFrame frame, int rate, int channels) throws MediaException {
            if (swr != null) {
                swr_free(swr);
            }
            swr = new SwrContext(null);
            try (AVChannelLayout stereo = new AVChannelLayout(); AVChannelLayout guess = new AVChannelLayout()) {
                av_channel_layout_default(stereo, AudioSink.CHANNELS);
                AVChannelLayout in = frame.ch_layout();
                if (in.order() == AV_CHANNEL_ORDER_UNSPEC) {
                    av_channel_layout_default(guess, channels);
                    in = guess;
                }
                int r = swr_alloc_set_opts2(swr, stereo, AV_SAMPLE_FMT_S16, rate, in, frame.format(),
                        frame.sample_rate(), 0, null);
                if (r >= 0) {
                    r = swr_init(swr);
                }
                if (r < 0) {
                    throw new MediaException("screen.vplayer.error.audio", errorText(r));
                }
            }
            inRate = frame.sample_rate();
            inFormat = frame.format();
            inChannels = channels;
            outRate = rate;
        }

        void close() {
            if (swr != null) {
                swr_free(swr);
            }
            buffer.deallocate();
            out.deallocate();
        }
    }

    /** 声音线程专用：把样本按时钟写进声卡，并反过来用声卡的进度校准时钟。 */
    private final class AudioWriter {
        private AudioSink sink = null;
        private boolean sinkPaused = false;
        /** 声卡缓冲里按先后排列的声音：{真实时长, 倍速}。切换倍速后新旧会同时存在。 */
        private final ArrayDeque<double[]> queued = new ArrayDeque<>();

        /** 按声卡剩余时长丢掉已经播出的部分，返回剩下的声音对应多少秒视频。 */
        private double queuedMedia(double pending) {
            double total = 0;
            for (double[] q : queued) {
                total += q[0];
            }
            double played = total - pending;
            while (played > 0 && !queued.isEmpty()) {
                double[] head = queued.peek();
                if (head[0] > played) {
                    head[0] -= played;
                    break;
                }
                played -= head[0];
                queued.poll();
            }
            double media = 0;
            for (double[] q : queued) {
                media += q[0] * q[1];
            }
            return media;
        }

        int open(int sourceRate) throws Exception {
            if (sink == null) {
                int rate = sourceRate == 44100 || sourceRate == 48000 ? sourceRate : 48000;
                sink = new AudioSink(rate);
                LOGGER.info("[VPlayer] 音频输出已打开: {}Hz", rate);
            }
            return sink.sampleRate();
        }

        /** 处理暂停；返回 false 表示当前数据已作废。 */
        private boolean checkpoint(int current) throws InterruptedException {
            while (true) {
                boolean wantPause;
                synchronized (lock) {
                    if (stopping || serial != current) {
                        return false;
                    }
                    wantPause = paused;
                }
                if (!wantPause) {
                    if (sinkPaused) {
                        sink.resume();
                        sinkPaused = false;
                    }
                    return true;
                }
                if (!sinkPaused && sink != null) {
                    sink.pause();
                    sinkPaused = true;
                }
                synchronized (lock) {
                    while (paused && !stopping && serial == current) {
                        lock.wait();
                    }
                }
            }
        }

        boolean play(short[] pcm, int frames, double pts, int current) throws InterruptedException {
            int rate = sink.sampleRate();
            int done = 0;
            synchronized (lock) {
                if (stopping || serial != current) {
                    return false;
                }
                decodedEnd = Math.max(decodedEnd, pts + (double) frames / rate);
                done = skipped(pts, frames, rate, skipPoint());
                if (done >= frames) {
                    return true;
                }
                while (priming) {
                    audioReadyPts = pts + (double) done / rate;
                    tryStart();
                    if (!priming) {
                        break;
                    }
                    lock.wait();
                    if (stopping || serial != current) {
                        return false;
                    }
                }
                done = Math.max(done, skipped(pts, frames, rate, skipUntil)); // 等待期间目标可能又往前走了
            }
            int piece = rate / 50; // 20 毫秒一段：暂停 / 停止 / 调音量都能很快生效
            while (done < frames) {
                if (!checkpoint(current)) {
                    return false;
                }
                int n = Math.min(piece, frames - done);
                double at = pts + (double) done / rate;
                double currentSpeed;
                double waiting = queuedMedia(sink.pendingSeconds()); // 查询声卡可能会慢，不能放在锁里
                synchronized (lock) {
                    currentSpeed = speed;
                    double lead = at - (now() + waiting);
                    if (lead > 0.1) {
                        // 声音还没到该响的时候（片头无声、中间有空白），等时钟走到
                        lock.wait(Math.max(1, Math.min(40, (long) (lead / currentSpeed * 1000))));
                        continue;
                    }
                    if (lead < -0.3) {
                        done += n; // 落后太多，跳过去追上画面
                        continue;
                    }
                }
                sink.write(pcm, done, n, currentSpeed, volume);
                done += n;
                double[] tail = queued.peekLast();
                double length = (double) n / rate / currentSpeed;
                if (tail != null && tail[1] == currentSpeed) {
                    tail[0] += length;
                } else {
                    queued.add(new double[]{length, currentSpeed});
                }
                double heard = pts + (double) done / rate - queuedMedia(sink.pendingSeconds());
                double heardSpeed = queued.isEmpty() ? currentSpeed : queued.peek()[1];
                synchronized (lock) {
                    if (serial == current && clockRunning()) {
                        syncClock(heard, heardSpeed);
                    }
                }
            }
            return true;
        }

        /** 这段声音里有多少个样本早于起播位置。 */
        private static int skipped(double pts, int frames, int rate, double from) {
            return pts < from ? (int) Math.min(frames, Math.round((from - pts) * rate)) : 0;
        }

        /** 等声卡把剩余的声音放完；返回 false 表示被打断。 */
        boolean drain(int current) throws InterruptedException {
            long end = System.nanoTime() + 1_000_000_000L;
            while (sink != null && System.nanoTime() < end) {
                if (!checkpoint(current)) {
                    return false;
                }
                if (sink.pendingSeconds() < 0.01) {
                    break;
                }
                synchronized (lock) {
                    lock.wait(10);
                }
            }
            return true;
        }

        void discard() {
            if (sink != null) {
                sink.discard();
                sinkPaused = false;
                queued.clear();
            }
        }

        void close() {
            if (sink != null) {
                try {
                    sink.close();
                } catch (Exception e) {
                    LOGGER.debug("[VPlayer] 关闭声卡输出失败", e);
                }
                sink = null;
            }
        }
    }
}
