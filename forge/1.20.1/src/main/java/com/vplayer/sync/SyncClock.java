package com.vplayer.sync;

/**
 * 统一的"服务器时间"（毫秒）。进度一律用它来标记时刻，而不是"收到数据包的时刻"，
 * 这样网络延迟、服务器卡顿、客户端卡顿都不会被误当成播放进度的偏差。
 */
public final class SyncClock {

    /** 两台电脑的计时快慢差异上限（万分之一），用来让很久以前的样本慢慢失效。 */
    private static final double DRIFT = 1e-4;

    private static double offset = Double.NaN;
    private static long sampledAt = 0;

    /** 本机的单调时钟；在服务端它就是服务器时间。 */
    public static long millis() {
        return System.nanoTime() / 1_000_000L;
    }

    /**
     * 客户端：收到服务端数据包时用它带来的发送时刻校准。
     * 数据包只会迟到不会早到，所以差值最大的那个样本延迟最小、最可信；卡顿时收到的样本自然被忽略。
     */
    public static synchronized void sample(long sentByServer) {
        long local = millis();
        double candidate = sentByServer - local;
        if (Double.isNaN(offset) || candidate >= offset - (local - sampledAt) * DRIFT) {
            offset = candidate;
            sampledAt = local;
        }
    }

    /** 客户端：现在的服务器时间。 */
    public static synchronized long serverNow() {
        return Double.isNaN(offset) ? millis() : Math.round(millis() + offset);
    }

    /** 客户端：离开服务器时调用，下一个服务器要重新校准。 */
    public static synchronized void reset() {
        offset = Double.NaN;
    }

    private SyncClock() {}
}
