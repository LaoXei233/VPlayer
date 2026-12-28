package com.vplayer.net;

import com.vplayer.VPlayerMod;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/**
 * 客户端 -> 服务端：汇报自己播到哪里，供服务端校准大家共同的时间线。
 *
 * @param at 读取 position 的那一刻（服务器时间），服务端据此识别过期的汇报
 */
public record ScreenReportPayload(long id, int rev, byte status, double position, double duration, long at)
        implements CustomPacketPayload {

    public static final CustomPacketPayload.Type<ScreenReportPayload> TYPE =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(VPlayerMod.MODID, "screen_report"));

    public static final StreamCodec<FriendlyByteBuf, ScreenReportPayload> STREAM_CODEC =
            StreamCodec.ofMember(ScreenReportPayload::encode, ScreenReportPayload::decode);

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

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(ScreenReportPayload msg, IPayloadContext context) {
        if (context.player() instanceof ServerPlayer player) {
            ScreenActions.handle(player, player.serverLevel(), msg);
        }
    }
}
