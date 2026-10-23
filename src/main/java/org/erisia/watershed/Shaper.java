package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;

import java.util.List;

/**
 * Terrain shaped to the streams' profiles (core.Profile; Baughn 2026-10-23: terrain may change, drops of 2+ as vanilla
 * cascades into plunge pools): a column's ground is dug down to its bed level or filled up to it, and where the bed
 * drops 2 or more to the next column downstream, the upper column holds a water source that pours down the lower
 * column (falling water, painted) into a pool one block deep on gravel. Every column paints only itself, from the
 * network alone, so chunks agree whatever order they are painted in. Drops of 1 are the bed model's notch.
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

    /** The side towards a neighbour downstream whose bed is 2+ lower (this column heads a cascade), or null. */
    static Direction cascadeOut(Network net, int x, int z, Bed b) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (!towards(b.seg, d)) continue;
            Bed n = bedAt(net, x + d.getStepX(), z + d.getStepZ());
            if (n != null && n.y <= b.y - 2) return d;
        }
        return null;
    }

    /** The highest bed among the neighbours upstream 2+ above this one (this column is a plunge pool), or MIN_VALUE. */
    static int cascadeIn(Network net, int x, int z, Bed b) {
        int top = Integer.MIN_VALUE;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            Bed n = bedAt(net, x + d.getStepX(), z + d.getStepZ());
            if (n != null && n.y >= b.y + 2 && towards(n.seg, d.getOpposite())) top = Math.max(top, n.y);
        }
        return top;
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

    /** Walls round a source at p where its sides are open, except side out (the cascade's) and other water or beds. */
    static void wall(ServerLevel level, BlockPos p, Direction out, BlockState with) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (d == out) continue;
            BlockPos n = p.relative(d);
            if (!level.hasChunkAt(n)) continue;
            BlockState s = level.getBlockState(n);
            if (s.getFluidState().isSource() || s.getBlock() instanceof StreamBedBlock || s.isCollisionShapeFullBlock(level, n)) continue;
            if (s.isAir() || Watershed.clearable(s)) level.setBlock(n, with, 2 | 16);
        }
    }

    /** The head of a cascade at (x, y, z), pouring out towards side out: a source in place of the bed. */
    static void head(ServerLevel level, int x, int y, int z, Direction out) {
        BlockPos p = new BlockPos(x, y, z);
        BlockState host = level.getBlockState(p);
        level.setBlock(p, Blocks.WATER.defaultBlockState(), 2 | 16);
        wall(level, p, out, fillFor(host));
        level.scheduleTick(p, Fluids.WATER, 1);
    }

    /** A plunge pool at (x, y, z) under a cascade from height from: a source on gravel, falling water above it. */
    static void pool(ServerLevel level, int x, int y, int z, int from) {
        BlockPos p = new BlockPos(x, y, z);
        BlockState host = level.getBlockState(p);
        if (!level.getBlockState(p.below()).isAir()) level.setBlock(p.below(), Blocks.GRAVEL.defaultBlockState(), 2 | 16);
        level.setBlock(p, Blocks.WATER.defaultBlockState(), 2 | 16);
        wall(level, p, null, fillFor(host));
        BlockState falling = Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 8);
        for (int yy = y + 1; yy <= from; yy++) {
            BlockPos q = new BlockPos(x, yy, z);
            if (level.getBlockState(q).isAir()) level.setBlock(q, falling, 2 | 16);
        }
        level.scheduleTick(new BlockPos(x, from, z), Fluids.WATER, 1);
    }
}
