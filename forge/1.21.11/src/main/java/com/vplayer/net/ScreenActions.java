package com.vplayer.net;

import com.vplayer.VPlayerConfig;
import com.vplayer.block.ScreenBlockEntity;
import com.vplayer.block.ScreenGrid;
import com.vplayer.client.media.MediaUrl;
import com.vplayer.sync.Playback;
import com.vplayer.sync.PlaybackSync;
import com.vplayer.sync.Playbacks;
import com.vplayer.sync.SyncClock;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * 服务端对屏幕控制请求的处理：校验、写入方块数据、广播给能看到屏幕的玩家。
 * 控制界面和 /vplay 命令都走这里。
 */
public final class ScreenActions {

    /** 控制界面只能在屏幕旁边打开，超出这个距离的请求不是正常操作（留了余量给增加触及距离的模组）。 */
    private static final double MAX_DISTANCE = 16.0;

    /** 每个玩家的操作额度；玩家对象被回收时自动清掉。只在服务端主线程访问。 */
    private static final Map<ServerPlayer, Budget> BUDGETS = new WeakHashMap<>();
    /** 进度汇报的额度：正常每块屏幕 5 秒一条，走进有很多屏幕的地方会一次来一批。 */
    private static final Map<ServerPlayer, Budget> REPORT_BUDGETS = new WeakHashMap<>();

    /** 处理玩家发来的控制请求。 */
    public static void handle(ServerPlayer player, ServerLevel level, ScreenControlPayload msg) {
        if (player.isSpectator()
                || player.distanceToSqr(msg.pos().getX() + 0.5, msg.pos().getY() + 0.5, msg.pos().getZ() + 0.5)
                > MAX_DISTANCE * MAX_DISTANCE) {
            return;
        }
        if (!BUDGETS.computeIfAbsent(player, p -> new Budget(12, 4)).take(msg.action() == ScreenControlPayload.ACTION_PLAY ? 4 : 1)) {
            return;
        }
        apply(level, msg);
    }

    /** 处理播放端的进度汇报。 */
    public static void handle(ServerPlayer player, ServerLevel level, ScreenReportPayload msg) {
        if (REPORT_BUDGETS.computeIfAbsent(player, p -> new Budget(60, 15)).take(1)) {
            Playbacks.of(level).report(level, player, msg.id(), msg.rev(), msg.status(), msg.position(), msg.duration(),
                    msg.at());
        }
    }

    /**
     * 操作频率限制。控制按钮平均每秒 4 点，最多攒 12 点；点播放花 4 点，其它操作花 1 点。
     * 手点怎么都够用；防止有人用修改过的客户端刷包，让附近所有人不停地重新加载视频。
     */
    private static final class Budget {
        private final double max;
        private final double perSecond;
        private double points;
        private long last = System.nanoTime();

        Budget(double max, double perSecond) {
            this.max = this.points = max;
            this.perSecond = perSecond;
        }

        boolean take(int cost) {
            long now = System.nanoTime();
            points = Math.min(max, points + (now - last) / 1e9 * perSecond);
            last = now;
            if (points < cost) {
                return false;
            }
            points -= cost;
            return true;
        }
    }

    /** 执行控制动作；数值不合法或位置上没有屏幕时返回 false。 */
    public static boolean apply(ServerLevel level, ScreenControlPayload msg) {
        BlockPos pos = msg.pos();
        if (!Float.isFinite(msg.value()) || !level.isLoaded(pos)
                || !(level.getBlockEntity(pos) instanceof ScreenBlockEntity)) {
            return false;
        }
        ScreenGrid.Group group = ScreenGrid.groupFor(level, pos);
        String url = MediaUrl.clean(msg.url());
        float value = msg.value();
        long now = SyncClock.millis();
        Playbacks playbacks = Playbacks.of(level);
        Playback playback = playbacks.find(level, group);
        switch (msg.action()) {
            case ScreenControlPayload.ACTION_PLAY -> {
                if (url.isEmpty()) {
                    return false;
                }
                // 整块大屏的每一格都记住地址 / 循环：之后从任意一块打开界面都能看到地址、直接续播
                forEachScreen(level, group, be -> be.setSource(url, msg.loop()));
                if (playback != null && playback.url.equals(url)) {
                    playback.resume(msg.loop(), now); // 同一个视频：暂停中就续播，正在播就什么都不变
                } else {
                    playback = playbacks.start(group, url, msg.loop());
                }
            }
            case ScreenControlPayload.ACTION_LOOP -> {
                forEachScreen(level, group, be -> be.setSource(be.getUrl(), msg.loop()));
                if (playback != null) {
                    playback.setLoop(msg.loop(), now);
                }
            }
            case ScreenControlPayload.ACTION_RANGE -> {
                int range = Math.max(1, Math.min(VPlayerConfig.MAX_AUDIO_RANGE, (int) value));
                value = range;
                forEachScreen(level, group, be -> be.setAudioRange(range));
            }
            case ScreenControlPayload.ACTION_SEEK -> {
                value = Math.max(0, value);
                if (playback != null) {
                    value = (float) playback.seek(value, now);
                }
            }
            case ScreenControlPayload.ACTION_SPEED -> {
                value = Math.max(0.25f, Math.min(4.0f, value));
                if (playback != null) {
                    playback.setSpeed(value, now);
                }
            }
            case ScreenControlPayload.ACTION_PAUSE -> {
                if (playback != null) {
                    playback.pause(now);
                }
            }
            case ScreenControlPayload.ACTION_STOP -> {
                if (playback != null) {
                    playbacks.stop(playback);
                    playback = null;
                }
            }
            default -> {
                return false;
            }
        }
        broadcast(level, group, new ScreenStatePayload(pos, playback == null ? url : playback.url, msg.loop(), msg.action(),
                value, playback == null ? PlaybackSync.NONE : playback.sync(now)));
        return true;
    }

    /** 修改整块大屏每一格的数据，只有真的变了才同步给客户端。 */
    private static void forEachScreen(ServerLevel level, ScreenGrid.Group group,
                                      java.util.function.Predicate<ScreenBlockEntity> change) {
        for (BlockPos cell : group.cells()) {
            if (level.isLoaded(cell) && level.getBlockEntity(cell) instanceof ScreenBlockEntity be && change.test(be)) {
                BlockState state = level.getBlockState(cell);
                level.sendBlockUpdated(cell, state, state, 3);
            }
        }
    }

    /** 每个能看到屏幕的玩家只发一次：大屏横跨多个区块时，逐区块广播会让同一个玩家重复收到。 */
    private static void broadcast(ServerLevel level, ScreenGrid.Group group, ScreenStatePayload payload) {
        for (ServerPlayer player : Playbacks.watchers(level, Playbacks.chunksOf(group.cells()))) {
            VPlayerNetwork.sendToPlayer(player, payload);
        }
    }

    private ScreenActions() {}
}