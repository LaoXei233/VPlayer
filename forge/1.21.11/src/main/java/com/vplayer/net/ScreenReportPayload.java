package com.vplayer.net;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.network.CustomPayloadEvent;

/**
 * 客户端 -> 服务端：汇报自己播到哪里，供服务端校准大家共同的时间线。
 *
 * Payloadparam at 读取 position 的那一刻（服务器时间），服务端据此识别过期的汇报
 */
public record ScreenReportPayload(long id, int rev, byte status, double position, double duration, long at) {

    public void encode(FriendlyByteBuf buf) {
        buf.writeLong(id);
        buf.writeInt(rev);
        buf.writeByte(status);
        buf.writeDouble(position);
        buf.writeDouble(duration);
        buf.writeLong(at);
    }

    public static ScreenReportPayload decode(FriendlyByteBuf buf) {
        return new ScreenReportPayload(buf.readLong(), buf.readInt(), buf.readByte(), buf.readDouble(), buf.readDouble(),
                buf.readLong());
    }

    /** 由 VPlayerNetwork 的 consumerMainThread 在主线程调用。 */
    public void handle(CustomPayloadEvent.Context ctx) {
        ServerPlayer player = ctx.getSender();
        if (player != null) {
            ScreenActions.handle(player, player.level(), this);
        }
    }
}
