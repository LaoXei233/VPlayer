package com.vplayer.client;

import com.vplayer.VPlayerMod;
import com.vplayer.client.media.VideoEngine;
import com.vplayer.client.render.ScreenBlockRenderer;
import com.vplayer.init.ModBlockEntities;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.bus.BusGroup;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;

/**
 * 客户端入口：注册渲染器与每帧更新（Forge 61 事件总线写法）。
 */
public final class VPlayerClient {

    public static void init(BusGroup modBusGroup) {
        FMLClientSetupEvent.getBus(modBusGroup).addListener(VPlayerClient::onClientSetup);
        EntityRenderersEvent.RegisterRenderers.BUS.addListener(VPlayerClient::onRegisterRenderers);
        TickEvent.ClientTickEvent.Post.BUS.addListener(VPlayerClient::onClientTick);
        TickEvent.RenderTickEvent.Pre.BUS.addListener(VPlayerClient::onRenderFrame);
        ClientPlayerNetworkEvent.LoggingOut.BUS.addListener(VPlayerClient::onLoggingOut);
    }

    public static void onClientSetup(FMLClientSetupEvent event) {
        VPlayerMod.LOGGER.info("[VPlayer] 客户端初始化");
    }

    public static void onRegisterRenderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerBlockEntityRenderer(ModBlockEntities.SCREEN.get(),
                ScreenBlockRenderer::new);
        VPlayerMod.LOGGER.info("[VPlayer] 屏幕渲染器已注册");
    }

    public static void onClientTick(TickEvent.ClientTickEvent.Post event) {
        ScreenBlockRenderer.ensureWhiteTexture();
        VideoEngine.get().tick();
    }

    /** 每个渲染帧开始前把到点的画面上传到显卡：画面帧率与游戏刻（每秒 20 次）脱钩。 */
    public static void onRenderFrame(TickEvent.RenderTickEvent.Pre event) {
        VideoEngine.get().frame();
    }

    /**
     * 本机玩家离开世界 / 断开服务器 / 关闭游戏时停止播放。
     * 注意不能用 PlayerLoggedOutEvent：那是服务端事件，连接别人的服务器时永远不会触发，
     * 而自己开局域网时任何一个玩家退出都会触发。
     */
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        VideoEngine.get().stopAll();
    }

    private VPlayerClient() {}
}
