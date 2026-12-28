package com.vplayer.block;

import com.vplayer.VPlayerConfig;
import com.vplayer.client.media.VideoEngine;
import com.vplayer.init.ModBlockEntities;
import com.vplayer.sync.Playbacks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 屏幕方块实体：保存视频源地址、循环开关与声音范围，并同步给客户端。
 */
public class ScreenBlockEntity extends BlockEntity {

    private String url = "";
    private boolean loop = false;
    private int audioRange = VPlayerConfig.DEFAULT_AUDIO_RANGE;

    public ScreenBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.SCREEN.get(), pos, state);
    }

    public String getUrl() {
        return url;
    }

    public boolean isLoop() {
        return loop;
    }

    /** 设置视频地址与循环开关，返回内容是否有变化。 */
    public boolean setSource(String url, boolean loop) {
        String value = url == null ? "" : url;
        if (value.equals(this.url) && loop == this.loop) {
            return false;
        }
        this.url = value;
        this.loop = loop;
        setChanged();
        return true;
    }

    public int getAudioRange() {
        return audioRange <= 0 ? VPlayerConfig.DEFAULT_AUDIO_RANGE : audioRange;
    }

    /** 设置声音范围，返回内容是否有变化。 */
    public boolean setAudioRange(int audioRange) {
        int value = Math.max(1, Math.min(VPlayerConfig.MAX_AUDIO_RANGE, audioRange));
        if (value == this.audioRange) {
            return false;
        }
        this.audioRange = value;
        setChanged();
        return true;
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider provider) {
        super.saveAdditional(tag, provider);
        tag.putString("url", url);
        tag.putBoolean("loop", loop);
        tag.putInt("audioRange", audioRange);
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider provider) {
        super.loadAdditional(tag, provider);
        this.url = tag.getString("url");
        this.loop = tag.getBoolean("loop");
        this.audioRange = tag.getInt("audioRange");
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider provider) {
        CompoundTag tag = new CompoundTag();
        tag.putString("url", url);
        tag.putBoolean("loop", loop);
        tag.putInt("audioRange", audioRange);
        if (level instanceof ServerLevel server) {
            tag.putString("sync", Playbacks.of(server).syncText(worldPosition));
        }
        return tag;
    }

    @Override
    public void handleUpdateTag(CompoundTag tag, HolderLookup.Provider provider) {
        this.url = tag.getString("url");
        this.loop = tag.getBoolean("loop");
        this.audioRange = tag.getInt("audioRange");
        if (this.level != null && this.level.isClientSide) {
            VideoEngine.get().syncBlock(worldPosition, url, loop, tag.getString("sync"));
        }
    }

    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
