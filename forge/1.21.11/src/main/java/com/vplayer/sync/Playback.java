package com.vplayer.sync;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 服务端记录的一次播放：时间线，以及正在看的人汇报的进度。不依赖游戏，便于单独测试。
 * <p>
 * 服务端不解码视频，不知道真实进度，所以时间线以观众的汇报为准：
 * <ul>
 * <li>只有一个人看：他播到哪就是哪，网络卡顿也不会逼他跳进度。</li>
 * <li>多个人看：取中位数，个别人卡住不会拖累大家，由落后的人自己追上来。</li>
 * </ul>
 */
public final class Playback {

    /** 处理一条汇报之后要做什么。 */
    public enum Result {
        /** 不用理会。 */
        IGNORE,
        /** 把最新的时间线回给汇报的人。 */
        REPLY,
        /** 时间线有明显变化，发给所有观众。 */
        BROADCAST,
        /** 播放已结束。 */
        FINISHED
    }

    /** 多久没有汇报就不再算作观众（汇报间隔是 5 秒）。 */
    private static final long FRESH_MILLIS = 12_000;
    /** 汇报里的时刻最多允许多旧 / 多新。 */
    private static final long MAX_AGE_MILLIS = 10_000;
    private static final long MAX_AHEAD_MILLIS = 500;
    /** 进度不可能比真实时间走得更快，超前这么多秒的汇报不可信。 */
    private static final double MAX_LEAD = 1.0;
    /** 时间线变化超过这么多秒才通知所有人。 */
    private static final double NOTICEABLE = 0.3;
    /** 没有任何人看的播放最多保留多久。 */
    private static final long ABANDONED_MILLIS = 12L * 3600 * 1000;

    private static final class Viewer {
        long seen;
        boolean playing;
        double drift;
    }

    public final long id;
    public final String url;
    private final Map<UUID, Viewer> viewers = new HashMap<>();
    private int rev = 1;
    private boolean loop;
    private boolean paused = false;
    private boolean waiting = true;
    private double speed = 1.0;
    private double position = 0;
    private long anchor;
    private long changedAt;
    private long lastSeen;
    /** 观众汇报的视频长度（秒），0 表示还不知道或是直播。 */
    private double duration = 0;

    public Playback(long id, String url, boolean loop, long now) {
        this.id = id;
        this.url = url;
        this.loop = loop;
        this.anchor = this.changedAt = this.lastSeen = now;
    }

    public PlaybackSync sync(long now) {
        return new PlaybackSync(id, rev, loop, paused, waiting, speed, position, anchor, now);
    }

    /** 已经播完，或者太久没有人看。 */
    public boolean finished(long now) {
        return !loop && !paused && !waiting && duration > 0 && sync(now).expected(now) > duration + 1.5
                || now - lastSeen > ABANDONED_MILLIS;
    }

    // ------------------------------------------------------------------ 操作

    public void resume(boolean loop, long now) {
        if (paused || this.loop != loop) {
            rebase(now);
            paused = false;
            this.loop = loop;
            changed(now);
        }
    }

    public void pause(long now) {
        if (!paused) {
            rebase(now);
            paused = true;
            changed(now);
        }
    }

    /** 跳转后每个人都要重新缓冲，时间线停在目标位置，等第一个人播出来再走。 */
    public double seek(double seconds, long now) {
        position = Math.max(0, duration > 0 ? Math.min(seconds, Math.max(0, duration - 0.2)) : seconds);
        anchor = now;
        waiting = true;
        changed(now);
        return position;
    }

    public void setSpeed(double value, long now) {
        rebase(now);
        speed = value;
        changed(now);
    }

    public void setLoop(boolean value, long now) {
        if (loop != value) {
            rebase(now);
            loop = value;
            changed(now);
        }
    }

    private void rebase(long now) {
        position = sync(now).expected(now);
        if (loop && duration > 0) {
            position %= duration; // 关掉循环时，进度要落在视频长度以内
        }
        anchor = now;
    }

    private void changed(long now) {
        rev++;
        changedAt = now;
        viewers.values().forEach(v -> v.playing = false); // 之前的汇报都过期了
    }

