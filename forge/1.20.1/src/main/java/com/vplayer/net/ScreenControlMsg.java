package com.vplayer.net;

import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 客户端 -> 服务端：控制屏幕（播放/暂停/停止/进度/倍速/声音范围/循环）。
 */
public record ScreenControlMsg(BlockPos pos, String url, boolean loop, byte action, float value) {

    public static final byte ACTION_PLAY = 0;
    public static final byte ACTION_PAUSE = 1;
    public static final byte ACTION_STOP = 2;
    public static final byte ACTION_SEEK = 3;
    public static final byte ACTION_SPEED = 4;
    public static final byte ACTION_RANGE = 5;
    /** 播放途中切换循环开关。 */
    public static final byte ACTION_LOOP = 6;

    private static final int MAX_URL_LENGTH = 4096;

    public void encode(FriendlyByteBuf buf) {
        buf.writeBlockPos(pos);
        String u = url == null ? "" : url;
        if (u.length() > MAX_URL_LENGTH) {
            u = u.substring(0, MAX_URL_LENGTH);
        }
        buf.writeUtf(u);
        buf.writeBoolean(loop);
        buf.writeByte(action);
        buf.writeFloat(value);
    }

    public static ScreenControlMsg decode(FriendlyByteBuf buf) {
        BlockPos pos = buf.readBlockPos();
        String url = buf.readUtf(MAX_URL_LENGTH);
        boolean loop = buf.readBoolean();
        byte action = buf.readByte();
        float value = buf.readFloat();
        return new ScreenControlMsg(pos, url, loop, action, value);
    }

    public void handle(Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        ctx.enqueueWork(() -> {
            ServerPlayer player = ctx.getSender();
            if (player != null) {
                ScreenActions.handle(player, player.serverLevel(), this);
            }
        });
        ctx.setPacketHandled(true);
    }
}
