package org.erisia.watershed.client;

import com.mojang.blaze3d.platform.Transparency;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.SimpleModelWrapper;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.ARGB;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.DelegateBlockStateModel;
import net.neoforged.neoforge.client.model.quad.MutableQuad;
import org.erisia.watershed.DamLand;
import org.erisia.watershed.Registry;
import org.erisia.watershed.StreamFallBlock;
import org.erisia.watershed.StreamPoolBlock;

import java.util.List;

/**
 * A culvert with a stream's water in it, where its floor is no bed (ballast): the water stands in no block, but is seen
 * wherever both ends of the pipe have some.
 */
final class PipeWater extends DelegateBlockStateModel {
    /** The pipe's walls and roof (trainmod's culvert), and the water on its floor as thin as a film's (stream_pool_film). */
    private static final float WALL = 3 / 16f, ROOF = 12.9f / 16, FILM = 1.5f / 16, OUT = 0.05f / 16;
    private static final int LONGEST = 14;   // (what a section's mesh may read round it is 16)

    private final Direction.Axis axis;
    private final Material.Baked water;

    PipeWater(BlockStateModel pipe, Direction.Axis axis, Material.Baked water) {
        super(pipe);
        this.axis = axis;
        this.water = water;
    }

    @Override
    public void collectParts(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, List<BlockStateModelPart> parts) {
        super.collectParts(level, pos, state, random, parts);
        if (under(level, pos)) return;
        float a = end(level, pos, Direction.fromAxisAndDirection(axis, Direction.AxisDirection.NEGATIVE)), b = end(level, pos, Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE));
        float y = a < 0 ? Math.min(b, FILM) : b < 0 ? Math.min(a, FILM) : Math.min(a, b);   // (of a very long pipe the near end tells, and no more than a film)
        if (y <= 0) return;
        boolean x = axis == Direction.Axis.X;
        QuadCollection.Builder qb = new QuadCollection.Builder();
        MutableQuad q = new MutableQuad();
        int colour = ARGB.multiply(0xFFD4D4D4, 0xFF000000 | BiomeColors.getAverageWaterColor(level, pos));
        for (Direction d : x ? new Direction[]{Direction.UP, Direction.WEST, Direction.EAST} : new Direction[]{Direction.UP, Direction.NORTH, Direction.SOUTH}) {
            if (d != Direction.UP && level.getBlockState(pos.relative(d)).is(state.getBlock()) && !under(level, pos.relative(d))) continue;
            q.reset().setSprite(water, Transparency.TRANSLUCENT).setColor(colour);
            q.setCubeFace(d, x ? 0 : WALL, 0, x ? WALL : 0, x ? 1 : 1 - WALL, y, x ? 1 - WALL : 1);
            q.bakeUvsFromPosition();
            // (an end reaches down to the water before it, which stands a little lower than the pipe's floor)
            if (d != Direction.UP) for (int i = 0; i < 4; i++) {
                if (q.y(i) < y / 2) q.setY(i, -Slopes.OVER);
                if (x) q.setX(i, d == Direction.WEST ? -OUT : 1 + OUT);
                else q.setZ(i, d == Direction.NORTH ? -OUT : 1 + OUT);
            }
            q.setAmbientOcclusion(false);
            q.setShadeOverride(Direction.UP);
            qb.addUnculledFace(q.toBakedQuad());
        }
        parts.add(new SimpleModelWrapper(qb.build(), false, water));
    }

    /** Does the water run in the block under this part of the pipe: in a bed, or down a slope? */
    private static boolean under(BlockAndTintGetter level, BlockPos pos) {
        BlockState s = level.getBlockState(pos.below());
        return s.is(Registry.STREAM_BED.get()) || s.is(Registry.STREAM_FALL.get());
    }

    /** How high the water past the pipe's end in direction d stands in it; 0 for none, -1 if the end is too far to see. */
    private float end(BlockAndTintGetter level, BlockPos pos, Direction d) {
        BlockState pipe = level.getBlockState(pos);
        BlockPos p = pos;
        for (int i = 0; i <= LONGEST; i++) {
            p = p.relative(d);
            BlockState s = level.getBlockState(p);
            if (s.is(pipe.getBlock())) {
                if (under(level, p)) return FILM;
                continue;
            }
            if (s.is(Registry.STREAM_POOL.get())) return s.getValue(StreamPoolBlock.PART) == StreamPoolBlock.Part.FILM ? FILM : ROOF;
            if (s.is(Registry.STREAM_FALL.get())) return ROOF;
            if (!DamLand.open(s) && !s.getCollisionShape(level, p).isEmpty()) return 0;   // (closed, as for the server)
            BlockState below = level.getBlockState(p.below());
            return below.is(Registry.STREAM_BED.get()) || below.is(Registry.STREAM_POOL.get()) && below.getValue(StreamPoolBlock.PART) == StreamPoolBlock.Part.TOP
                || below.is(Registry.STREAM_FALL.get()) && below.getValue(StreamFallBlock.TOP) ? FILM : 0;
        }
        return -1;
    }

    @Override
    public Object createGeometryKey(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random) {
        return null;
    }
}
