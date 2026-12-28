package com.vplayer.client.screen;

import com.vplayer.VPlayerConfig;
import com.vplayer.VPlayerMod;
import com.vplayer.block.ScreenBlock;
import com.vplayer.block.ScreenBlockEntity;
import com.vplayer.block.ScreenGrid;
import com.vplayer.client.media.MediaUrl;
import com.vplayer.client.media.VideoEngine;
import com.vplayer.net.ScreenControlPayload;
import com.vplayer.net.VPlayerNetwork;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraftforge.network.PacketDistributor;

import java.util.List;
import java.util.Locale;

/**
 * 屏幕控制界面：播放/暂停/停止、进度条拖动、±10 秒、循环、倍速、音量、声音范围。
 * <p>
 * 按钮只向服务端发请求，由服务端广播给所有人（包括自己）后才真正执行，保证大家看到的一致。
 */
public class ScreenScreen extends Screen {

    private static final int BAR_WIDTH = 200;
    private static final int BAR_HEIGHT = 10;
    private static final int BAR_Y = 90;
    private static final float[] SPEEDS = {0.5f, 1.0f, 1.5f, 2.0f};

    private final BlockPos pos;
    private BlockPos master;
    private int groupWidth = 1;
    private int groupHeight = 1;
    private boolean merged = false;

    private EditBox urlField;
    private Button loopButton;
    private Button speedButton;
    private Button rangeButton;
    private boolean loopOn = false;
    private float volume = 1.0f;
    private double speed = 1.0;
    private int audioRange = VPlayerConfig.DEFAULT_AUDIO_RANGE;
    private String notice = "";
    /** 正在拖动进度条时的位置（0~1），没在拖动为 -1。松手才真正跳转。 */
    private double dragging = -1;
    private int x0;

    public ScreenScreen(BlockPos pos) {
        super(Component.translatable("screen.vplayer.title"));
        this.pos = pos;
    }

    public static void open(BlockPos pos) {
        Minecraft.getInstance().setScreen(new ScreenScreen(pos));
    }

    @Override
    protected void init() {
        x0 = this.width / 2 - 145;
        updateGroup();
        String typed = urlField == null ? null : urlField.getValue();
        ScreenBlockEntity be = blockEntity(pos);
        VideoEngine engine = VideoEngine.get();
        boolean active = engine.getState(master) != VideoEngine.STATE_STOPPED;
        if (typed == null) {
            loopOn = active ? engine.isLoop(master) : be != null && be.isLoop();
        }

        urlField = new EditBox(font, x0, 40, BAR_WIDTH, 18, Component.translatable("screen.vplayer.url"));
        urlField.setMaxLength(4096);
        urlField.setValue(typed != null ? typed : initialUrl(be));
        addRenderableWidget(urlField);

        button(0, 66, 62, Component.translatable("screen.vplayer.play"), b -> play());
        button(66, 66, 62, Component.translatable("screen.vplayer.pause"),
                b -> send(ScreenControlPayload.ACTION_PAUSE, 0));
        button(132, 66, 68, Component.translatable("screen.vplayer.stop"),
                b -> send(ScreenControlPayload.ACTION_STOP, 0));
        button(206, 86, 40, Component.translatable("screen.vplayer.back10"), b -> skip(-10));
        button(249, 86, 40, Component.translatable("screen.vplayer.forward10"), b -> skip(10));
        loopButton = button(0, 122, 88, loopLabel(), b -> toggleLoop());
        button(92, 122, 22, Component.literal("-"), b -> adjustVolume(-0.1f));
        button(116, 122, 22, Component.literal("+"), b -> adjustVolume(0.1f));
        speedButton = button(142, 122, 58, speedLabel(), b -> nextSpeed());
        rangeButton = button(0, 146, 110, rangeLabel(), b -> nextRange());
        refresh();
    }

    private Button button(int x, int y, int width, Component label, Button.OnPress action) {
        return addRenderableWidget(Button.builder(label, action).bounds(x0 + x, y, width, 18).build());
    }

    private void updateGroup() {
        if (minecraft == null || minecraft.level == null) {
            master = pos;
            return;
        }
        ScreenGrid.Group group = ScreenGrid.groupFor(minecraft.level, pos);
        master = group.master();
        groupWidth = group.width();
        groupHeight = group.height();
        merged = group.cells().size() > 1;
    }

