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
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.CameraRenderState;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.jspecify.annotations.Nullable;

/**
 * 屏幕渲染器：完整方块（显示器造型），正面画视频，夜里也亮。
 * 边框只画在整块大屏的外缘（按格子在组内的位置判断），保证拼接无缝隙。
 * <p>
 * 1.21.11 的渲染分两步：extractRenderState 收集数据，submit 提交几何。
 * <p>
 * 使用原版画地图 / 文字的 {@link RenderTypes#text}：它不做实体的方向光计算，画面亮度就是视频本来的亮度。
 * 1.0.0 用的是实体材质，会按"屏幕朝向与光源的夹角"把画面压暗。
 */
public final class ScreenBlockRenderer implements BlockEntityRenderer<ScreenBlockEntity, ScreenRenderState> {

    private static final Identifier WHITE_TEXTURE =
            Identifier.fromNamespaceAndPath(VPlayerMod.MODID, "white");
    private static boolean whiteRegistered = false;

    /** 屏面略微凸出方块表面，避免和贴在前面的方块重叠闪烁。 */
    private static final float FRONT = 0.5006f;
    private static final int BACK_COLOR = 0x0B0B0D;
    private static final int SIDE_COLOR = 0x17171A;
    private static final int OFF_COLOR = 0x090D16;

    public ScreenBlockRenderer(BlockEntityRendererProvider.Context context) {}

    /** 纯白纹理（没有视频时画边框和关屏面用）。必须在渲染开始之前创建，由客户端刻调用。 */
    public static void ensureWhiteTexture() {
        if (!whiteRegistered) {
            NativeImage img = new NativeImage(2, 2, false);
            img.fillRect(0, 0, 2, 2, 0xFFFFFFFF);
            Minecraft.getInstance().getTextureManager().register(WHITE_TEXTURE,
                    new DynamicTexture(() -> "VPlayer White", img));
            whiteRegistered = true;
        }
    }

    @Override
    public ScreenRenderState createRenderState() {
        return new ScreenRenderState();
    }

    @Override
    public void extractRenderState(ScreenBlockEntity be, ScreenRenderState state, float partialTick,
                                   Vec3 cameraPos, ModelFeatureRenderer.@Nullable CrumblingOverlay crumbling) {
        BlockEntityRenderer.super.extractRenderState(be, state, partialTick, cameraPos, crumbling);
        state.group = null;
        if (be.getLevel() == null || !(be.getBlockState().getBlock() instanceof ScreenBlock)) {
            return;
        }
        VPlayerNatives.preload();
        VideoEngine engine = VideoEngine.get();
        state.pos = be.getBlockPos();
        state.group = ScreenGroups.get(be.getLevel(), state.pos);
        state.texture = engine.getTexture(state.group.master());
        state.surface = state.texture == null ? null : engine.getSurface(state.group.master());
    }

    @Override
    public void submit(ScreenRenderState state, PoseStack poseStack, SubmitNodeCollector collector,
                       CameraRenderState camera) {
        if (state.group == null || !whiteRegistered) {
            return;
        }
        poseStack.pushPose();
        poseStack.translate(0.5, 0.5, 0.5);
        poseStack.mulPose(facingRotation(state.group.facing()));
        // 边框和画面取自同一张纹理，整块大屏可以合并成一次绘制
        collector.submitCustomGeometry(poseStack,
                RenderTypes.text(state.surface == null ? WHITE_TEXTURE : state.texture),
                (pose, vc) -> draw(new Quads(vc, pose.pose(), state.surface), state));
        poseStack.popPose();
    }
    private static void draw(Quads q, ScreenRenderState state) {
        ScreenGrid.Group group = state.group;
        BlockPos pos = state.pos;
        Direction facing = group.facing();
        VideoSurface surface = state.surface;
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
            vc.addVertex(matrix, x, y, z)
                    .setColor(color >> 16 & 255, color >> 8 & 255, color & 255, 255)
                    .setUv(u, v)
                    .setLight(LightTexture.FULL_BRIGHT);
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
}