    // ------------------------------------------------------------------ 汇报

    /**
     * 处理观众的汇报。
     *
     * @param at 汇报者读取进度的那一刻（服务器时间）
     */
    public Result report(UUID who, int rev, byte status, double pos, double length, long at, long now) {
        if (!Double.isFinite(pos) || !Double.isFinite(length) || pos < 0 || length < 0
                || pos > PlaybackSync.MAX_SECONDS || length > PlaybackSync.MAX_SECONDS) {
            return Result.IGNORE;
        }
        lastSeen = now;
        if (status == PlaybackSync.ENDED || status == PlaybackSync.FAILED) {
            return left(who, rev, status, length, now);
        }
        Viewer viewer = viewers.computeIfAbsent(who, k -> new Viewer());
        viewer.seen = now;
        viewer.playing = false;
        // 修订号对不上：他还没收到最新的操作；时刻太旧、来自未来、早于最近一次操作：不能用来校准
        if (status != PlaybackSync.PLAYING || rev != this.rev || paused
                || at > now + MAX_AHEAD_MILLIS || at < now - MAX_AGE_MILLIS || at < changedAt - MAX_AHEAD_MILLIS) {
            return Result.REPLY;
        }
        boolean alone = watching(now) <= 1;
        if (length > 0 && (duration <= 0 || alone)) {
            duration = length;
        }
        if (waiting) {
            if (!alone && (pos < position - 2 || pos > position + 5)) {
                return Result.REPLY;
            }
            waiting = false;
            position = pos;
            anchor = at;
            viewer.playing = true;
            viewer.drift = 0;
            return Result.BROADCAST;
        }
        if (length <= 0) {
            return Result.REPLY; // 直播没有统一的进度，各看各的
        }
        double drift = wrap(pos - sync(now).expected(at), loop ? length : 0);
        if (drift > MAX_LEAD && !alone) {
            return Result.REPLY;
        }
        viewer.playing = true;
        viewer.drift = drift;
        double shift = median(now);
        if (Math.abs(shift) < 0.05) {
            return Result.REPLY;
        }
        position += shift;
        if (position < 0) {
            if (loop) {
                position += length;
            } else {
                anchor -= Math.round(position / speed * 1000); // 位置不能为负，改为推迟起点
                position = 0;
            }
        }
        viewers.values().forEach(v -> v.drift -= shift);
        return Math.abs(shift) > NOTICEABLE && !alone ? Result.BROADCAST : Result.REPLY;
    }

    /** 有人播完或播放失败。没有别人在看时这次播放就结束了，下次点播放会从头开始。 */
    private Result left(UUID who, int rev, byte status, double length, long now) {
        Viewer viewer = viewers.remove(who);
        if (viewer == null || status == PlaybackSync.ENDED && rev != this.rev) {
            return Result.IGNORE;
        }
        boolean others = paused ? !viewers.isEmpty() : watching(now) > 0;
        double known = duration > 0 ? duration : length;
        boolean over = status == PlaybackSync.ENDED && !loop && !waiting && known > 0
                && sync(now).expected(now) >= known - 2;
        return !others || over ? Result.FINISHED : Result.IGNORE;
    }

    private int watching(long now) {
        viewers.values().removeIf(v -> now - v.seen > FRESH_MILLIS && !paused);
        return viewers.size();
    }

    /** 所有正在播放的观众偏差的中位数；两个人时取更靠前的那个，让卡住的人去追。 */
    private double median(long now) {
        double[] drifts = viewers.values().stream()
                .filter(v -> v.playing && now - v.seen <= FRESH_MILLIS).mapToDouble(v -> v.drift).toArray();
        if (drifts.length == 0) {
            return 0;
        }
        Arrays.sort(drifts);
        return drifts[drifts.length / 2];
    }

    /** 循环播放时，"开头"和"结尾"是挨着的：把差值折算到最近的一圈。 */
    public static double wrap(double diff, double length) {
        return length > 0 ? diff - Math.rint(diff / length) * length : diff;
    }
}
