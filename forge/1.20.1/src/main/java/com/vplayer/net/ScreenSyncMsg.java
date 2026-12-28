package com.vplayer.net;

import com.vplayer.client.media.VideoEngine;
import com.vplayer.sync.PlaybackSync;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 服务端 -> 客户端：最新的时间线，客户端据此检查自己有没有偏差。
 *
 * Msgparam gone 这次播放已经结束，不用再播了
 */
public record ScreenSyncMsg(PlaybackSync sync, boolean gone) {

    public void encode(FriendlyByteBuf buf) {
        sync.write(buf);
        buf.writeBoolean(gone);
    }

    public static ScreenSyncMsg decode(FriendlyByteBuf buf) {
        return new ScreenSyncMsg(PlaybackSync.read(buf), buf.readBoolean());
    }

    public void handle(Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ctx.enqueueWork(() -> VideoEngine.get().onSync(sync, gone));
        }
        ctx.setPacketHandled(true);
    }
}
