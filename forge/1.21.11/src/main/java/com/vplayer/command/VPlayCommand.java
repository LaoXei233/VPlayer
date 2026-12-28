package com.vplayer.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.vplayer.block.ScreenBlockEntity;
import com.vplayer.net.ScreenActions;
import com.vplayer.net.ScreenControlPayload;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * /vplay <url> 或 /vplay stop —— 对附近屏幕执行播放控制。
 * 注意：与 1.21.1 版一致，本命令未注册（避免聊天栏提示），仅保留代码。
 */
public final class VPlayCommand {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("vplay")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("stop").executes(VPlayCommand::stop))
                .then(Commands.argument("url", StringArgumentType.greedyString())
                        .executes(VPlayCommand::play)));
    }

    private static int play(CommandContext<CommandSourceStack> ctx) {
        String url = StringArgumentType.getString(ctx, "url").trim();
        return run(ctx, url, ScreenControlPayload.ACTION_PLAY, Component.translatable("command.vplayer.playing", url));
    }

    private static int stop(CommandContext<CommandSourceStack> ctx) {
        return run(ctx, "", ScreenControlPayload.ACTION_STOP, Component.translatable("command.vplayer.stopped"));
    }

    private static int run(CommandContext<CommandSourceStack> ctx, String url, byte action, Component success) {
        CommandSourceStack source = ctx.getSource();
        ServerLevel level = source.getLevel();
        BlockPos pos = findNearestScreen(level, BlockPos.containing(source.getPosition()));
        if (pos == null || !ScreenActions.apply(level, new ScreenControlPayload(pos, url, false, action, 0f))) {
            source.sendFailure(Component.translatable("command.vplayer.none"));
            return 0;
        }
        source.sendSuccess(() -> success, true);
        return 1;
    }
    private static BlockPos findNearestScreen(ServerLevel level, BlockPos origin) {
        BlockPos nearest = null;
        double best = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(origin.offset(-4, -4, -4), origin.offset(4, 4, 4))) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be instanceof ScreenBlockEntity) {
                double dist = pos.distSqr(origin);
                if (dist < best) {
                    best = dist;
                    nearest = pos.immutable();
                }
            }
        }
        return nearest;
    }

    private VPlayCommand() {}
}
