package com.vplayer.client.media;

import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Pointer;

/**
 * 一帧已经转换好的 RGBA 画面，存放在堆外内存里，渲染线程可以整块上传到显卡。
 * <p>
 * 画面下方多出 {@link #WHITE_ROWS} 行纯白像素：屏幕的背板 / 侧边也从这张纹理里取色，
 * 整块大屏就能一次画完，不用在"白色纹理"和"视频纹理"之间来回切换。
 */
public final class VideoFrame {

    /** 画面下方附带的纯白行数。 */
    public static final int WHITE_ROWS = 4;

    /** 每行按 16 像素对齐：swscale 的 SIMD 需要对齐，否则会变慢甚至写出边界。 */
    private static final int ALIGN = 16;

    /** 画面宽高（像素）。 */
    public final int width;
    public final int height;
    /** 纹理宽高（像素）：宽度含对齐填充，高度含底部白行。 */
    public final int textureWidth;
    public final int textureHeight;

    final BytePointer data;
    double pts;

    VideoFrame(int width, int height) {
        this.width = width;
        this.height = height;
        this.textureWidth = (width + ALIGN - 1) / ALIGN * ALIGN;
        this.textureHeight = height + WHITE_ROWS;
        long size = byteSize();
        // 末尾留一点余量，防止 SIMD 按整块写时越界
        this.data = new BytePointer(size + 64);
        Pointer.memset(data, 0xFF, size + 64);
    }

    int stride() {
        return textureWidth * 4;
    }

    /** 整张纹理的字节数。 */
    public long byteSize() {
        return (long) textureWidth * textureHeight * 4;
    }

    /** 像素数据的内存地址（RGBA 顺序，行距 = textureWidth * 4）。 */
    public long address() {
        return data.address();
    }

    boolean matches(int w, int h) {
        return width == w && height == h;
    }

    void free() {
        data.deallocate();
    }
}
