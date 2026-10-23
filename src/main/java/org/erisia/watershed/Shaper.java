package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

/**
 * Terrain shaped to the streams' profiles (core.Profile; Baughn 2026-10-23: terrain may change): a column's ground is
 * dug down to its bed level or filled up to it, and where the bed drops from the column upstream, falling water
 * (StreamFallBlock) stands over the lower column's bed up to the upper bed (on gravel under drops of 2+). Vanilla
 * cascades spread 4-5 blocks wide down the slopes (AdventurAgent); a notch cut into the upper bed for 1-block steps
 * rendered badly (Baughn). Every column paints only itself, from the network alone, so chunks agree whatever order they
 * are painted in.
 */
final class Shaper {
    private Shaper() {
    }

    /** A column's bed: its level, the ground there at compute time, and the segment (nearest the column's centre). */
    record Bed(int y, int g, Network.Segment seg) {
    }

    /** The bed at column (x, z), from the segments of its chunk; null if no profiled segment covers it. */
    static Bed bedAt(Network net, int x, int z) {
        return bedAt(net.segmentsIn(x >> 4, z >> 4), x, z);
    }

    static Bed bedAt(List<Network.Segment> segs, int x, int z) {
        Network.Segment best = null;
        double bd = Double.MAX_VALUE;
        for (Network.Segment s : segs) {
            if (s.width() < 0 || Float.isNaN(s.y())) continue;
            double d = s.distance(x + 0.5, z + 0.5);
            if (d <= Math.max(0.75, s.width() / 2) && d < bd) {
                bd = d;
                best = s;
            }
        }
        return best == null ? null : new Bed((int) best.y(), (int) best.g(), best);
    }

    /** Does the segment run from column (x, z) towards side d (its direction, x1 to x2, is downstream)? */
    static boolean towards(Network.Segment s, Direction d) {
        double dx = s.x2() - s.x1(), dz = s.z2() - s.z1(), l = Math.hypot(dx, dz);
        return l > 1e-6 && (dx * d.getStepX() + dz * d.getStepZ()) / l > 0.3;
    }

    /** A drop into a column: the upper bed's level and the side it is on. */
    record Fall(int top, Direction from) {
    }

    /** The highest bed among the neighbours upstream above this one (this column takes their fall), or null. */
    static Fall cascadeIn(Network net, int x, int z, Bed b) {
        Fall f = null;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            Bed n = bedAt(net, x + d.getStepX(), z + d.getStepZ());
            if (n != null && n.y > b.y && towards(n.seg, d.getOpposite()) && (f == null || n.y > f.top)) f = new Fall(n.y, d);
        }
        return f;
    }

    /** Stone and the like: a stream doesn't cut a groove in bare rock, it runs on gravel (Baughn). */
    static boolean rocky(BlockState s) {
        return s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(Blocks.COBBLESTONE) || s.is(Blocks.CALCITE) || s.is(Blocks.DRIPSTONE_BLOCK)
            || s.is(BlockTags.TERRACOTTA) || s.is(Blocks.SMOOTH_BASALT);
    }

    /** What fills under a raised bed: soil under grass, gravel for rock, else the ground's own block. */
    static BlockState fillFor(BlockState top) {
        if (top.is(Blocks.GRASS_BLOCK) || top.is(Blocks.PODZOL) || top.is(Blocks.MYCELIUM) || top.is(Blocks.DIRT_PATH)) return Blocks.DIRT.defaultBlockState();
        if (rocky(top) || !top.isSolid() || top.hasBlockEntity()) return Blocks.GRAVEL.defaultBlockState();
        if (top.is(BlockTags.SNOW) || top.is(BlockTags.ICE)) return Blocks.GRAVEL.defaultBlockState();
        return top;
    }

    static boolean fluidNext(ServerLevel level, BlockPos p) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos n = p.relative(d);
            if (!level.hasChunkAt(n)) continue;
            BlockState s = level.getBlockState(n);
            if (!s.getFluidState().isEmpty()) return true;
        }
        return false;
    }

    /**
     * Shapes column (x, z) for a bed at y: dug down from the ground's top to y + 1 (logs, plants and snow too), or
     * filled from the top up to y. Not dug beside water (AdventurAgent would see a lake drain into the trench): the bed
     * stays at the highest level where a neighbour is wet. Returns the bed's level, or MIN_VALUE where the ground no
     * longer matches the compute's (built over or dug since) and the column is left alone.
     */
    static int shape(ServerLevel level, int x, int z, int top, Bed b) {
        if (Math.abs(top - b.g) > 3) return Integer.MIN_VALUE;
        if (!level.getBlockState(new BlockPos(x, top, z)).getFluidState().isEmpty()) return Integer.MIN_VALUE;   // (water already)
        int y = b.y;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int yy = top; yy > y; yy--)
            if (fluidNext(level, p.set(x, yy, z))) {
                y = yy;
                break;
            }
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState above = level.getBlockState(p.set(x, top + 1, z));
        if (!above.isAir() && Watershed.clearable(above)) level.setBlock(p, air, 2 | 16);
        for (int yy = top; yy > y; yy--) {
            BlockState s = level.getBlockState(p.set(x, yy, z));
            if (s.hasBlockEntity() || !s.getFluidState().isEmpty()) return Integer.MIN_VALUE;
            level.setBlock(p, air, 2 | 16);
        }
        if (top < y) {
            BlockState fill = fillFor(level.getBlockState(p.set(x, top, z)));
            for (int yy = top + 1; yy <= y; yy++) {
                BlockState s = level.getBlockState(p.set(x, yy, z));
                if (s.isAir() || Watershed.clearable(s)) level.setBlock(p, fill, 2 | 16);
            }
        }
        return y;
    }

    /** Does a piece (block-local x1 z1 x2 z2 w) come in through side d (an end within 0.1 of it)? */
    static boolean reaches(List<Float> p, Direction d) {
        for (int i = 0; i + 4 < p.size(); i += 5)
            for (int e = 0; e < 4; e += 2) {
                double x = p.get(i + e), z = p.get(i + e + 1);
                double along = d.getAxis() == Direction.Axis.X ? x : z;
                double edge = d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1 : 0;
                if (Math.abs(along - edge) <= 0.1 || (edge == 0 ? along < 0 : along > 1)) return true;
            }
        return false;
    }

    /** The falling water over the bed at (x, y, z): from the block above it up to the upper bed's level. */
    static void fall(ServerLevel level, int x, int y, int z, Fall f, List<Float> pieces) {
        if (!reaches(pieces, f.from())) return;   // (a bank column of a wide stream: AdventurAgent saw water walls on dry gravel)
        float[] arr = new float[pieces.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = pieces.get(i);
        for (int yy = y + 1; yy <= f.top(); yy++) {
            BlockPos p = new BlockPos(x, yy, z);
            BlockState s = level.getBlockState(p);
            if (!s.isAir() && !Watershed.clearable(s) || !s.getFluidState().isEmpty()) break;
            level.setBlock(p, Registry.STREAM_FALL.get().defaultBlockState().setValue(StreamFallBlock.FACING, f.from())
                .setValue(StreamFallBlock.TOP, yy == f.top()), 2 | 16);
            if (level.getBlockEntity(p) instanceof StreamBedEntity e) e.set(null, arr);
        }
    }
}
