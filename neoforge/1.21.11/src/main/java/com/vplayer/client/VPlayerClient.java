package com.vplayer.client;

import com.vplayer.VPlayerMod;
import com.vplayer.client.media.VideoEngine;
import com.vplayer.client.render.ScreenBlockRenderer;
import com.vplayer.init.ModBlockEntities;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;

/**
 * 客户端入口：注册渲染器与每帧更新。
 */
public final class VPlayerClient {

    public static void init(IEventBus modEventBus, IEventBus gameBus) {
        modEventBus.addListener(VPlayerClient::onClientSetup);
        modEventBus.addListener(VPlayerClient::onRegisterRenderers);
        gameBus.addListener(VPlayerClient::onClientTick);
        gameBus.addListener(VPlayerClient::onRenderFrame);
        gameBus.addListener(VPlayerClient::onLoggingOut);
    }

    public static void onClientSetup(FMLClientSetupEvent event) {
        VPlayerMod.LOGGER.info("[VPlayer] 客户端初始化");
    }

    public static void onRegisterRenderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerBlockEntityRenderer(ModBlockEntities.SCREEN.get(),
                context -> new ScreenBlockRenderer(context));
        VPlayerMod.LOGGER.info("[VPlayer] 屏幕渲染器已注册");
    }

    public static void onClientTick(ClientTickEvent.Post event) {
        ScreenBlockRenderer.ensureWhiteTexture();
        VideoEngine.get().tick();
    }

    /** 每个渲染帧开始前把到点的画面上传到显卡：画面帧率与游戏刻（每秒 20 次）脱钩。 */
    public static void onRenderFrame(RenderFrameEvent.Pre event) {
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
