package com.vplayer.client.render;

import com.vplayer.block.ScreenGrid;
import com.vplayer.client.media.VideoSurface;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

/**
 * 屏幕方块实体的渲染状态（1.21.11 起渲染拆分为 extract / submit 两阶段）。
 */
public class ScreenRenderState extends BlockEntityRenderState {

    public BlockPos pos = BlockPos.ZERO;
    /** 本格所在的大屏；为 null 表示本帧不用画。 */
    public ScreenGrid.@Nullable Group group = null;
    /** 视频纹理与画面位置；没有画面时都是 null。 */
    public @Nullable Identifier texture = null;
    public @Nullable VideoSurface surface = null;
}