package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.erisia.watershed.core.Hash;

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
            if (!s.hasBed()) continue;
            double d = s.distance(x + 0.5, z + 0.5);
            if (d <= s.reach() && d < bd) {
                bd = d;
                best = s;
            }
        }
        return best == null ? null : new Bed((int) best.y(), (int) best.g(), best);
    }

    /** How far above and below its level in the network a column's bed is looked for (shape() leaves it higher beside water; a block below is only margin). */
    static final int BED_ABOVE = 3, BED_BELOW = 1;

    /** The highest level round the network's (bed) at which a column has its bed, or MIN_VALUE. */
    static int bedLevel(int bed, java.util.function.IntPredicate isBed) {
        for (int y = bed + BED_ABOVE; y >= bed - BED_BELOW; y--) if (isBed.test(y)) return y;
        return Integer.MIN_VALUE;
    }

    /** Does the segment run from column (x, z) towards side d (its direction, x1 to x2, is downstream)? */
    static boolean towards(Network.Segment s, Direction d) {
        double dx = s.x2() - s.x1(), dz = s.z2() - s.z1(), l = Math.hypot(dx, dz);
        return l > 1e-6 && (dx * d.getStepX() + dz * d.getStepZ()) / l > 0.3;
    }

    /** How fast the stream runs at a column: its bed's fall from 3 blocks up to 3 blocks down the stream (0 none, 1 a block, 2 more). */
    static int speed(Network net, int x, int z, Bed b) {
        double dx = b.seg().x2() - b.seg().x1(), dz = b.seg().z2() - b.seg().z1(), l = Math.hypot(dx, dz);
        if (l < 1e-6) return 1;
        Bed up = bedAt(net, (int) Math.floor(x + 0.5 - 3 * dx / l), (int) Math.floor(z + 0.5 - 3 * dz / l));
        Bed dn = bedAt(net, (int) Math.floor(x + 0.5 + 3 * dx / l), (int) Math.floor(z + 0.5 + 3 * dz / l));
        int fall = (up != null ? up.y() : b.y()) - (dn != null ? dn.y() : b.y());
        return Math.max(0, Math.min(2, fall));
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

    /** The ground a bed is cut into: gravel for rock, snow and ice (Baughn: carving bare stone looked wrong; a groove in snow too), else the block itself. */
    static BlockState bedGround(BlockState s) {
        return rocky(s) || s.is(BlockTags.SNOW) || s.is(BlockTags.ICE) ? Blocks.GRAVEL.defaultBlockState() : s;
    }

    /** What fills under a raised bed: soil under grass, gravel for rock, else the ground's own block. */
    static BlockState fillFor(BlockState top) {
        if (top.is(Blocks.GRASS_BLOCK) || top.is(Blocks.PODZOL) || top.is(Blocks.MYCELIUM) || top.is(Blocks.DIRT_PATH)) return Blocks.DIRT.defaultBlockState();
        return !top.isSolid() || top.hasBlockEntity() ? Blocks.GRAVEL.defaultBlockState() : bedGround(top);
    }

    static boolean fluidNext(ServerLevel level, BlockPos p) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos n = p.relative(d);
            if (!Watershed.loaded(level, n)) continue;
            BlockState s = level.getBlockState(n);
            if (!s.getFluidState().isEmpty()) return true;
        }
        return false;
    }

    /** Why the last shape() left its column alone (main thread; for /watershed why). */
    static String skip;

    /**
     * Shapes column (x, z) for a bed at y: dug down from the ground's top to y + 1 (logs, plants and snow too), or
     * filled from the top up to y. Not dug beside water (AdventurAgent would see a lake drain into the trench): the bed
     * stays at the highest level where a neighbour is wet. Returns the bed's level, or MIN_VALUE where the ground no
     * longer matches the compute's (built over or dug since) and the column is left alone.
     * treed: a tree stood here (untree), which the compute may have taken for the ground: the ground is checked
     * against the bed's level instead (so is ground lower than the compute's).
     */
    static int shape(ServerLevel level, int x, int z, int top, Bed b, boolean treed) {
        // (lower than the compute's: often a tree it stood on, cleared from a neighbouring column: fine near the bed)
        if (Math.abs(top - b.g) > 3 && !((treed || top < b.g) && Math.abs(top - b.y) <= 3)) {
            skip = "ground " + top + " vs the compute's " + b.g + (treed ? " (a tree stood here)" : "");
            return Integer.MIN_VALUE;
        }
        if (!level.getBlockState(new BlockPos(x, top, z)).getFluidState().isEmpty()) {
            skip = "water at the top";
            return Integer.MIN_VALUE;   // (water already)
        }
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
            if (s.hasBlockEntity() || !s.getFluidState().isEmpty()) {
                skip = "a block entity or fluid at " + yy + " (" + s.getBlock() + ")";
                return Integer.MIN_VALUE;
            }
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

    /**
     * The falling water over the bed at (x, y, z): from the block above it up to the upper bed's level. The water runs
     * inside the ground, never in the air (Baughn 2026-10-24: a fall's sheet stood in the air beside the grass where the
     * column upstream wasn't raised to its bed): the ground behind each fall block and on its sides is filled where it is
     * open; only its downstream face shows.
     */
    static void fall(ServerLevel level, Network net, int x, int y, int z, Fall f, List<Float> pieces) {
        if (!reaches(pieces, f.from())) return;   // (a bank column of a wide stream: AdventurAgent saw water walls on dry gravel)
        float[] arr = StreamBedEntity.floats(pieces);
        for (int yy = y + 1; yy <= f.top(); yy++) {
            BlockPos p = new BlockPos(x, yy, z);
            BlockState s = level.getBlockState(p);
            if (!s.isAir() && !Watershed.clearable(s) || !s.getFluidState().isEmpty()) break;
            level.setBlock(p, Registry.STREAM_FALL.get().defaultBlockState().setValue(StreamFallBlock.FACING, f.from())
                .setValue(StreamFallBlock.TOP, yy == f.top()), 2 | 16);
            if (level.getBlockEntity(p) instanceof StreamBedEntity e) e.set(null, arr);
            for (Direction d : Direction.Plane.HORIZONTAL) {
                if (d == f.from().getOpposite()) continue;   // (downstream: the fall's face)
                // the sides only where the stream isn't (a wide stream's next column has its own bed or fall)
                if (d != f.from() && bedAt(net, x + d.getStepX(), z + d.getStepZ()) != null) continue;
                embed(level, p.relative(d));
            }
        }
    }

    /** Ground at p if it is open (air or a plant): the soil under it carried up (grass stays on top), else what fillFor gives. */
    static void embed(ServerLevel level, BlockPos p) {
        if (!Watershed.loaded(level, p)) return;
        BlockState s = level.getBlockState(p);
        if (!(s.isAir() || Watershed.clearable(s)) || !s.getFluidState().isEmpty()) return;
        if (s.is(Registry.STREAM_FALL.get()) || s.is(Registry.STREAM_BED.get())) return;
        BlockState above = level.getBlockState(p.above());
        if (above.getBlock() instanceof net.minecraft.world.level.block.DoublePlantBlock) level.setBlock(p.above(), Blocks.AIR.defaultBlockState(), 2 | 16);
        BlockPos b = p.below();
        BlockState under = level.getBlockState(b);
        if (under.is(Blocks.GRASS_BLOCK) || under.is(Blocks.PODZOL) || under.is(Blocks.MYCELIUM) || under.is(Blocks.MOSS_BLOCK)) {
            level.setBlock(b, Blocks.DIRT.defaultBlockState(), 2 | 16);
            level.setBlock(p, under, 2 | 16);
        } else level.setBlock(p, fillFor(under), 2 | 16);
    }

    /**
     * A tree standing on a stream's column (free research 2026-10-24: 3-7 % of stream columns were left alone because a
     * trunk, bamboo or a huge mushroom counted as their ground, so the stream broke there and a fall below met a wall).
     * A lone trunk with a free, dry neighbour at the same ground leans aside: its bottom two logs move one block over,
     * so the trunk runs diagonally over the stream (Baughn's idea); other trees are taken out (Lakes.clearTree, wild
     * leaves only, so player builds stay). Returns the column's top after it.
     */
    static int untree(ServerLevel level, Network net, int x, int z, int top, java.util.List<net.minecraft.world.level.levelgen.structure.BoundingBox> keep) {
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos(x, top, z);
        if (!Lakes.woody(level.getBlockState(p)) || Ruins.in(keep, x, top, z)) return top;
        int g = top;
        while (g > level.getMinY() && Lakes.woody(level.getBlockState(p.set(x, g, z)))) g--;
        BlockState ground = level.getBlockState(p.set(x, g, z));
        // a trunk standing here leans aside if it can; else (a trunk, or a branch or cap over the column from a tree
        // rooted elsewhere: cherries, dark oaks, huge mushrooms) the whole tree goes
        if (!ground.isAir() && ground.getFluidState().isEmpty() && lean(level, net, x, g, z, top)) return g;
        Lakes.clearTree(level, new BlockPos(x, top, z), keep);
        int h = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
        return Lakes.woody(level.getBlockState(p.set(x, h, z))) ? top : Watershed.ground(level, x, z, h);
    }

    /** The lean: a one-block log trunk at least 4 logs tall from g + 1, a side column off the stream with the same ground
     *  and room; its logs at g + 1 and g + 2 move there. */
    static boolean lean(ServerLevel level, Network net, int x, int g, int z, int top) {
        BlockPos base = new BlockPos(x, g + 1, z);
        BlockState log = level.getBlockState(base);
        if (!log.is(BlockTags.LOGS) || top - g < 4) return false;
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++)
                if ((dx != 0 || dz != 0) && level.getBlockState(base.offset(dx, 0, dz)).is(BlockTags.LOGS)) return false;
        int k = (int) (Hash.hash(x, z, 61) * 4);
        for (int i = 0; i < 4; i++) {
            Direction d = Direction.from2DDataValue((k + i) & 3);
            int nx = x + d.getStepX(), nz = z + d.getStepZ();
            if (bedAt(net, nx, nz) != null) continue;
            BlockPos n = new BlockPos(nx, g, nz);
            if (!Watershed.loaded(level, n)) continue;
            BlockState ng = level.getBlockState(n);
            if (ng.isAir() || !ng.isSolid() || !ng.getFluidState().isEmpty()) continue;
            BlockState a1 = level.getBlockState(n.above()), a2 = level.getBlockState(n.above(2));
            if (!(a1.isAir() || Watershed.clearable(a1)) || !(a2.isAir() || Watershed.clearable(a2))) continue;
            if (!a1.getFluidState().isEmpty() || !a2.getFluidState().isEmpty()) continue;
            if (ng.is(Blocks.GRASS_BLOCK) || ng.is(Blocks.PODZOL) || ng.is(Blocks.MYCELIUM)) level.setBlock(n, Blocks.DIRT.defaultBlockState(), 2 | 16);
            if (level.getBlockState(n.above(3)).getBlock() instanceof DoublePlantBlock) level.setBlock(n.above(3), Blocks.AIR.defaultBlockState(), 2 | 16);
            level.setBlock(n.above(), level.getBlockState(base), 2 | 16);
            level.setBlock(n.above(2), level.getBlockState(base.above()), 2 | 16);
            level.setBlock(base, Blocks.AIR.defaultBlockState(), 2 | 16);
            level.setBlock(base.above(), Blocks.AIR.defaultBlockState(), 2 | 16);
            return true;
        }
        return false;
    }

    /**
     * A bank (Baughn: grass beside running water wouldn't look the same): some grass within two blocks of a stream's line
     * becomes coarse dirt, rooted dirt, moss or mud. Plants grow along it (Baughn 2026-10-24: scattered plants,
     * biologically right): in the open grass and tall grass, under a canopy ferns, large ferns and moss, thicker right
     * beside the water. From the network alone. Returns the blocks changed.
     */
    static int bank(ServerLevel level, Network net, int x, int top, int z) {
        int near = 3;
        for (int dx = -2; dx <= 2 && near > 1; dx++)
            for (int dz = -2; dz <= 2; dz++)
                if ((dx != 0 || dz != 0) && bedAt(net, x + dx, z + dz) != null) near = Math.min(near, Math.max(Math.abs(dx), Math.abs(dz)));
        if (near > 2) return 0;
        BlockPos p = new BlockPos(x, top, z);
        BlockState g = level.getBlockState(p);
        if (!g.is(Blocks.GRASS_BLOCK) && !g.is(Blocks.PODZOL)) return 0;
        // shade: leaves (or anything) over the bank, a few blocks up
        boolean shade = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) > top + 3;
        int n = 0;
        BlockState with = g;
        if (Hash.hash(x, z, 41) <= (near == 1 ? 0.4f : 0.15f)) {
            float h = Hash.hash(x, z, 43);
            // moss only in the shade (in the open its lime read as paint, and mud as holes: AdventurAgent), mud only at the water
            if (shade) with = h < 0.3f ? Blocks.COARSE_DIRT.defaultBlockState() : h < 0.5f ? Blocks.ROOTED_DIRT.defaultBlockState()
                : h < 0.85f || near > 1 ? Blocks.MOSS_BLOCK.defaultBlockState() : Blocks.MUD.defaultBlockState();
            else with = h < 0.6f ? Blocks.COARSE_DIRT.defaultBlockState() : h < 0.9f || near > 1 ? Blocks.ROOTED_DIRT.defaultBlockState()
                : Blocks.MUD.defaultBlockState();
            level.setBlock(p, with, 2 | 16);
            n++;
        }
        BlockPos up = p.above();
        BlockState a = level.getBlockState(up);
        if (with.is(Blocks.MUD)) {
            if (!a.isAir() && !a.is(Blocks.FERN) && Watershed.clearable(a)) level.setBlock(up, Blocks.AIR.defaultBlockState(), 2 | 16);
            return n;
        }
        if (!a.isAir() || Hash.hash(x, z, 47) > (near == 1 ? 0.5f : 0.25f)) return n;
        boolean tallRoom = level.getBlockState(up.above()).isAir();
        float k = Hash.hash(x, z, 49);
        BlockState plant;
        if (shade || with.is(Blocks.MOSS_BLOCK)) plant = k < 0.45f ? Blocks.FERN.defaultBlockState() : k < 0.65f && tallRoom ? Blocks.LARGE_FERN.defaultBlockState()
            : k < 0.8f ? Blocks.MOSS_CARPET.defaultBlockState() : Blocks.SHORT_GRASS.defaultBlockState();
        else plant = k < 0.5f ? Blocks.SHORT_GRASS.defaultBlockState() : k < 0.8f && tallRoom ? Blocks.TALL_GRASS.defaultBlockState()
            : Blocks.FERN.defaultBlockState();
        if (!plant.canSurvive(level, up)) return n;
        if (plant.is(Blocks.TALL_GRASS) || plant.is(Blocks.LARGE_FERN))
            DoublePlantBlock.placeAt(level, plant, up, 2 | 16);
        else level.setBlock(up, plant, 2 | 16);
        return n + 1;
    }
}
