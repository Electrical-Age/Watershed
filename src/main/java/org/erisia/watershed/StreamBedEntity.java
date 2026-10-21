package org.erisia.watershed;

import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.neoforged.neoforge.model.data.ModelData;
import net.neoforged.neoforge.model.data.ModelProperty;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * A stream bed's data: the ground block it replaced (drawn, and dropped), and the stream's pieces through it in
 * block-local coordinates: (x1, z1, x2, z2, width) per piece, 0..1 (clipped from the network's segments).
 */
public class StreamBedEntity extends BlockEntity {
    public static final ModelProperty<BlockState> HOST = new ModelProperty<>();
    public static final ModelProperty<float[]> PIECES = new ModelProperty<>();

    @Nullable BlockState host;
    float[] pieces = new float[0];

    public StreamBedEntity(BlockPos pos, BlockState state) {
        super(Registry.STREAM_BED_ENTITY.get(), pos, state);
    }

    public void set(BlockState host, float[] pieces) {
        this.host = host;
        this.pieces = pieces;
        setChanged();
    }

    @Override
    public ModelData getModelData() {
        return ModelData.builder().with(HOST, host).with(PIECES, pieces).build();
    }

    @Override
    protected void saveAdditional(ValueOutput out) {
        super.saveAdditional(out);
        if (host != null) out.store("host", BlockState.CODEC, host);
        java.util.List<Float> l = new java.util.ArrayList<>(pieces.length);
        for (float f : pieces) l.add(f);
        out.store("pieces", Codec.FLOAT.listOf(), l);
    }

    @Override
    protected void loadAdditional(ValueInput in) {
        super.loadAdditional(in);
        host = in.read("host", BlockState.CODEC).orElse(Blocks.DIRT.defaultBlockState());
        List<Float> l = in.read("pieces", Codec.FLOAT.listOf()).orElse(List.of());
        pieces = new float[l.size()];
        for (int i = 0; i < pieces.length; i++) pieces[i] = l.get(i);
        if (level != null && level.isClientSide()) {
            requestModelDataUpdate();
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), Block.UPDATE_IMMEDIATE);
        }
    }

    @Override
    public net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket getUpdatePacket() {
        return net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    public net.minecraft.nbt.CompoundTag getUpdateTag(net.minecraft.core.HolderLookup.Provider registries) {
        return saveCustomOnly(registries);
    }
}
