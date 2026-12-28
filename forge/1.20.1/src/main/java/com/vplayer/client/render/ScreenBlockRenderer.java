package com.vplayer.client.render;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.vplayer.VPlayerMod;
import com.vplayer.block.ScreenBlock;
import com.vplayer.block.ScreenBlockEntity;
import com.vplayer.block.ScreenGrid;
import com.vplayer.client.VPlayerNatives;
import com.vplayer.client.media.VideoEngine;
import com.vplayer.client.media.VideoSurface;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

/**
 * 屏幕渲染器：完整方块（显示器造型），正面画视频，夜里也亮。
 * 边框只画在整块大屏的外缘（按格子在组内的位置判断），保证拼接无缝隙。
 * <p>
 * 使用原版画地图 / 文字的 {@link RenderType#text}：它不做实体的方向光计算。
 * 1.0.0 用的是实体材质，亮度会随"屏幕朝向与光源的夹角"变化，1.20.1 的光源又是跟着视角转的，
 * 于是抬头看画面就变暗。
 */
public final class ScreenBlockRenderer implements BlockEntityRenderer<ScreenBlockEntity> {

    private static final ResourceLocation WHITE_TEXTURE =
            new ResourceLocation(VPlayerMod.MODID, "white");
    private static boolean whiteRegistered = false;

    /** 屏面略微凸出方块表面，避免和贴在前面的方块重叠闪烁。 */
    private static final float FRONT = 0.5006f;
    private static final int BACK_COLOR = 0x0B0B0D;
    private static final int SIDE_COLOR = 0x17171A;
    private static final int OFF_COLOR = 0x090D16;

    public ScreenBlockRenderer(BlockEntityRendererProvider.Context context) {}

    @Override
    public void render(ScreenBlockEntity be, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource,
                       int packedLight, int packedOverlay) {
        BlockState state = be.getBlockState();
        if (be.getLevel() == null || !(state.getBlock() instanceof ScreenBlock)) {
            return;
        }
        VPlayerNatives.preload();
        BlockPos pos = be.getBlockPos();
        Direction facing = state.getValue(ScreenBlock.FACING);
        ScreenGrid.Group group = ScreenGroups.get(be.getLevel(), pos);
        VideoEngine engine = VideoEngine.get();
        ResourceLocation videoTexture = engine.getTexture(group.master());
        VideoSurface surface = videoTexture == null ? null : engine.getSurface(group.master());

        poseStack.pushPose();
        poseStack.translate(0.5, 0.5, 0.5);
        poseStack.mulPose(facingRotation(facing));
        // 边框和画面取自同一张纹理，整块大屏可以合并成一次绘制
        VertexConsumer vc = bufferSource.getBuffer(RenderType.text(surface == null ? whiteTexture() : videoTexture));
        draw(new Quads(vc, poseStack.last().pose(), surface), group, pos, facing, surface);
        poseStack.popPose();
    }

    private static void draw(Quads q, ScreenGrid.Group group, BlockPos pos, Direction facing, VideoSurface surface) {
        // 侧面按"实际有没有相邻屏幕方块"判断：L 形、缺口、内部拐角也要正确封边
        Direction u = ScreenGrid.uAxis(facing);
        Direction v = ScreenGrid.vAxis(facing);
        final float n = -0.5f;
        final float p = 0.5f;
        q.solid(BACK_COLOR, p, n, n, n, n, n, n, p, n, p, p, n);
        if (!group.cells().contains(pos.relative(u.getOpposite()))) {
            q.solid(SIDE_COLOR, n, n, n, n, n, FRONT, n, p, FRONT, n, p, n);
        }
        if (!group.cells().contains(pos.relative(u))) {
            q.solid(SIDE_COLOR, p, n, FRONT, p, n, n, p, p, n, p, p, FRONT);
        }
        if (!group.cells().contains(pos.relative(v.getOpposite()))) {
            q.solid(SIDE_COLOR, n, n, n, p, n, n, p, n, FRONT, n, n, FRONT);
        }
        if (!group.cells().contains(pos.relative(v))) {
            q.solid(SIDE_COLOR, n, p, FRONT, p, p, FRONT, p, p, n, n, p, n);
        }
        // 本格在"画面区域"中的位置；不在区域内的方块（凸出来的零散格）不显示画面
        ScreenGrid.VideoRect video = group.video();
        int col = group.cellU() - video.offsetU();
        int row = group.cellV() - video.offsetV();
        if (surface != null && col >= 0 && row >= 0 && col < video.width() && row < video.height()) {
            float left = (float) col / video.width();
            float right = (float) (col + 1) / video.width();
            float bottom = 1 - (float) row / video.height();
            float top = 1 - (float) (row + 1) / video.height();
            q.vertex(n, n, FRONT, 0xFFFFFF, surface.u(left, bottom), surface.v(left, bottom));
            q.vertex(p, n, FRONT, 0xFFFFFF, surface.u(right, bottom), surface.v(right, bottom));
            q.vertex(p, p, FRONT, 0xFFFFFF, surface.u(right, top), surface.v(right, top));
            q.vertex(n, p, FRONT, 0xFFFFFF, surface.u(left, top), surface.v(left, top));
        } else {
            q.solid(OFF_COLOR, n, n, FRONT, p, n, FRONT, p, p, FRONT, n, p, FRONT);
        }
    }

    /** 顶点输出。所有四边形从外面看都是逆时针，背对镜头的面会被自动剔除。 */
    private record Quads(VertexConsumer vc, Matrix4f matrix, VideoSurface surface) {

        void solid(int color, float x0, float y0, float z0, float x1, float y1, float z1,
                   float x2, float y2, float z2, float x3, float y3, float z3) {
            float u = surface == null ? 0.5f : surface.whiteU();
            float v = surface == null ? 0.5f : surface.whiteV();
            vertex(x0, y0, z0, color, u, v);
            vertex(x1, y1, z1, color, u, v);
            vertex(x2, y2, z2, color, u, v);
            vertex(x3, y3, z3, color, u, v);
        }

        void vertex(float x, float y, float z, int color, float u, float v) {
            vc.vertex(matrix, x, y, z)
                    .color(color >> 16 & 255, color >> 8 & 255, color & 255, 255)
                    .uv(u, v)
                    .uv2(LightTexture.FULL_BRIGHT)
                    .endVertex();
        }
    }

    /** 大屏常常离得很远观看，默认的 64 格会让屏幕一块一块地消失。 */
    @Override
    public int getViewDistance() {
        return 160;
    }

    /** 将默认朝向（正面 +Z、上方 +Y）旋转到指定朝向。 */
    private static Quaternionf facingRotation(Direction facing) {
        return switch (facing) {
            case SOUTH -> new Quaternionf();
            case NORTH -> new Quaternionf().rotateY((float) Math.PI);
            case EAST -> new Quaternionf().rotateY((float) (Math.PI / 2));
            case WEST -> new Quaternionf().rotateY((float) (-Math.PI / 2));
            case UP -> new Quaternionf().rotateX((float) (-Math.PI / 2));
            case DOWN -> new Quaternionf().rotateX((float) (Math.PI / 2));
        };
    }

    private static ResourceLocation whiteTexture() {
        if (!whiteRegistered) {
            NativeImage img = new NativeImage(2, 2, false);
            img.fillRect(0, 0, 2, 2, 0xFFFFFFFF);
            Minecraft.getInstance().getTextureManager().register(WHITE_TEXTURE, new DynamicTexture(img));
            whiteRegistered = true;
        }
        return WHITE_TEXTURE;
    }
}