package com.vplayer.sync;

import com.vplayer.block.ScreenBlock;
import com.vplayer.block.ScreenBlockEntity;
import com.vplayer.block.ScreenGrid;
import com.vplayer.net.ScreenSyncPayload;
import com.vplayer.net.VPlayerNetwork;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 服务端：一个维度里正在进行的所有播放，以及它们各自占用哪些屏幕方块。
 * 只存在内存里，服务器重启后不会自动续播。
 */
public final class Playbacks {

    private static final Map<ServerLevel, Playbacks> LEVELS = new WeakHashMap<>();
    private static long lastId = 0;

    private static final class Entry {
        final Playback playback;
        final Set<BlockPos> cells = new HashSet<>();
        Set<ChunkPos> chunks = new HashSet<>();

        Entry(Playback playback) {
            this.playback = playback;
        }
    }

    private final Map<BlockPos, Entry> byCell = new HashMap<>();
    private final Map<Long, Entry> byId = new HashMap<>();

    public static Playbacks of(ServerLevel level) {
        synchronized (LEVELS) {
            return LEVELS.computeIfAbsent(level, k -> new Playbacks());
        }
    }

    // ------------------------------------------------------------------ 查询与分配

    /** 这块大屏上正在进行的播放，没有返回 null。 */
    public synchronized Playback find(ServerLevel level, ScreenGrid.Group group) {
        long now = SyncClock.millis();
        Entry best = null;
        for (BlockPos cell : group.cells()) {
            Entry entry = byCell.get(cell);
            if (entry != null && entry.playback.finished(now)) {
                remove(entry);
            } else if (entry != null && (best == null || entry.playback.id > best.playback.id)) {
                best = entry; // 两块播放中的屏幕连到一起时，以较新的为准，客户端也是这样选
            }
        }
        if (best == null) {
            return null;
        }
        if (!group.cells().containsAll(best.cells) && largerPartElsewhere(level, group, best)) {
            group.cells().forEach(this::release);
            return null; // 屏幕被拆成了几块，画面留在最大的那块上，这一块没有在播放
        }
        assign(best, group);
        return best.playback;
    }

    public synchronized Playback start(ScreenGrid.Group group, String url, boolean loop) {
        Entry entry = new Entry(new Playback(++lastId, url, loop, SyncClock.millis()));
        byId.put(entry.playback.id, entry);
        assign(entry, group);
        return entry.playback;
    }

    public synchronized void stop(Playback playback) {
        Entry entry = byId.get(playback.id);
        if (entry != null) {
            remove(entry);
        }
    }

