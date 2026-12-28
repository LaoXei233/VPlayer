package com.vplayer.client.media;

import com.vplayer.VPlayerConfig;
import com.vplayer.VPlayerMod;
import com.vplayer.block.ScreenBlockEntity;
import com.vplayer.block.ScreenGrid;
import com.vplayer.client.VPlayerNatives;
import com.vplayer.client.render.ScreenGroups;
import com.vplayer.net.ScreenControlPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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

    private static final VideoEngine INSTANCE = new VideoEngine();
    /** 还在运行的播放器，供游戏进程退出时统一静音。 */
    private static final Set<MediaPlayer> LIVE = ConcurrentHashMap.newKeySet();

    static {
        // 正常退出由"离开世界"事件处理；这里兜底崩溃、强制结束等情况，保证声音立刻停下
        Runtime.getRuntime().addShutdownHook(new Thread(() -> LIVE.forEach(MediaPlayer::close), "VPlayer-shutdown"));
    }

    private final Map<BlockPos, Session> sessions = new LinkedHashMap<>();

    public static VideoEngine get() {
        return INSTANCE;
    }

    /** 处理服务端广播（pos 为被操作的屏幕方块，自动解析到组合主屏）。 */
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
        return sessions.computeIfAbsent(master, k -> new Session());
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
        return session == null ? VPlayerConfig.DEFAULT_VOLUME : session.userVolume;
    }

    public void setVolume(BlockPos master, float volume) {
        session(master).userVolume = Math.max(0.0f, Math.min(1.0f, volume));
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
        if (sessions.isEmpty()) {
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
            return;
        }
        followScreens(level);
        Vec3 ear = mc.player == null ? null : mc.player.getEyePosition();
        float master = mc.options.getSoundSourceVolume(SoundSource.MASTER);
        sessions.forEach((pos, session) -> session.updateVolume(ScreenGroups.get(level, pos), ear, master));
    }

    /**
     * 让会话跟着屏幕走：大屏被扩建、拆掉一部分（包括主屏方块本身）时迁移到新的主屏继续播放，
     * 整块屏幕都没了才停止。
     */
    private void followScreens(Level level) {
        for (BlockPos key : new ArrayList<>(sessions.keySet())) {
            Session session = sessions.get(key);
            BlockPos master = level.getBlockEntity(key) instanceof ScreenBlockEntity
                    ? ScreenGroups.get(level, key).master() : largestRemains(level, session.group);
            if (key.equals(master)) {
                continue;
            }
            sessions.remove(key);
            Session existing = master == null ? null : sessions.get(master);
            if (master == null || existing != null && existing.state() != STATE_STOPPED) {
                session.dispose(); // 屏幕没了，或者并入了另一块正在播放的屏幕
                continue;
            }
            if (existing != null) {
                existing.dispose();
            }
            sessions.put(master, session);
        }
    }

    /** 主屏方块不在了：在原来那块大屏剩下的部分里，选最大的一块，返回它的主屏。 */
    private static BlockPos largestRemains(Level level, ScreenGrid.Group old) {
        ScreenGrid.Group best = null;
        if (old != null) {
            for (BlockPos cell : old.cells()) {
                if (level.getBlockEntity(cell) instanceof ScreenBlockEntity) {
                    ScreenGrid.Group group = ScreenGroups.get(level, cell);
                    // 一样大时按坐标选，保证每个玩家看到的结果相同
                    if (best == null || group.cells().size() > best.cells().size()
                            || group.cells().size() == best.cells().size()
                            && group.master().compareTo(best.master()) < 0) {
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
    }

    /** 单块大屏的播放会话。 */
    private static final class Session {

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
            speed = 1.0; // 倍速不保存在服务端：每次重新播放都从 1 倍开始，后来的玩家才能和大家一致
            url = newUrl;
            Minecraft mc = Minecraft.getInstance();
            boolean trusted = mc.getSingleplayerServer() != null && !mc.getSingleplayerServer().isPublished();
            urlProblem = MediaUrl.problem(newUrl, trusted);
            if (urlProblem != null) {
                VPlayerMod.LOGGER.warn("[VPlayer] 已拒绝播放该地址: {}", newUrl);
                releaseTexture();
                return;
            }
            player = new MediaPlayer(newUrl, loop, volume, speed,
                    VPlayerConfig.MAX_VIDEO_WIDTH, VPlayerConfig.MAX_VIDEO_HEIGHT, VPlayerNatives::load);
            LIVE.add(player);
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
            volume = userVolume * master
                    * (ear == null ? 1 : distanceGain(group.distanceTo(ear.x, ear.y, ear.z), audioRange));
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