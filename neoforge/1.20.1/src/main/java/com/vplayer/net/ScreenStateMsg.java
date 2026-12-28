package com.vplayer.net;

import com.vplayer.client.media.VideoEngine;
import com.vplayer.sync.PlaybackSync;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 服务端 -> 客户端：有人操作了屏幕（播放/暂停/停止/进度/倍速/声音范围），附带操作之后的时间线。
 */
public record ScreenStateMsg(BlockPos pos, String url, boolean loop, byte action, float value, PlaybackSync sync) {

    private static final int MAX_URL_LENGTH = 4096;

    public void encode(FriendlyByteBuf buf) {
        buf.writeBlockPos(pos);
        String u = url == null ? "" : url;
        if (u.length() > MAX_URL_LENGTH) {
            u = u.substring(0, MAX_URL_LENGTH);
        }
        buf.writeUtf(u, MAX_URL_LENGTH);
        buf.writeBoolean(loop);
        buf.writeByte(action);
        buf.writeFloat(value);
        sync.write(buf);
    }

    public static ScreenStateMsg decode(FriendlyByteBuf buf) {
        return new ScreenStateMsg(buf.readBlockPos(), buf.readUtf(MAX_URL_LENGTH), buf.readBoolean(), buf.readByte(),
                buf.readFloat(), PlaybackSync.read(buf));
    }

    public void handle(Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ctx.enqueueWork(() -> VideoEngine.get().applyState(pos, url, loop, action, value, sync));
        }
        ctx.setPacketHandled(true);
    }
}
