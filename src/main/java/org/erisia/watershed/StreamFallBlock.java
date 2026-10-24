package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

/**
 * Where a stream drops 2 or more blocks: the falling water in the open column below the upper bed's lip, a sheet against
 * the side it comes from (client/StreamFallModel), from the lower bed up to the upper bed's water (TOP). Not vanilla
 * water: AdventurAgent saw vanilla cascades spread 4-5 blocks wide down the slope (138 flowing blocks for 10 sources).
 * No collision or outline; replaceable, so it never gets in a player's way. Its block entity holds the stream's pieces through the
 * column (StreamBedEntity, no host).
 */
public class StreamFallBlock extends Block implements EntityBlock {
    /** The side the water comes from (the upper bed's). */
    public static final EnumProperty<Direction> FACING = BlockStateProperties.HORIZONTAL_FACING;
    /** The top block of the fall: its sheet ends at the upper bed's water, with a surface. */
    public static final BooleanProperty TOP = BooleanProperty.create("top");

    public StreamFallBlock(Properties p) {
        super(p);
        registerDefaultState(stateDefinition.any().setValue(FACING, Direction.NORTH).setValue(TOP, false));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> b) {
        b.add(FACING, TOP);
    }

    @Override
    public @Nullable BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new StreamBedEntity(pos, state);
    }

    /** Splashes and spray where the fall lands (the block over the lower bed), now and then a bubble bursting. */
    @Override
    public void animateTick(BlockState state, net.minecraft.world.level.Level level, BlockPos pos, net.minecraft.util.RandomSource random) {
        if (level.getBlockState(pos.below()).getBlock() instanceof StreamFallBlock) return;
        Direction d = state.getValue(FACING);
        double x = pos.getX() + 0.5 + d.getStepX() * 0.3 + (random.nextDouble() - 0.5) * 0.4 * (d.getStepX() == 0 ? 1 : 0.3);
        double z = pos.getZ() + 0.5 + d.getStepZ() * 0.3 + (random.nextDouble() - 0.5) * 0.4 * (d.getStepZ() == 0 ? 1 : 0.3);
        for (int k = 0; k < 2; k++)
            level.addParticle(net.minecraft.core.particles.ParticleTypes.SPLASH, x, pos.getY() + 0.05, z, (random.nextDouble() - 0.5) * 0.1, 0.05, (random.nextDouble() - 0.5) * 0.1);
        if (random.nextInt(4) == 0)
            level.addParticle(net.minecraft.core.particles.ParticleTypes.BUBBLE_POP, x, pos.getY() + 0.02, z, 0, 0.01, 0);
    }

    @Override
    protected VoxelShape getCollisionShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext ctx) {
        return Shapes.empty();
    }

    /** None either, as water: the full block's outline, drawn wherever the crosshair fell on it, z-fought the beds beside it
     *  in a dashed black line (AdventurAgent's 'teeth'). */
    @Override
    protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext ctx) {
        return Shapes.empty();
    }
}
