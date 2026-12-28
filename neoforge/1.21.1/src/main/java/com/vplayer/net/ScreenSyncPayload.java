package com.vplayer.net;

import com.vplayer.VPlayerMod;
import com.vplayer.client.media.VideoEngine;
import com.vplayer.sync.PlaybackSync;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/**
 * 服务端 -> 客户端：最新的时间线，客户端据此检查自己有没有偏差。
 *
 * @param gone 这次播放已经结束，不用再播了
 */
public record ScreenSyncPayload(PlaybackSync sync, boolean gone) implements CustomPacketPayload {

    public static final CustomPacketPayload.Type<ScreenSyncPayload> TYPE =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(VPlayerMod.MODID, "screen_sync"));

    public static final StreamCodec<FriendlyByteBuf, ScreenSyncPayload> STREAM_CODEC =
            StreamCodec.ofMember(ScreenSyncPayload::encode, ScreenSyncPayload::decode);

    public void encode(FriendlyByteBuf buf) {
        sync.write(buf);
        buf.writeBoolean(gone);
    }

    public static ScreenSyncPayload decode(FriendlyByteBuf buf) {
        return new ScreenSyncPayload(PlaybackSync.read(buf), buf.readBoolean());
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(ScreenSyncPayload msg, IPayloadContext context) {
        if (FMLEnvironment.dist.isClient()) {
            VideoEngine.get().onSync(msg.sync(), msg.gone());
        }
    }
}
