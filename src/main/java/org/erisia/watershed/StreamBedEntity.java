package org.erisia.watershed;

import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
    /** The streams' wetness here (mean 1), in steps of 25 %, client side: how wide the water runs in the groove. */
    public static final ModelProperty<Float> WET = new ModelProperty<>();
    /** How fast the stream runs here, 0 slow .. 2 fast (its bed's fall over a few blocks, set when painted): the floor's mix. */
    public static final ModelProperty<Integer> SPEED = new ModelProperty<>();
    /** Client: the stream beds loaded, for the wetness's re-mesh (WeatherHooks). */
    public static final java.util.Set<StreamBedEntity> CLIENT = java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));
    /** Client: the wetness step the model was last built with. */
    public int wetStep = Integer.MIN_VALUE;

    /** Client: the wetness at (x, z) now (ClientWeather). A new bed asks at once: it was drawn brim-full till the next look. */
    public static java.util.function.DoubleBinaryOperator wetNow = (x, z) -> 1;

    public static int wetStep(double w) {
        return (int) Math.round(Math.log(Math.max(0.01, w)) / Math.log(1.25));
    }

    public static float wetOf(int step) {
        return (float) Math.pow(1.25, step);
    }

    @Nullable BlockState host;
    float[] pieces = new float[0];
    int speed = 1;

    public StreamBedEntity(BlockPos pos, BlockState state) {
        super(Registry.STREAM_BED_ENTITY.get(), pos, state);
    }

    /** Pieces from a list, as the painter and the dams make them. */
    static float[] floats(List<Float> l) {
        float[] a = new float[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }

    public void set(BlockState host, float[] pieces) {
        this.host = host;
        this.pieces = pieces;
        setChanged();
    }

    public void setSpeed(int speed) {
        this.speed = speed;
        setChanged();
    }

    @Override
    public ModelData getModelData() {
        var b = ModelData.builder().with(HOST, host).with(PIECES, pieces).with(SPEED, speed);
        if (wetStep != Integer.MIN_VALUE) b.with(WET, wetOf(wetStep));
        return b.build();
    }

    @Override
    protected void saveAdditional(ValueOutput out) {
        super.saveAdditional(out);
        if (host != null) out.store("host", BlockState.CODEC, host);
        java.util.List<Float> l = new java.util.ArrayList<>(pieces.length);
        for (float f : pieces) l.add(f);
        out.store("pieces", Codec.FLOAT.listOf(), l);
        out.putInt("speed", speed);
    }

    @Override
    protected void loadAdditional(ValueInput in) {
        super.loadAdditional(in);
        host = in.read("host", BlockState.CODEC).orElse(Blocks.DIRT.defaultBlockState());
        List<Float> l = in.read("pieces", Codec.FLOAT.listOf()).orElse(List.of());
        pieces = floats(l);
        speed = in.getIntOr("speed", 1);
        if (level != null && level.isClientSide()) {
            CLIENT.add(this);
            if (wetStep == Integer.MIN_VALUE) wetStep = wetStep(wetNow.applyAsDouble(worldPosition.getX() + 0.5, worldPosition.getZ() + 0.5));
            requestModelDataUpdate();
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), Block.UPDATE_CLIENTS);   // (not immediate: a chunk of beds hitched)
            pipes();
        }
    }

    @Override
    public void setRemoved() {
        super.setRemoved();
        if (level != null && level.isClientSide()) pipes();
    }

    /** Client: the culverts that end here draw their water anew (client/PipeWater), also where they reach into other sections. */
    private void pipes() {
        for (Direction d : Direction.Plane.HORIZONTAL)
            for (int up = 0; up <= 1; up++)
                for (BlockPos p = worldPosition.relative(d).above(up); p.distManhattan(worldPosition) < 16; p = p.relative(d)) {
                    BlockState s = level.getBlockState(p);
                    if (!s.is(Registry.LETS_THROUGH)) break;
                    level.sendBlockUpdated(p, s, s, Block.UPDATE_CLIENTS);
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
