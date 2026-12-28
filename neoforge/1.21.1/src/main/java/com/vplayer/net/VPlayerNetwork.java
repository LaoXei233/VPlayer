package com.vplayer.net;

import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/**
 * NeoForge 1.21.1 的 Payload 注册。处理器默认运行在主线程。
 */
public final class VPlayerNetwork {

    public static void init0(IEventBus modEventBus) {
        modEventBus.addListener(VPlayerNetwork::register);
    }

    public static void register(RegisterPayloadHandlersEvent event) {
        // 数据包格式变了就要改这个版本号：版本不同的服务端和客户端会在连接时得到明确提示
        PayloadRegistrar registrar = event.registrar("2");

        registrar.playToServer(
                ScreenControlPayload.TYPE,
                ScreenControlPayload.STREAM_CODEC,
                ScreenControlPayload::handle);

        registrar.playToClient(
                ScreenStatePayload.TYPE,
                ScreenStatePayload.STREAM_CODEC,
                ScreenStatePayload::handle);

        registrar.playToServer(
                ScreenReportPayload.TYPE,
                ScreenReportPayload.STREAM_CODEC,
                ScreenReportPayload::handle);

        registrar.playToClient(
                ScreenSyncPayload.TYPE,
                ScreenSyncPayload.STREAM_CODEC,
                ScreenSyncPayload::handle);
    }

    public static void sendToPlayer(ServerPlayer player, CustomPacketPayload payload) {
        PacketDistributor.sendToPlayer(player, payload);
    }

    private VPlayerNetwork() {}
}
