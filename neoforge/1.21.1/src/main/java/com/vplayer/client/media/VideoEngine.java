package com.vplayer.client.media;

import com.vplayer.VPlayerConfig;
import com.vplayer.VPlayerMod;
import com.vplayer.block.ScreenBlockEntity;
import com.vplayer.block.ScreenGrid;
import com.vplayer.client.ClientNet;
import com.vplayer.client.VPlayerNatives;
import com.vplayer.client.render.ScreenGroups;
import com.vplayer.net.ScreenControlPayload;
import com.vplayer.sync.Playback;
import com.vplayer.sync.PlaybackSync;
import com.vplayer.sync.SyncClock;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 客户端播放管理：每块大屏一个会话，把播放器（{@link MediaPlayer}）和游戏里的屏幕、纹理对应起来。
 * 所有方法都在游戏主线程（渲染线程）调用，并且都不会阻塞。
 */
public final class VideoEngine {

    public static final int STATE_STOPPED = 0;
    public static final int STATE_PLAYING = 1;
    public static final int STATE_PAUSED = 2;
    public static final int STATE_LOADING = 3;

    /** 屏幕多久没被画到就算"看不见"，看不见时不上传画面。 */
    private static final long UNSEEN_NANOS = 500_000_000L;
    /** 离屏幕这么远（格）就看不见也听不见了，停止解码；走回来时按时间线接着放。两个值错开，避免在边界上反复开关。 */
    private static final double SLEEP_DISTANCE = 176;
    private static final double WAKE_DISTANCE = 164;
    /** 向服务端汇报进度的间隔；开始播放 / 缓冲结束时会提前汇报。 */
    private static final long REPORT_NANOS = 5_000_000_000L;
    private static final long REPORT_SOON_NANOS = 1_000_000_000L;
    /** 和大家相差多少秒才跳过去对齐。跳转要重新缓冲，小偏差不值得。 */
    private static final double MAX_DRIFT = 1.0;
    /** 两次对齐之间至少隔多久；一直对不齐（网速太慢等）就加倍，免得不停地跳。 */
    private static final long FIX_NANOS = 10_000_000_000L;
    private static final long FIX_NANOS_MAX = 120_000_000_000L;

    private static final VideoEngine INSTANCE = new VideoEngine();
    /** 还在运行的播放器，供游戏进程退出时统一静音。 */
    private static final Set<MediaPlayer> LIVE = ConcurrentHashMap.newKeySet();

    static {
        // 正常退出由"离开世界"事件处理；这里兜底崩溃、强制结束等情况，保证声音立刻停下
        Runtime.getRuntime().addShutdownHook(new Thread(() -> LIVE.forEach(MediaPlayer::close), "VPlayer-shutdown"));
    }

    private final Map<BlockPos, Session> sessions = new LinkedHashMap<>();
    /** 刚收到的方块数据里带着的播放，等这一刻的区块都到齐后再处理。 */
    private final Map<Long, Pending> pending = new LinkedHashMap<>();
    /** 玩家给每块屏幕调的音量：走远再回来、重新加入播放时要保持不变。 */
    private final Map<Place, Float> volumes = new HashMap<>();
    /** 同上，按播放编号记：大屏跨区块时先到的只是一小块，主屏位置还没定下来，靠编号才认得出。 */
    private final Map<Long, Float> volumesById = new HashMap<>();

    private record Place(ResourceKey<Level> dimension, BlockPos master) {}

    private record Pending(Level level, String url, PlaybackSync sync, Set<BlockPos> cells) {}

    public static VideoEngine get() {
        return INSTANCE;
    }

    // ------------------------------------------------------------------ 与服务端同步