    private static boolean largerPartElsewhere(ServerLevel level, ScreenGrid.Group group, Entry entry) {
        Set<BlockPos> checked = new HashSet<>(group.cells());
        for (BlockPos cell : entry.cells) {
            if (!checked.contains(cell) && level.isLoaded(cell)
                    && level.getBlockEntity(cell) instanceof ScreenBlockEntity) {
                ScreenGrid.Group other = ScreenGrid.groupFor(level, cell);
                checked.addAll(other.cells());
                if (other.isPreferredOver(group)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void assign(Entry entry, ScreenGrid.Group group) {
        if (entry.cells.equals(group.cells())) {
            return;
        }
        for (BlockPos cell : Set.copyOf(entry.cells)) {
            byCell.remove(cell, entry);
        }
        entry.cells.clear();
        for (BlockPos cell : group.cells()) {
            release(cell);
            byCell.put(cell, entry);
            entry.cells.add(cell);
        }
        entry.chunks = chunksOf(entry.cells);
    }

    /** 某一格不再属于原来的播放；播放失去最后一格时一并清掉。 */
    private void release(BlockPos cell) {
        Entry entry = byCell.remove(cell);
        if (entry != null) {
            entry.cells.remove(cell);
            if (entry.cells.isEmpty()) {
                byId.remove(entry.playback.id);
            }
        }
    }

    private void remove(Entry entry) {
        entry.cells.forEach(cell -> byCell.remove(cell, entry));
        entry.cells.clear();
        byId.remove(entry.playback.id);
    }

    /** 放下一块屏幕方块：旧记录作废，旁边的大屏正在播放就加入它。 */
    public synchronized void placed(ServerLevel level, BlockPos pos, BlockState state) {
        if (byCell.isEmpty()) {
            return;
        }
        release(pos);
        Direction facing = state.getValue(ScreenBlock.FACING);
        Direction u = ScreenGrid.uAxis(facing);
        Direction v = ScreenGrid.vAxis(facing);
        Entry best = null;
        for (Direction d : new Direction[]{u, u.getOpposite(), v, v.getOpposite()}) {
            BlockPos next = pos.relative(d);
            Entry entry = byCell.get(next);
            if (entry == null || best != null && best.playback.id > entry.playback.id) {
                continue;
            }
            BlockState neighbor = level.getBlockState(next);
            if (neighbor.getBlock() instanceof ScreenBlock && neighbor.getValue(ScreenBlock.FACING) == facing) {
                best = entry;
            }
        }
        if (best != null) {
            BlockPos cell = pos.immutable();
            byCell.put(cell, best);
            best.cells.add(cell);
            best.chunks.add(new ChunkPos(cell.getX() >> 4, cell.getZ() >> 4));
        }
    }

    // ------------------------------------------------------------------ 同步

    /** 随方块数据一起发给玩家的时间线：玩家一进入范围，收到区块的同时就知道该从哪里播。 */
    public synchronized String syncText(BlockPos pos) {
        Entry entry = byCell.get(pos);
        if (entry == null) {
            return "";
        }
        long now = SyncClock.millis();
        if (entry.playback.finished(now)) {
            remove(entry);
            return "";
        }
        return entry.playback.sync(now).text();
    }

    /** 处理播放端的汇报。 */
    public synchronized void report(ServerLevel level, ServerPlayer player, long id, int rev, byte status,
                                    double position, double duration, long at) {
        long now = SyncClock.millis();
        Entry entry = byId.get(id);
        if (entry == null || entry.playback.finished(now)) {
            if (entry != null) {
                remove(entry);
            }
            if (status == PlaybackSync.LOADING) {
                // 刚进入范围，但那次播放已经结束了
                VPlayerNetwork.sendToPlayer(player, new ScreenSyncPayload(
                        new PlaybackSync(id, Integer.MAX_VALUE, false, true, false, 1, 0, now, now), true));
            }
            return;
        }
        if (!near(level, player, entry)) {
            return;
        }
        switch (entry.playback.report(player.getUUID(), rev, status, position, duration, at, now)) {
            case REPLY -> VPlayerNetwork.sendToPlayer(player, new ScreenSyncPayload(entry.playback.sync(now), false));
            case BROADCAST -> {
                ScreenSyncPayload payload = new ScreenSyncPayload(entry.playback.sync(now), false);
                Set<ServerPlayer> players = watchers(level, entry.chunks);
                players.add(player);
                players.forEach(p -> VPlayerNetwork.sendToPlayer(p, payload));
            }
            case FINISHED -> remove(entry);
            default -> {
            }
        }
    }

    /** 只接受屏幕附近的玩家的汇报。 */
    private static boolean near(ServerLevel level, ServerPlayer player, Entry entry) {
        int range = level.getServer().getPlayerList().getViewDistance() + 2;
        int x = player.getBlockX() >> 4;
        int z = player.getBlockZ() >> 4;
        for (ChunkPos chunk : entry.chunks) {
            BlockPos corner = chunk.getWorldPosition();
            if (Math.abs((corner.getX() >> 4) - x) <= range && Math.abs((corner.getZ() >> 4) - z) <= range) {
                return true;
            }
        }
        return false;
    }

    public static Set<ChunkPos> chunksOf(Set<BlockPos> cells) {
        Set<ChunkPos> chunks = new HashSet<>();
        for (BlockPos cell : cells) {
            chunks.add(new ChunkPos(cell.getX() >> 4, cell.getZ() >> 4));
        }
        return chunks;
    }

    /** 能看到这些区块的玩家，每人只出现一次。 */
    public static Set<ServerPlayer> watchers(ServerLevel level, Set<ChunkPos> chunks) {
        Set<ServerPlayer> players = new LinkedHashSet<>();
        for (ChunkPos chunk : chunks) {
            players.addAll(level.getChunkSource().chunkMap.getPlayers(chunk, false));
        }
        return players;
    }
}
