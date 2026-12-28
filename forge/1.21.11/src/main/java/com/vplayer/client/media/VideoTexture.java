package com.vplayer.client.media;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import com.vplayer.VPlayerMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryUtil;

import java.util.BitSet;

/** 视频专用纹理：像素从解码线程的内存整块上传，不经过逐像素转换。只能在渲染线程使用。 */
final class VideoTexture extends AbstractTexture {

    /** 纹理名重复利用：原版会永久缓存每个纹理名对应的 RenderType，一直用新名字会泄漏。 */
    private static final BitSet SLOTS = new BitSet();

    private final int slot;
    final Identifier location;
    private int width = -1;
    private int height = -1;

    VideoTexture() {
        slot = SLOTS.nextClearBit(0);
        SLOTS.set(slot);
        location = Identifier.fromNamespaceAndPath(VPlayerMod.MODID, "video/" + slot);
        // 线性过滤：远看不闪烁、近看没有锯齿
        sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
    }

    void upload(VideoFrame frame) {
        GpuDevice device = RenderSystem.getDevice();
        if (width != frame.textureWidth || height != frame.textureHeight) {
            close();
            width = frame.textureWidth;
            height = frame.textureHeight;
            texture = device.createTexture("VPlayer video " + slot,
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, TextureFormat.RGBA8,
                    width, height, 1, 1);
            textureView = device.createTextureView(texture);
            Minecraft.getInstance().getTextureManager().register(location, this);
        }
        device.createCommandEncoder().writeToTexture(texture,
                MemoryUtil.memByteBuffer(frame.address(), (int) frame.byteSize()),
                NativeImage.Format.RGBA, 0, 0, 0, 0, width, height);
    }

    void release() {
        Minecraft.getInstance().getTextureManager().release(location);
        SLOTS.clear(slot);
    }
}