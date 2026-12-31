package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** The still pool behind a dam in a stream (Diversions). Not a fluid: it can't flow, flood or fill a bucket. */
public class StreamPoolBlock extends Block {
    /** The pool's surface (the block is a little lower). */
    public static final BooleanProperty TOP = BooleanProperty.create("top");

    public StreamPoolBlock(Properties p) {
        super(p);
        registerDefaultState(stateDefinition.any().setValue(TOP, true));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> b) {
        b.add(TOP);
    }

    @Override
    protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext ctx) {
        return Shapes.empty();   // (as StreamFallBlock)
    }

    @Override
    protected boolean skipRendering(BlockState state, BlockState neighbour, Direction side) {
        return neighbour.is(this) || super.skipRendering(state, neighbour, side);
    }
}
