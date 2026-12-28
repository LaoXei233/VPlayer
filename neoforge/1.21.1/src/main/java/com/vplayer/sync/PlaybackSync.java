package com.vplayer.sync;

import net.minecraft.network.FriendlyByteBuf;

/**
 * 一次播放的时间线：在服务器时间 {@code anchor} 这一刻，播放到 {@code position} 秒。
 * 任何时候收到它，都能算出现在应该播到哪里。
 *
 * @param id       播放编号，越大越新；0 表示没有在播放
 * @param rev      修订号，每次有人操作（暂停、跳转、倍速…）加一，用来识别过期的数据
 * @param waiting  还没有任何人真正播出来（正在加载），时间线停在 position 等第一个人开始
 * @param position 秒；循环播放时会超过视频长度，由播放端按自己知道的长度取余
 * @param sent     发出这份数据时的服务器时间
 */
public record PlaybackSync(long id, int rev, boolean loop, boolean paused, boolean waiting, double speed,
                           double position, long anchor, long sent) {

    public static final PlaybackSync NONE = new PlaybackSync(0, 0, false, false, false, 1, 0, 0, 0);

    /** 播放端汇报的状态。 */
    public static final byte LOADING = 0;
    public static final byte PLAYING = 1;
    public static final byte ENDED = 2;
    public static final byte FAILED = 3;

    /** 合理的播放位置上限（秒），约 115 天。 */
    public static final double MAX_SECONDS = 1e7;

    public PlaybackSync {
        speed = Double.isFinite(speed) ? Math.max(0.25, Math.min(4.0, speed)) : 1;
        position = Double.isFinite(position) ? Math.max(0, Math.min(MAX_SECONDS, position)) : 0;
    }

    public boolean active() {
        return id > 0;
    }

    public boolean running() {
        return !paused && !waiting;
    }

    /** 某个服务器时刻应该播到的位置（秒，未按视频长度取余）。 */
    public double expected(long serverTime) {
        return running() ? Math.max(0, position + (serverTime - anchor) / 1000.0 * speed) : position;
    }

    public void write(FriendlyByteBuf buf) {
        buf.writeLong(id);
        buf.writeInt(rev);
        buf.writeByte((loop ? 1 : 0) | (paused ? 2 : 0) | (waiting ? 4 : 0));
        buf.writeDouble(speed);
        buf.writeDouble(position);
        buf.writeLong(anchor);
        buf.writeLong(sent);
    }

    public static PlaybackSync read(FriendlyByteBuf buf) {
        long id = buf.readLong();
        int rev = buf.readInt();
        int flags = buf.readByte();
        return new PlaybackSync(id, rev, (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0,
                buf.readDouble(), buf.readDouble(), buf.readLong(), buf.readLong());
    }

    /** 写进方块数据用的文字形式：各版本读写 NBT 的接口不同，只用一个字符串最省事。 */
    public String text() {
        return id + ";" + rev + ";" + ((loop ? 1 : 0) | (paused ? 2 : 0) | (waiting ? 4 : 0)) + ";" + speed + ";"
                + position + ";" + anchor + ";" + sent;
    }

    /** 解析失败一律当作没有在播放。 */
    public static PlaybackSync parse(String text) {
        if (text == null || text.isEmpty()) {
            return NONE;
        }
        try {
            String[] p = text.split(";");
            int flags = Integer.parseInt(p[2]);
            return new PlaybackSync(Long.parseLong(p[0]), Integer.parseInt(p[1]),
                    (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0, Double.parseDouble(p[3]),
                    Double.parseDouble(p[4]), Long.parseLong(p[5]), Long.parseLong(p[6]));
        } catch (RuntimeException e) {
            return NONE;
        }
    }
}
