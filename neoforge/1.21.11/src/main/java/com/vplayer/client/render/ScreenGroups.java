package com.vplayer.client.render;

import com.vplayer.block.ScreenGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;

import java.util.HashMap;
import java.util.Map;

/**
 * 大屏合并结果的缓存（仅渲染线程）。
 * <p>
 * 合并计算要遍历整块大屏。1.0.0 是每个方块每一帧都从头算一遍，工作量是方块数的平方：
 * 240 格的屏幕光是摆着不播放就能让帧率掉到几分之一。现在整块屏幕每个游戏刻只算一次。
 */
public final class ScreenGroups {

    private static final Map<BlockPos, ScreenGrid.Group> CACHE = new HashMap<>();
    private static BlockGetter owner = null;

    public static ScreenGrid.Group get(BlockGetter level, BlockPos pos) {
        if (owner != level) {
            CACHE.clear();
            owner = level;
        }
        ScreenGrid.Group group = CACHE.get(pos);
        if (group == null) {
            group = ScreenGrid.groupFor(level, pos);
            for (BlockPos cell : group.cells()) {
                CACHE.putIfAbsent(cell, group.at(cell));
            }
            CACHE.put(pos.immutable(), group);
        }
        return group;
    }

    /** 每个游戏刻调用一次：方块变化最多晚一刻（50 毫秒）反映到画面上。 */
    public static void invalidate() {
        CACHE.clear();
        owner = null;
    }

    private ScreenGroups() {}
}