package com.vplayer.net;

import com.vplayer.VPlayerMod;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.NetworkDirection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

/**
 * Forge / NeoForge 1.20.1 的 SimpleChannel 网络注册。
 */
public final class VPlayerNetwork {

    /** 数据包格式变了就要改：版本不同的服务端和客户端会在连接时得到明确提示。 */
    private static final String PROTOCOL = "2";

    public static final SimpleChannel CHANNEL = NetworkRegistry.ChannelBuilder
            .named(new ResourceLocation(VPlayerMod.MODID, "main"))
            .networkProtocolVersion(() -> PROTOCOL)
            .clientAcceptedVersions(PROTOCOL::equals)
            .serverAcceptedVersions(PROTOCOL::equals)
            .simpleChannel();

    private static int id = 0;

    public static void init() {
        CHANNEL.messageBuilder(ScreenControlMsg.class, id++, NetworkDirection.PLAY_TO_SERVER)
                .encoder(ScreenControlMsg::encode)
                .decoder(ScreenControlMsg::decode)
                .consumerMainThread(ScreenControlMsg::handle)
                .add();

        CHANNEL.messageBuilder(ScreenStateMsg.class, id++, NetworkDirection.PLAY_TO_CLIENT)
                .encoder(ScreenStateMsg::encode)
                .decoder(ScreenStateMsg::decode)
                .consumerMainThread(ScreenStateMsg::handle)
                .add();

        CHANNEL.messageBuilder(ScreenReportMsg.class, id++, NetworkDirection.PLAY_TO_SERVER)
                .encoder(ScreenReportMsg::encode)
                .decoder(ScreenReportMsg::decode)
                .consumerMainThread(ScreenReportMsg::handle)
                .add();

        CHANNEL.messageBuilder(ScreenSyncMsg.class, id++, NetworkDirection.PLAY_TO_CLIENT)
                .encoder(ScreenSyncMsg::encode)
                .decoder(ScreenSyncMsg::decode)
                .consumerMainThread(ScreenSyncMsg::handle)
                .add();
    }

    public static void sendToPlayer(ServerPlayer player, Object payload) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), payload);
    }

    private VPlayerNetwork() {}
}