    /** 处理服务端广播的操作，sync 是操作之后的时间线。 */
    public void applyState(BlockPos pos, String url, boolean loop, byte action, float value, PlaybackSync sync) {
        Level level = Minecraft.getInstance().level;
        if (level == null || !(level.getBlockEntity(pos) instanceof ScreenBlockEntity)) {
            return; // 区块还没到，时间线会随区块数据一起来
        }
        if (!sync.active()) {
            apply(pos, url, loop, action, value);
            return;
        }
        SyncClock.sample(sync.sent());
        ScreenGrid.Group group = ScreenGrid.groupFor(level, pos);
        session(group.master()).control(url, action, value, sync, group);
    }

    /** 服务端对进度汇报的答复，或时间线有变化时的通知。 */
    public void onSync(PlaybackSync sync, boolean gone) {
        SyncClock.sample(sync.sent());
        for (Session session : sessions.values()) {
            if (session.sync.id() == sync.id()) {
                if (gone) {
                    session.stop();
                } else {
                    session.adopt(sync);
                    session.correct();
                }
                return;
            }
        }
    }

    /** 收到方块数据（玩家进入范围、区块重新加载时）：屏幕正在播放的话，稍后加入。 */
    public void syncBlock(BlockPos pos, String url, boolean loop, String syncText) {
        PlaybackSync sync = PlaybackSync.parse(syncText);
        Level level = Minecraft.getInstance().level;
        if (!sync.active() || level == null) {
            syncUrl(pos, url, loop);
            return;
        }
        SyncClock.sample(sync.sent());
        Pending old = pending.get(sync.id());
        Set<BlockPos> cells = old == null ? new HashSet<>() : old.cells;
        cells.add(pos.immutable());
        pending.put(sync.id(), new Pending(level, url, sync, cells));
    }

    private void joinPending(Level level) {
        for (Pending p : pending.values()) {
            ScreenGrid.Group best = null;
            for (BlockPos cell : p.cells) {
                if (p.level != level || best != null && best.cells().contains(cell)
                        || !(level.getBlockEntity(cell) instanceof ScreenBlockEntity)) {
                    continue;
                }
                ScreenGrid.Group group = ScreenGroups.get(level, cell);
                if (best == null || group.isPreferredOver(best)) {
                    best = group;
                }
            }
            if (best != null) {
                join(level, p, best);
            }
        }
        pending.clear();
    }

    private void join(Level level, Pending p, ScreenGrid.Group group) {
        for (Map.Entry<BlockPos, Session> e : sessions.entrySet()) {
            Session session = e.getValue();
            if (session.sync.id() == p.sync.id()) {
                session.adopt(p.sync);
                // 大屏跨好几个区块时是一块一块到的：先到的小块已经开始放了，更大的部分到了就搬过去
                if (!e.getKey().equals(group.master()) && group.isPreferredOver(ScreenGroups.get(level, e.getKey()))) {
                    move(e.getKey(), group.master());
                }
                return;
            }
        }
        Session session = session(group.master());
        if (session.sync.id() < p.sync.id()) {
            session.join(p.url, p.sync, group);
        }
    }

    /** 直接操作本机的播放，不经过服务端（pos 为被操作的屏幕方块，自动解析到组合主屏）。 */
    public void apply(BlockPos pos, String url, boolean loop, byte action, float value) {
        BlockPos key = resolveMaster(pos);
        if (key == null) {
            return;
        }
        if (action == ScreenControlPayload.ACTION_PLAY) {
            session(key).play(MediaUrl.clean(url), loop);
            return;
        }
        Session session = sessions.get(key);
        if (session == null) {
            return;
        }
        switch (action) {
            case ScreenControlPayload.ACTION_PAUSE -> session.pause();
            case ScreenControlPayload.ACTION_STOP -> session.stop();
            case ScreenControlPayload.ACTION_SEEK -> session.seek(value);
            case ScreenControlPayload.ACTION_SPEED -> session.setSpeed(value);
            case ScreenControlPayload.ACTION_RANGE -> session.setAudioRange((int) value);
            case ScreenControlPayload.ACTION_LOOP -> session.setLoop(loop);
            default -> {
            }
        }
    }

    private Session session(BlockPos master) {
        return sessions.computeIfAbsent(master, k -> {
            Session session = new Session();
            session.userVolume = savedVolume(session.level, master);
            return session;
        });
    }

