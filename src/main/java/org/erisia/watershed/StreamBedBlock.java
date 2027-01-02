package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import org.jspecify.annotations.Nullable;

import java.util.List;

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
    protected ItemStack getCloneItemStack(net.minecraft.world.level.LevelReader level, BlockPos pos, BlockState state, boolean includeData) {
        BlockState host = level.getBlockEntity(pos) instanceof StreamBedEntity e && e.host != null ? e.host : net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState();
        ItemStack st = new ItemStack(host.getBlock().asItem());
        if (st.isEmpty()) st = new ItemStack(net.minecraft.world.item.Items.DIRT);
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
    public int getExpDrop(BlockState state, LevelAccessor level, BlockPos pos, @Nullable BlockEntity be, @Nullable Entity breaker, ItemStack tool) {
        return be instanceof StreamBedEntity e && e.host != null ? e.host.getExpDrop(level, pos, be, breaker, tool) : 0;
    }

    /** What its ground block would drop, whoever or whatever breaks it; nothing where the dams laid it over nothing. */
    @Override
    protected List<ItemStack> getDrops(BlockState state, LootParams.Builder params) {
        BlockPos pos = BlockPos.containing(params.getParameter(LootContextParams.ORIGIN));
        BlockEntity be = params.getOptionalParameter(LootContextParams.BLOCK_ENTITY);
        if (be == null) be = params.getLevel().getBlockEntity(pos);   // (some callers don't give it)
        return be instanceof StreamBedEntity e && e.host != null && !Dams.made(params.getLevel(), pos) ? e.host.getDrops(params) : List.of();
    }
}