    private ScreenBlockEntity blockEntity(BlockPos at) {
        return minecraft != null && minecraft.level != null
                && minecraft.level.getBlockEntity(at) instanceof ScreenBlockEntity be ? be : null;
    }

    private String initialUrl(ScreenBlockEntity be) {
        // 优先回显正在播放的地址，点"播放"就能原地续播
        String url = VideoEngine.get().getSourceUrl(master);
        if (url.isEmpty() && be != null) {
            url = be.getUrl();
        }
        ScreenBlockEntity masterBe = url.isEmpty() ? blockEntity(master) : null;
        return masterBe != null ? masterBe.getUrl() : url;
    }

    /** 其他玩家也可能在操作同一块屏幕，界面显示要跟着实际状态走。 */
    private void refresh() {
        VideoEngine engine = VideoEngine.get();
        volume = engine.getVolume(master);
        speed = engine.getSpeed(master);
        ScreenBlockEntity be = blockEntity(master);
        audioRange = be != null ? be.getAudioRange() : engine.getAudioRange(master);
        if (engine.getState(master) != VideoEngine.STATE_STOPPED) {
            loopOn = engine.isLoop(master);
        }
        loopButton.setMessage(loopLabel());
        speedButton.setMessage(speedLabel());
        speedButton.active = engine.getState(master) != VideoEngine.STATE_STOPPED;
        rangeButton.setMessage(rangeLabel());
    }

    @Override
    public void tick() {
        super.tick();
        if (minecraft == null || minecraft.level == null
                || !(minecraft.level.getBlockState(pos).getBlock() instanceof ScreenBlock)) {
            onClose(); // 屏幕被拆掉了
            return;
        }
        updateGroup();
        refresh();
    }

    private Component loopLabel() {
        return Component.translatable("screen.vplayer.loop",
                Component.translatable(loopOn ? "screen.vplayer.loop.on" : "screen.vplayer.loop.off"));
    }

    private Component speedLabel() {
        return Component.translatable("screen.vplayer.speed", String.format(Locale.ROOT, "%.1fx", speed));
    }

    private Component rangeLabel() {
        return Component.translatable("screen.vplayer.range", audioRange);
    }

    private void play() {
        String url = MediaUrl.clean(urlField.getValue());
        if (url.isEmpty()) {
            notice = Component.translatable("screen.vplayer.empty").getString();
            return;
        }
        urlField.setValue(url);
        String problem = MediaUrl.problem(url, true);
        if (problem != null) {
            notice = Component.translatable(problem).getString();
            return;
        }
        send(ScreenControlPayload.ACTION_PLAY, 0);
    }

    private void toggleLoop() {
        loopOn = !loopOn;
        loopButton.setMessage(loopLabel());
        if (VideoEngine.get().getState(master) != VideoEngine.STATE_STOPPED) {
            send(ScreenControlPayload.ACTION_LOOP, 0);
        }
    }

    private void adjustVolume(float delta) {
        volume = Math.max(0.0f, Math.min(1.0f, Math.round((volume + delta) * 10) / 10f));
        VideoEngine.get().setVolume(master, volume);
    }

    private void nextSpeed() {
        int next = 0;
        for (int i = 0; i < SPEEDS.length; i++) {
            if (Math.abs(SPEEDS[i] - speed) < 0.01) {
                next = (i + 1) % SPEEDS.length;
            }
        }
        send(ScreenControlPayload.ACTION_SPEED, SPEEDS[next]);
    }

    private void nextRange() {
        int[] steps = VPlayerConfig.AUDIO_RANGE_STEPS;
        int next = 0;
        while (next < steps.length && steps[next] <= audioRange) {
            next++;
        }
        send(ScreenControlPayload.ACTION_RANGE, steps[next % steps.length]);
    }

    private void skip(double seconds) {
        VideoEngine engine = VideoEngine.get();
        if (engine.getState(master) != VideoEngine.STATE_STOPPED) {
            send(ScreenControlPayload.ACTION_SEEK, (float) Math.max(0, engine.getPosition(master) + seconds));
        }
    }

    private void send(byte action, float value) {
        notice = "";
        try {
            VPlayerNetwork.CHANNEL.send(
                    new ScreenControlPayload(pos, MediaUrl.clean(urlField.getValue()), loopOn, action, value),
                    PacketDistributor.SERVER.noArg());
        } catch (Exception e) {
            notice = Component.translatable("screen.vplayer.error.send", String.valueOf(e.getMessage())).getString();
            VPlayerMod.LOGGER.error("[VPlayer] 发送控制包失败", e);
        }
    }

