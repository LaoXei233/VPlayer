package com.vplayer.client.media;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;

/**
 * 声卡输出：16bit 双声道 PCM，支持倍速重采样与平滑音量。
 * <p>
 * 只允许播放器自己的音频线程使用。写声卡会阻塞，绝不能让游戏线程碰到这里的任何方法。
 */
final class AudioSink {

    static final int CHANNELS = 2;
    private static final int FRAME_BYTES = CHANNELS * 2;
    /** 声卡缓冲时长：太短容易爆音，太长则调音量 / 暂停有延迟。 */
    private static final double BUFFER_SECONDS = 0.12;

    private final int sampleRate;
    private final SourceDataLine line;
    private byte[] bytes = new byte[8192];
    private short[] stretched = new short[4096];

    // 倍速重采样的状态：跨数据块保留，避免每块接缝处爆音、长时间播放累积误差
    private double resamplePos = 0;
    private short prevL = 0;
    private short prevR = 0;
    private boolean hasPrev = false;
    private float gain = 0;

    AudioSink(int sampleRate) throws LineUnavailableException {
        this.sampleRate = sampleRate;
        AudioFormat format = new AudioFormat(sampleRate, 16, CHANNELS, true, false);
        SourceDataLine l = AudioSystem.getSourceDataLine(format);
        l.open(format, (int) (sampleRate * BUFFER_SECONDS) * FRAME_BYTES);
        l.start();
        this.line = l;
    }

    int sampleRate() {
        return sampleRate;
    }

    /**
     * 写入一小段声音（会阻塞到声卡有空位）。
     *
     * @param pcm    交错排列的双声道样本
     * @param offset 起始帧
     * @param frames 帧数（一帧 = 左右各一个样本）
     */
    void write(short[] pcm, int offset, int frames, double speed, float targetGain) {
        short[] src = pcm;
        int from = offset;
        int count = frames;
        if (Math.abs(speed - 1.0) > 0.001) {
            count = resample(pcm, offset, frames, speed);
            src = stretched;
            from = 0;
        } else {
            hasPrev = false;
        }
        if (count <= 0) {
            return;
        }
        int size = count * FRAME_BYTES;
        if (bytes.length < size) {
            bytes = new byte[size * 2];
        }
        // 音量在这一小段内平滑过渡，拖动音量 / 走远走近时没有"咔嗒"声
        float g = gain;
        float step = (targetGain - g) / count;
        int o = 0;
        int s = from * CHANNELS;
        for (int i = 0; i < count; i++) {
            g += step;
            for (int c = 0; c < CHANNELS; c++) {
                int v = Math.round(src[s++] * g);
                v = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
                bytes[o++] = (byte) v;
                bytes[o++] = (byte) (v >> 8);
            }
        }
        gain = targetGain;
        line.write(bytes, 0, size);
    }

    /** 线性插值重采样，返回输出帧数，结果放在 stretched 里。 */
    private int resample(short[] pcm, int offset, int frames, double speed) {
        int max = (int) (frames / speed) + 4;
        if (stretched.length < max * CHANNELS) {
            stretched = new short[max * CHANNELS * 2];
        }
        if (!hasPrev) {
            hasPrev = true;
            resamplePos = 0;
            prevL = pcm[offset * CHANNELS];
            prevR = pcm[offset * CHANNELS + 1];
        }
        // 位置 0 表示上一块的最后一帧，位置 n 表示本块第 n 帧（从 1 数起）
        int out = 0;
        double pos = resamplePos;
        while (pos < frames && out < max) {
            int i = (int) pos;
            float f = (float) (pos - i);
            int b = (offset + i) * CHANNELS;
            int l0 = i == 0 ? prevL : pcm[b - 2];
            int r0 = i == 0 ? prevR : pcm[b - 1];
            stretched[out * 2] = (short) (l0 + (pcm[b] - l0) * f);
            stretched[out * 2 + 1] = (short) (r0 + (pcm[b + 1] - r0) * f);
            out++;
            pos += speed;
        }
        resamplePos = Math.max(0, pos - frames);
        prevL = pcm[(offset + frames - 1) * CHANNELS];
        prevR = pcm[(offset + frames - 1) * CHANNELS + 1];
        return out;
    }

    /** 声卡缓冲里还没播出来的时长（秒，按真实时间）。 */
    double pendingSeconds() {
        int pending = line.getBufferSize() - line.available();
        return Math.max(0, pending) / (double) (FRAME_BYTES * sampleRate);
    }

    /** 暂停输出，缓冲里的声音保留，恢复时接着放。 */
    void pause() {
        line.stop();
    }

    void resume() {
        line.start();
    }

    /** 丢掉缓冲里还没播的声音（跳转进度时用）。 */
    void discard() {
        line.stop();
        line.flush();
        line.start();
        hasPrev = false;
        gain = 0;
    }

    void close() {
        try {
            line.stop();
            line.flush();
        } finally {
            line.close();
        }
    }
}
