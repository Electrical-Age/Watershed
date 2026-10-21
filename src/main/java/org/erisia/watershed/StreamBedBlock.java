package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * A stream bed: the ground block a trickle runs over (under a block wide), with a groove two pixels deep along the
 * stream and water in it (client/StreamBedModel). Broken, it drops what its ground block would.
 */
public class StreamBedBlock extends Block implements EntityBlock {
    public StreamBedBlock(Properties p) {
        super(p);
    }

    @Override
    public @Nullable BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new StreamBedEntity(pos, state);
    }

    @Override
    public BlockState playerWillDestroy(Level level, BlockPos pos, BlockState state, Player player) {
        if (!level.isClientSide() && !player.isCreative() && level.getBlockEntity(pos) instanceof StreamBedEntity e && e.host != null
            && level instanceof net.minecraft.server.level.ServerLevel sl)
            Block.dropResources(e.host, sl, pos, null, player, player.getMainHandItem());
        return super.playerWillDestroy(level, pos, state, player);
    }
}
