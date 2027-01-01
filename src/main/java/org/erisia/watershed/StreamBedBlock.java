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

    /** The host's item, named "Stream in Dirt" etc. (Baughn: Jade showed a raw key). Jade shows this name only while
     *  block.watershed.stream_bed has no translation (else the block's own name): keep it out of the lang file. */
    @Override
    protected net.minecraft.world.item.ItemStack getCloneItemStack(net.minecraft.world.level.LevelReader level, BlockPos pos, BlockState state, boolean includeData) {
        BlockState host = level.getBlockEntity(pos) instanceof StreamBedEntity e && e.host != null ? e.host : net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState();
        net.minecraft.world.item.ItemStack st = new net.minecraft.world.item.ItemStack(host.getBlock().asItem());
        if (st.isEmpty()) st = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT);
        st.set(net.minecraft.core.component.DataComponents.ITEM_NAME,
            net.minecraft.network.chat.Component.translatable("block.watershed.stream_in", host.getBlock().getName()));
        return st;
    }

    /** White flecks on fast water (Baughn: particles on fast-moving water): splashes over the stream's middle. */
    @Override
    public void animateTick(BlockState state, Level level, BlockPos pos, net.minecraft.util.RandomSource random) {
        if (!(level.getBlockEntity(pos) instanceof StreamBedEntity e) || e.speed < 2 || e.pieces.length < 5 || random.nextInt(3) != 0) return;
        int i = random.nextInt(e.pieces.length / 5) * 5;
        float t = random.nextFloat();
        double x = e.pieces[i] + (e.pieces[i + 2] - e.pieces[i]) * t, z = e.pieces[i + 1] + (e.pieces[i + 3] - e.pieces[i + 1]) * t;
        if (x < 0 || x > 1 || z < 0 || z > 1) return;
        level.addParticle(net.minecraft.core.particles.ParticleTypes.SPLASH, pos.getX() + x, pos.getY() + 0.97, pos.getZ() + z, 0, 0, 0);
    }

    @Override
    public BlockState playerWillDestroy(Level level, BlockPos pos, BlockState state, Player player) {
        if (!level.isClientSide() && !player.isCreative() && level.getBlockEntity(pos) instanceof StreamBedEntity e && e.host != null
            && level instanceof net.minecraft.server.level.ServerLevel sl && !Dams.made(sl, pos))
            Block.dropResources(e.host, sl, pos, null, player, player.getMainHandItem());
        return super.playerWillDestroy(level, pos, state, player);
    }
}