    // ---- 进度条

    private boolean pressBar(double mouseX, double mouseY) {
        if (mouseX < x0 || mouseX > x0 + BAR_WIDTH || mouseY < BAR_Y || mouseY > BAR_Y + BAR_HEIGHT
                || VideoEngine.get().getDuration(master) <= 0) {
            return false;
        }
        dragBar(mouseX);
        return true;
    }

    private void dragBar(double mouseX) {
        dragging = Math.max(0, Math.min(1, (mouseX - x0) / BAR_WIDTH));
    }

    private void releaseBar() {
        double target = dragging * VideoEngine.get().getDuration(master);
        dragging = -1;
        send(ScreenControlPayload.ACTION_SEEK, (float) target);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() == 0 && pressBar(event.x(), event.y())) {
            return true;
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (dragging >= 0) {
            dragBar(event.x());
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (dragging >= 0) {
            releaseBar();
            return true;
        }
        return super.mouseReleased(event);
    }
    private static String formatTime(double seconds) {
        int total = (int) Math.max(0, seconds);
        int h = total / 3600;
        int m = total % 3600 / 60;
        int s = total % 60;
        return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) : String.format(Locale.ROOT, "%02d:%02d", m, s);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        // 颜色必须带上不透明度（最高字节 FF）：1.21.6 起不带的话文字完全不显示
        text(graphics, Component.translatable("screen.vplayer.url"), 0, 28, 0xFFCCCCCC);

        VideoEngine engine = VideoEngine.get();
        double duration = engine.getDuration(master);
        double position = dragging >= 0 ? dragging * duration : engine.getPosition(master);
        int state = engine.getState(master);
        graphics.fill(x0, BAR_Y, x0 + BAR_WIDTH, BAR_Y + BAR_HEIGHT, 0xFF20202A);
        if (duration > 0) {
            int filled = (int) (BAR_WIDTH * Math.max(0, Math.min(1, position / duration)));
            graphics.fill(x0, BAR_Y, x0 + filled, BAR_Y + BAR_HEIGHT, 0xFF3FA9F5);
            graphics.fill(x0 + filled - 1, BAR_Y - 1, x0 + filled + 1, BAR_Y + BAR_HEIGHT + 1, 0xFFFFFFFF);
        } else if (state != VideoEngine.STATE_STOPPED) {
            graphics.fill(x0, BAR_Y, x0 + BAR_WIDTH / 3, BAR_Y + BAR_HEIGHT, 0xFF3FA9F5);
        }
        text(graphics, Component.literal(formatTime(position) + " / " + (duration > 0 ? formatTime(duration) : "--:--")),
                0, 103, 0xFFDDDDDD);
        text(graphics, Component.translatable("screen.vplayer.volume", Math.round(volume * 100)), 92, 112, 0xFF999999);

        String stateKey = switch (state) {
            case VideoEngine.STATE_PLAYING -> "screen.vplayer.state.playing";
            case VideoEngine.STATE_PAUSED -> "screen.vplayer.state.paused";
            case VideoEngine.STATE_LOADING -> "screen.vplayer.state.loading";
            default -> "screen.vplayer.state.stopped";
        };
        text(graphics, Component.translatable("screen.vplayer.state", Component.translatable(stateKey)), 0, 172, 0xFFFFFFFF);
        int y = 184;
        if (merged) {
            text(graphics, Component.translatable("screen.vplayer.big", groupWidth, groupHeight), 0, y, 0xFFAADDFF);
            y += 12;
        }
        if (!notice.isEmpty()) {
            y = wrapped(graphics, notice, y, 0xFFFFAA00);
        }
        String error = engine.getError(master);
        if (error != null) {
            wrapped(graphics, error, y, 0xFFFF5555);
        }
    }

    private void text(GuiGraphics graphics, Component text, int x, int y, int color) {
        graphics.drawString(font, text, x0 + x, y, color);
    }

    private int wrapped(GuiGraphics graphics, String text, int y, int color) {
        List<FormattedCharSequence> lines = font.split(Component.literal(text), 290);
        for (int i = 0; i < lines.size() && i < 3; i++) {
            graphics.drawString(font, lines.get(i), x0, y, color);
            y += 11;
        }
        return y;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}