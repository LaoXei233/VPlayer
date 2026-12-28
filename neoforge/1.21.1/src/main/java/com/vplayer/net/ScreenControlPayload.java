package com.vplayer.net;

import com.vplayer.VPlayerMod;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/**
 * 客户端 -> 服务端：控制屏幕（播放/暂停/停止/进度/倍速/声音范围/循环）。
 */
public record ScreenControlPayload(BlockPos pos, String url, boolean loop, byte action, float value)
        implements CustomPacketPayload {

    public static final byte ACTION_PLAY = 0;
    public static final byte ACTION_PAUSE = 1;
    public static final byte ACTION_STOP = 2;
    public static final byte ACTION_SEEK = 3;
    public static final byte ACTION_SPEED = 4;
    public static final byte ACTION_RANGE = 5;
    /** 播放途中切换循环开关。 */
    public static final byte ACTION_LOOP = 6;

    private static final int MAX_URL_LENGTH = 4096;

    public static final CustomPacketPayload.Type<ScreenControlPayload> TYPE =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(VPlayerMod.MODID, "screen_control"));

    public static final StreamCodec<RegistryFriendlyByteBuf, ScreenControlPayload> STREAM_CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, ScreenControlPayload::pos,
            ByteBufCodecs.STRING_UTF8, ScreenControlPayload::url,
            ByteBufCodecs.BOOL, ScreenControlPayload::loop,
            ByteBufCodecs.BYTE, ScreenControlPayload::action,
            ByteBufCodecs.FLOAT, ScreenControlPayload::value,
            ScreenControlPayload::new);

    public ScreenControlPayload {
        if (url == null) {
            url = "";
        }
        if (url.length() > MAX_URL_LENGTH) {
            url = url.substring(0, MAX_URL_LENGTH);
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(ScreenControlPayload msg, IPayloadContext context) {
        if (context.player() instanceof ServerPlayer player) {
            ScreenActions.handle(player, player.serverLevel(), msg);
        }
    }
}
