package com.vplayer.client.media;

import com.mojang.blaze3d.platform.GlStateManager;
import com.vplayer.VPlayerMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;

import java.util.BitSet;

/** 视频专用纹理：像素从解码线程的内存整块上传，不经过逐像素转换。只能在渲染线程使用。 */
final class VideoTexture extends AbstractTexture {

    /** 纹理名重复利用：原版会永久缓存每个纹理名对应的 RenderType，一直用新名字会泄漏。 */
    private static final BitSet SLOTS = new BitSet();

    private final int slot;
    final ResourceLocation location;
    private int width = -1;
    private int height = -1;

    VideoTexture() {
        slot = SLOTS.nextClearBit(0);
        SLOTS.set(slot);
        location = ResourceLocation.fromNamespaceAndPath(VPlayerMod.MODID, "video/" + slot);
        Minecraft.getInstance().getTextureManager().register(location, this);
    }

    void upload(VideoFrame frame) {
        GlStateManager._bindTexture(getId());
        // 其它模组可能留下绑定的像素缓冲，不清掉的话地址会被当成缓冲偏移
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_ALIGNMENT, 4);
        if (width != frame.textureWidth || height != frame.textureHeight) {
            width = frame.textureWidth;
            height = frame.textureHeight;
            GL11.nglTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, frame.address());
            applyFilter();
        } else {
            GL11.nglTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, width, height,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, frame.address());
        }
    }

    /** 线性过滤：远看不闪烁、近看没有锯齿；没有 mipmap，必须限制最大层级为 0。 */
    private static void applyFilter() {
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
    }

    /** 原版每次绘制前都会按 RenderType 把过滤方式改回"最近点"，这里固定为线性。 */
    @Override
    public void setFilter(boolean blur, boolean mipmap) {
        GlStateManager._bindTexture(getId());
        if (width > 0) {
            applyFilter();
        }
    }

    @Override
    public void load(ResourceManager manager) {
        // 画面来自解码器，重载资源包时不需要做任何事
    }

    void release() {
        Minecraft.getInstance().getTextureManager().release(location);
        SLOTS.clear(slot);
    }
}