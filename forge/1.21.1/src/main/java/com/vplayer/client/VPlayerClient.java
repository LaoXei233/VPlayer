package com.vplayer.client;

import com.vplayer.VPlayerMod;
import com.vplayer.client.media.VideoEngine;
import com.vplayer.client.render.ScreenBlockRenderer;
import com.vplayer.init.ModBlockEntities;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.AddReloadListenerEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;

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
            Minecraft mc = Minecraft.getInstance();
            VideoEngine.get().tick();
            ForgeLootFix.tick(mc);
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

    /**
     * 环境兼容修补（Forge 52.1.x）：实测本机 1.21.1 + Forge 52.1.21 生产环境里，
     * 建造世界时 Forge 内部的 AddReloadListenerEvent 没有被触发（不放任何模组也会复现），
     * 导致 Forge 的 LootModifierManager 从未初始化；之后世界里任何方块掉落
     * （挖草、水流冲掉植物、火焰烧掉方块等）都会让服务端线程抛
     * "Can not retrieve LootModifierManager until resources have loaded once" 并崩游戏。
     * <p>
     * 修补方式：进单人世界后先做一次无害的掉落查询，发现未初始化就补发一次
     * {@link AddReloadListenerEvent}（Forge 的监听器会正常执行并初始化掉落管理器）。
     * 在事件正常触发的环境里会直接返回，不影响已经加载的全局掉落修饰器。
     */
    static final class ForgeLootFix {

        private static boolean checked = false;

        static void tick(Minecraft mc) {
            if (checked || mc.level == null || mc.player == null) {
                return;
            }
            MinecraftServer server = mc.getSingleplayerServer();
            if (server == null) {
                return;
            }
            checked = true;
            server.execute(() -> apply(server, mc));
        }

        private static void apply(MinecraftServer server, Minecraft mc) {
            try {
                Block.getDrops(Blocks.DIRT.defaultBlockState(), server.overworld(),
                        mc.player.blockPosition(), null, mc.player, ItemStack.EMPTY);
                return; // 掉落管理器正常，无需修补
            } catch (IllegalStateException expected) {
                // 未初始化 → 继续修补
            } catch (Throwable ignored) {
                return; // 其它异常不是这个环境问题
            }
            try {
                MinecraftForge.EVENT_BUS.post(new AddReloadListenerEvent(
                        null, server.registryAccess(), server.registryAccess()));
                VPlayerMod.LOGGER.info("[VPlayer] 已修补 Forge 掉落管理器初始化缺失（Forge 52.1.x 环境兼容）");
            } catch (Throwable t) {
                VPlayerMod.LOGGER.warn("[VPlayer] 修补 Forge 掉落管理器失败", t);
            }
        }

        private ForgeLootFix() {}
    }

    private VPlayerClient() {}
}
