package com.vplayer.client;

import com.vplayer.net.ScreenReportPayload;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;

/** 客户端向服务端发送数据。单独一个类，专用服务器不会加载到它。 */
public final class ClientNet {

    public static void report(long id, int rev, byte status, double position, double duration, long at) {
        ClientPacketDistributor.sendToServer(new ScreenReportPayload(id, rev, status, position, duration, at));
    }

    private ClientNet() {}
}
