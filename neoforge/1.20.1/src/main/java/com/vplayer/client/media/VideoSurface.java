package com.vplayer.client.media;

/**
 * 视频画面在纹理里的位置：把"屏幕上的位置"换算成纹理坐标。
 * 同时处理对齐填充、底部白行，以及手机竖拍视频自带的旋转标记。
 */
public final class VideoSurface {

    private final float width;
    private final float height;
    private final float textureWidth;
    private final float textureHeight;
    private final int rotation;

    VideoSurface(VideoFrame frame, int rotation) {
        this.width = frame.width;
        this.height = frame.height;
        this.textureWidth = frame.textureWidth;
        this.textureHeight = frame.textureHeight;
        this.rotation = rotation;
    }

    boolean matches(VideoFrame frame, int rotation) {
        return width == frame.width && height == frame.height && this.rotation == rotation;
    }

    /** 转正之后的宽高比。 */
    public float aspect() {
        return rotation == 90 || rotation == 270 ? height / width : width / height;
    }

    /** @param s 从左到右 0~1；@param t 从上到下 0~1 */
    public float u(float s, float t) {
        float x = switch (rotation) {
            case 90 -> t;
            case 180 -> 1 - s;
            case 270 -> 1 - t;
            default -> s;
        };
        // 向内收半个像素：线性过滤时不会混进旁边的填充像素
        return Math.max(0.5f, Math.min(width - 0.5f, x * width)) / textureWidth;
    }

    public float v(float s, float t) {
        float y = switch (rotation) {
            case 90 -> 1 - s;
            case 180 -> 1 - t;
            case 270 -> s;
            default -> t;
        };
        return Math.max(0.5f, Math.min(height - 0.5f, y * height)) / textureHeight;
    }

    /** 纯白区域的坐标，用来画固定颜色的边框和背板。 */
    public float whiteU() {
        return 0.5f;
    }

    public float whiteV() {
        return (height + VideoFrame.WHITE_ROWS / 2f) / textureHeight;
    }
}