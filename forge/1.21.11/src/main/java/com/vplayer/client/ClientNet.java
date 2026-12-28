package com.vplayer.client;

import com.vplayer.net.ScreenReportPayload;
import com.vplayer.net.VPlayerNetwork;
import net.minecraftforge.network.PacketDistributor;

/** 客户端向服务端发送数据。单独一个类，专用服务器不会加载到它。 */
public final class ClientNet {

    public static void report(long id, int rev, byte status, double position, double duration, long at) {
        VPlayerNetwork.CHANNEL.send(new ScreenReportPayload(id, rev, status, position, duration, at),
                PacketDistributor.SERVER.noArg());
    }

    private ClientNet() {}
}
