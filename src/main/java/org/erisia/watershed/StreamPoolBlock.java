package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * The water behind a dam in a stream (Dams), and where it runs over something built. A pond is vanilla's still water to
 * everything that asks (swimming, boats, falls, the picture), but never gets a fluid tick: it can't flow, flood or fill a bucket.
 */
public class StreamPoolBlock extends Block {
    /** FULL: water over it. TOP: a pond's surface, a little lower than the block. FILM: thin water over a built floor. */
    public enum Part implements StringRepresentable {
        FULL, TOP, FILM;

        @Override
        public String getSerializedName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public static final EnumProperty<Part> PART = EnumProperty.create("part", Part.class);

    public StreamPoolBlock(Properties p) {
        super(p);
        registerDefaultState(stateDefinition.any().setValue(PART, Part.TOP));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> b) {
        b.add(PART);
    }

    @Override
    protected FluidState getFluidState(BlockState state) {
        return state.getValue(PART) == Part.FILM ? Fluids.EMPTY.defaultFluidState() : Fluids.WATER.getSource(false);
    }

    @Override
    protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext ctx) {
        return Shapes.empty();   // (as StreamFallBlock)
    }

    @Override
    protected boolean skipRendering(BlockState state, BlockState neighbour, Direction side) {
        return neighbour.is(this) && (neighbour.getValue(PART) != Part.FILM || state.getValue(PART) == Part.FILM) || super.skipRendering(state, neighbour, side);
    }
}