    private float savedVolume(Level level, BlockPos master) {
        return level == null ? VPlayerConfig.DEFAULT_VOLUME
                : volumes.getOrDefault(new Place(level.dimension(), master), VPlayerConfig.DEFAULT_VOLUME);
    }

    /** 当前会话正在使用的地址（给界面回显用，避免地址框空掉后重贴地址导致重新加载）。 */
    public String getSourceUrl(BlockPos master) {
        Session session = master == null ? null : sessions.get(master);
        return session == null ? "" : session.url;
    }

    /** 方块实体数据同步：只更新正在播放的同一个视频的循环开关，不改变播放状态。 */
    public void syncUrl(BlockPos pos, String url, boolean loop) {
        Level level = Minecraft.getInstance().level;
        if (sessions.isEmpty() || level == null) {
            return; // 区块加载时每一格都会调用，没有播放就不要去计算合并
        }
        Session session = sessions.get(ScreenGroups.get(level, pos).master());
        // 大屏里没播放过的格子地址是空的，不能拿它覆盖会话正在播放的地址
        if (session != null && !session.url.isEmpty() && session.url.equals(MediaUrl.clean(url))) {
            session.setLoop(loop);
        }
    }

    private static BlockPos resolveMaster(BlockPos pos) {
        Level level = Minecraft.getInstance().level;
        return level == null ? null : ScreenGrid.masterFor(level, pos);
    }

    public int getState(BlockPos master) {
        Session session = sessions.get(master);
        return session == null ? STATE_STOPPED : session.state();
    }

    public float getVolume(BlockPos master) {
        Session session = sessions.get(master);
        return session == null ? savedVolume(Minecraft.getInstance().level, master) : session.userVolume;
    }

    public void setVolume(BlockPos master, float volume) {
        Session session = session(master);
        session.userVolume = Math.max(0.0f, Math.min(1.0f, volume));
        volumes.put(new Place(session.level.dimension(), master.immutable()), session.userVolume);
        if (session.sync.active()) {
            volumesById.put(session.sync.id(), session.userVolume);
        }
    }

    /** 渲染器取画面用的纹理；没有画面返回 null。 */
    public ResourceLocation getTexture(BlockPos master) {
        Session session = sessions.get(master);
        if (session == null) {
            return null;
        }
        session.lastSeen = System.nanoTime();
        return session.texture == null ? null : session.texture.location;
    }

    /** 画面在纹理里的位置，与 {@link #getTexture} 配套使用。 */
    public VideoSurface getSurface(BlockPos master) {
        Session session = sessions.get(master);
        return session == null ? null : session.surface;
    }

    public float getAspect(BlockPos master) {
        VideoSurface surface = getSurface(master);
        return surface == null ? 16f / 9f : surface.aspect();
    }

    /** 当前播放位置（秒）。 */
    public double getPosition(BlockPos master) {
        Session session = sessions.get(master);
        return session == null || session.player == null ? 0 : session.player.position();
    }

    /** 视频总时长（秒），未知返回 0。 */
    public double getDuration(BlockPos master) {
        Session session = sessions.get(master);
        return session == null || session.player == null ? 0 : session.player.duration();
    }

    /** 当前播放倍速。 */
    public double getSpeed(BlockPos master) {
        Session session = sessions.get(master);
        return session == null ? 1.0 : session.speed;
    }

    /** 当前是否循环播放。 */
    public boolean isLoop(BlockPos master) {
        Session session = sessions.get(master);
        return session != null && session.loop;
    }

    /** 本屏幕的声音传播范围（格）。 */
    public int getAudioRange(BlockPos master) {
        Session session = sessions.get(master);
        return session == null ? VPlayerConfig.DEFAULT_AUDIO_RANGE : session.audioRange;
    }

    /** 最近一次播放失败的原因（已翻译）；没有错误返回 null。 */
    public String getError(BlockPos master) {
        Session session = sessions.get(master);
        return session == null ? null : session.error();
    }

