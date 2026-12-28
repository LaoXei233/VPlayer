package com.vplayer.client;

import com.vplayer.VPlayerMod;
import com.vplayer.client.media.VideoEngine;
import com.vplayer.client.render.ScreenBlockRenderer;
import com.vplayer.init.ModBlockEntities;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * 客户端入口：注册渲染器与每帧更新。
 */
@Mod.EventBusSubscriber(modid = VPlayerMod.MODID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class VPlayerClient {

    public static void init(IEventBus modEventBus) {
        // 通过注解自动订阅事件
    }

    @SubscribeEvent
    public static void onRegisterRenderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerBlockEntityRenderer(ModBlockEntities.SCREEN.get(), ScreenBlockRenderer::new);
        VPlayerMod.LOGGER.info("[VPlayer] 屏幕渲染器已注册");
    }

    @Mod.EventBusSubscriber(modid = VPlayerMod.MODID, value = Dist.CLIENT)
    public static final class GameEvents {

        @SubscribeEvent
        public static void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            VideoEngine.get().tick();
        }

        /** 每个渲染帧开始前把到点的画面上传到显卡：画面帧率与游戏刻（每秒 20 次）脱钩。 */
        @SubscribeEvent
        public static void onRenderFrame(TickEvent.RenderTickEvent event) {
            if (event.phase == TickEvent.Phase.START) {
                VideoEngine.get().frame();
            }
        }

        /**
         * 本机玩家离开世界 / 断开服务器 / 关闭游戏时停止播放。
         * 注意不能用 PlayerLoggedOutEvent：那是服务端事件，连接别人的服务器时永远不会触发，
         * 而自己开局域网时任何一个玩家退出都会触发。
         */
        @SubscribeEvent
        public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
            VideoEngine.get().stopAll();
        }
    }

    private VPlayerClient() {}
}
