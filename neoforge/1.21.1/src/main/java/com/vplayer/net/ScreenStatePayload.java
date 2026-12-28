package com.vplayer.net;

import com.vplayer.VPlayerMod;
import com.vplayer.client.media.VideoEngine;
import com.vplayer.sync.PlaybackSync;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/**
 * 服务端 -> 客户端：有人操作了屏幕（播放/暂停/停止/进度/倍速/声音范围），附带操作之后的时间线。
 */
public record ScreenStatePayload(BlockPos pos, String url, boolean loop, byte action, float value, PlaybackSync sync)
        implements CustomPacketPayload {

    private static final int MAX_URL_LENGTH = 4096;

    public static final CustomPacketPayload.Type<ScreenStatePayload> TYPE =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(VPlayerMod.MODID, "screen_state"));

    public static final StreamCodec<FriendlyByteBuf, ScreenStatePayload> STREAM_CODEC =
            StreamCodec.ofMember(ScreenStatePayload::encode, ScreenStatePayload::decode);

    public ScreenStatePayload {
        if (url == null) {
            url = "";
        }
        if (url.length() > MAX_URL_LENGTH) {
            url = url.substring(0, MAX_URL_LENGTH);
        }
    }

    public void encode(FriendlyByteBuf buf) {
        buf.writeBlockPos(pos);
        buf.writeUtf(url, MAX_URL_LENGTH);
        buf.writeBoolean(loop);
        buf.writeByte(action);
        buf.writeFloat(value);
        sync.write(buf);
    }

    public static ScreenStatePayload decode(FriendlyByteBuf buf) {
        return new ScreenStatePayload(buf.readBlockPos(), buf.readUtf(MAX_URL_LENGTH), buf.readBoolean(), buf.readByte(),
                buf.readFloat(), PlaybackSync.read(buf));
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(ScreenStatePayload msg, IPayloadContext context) {
        if (FMLEnvironment.dist.isClient()) {
            VideoEngine.get().applyState(msg.pos(), msg.url(), msg.loop(), msg.action(), msg.value(), msg.sync());
        }
    }
}
