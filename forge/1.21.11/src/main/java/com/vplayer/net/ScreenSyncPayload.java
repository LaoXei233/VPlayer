package com.vplayer.net;

import com.vplayer.client.media.VideoEngine;
import com.vplayer.sync.PlaybackSync;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.event.network.CustomPayloadEvent;

/**
 * 服务端 -> 客户端：最新的时间线，客户端据此检查自己有没有偏差。
 *
 * Payloadparam gone 这次播放已经结束，不用再播了
 */
public record ScreenSyncPayload(PlaybackSync sync, boolean gone) {

    public void encode(FriendlyByteBuf buf) {
        sync.write(buf);
        buf.writeBoolean(gone);
    }

    public static ScreenSyncPayload decode(FriendlyByteBuf buf) {
        return new ScreenSyncPayload(PlaybackSync.read(buf), buf.readBoolean());
    }

    /** 由 VPlayerNetwork 的 consumerMainThread 在客户端主线程调用。 */
    public void handle(CustomPayloadEvent.Context ctx) {
        if (ctx.isClientSide()) {
            VideoEngine.get().onSync(sync, gone);
        }
    }
}