    /** 每个渲染帧开始时调用：显示到点的画面。画面按视频自己的帧率走，与游戏帧率互不影响。 */
    public void frame() {
        if (sessions.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        for (Session session : sessions.values()) {
            session.present(now);
        }
    }

    /** 每个客户端游戏刻调用：调整音量、清理失效会话。 */
    public void tick() {
        ScreenGroups.invalidate();
        if (sessions.isEmpty() && pending.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        // 不论用什么方式离开世界 / 切换维度，原来世界里的视频都要停
        sessions.values().removeIf(session -> {
            if (session.level == level) {
                return false;
            }
            session.dispose();
            return true;
        });
        if (level == null) {
            pending.clear();
            return;
        }
        followScreens(level);
        if (!pending.isEmpty()) {
            joinPending(level);
        }
        Vec3 ear = Session.ear();
        float master = mc.options.getSoundSourceVolume(SoundSource.MASTER);
        long now = System.nanoTime();
        sessions.forEach((pos, session) -> {
            session.updateVolume(ScreenGroups.get(level, pos), ear, master);
            session.updateSync(now);
        });
    }

    /**
     * 让会话跟着屏幕走：大屏被扩建、拆掉一部分（包括主屏方块本身）时迁移到新的主屏继续播放，
     * 整块屏幕都没了才停止。
     */
    private void followScreens(Level level) {
        for (BlockPos key : new ArrayList<>(sessions.keySet())) {
            Session session = sessions.get(key);
            ScreenGrid.Group current = level.getBlockEntity(key) instanceof ScreenBlockEntity
                    ? ScreenGroups.get(level, key) : null;
            // 变小了说明被拆掉了一部分，也可能断成了几块：画面留在最大的那块上，与服务端的选择一致
            BlockPos master = current != null && (session.group == null
                    || current.cells().size() >= session.group.cells().size())
                    ? current.master() : largestRemains(level, session.group);
            if (key.equals(master)) {
                continue;
            }
            move(key, master);
        }
    }

    private void move(BlockPos from, BlockPos to) {
        Session session = sessions.remove(from);
        Session existing = to == null ? null : sessions.get(to);
        // 屏幕没了，或者并入了另一块正在播放的屏幕：两块都在播时留下较新的，与服务端的选择一致
        if (to == null || existing != null && existing.busy() && existing.sync.id() >= session.sync.id()) {
            session.dispose();
            return;
        }
        if (existing != null) {
            existing.dispose();
        }
        sessions.put(to, session);
    }

    /** 主屏方块不在了：在原来那块大屏剩下的部分里，选最大的一块，返回它的主屏。 */
    private static BlockPos largestRemains(Level level, ScreenGrid.Group old) {
        ScreenGrid.Group best = null;
        if (old != null) {
            for (BlockPos cell : old.cells()) {
                if (level.getBlockEntity(cell) instanceof ScreenBlockEntity) {
                    ScreenGrid.Group group = ScreenGroups.get(level, cell);
                    if (best == null || group.isPreferredOver(best)) {
                        best = group;
                    }
                }
            }
        }
        return best == null ? null : best.master();
    }

    /** 停止一切播放并释放资源（离开世界时调用）。 */
    public void stopAll() {
        sessions.values().forEach(Session::dispose);
        sessions.clear();
        pending.clear();
        volumes.clear();
        volumesById.clear();
        SyncClock.reset();
    }

    /** 单块大屏的播放会话。 */
    private static final class Session implements MediaPlayer.Timeline {

        private final Level level = Minecraft.getInstance().level;
        private MediaPlayer player = null;
        private VideoTexture texture = null;
        private VideoSurface surface = null;
        /** 上一刻所在的大屏，主屏方块被拆掉时用来找剩下的部分。 */
        private ScreenGrid.Group group = null;
        /** 已取出但还没上传的最新画面（屏幕不在视野内时先留着）。 */
        private VideoFrame held = null;
        private long lastSeen = 0;

        private String url = "";
        private String urlProblem = null;
        private boolean loop = false;
        private double speed = 1.0;
        private float userVolume = VPlayerConfig.DEFAULT_VOLUME;
        private float volume = 0;
        private int audioRange = VPlayerConfig.DEFAULT_AUDIO_RANGE;

        /** 服务端的时间线；读取线程也会用到。没有经过服务端的播放是 NONE。 */
        private volatile PlaybackSync sync = PlaybackSync.NONE;
        /** 离得太远，暂时停止解码。 */
        private boolean asleep = false;
        private double distance = 0;
        private boolean finalReported = false;
        private long lastReport = 0;
        private long nextReport = 0;
        private long nextFix = 0;
        private long fixInterval = FIX_NANOS;

        // ---- 时间线

        /** 现在应该播到哪里；循环播放时折算到视频长度以内。 */
        @Override
        public double positionAt(double duration) {
            if (duration <= 0) {
                return Double.NaN;
            }
            PlaybackSync s = sync;
            double at = s.expected(SyncClock.serverNow());
            if (at < duration) {
                return at;
            }
            return s.loop() ? at % duration : Double.POSITIVE_INFINITY;
        }

        /** 执行服务端广播的操作。 */
        private void control(String newUrl, byte action, float value, PlaybackSync next, ScreenGrid.Group at) {
            if (next.id() < sync.id()) {
                return;
            }
            boolean same = next.id() == sync.id();
            boolean reopen = action == ScreenControlPayload.ACTION_PLAY || action == ScreenControlPayload.ACTION_SEEK;
            if (!same || reopen && !busy()) {
                join(newUrl, next, at); // 新的播放；或者自己这边已经播完 / 出错，重新加入
                return;
            }
            adopt(next);
            if (action == ScreenControlPayload.ACTION_SEEK && player != null) {
                player.follow(this);
            } else if (action == ScreenControlPayload.ACTION_RANGE) {
                setAudioRange((int) value);
            }
        }

        /** 按时间线加入一次播放。 */
        private void join(String newUrl, PlaybackSync next, ScreenGrid.Group at) {
            closePlayer();
            url = MediaUrl.clean(newUrl);
            sync = next;
            loop = next.loop();
            speed = next.speed();
            group = at;
            userVolume = INSTANCE.volumesById.getOrDefault(next.id(), userVolume);
            nextFix = 0;
            fixInterval = FIX_NANOS;
            Vec3 ear = ear();
            distance = ear == null ? 0 : at.distanceTo(ear.x, ear.y, ear.z);
            asleep = distance > WAKE_DISTANCE;
            if (asleep) {
                releaseTexture();
                urlProblem = null;
            } else {
                open();
            }
        }

        /** 换上更新的时间线，过期的忽略。有人操作过的话，照着改变播放状态。 */
        private void adopt(PlaybackSync next) {
            if (next.id() != sync.id() || next.rev() < sync.rev() || next.rev() == sync.rev() && next.sent() < sync.sent()) {
                return;
            }
            boolean changed = next.rev() > sync.rev();
            sync = next;
            if (!changed) {
                return;
            }
            setLoop(next.loop());
            setSpeed(next.speed());
            nextReport = 0;
            if (state() != STATE_STOPPED) {
                if (next.paused()) {
                    player.pause();
                } else {
                    player.resume();
                }
                if (Math.abs(drift()) > MAX_DRIFT) {
                    player.follow(this);
                }
            }
        }

        /** 比大家快（正）或慢（负）多少秒；还在缓冲、直播等没法比较的情况返回 0。 */
        private double drift() {
            if (player == null || player.isBuffering()) {
                return 0;
            }
            double length = player.duration();
            double target = positionAt(length);
            return Double.isFinite(target) ? Playback.wrap(player.position() - target, loop ? length : 0) : 0;
        }

        /** 核对进度，偏差太大就跳过去。只在刚收到服务端的答复时调用，保证对照的是最新的时间线。 */
        private void correct() {
            if (state() != STATE_PLAYING || !sync.running()) {
                return;
            }
            long now = System.nanoTime();
            double drift = drift();
            if (Math.abs(drift) <= MAX_DRIFT) {
                if (now > nextFix + FIX_NANOS_MAX) {
                    fixInterval = FIX_NANOS;
                }
                return;
            }
            if (player.takeChaseFailed()) {
                // 网速或电脑跟不上：再跳一次还是追不上，只会让他一直在缓冲
                fixInterval = FIX_NANOS_MAX;
                nextFix = now + fixInterval;
            }
            if (now < nextFix) {
                return;
            }
            VPlayerMod.LOGGER.info("[VPlayer] 与其他人相差 {} 秒，重新对齐", String.format(Locale.ROOT, "%+.1f", drift));
            nextFix = now + fixInterval;
            fixInterval = Math.min(FIX_NANOS_MAX, fixInterval * 2);
            player.follow(this);
        }

        /** 每个游戏刻：离得太远就停止解码，走近了接着放；按时汇报进度。 */
        private void updateSync(long now) {
            if (!sync.active()) {
                return;
            }
            if (asleep) {
                if (distance < WAKE_DISTANCE) {
                    asleep = false;
                    open();
                }
                return;
            }
            if (distance > SLEEP_DISTANCE && state() != STATE_STOPPED) {
                asleep = true;
                closePlayer();
                releaseTexture();
                return;
            }
            if (player == null) {
                return;
            }
            MediaPlayer.Phase phase = player.phase();
            if (phase == MediaPlayer.Phase.ENDED || phase == MediaPlayer.Phase.FAILED) {
                if (!finalReported) {
                    finalReported = true;
                    report(phase == MediaPlayer.Phase.ENDED ? PlaybackSync.ENDED : PlaybackSync.FAILED);
                }
            } else if (state() != STATE_PLAYING) {
                nextReport = lastReport + REPORT_SOON_NANOS; // 一恢复播放就汇报
            } else if (now >= nextReport) {
                lastReport = now;
                nextReport = now + REPORT_NANOS;
                report(PlaybackSync.PLAYING);
            }
        }

        private void report(byte status) {
            double position = player == null ? 0 : player.position();
            double duration = player == null ? 0 : player.duration();
            ClientNet.report(sync.id(), sync.rev(), status, position, duration, SyncClock.serverNow());
        }

        /** 正在播放（包括因为太远而暂时停止解码）。 */
        private boolean busy() {
            return asleep || state() != STATE_STOPPED;
        }

        private static Vec3 ear() {
            Minecraft mc = Minecraft.getInstance();
            return mc.player == null ? null : mc.player.getEyePosition();
        }

        // ---- 播放

        private int state() {
            if (player == null) {
                return STATE_STOPPED;
            }
            MediaPlayer.Phase phase = player.phase();
            if (phase != MediaPlayer.Phase.LOADING && phase != MediaPlayer.Phase.PLAYING) {
                return STATE_STOPPED;
            }
            if (player.isPaused()) {
                return STATE_PAUSED;
            }
            return player.isBuffering() ? STATE_LOADING : STATE_PLAYING;
        }

        private void play(String newUrl, boolean loop) {
            if (newUrl.isEmpty()) {
                return;
            }
            setLoop(loop);
            // 同一个视频：暂停中就原地续播，播放中 / 加载中什么都不做，绝不重新加载
            if (state() != STATE_STOPPED && newUrl.equals(url)) {
                player.resume();
                return;
            }
            closePlayer();
            speed = 1.0;
            sync = PlaybackSync.NONE;
            asleep = false;
            url = newUrl;
            open();
        }

        private void open() {
            Minecraft mc = Minecraft.getInstance();
            boolean trusted = mc.getSingleplayerServer() != null && !mc.getSingleplayerServer().isPublished();
            urlProblem = MediaUrl.problem(url, trusted);
            if (urlProblem != null) {
                VPlayerMod.LOGGER.warn("[VPlayer] 已拒绝播放该地址: {}", url);
                releaseTexture();
                return;
            }
            player = new MediaPlayer(url, loop, volume, speed,
                    VPlayerConfig.MAX_VIDEO_WIDTH, VPlayerConfig.MAX_VIDEO_HEIGHT, VPlayerNatives::load);
            LIVE.add(player);
            finalReported = false;
            lastReport = nextReport = 0;
            if (sync.active()) {
                player.follow(this);
                if (sync.paused()) {
                    player.pause(); // 停在大家暂停的那一帧
                }
                report(PlaybackSync.LOADING);
            }
            player.start();
        }

        private void pause() {
            if (state() != STATE_STOPPED) {
                player.pause();
            }
        }

        private void stop() {
            closePlayer();
            releaseTexture();
            urlProblem = null;
            asleep = false;
        }

        private void seek(double seconds) {
            if (state() != STATE_STOPPED) {
                player.seek(seconds);
            }
        }

        private void setSpeed(double value) {
            if (!Double.isFinite(value)) {
                return;
            }
            speed = Math.max(0.25, Math.min(4.0, value));
            if (player != null) {
                player.setSpeed(speed);
            }
        }

        private void setLoop(boolean value) {
            loop = value;
            if (player != null) {
                player.setLoop(value);
            }
        }

        private void setAudioRange(int range) {
            audioRange = Math.max(1, Math.min(VPlayerConfig.MAX_AUDIO_RANGE, range));
        }

        private String error() {
            if (urlProblem != null) {
                return Component.translatable(urlProblem).getString();
            }
            if (player == null || player.errorKey() == null) {
                return null;
            }
            return Component.translatable(player.errorKey(), player.errorDetail()).getString();
        }

        /** 音量 = 界面音量 × 游戏主音量 × 距离衰减。每个客户端按自己的位置独立计算。 */
        private void updateVolume(ScreenGrid.Group group, Vec3 ear, float master) {
            this.group = group;
            if (level.getBlockEntity(group.master()) instanceof ScreenBlockEntity be) {
                audioRange = be.getAudioRange();
            }
            distance = ear == null ? 0 : group.distanceTo(ear.x, ear.y, ear.z);
            volume = userVolume * master * distanceGain(distance, audioRange);
            if (player != null) {
                player.setVolume(volume);
            }
        }

        /** 范围的前 20% 是全音量，之后平滑淡出，到最远距离完全无声。 */
        private static float distanceGain(double distance, int range) {
            double end = Math.max(1.0, Math.min(VPlayerConfig.MAX_AUDIO_RANGE, range));
            double start = end * 0.2;
            double t = Math.max(0, Math.min(1, (distance - start) / (end - start)));
            return (float) (1.0 - t * t * (3.0 - 2.0 * t));
        }

        private void present(long now) {
            if (player == null) {
                return;
            }
            if (player.phase() == MediaPlayer.Phase.FAILED) {
                LIVE.remove(player);
                releaseTexture();
                return;
            }
            VideoFrame next = player.poll();
            if (next != null) {
                recycleHeld();
                held = next;
            }
            if (held != null && (texture == null || now - lastSeen < UNSEEN_NANOS)) {
                if (texture == null) {
                    texture = new VideoTexture();
                }
                texture.upload(held);
                if (surface == null || !surface.matches(held, player.rotation())) {
                    surface = new VideoSurface(held, player.rotation());
                }
                recycleHeld();
            }
        }

        private void recycleHeld() {
            if (held != null) {
                player.recycle(held);
                held = null;
            }
        }

        private void closePlayer() {
            if (player != null) {
                recycleHeld();
                player.close();
                LIVE.remove(player);
                player = null;
            }
        }

        private void releaseTexture() {
            if (texture != null) {
                texture.release();
                texture = null;
                surface = null;
            }
        }

        private void dispose() {
            closePlayer();
            releaseTexture();
        }
    }

    private VideoEngine() {}
}