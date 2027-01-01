package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import org.erisia.watershed.core.Detour;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The blocks of a dammed stream's pond and new bed (Detour.Way), in the order they are laid. */
final class DamWater {
    /** The widest new bed, and about how many steps a pond fills in. */
    static final double MAX_WIDTH = 5;
    private static final int POND_STEPS = 40;

    private final DamLand land;
    private final Detour.Way way;
    /** The bed entities' contents, read from the world as they were. */
    private final java.util.function.Function<BlockPos, Optional<Dams.Bed>> bedWas;
    private final Map<BlockPos, Dams.Claim> claims = new LinkedHashMap<>();
    /** Where the old stream runs again below the dam, by column. */
    private final java.util.function.IntPredicate wet;
    /** Only the new bed's water in the old bed's next column: it lies above where the water comes back. */
    private boolean ends;
    private int step;

    private DamWater(DamLand land, Detour.Way way, java.util.function.Function<BlockPos, Optional<Dams.Bed>> bedWas, java.util.function.IntPredicate wet) {
        this.wet = wet;
        this.land = land;
        this.way = way;
        this.bedWas = bedWas;
    }

    static Map<BlockPos, Dams.Claim> lay(DamLand land, Detour.Way way, java.util.function.Function<BlockPos, Optional<Dams.Bed>> bedWas, java.util.function.IntPredicate wet) {
        DamWater w = new DamWater(land, way, bedWas, wet);
        w.pond();
        if (way.path().size() > 1) w.bed();
        return w.claims;
    }

    private void set(BlockPos p, BlockState s, Dams.Bed bed) {
        claims.put(p, new Dams.Claim(step, new Dams.Cell(s, Optional.ofNullable(bed))));
    }

    /** The plant at y goes, both halves, and all of a reed from there up. */
    private void clear(int i, int y) {
        BlockState s = land.state(i, y);
        if (s.isAir() || DamLand.runs(s) || !DamLand.open(s) || s.is(Registry.LETS_THROUGH) || s.is(Registry.STREAM_FALL.get()) || claims.containsKey(land.pos(i, y))) return;
        set(land.pos(i, y), Blocks.AIR.defaultBlockState(), null);
        if (s.getBlock() instanceof DoublePlantBlock) clear(i, s.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.LOWER ? y + 1 : y - 1);
        if (s.getBlock() instanceof SugarCaneBlock && land.state(i, y + 1).is(s.getBlock())) clear(i, y + 1);
    }

    private void pond() {
        List<Detour.Pool> pools = new ArrayList<>(way.pond());
        pools.sort(Comparator.comparingDouble((Detour.Pool p) -> land.away(p.column())).thenComparingInt(Detour.Pool::floor));
        int each = Math.max(1, pools.size() / POND_STEPS), n = 0;
        for (var p : pools) {
            int i = p.column();
            for (int y = p.floor() + 1; y <= p.top(); y++)
                if (!land.state(i, y).is(Registry.LETS_THROUGH)) set(land.pos(i, y), pool(y == p.top() ? StreamPoolBlock.Part.TOP : StreamPoolBlock.Part.FULL), null);
            if (land.open(i, p.top() + 1)) clear(i, p.top() + 1);
            if (++n % each == 0) step++;
        }
        step++;
    }

    private static BlockState pool(StreamPoolBlock.Part part) {
        return Registry.STREAM_POOL.get().defaultBlockState().setValue(StreamPoolBlock.PART, part);
    }

    // --- the new bed ---------------------------------------------------------------------------------------------------

    private void bed() {
        List<Detour.Step> path = way.path();
        float width = (float) Math.min(MAX_WIDTH, land.here.width());
        // its line: from the old water to the new, through the middles of the sides between the columns
        List<Network.Segment> line = new ArrayList<>();
        float[] from = middle(path.getFirst().column());
        for (int k = 1; k < path.size(); k++) {
            float[] to = {(land.x(path.get(k - 1).column()) + land.x(path.get(k).column())) / 2f + 0.5f, (land.z(path.get(k - 1).column()) + land.z(path.get(k).column())) / 2f + 0.5f};
            line.add(segment(from, to, width));
            from = to;
        }
        int last = path.getLast().column();
        float[] to = middle(last), on = land.bedLevel(last) == DamLand.NO_BED ? null : onLine(last, width);
        line.add(segment(from, on == null ? to : on, width));
        Set<Integer> onPath = new HashSet<>();
        for (var s : path) onPath.add(s.column());
        Set<Integer> still = new HashSet<>();
        for (var p : way.pond()) still.add(p.column());
        Map<Integer, Integer> laid = new HashMap<>();
        int reach = (int) Math.ceil(width / 2);
        boolean slid = false;   // (the water came down a slope, a block lower than the search's)
        for (int k = 0; k < path.size(); k++, step++) {
            int i = path.get(k).column(), lv = path.get(k).level(), before = k == 0 ? lv : path.get(k - 1).level() - (slid ? 1 : 0);
            slid = false;
            if (path.get(k).still()) continue;
            Direction in = k == 0 ? null : side(i, path.get(k - 1).column());
            if (k < path.size() - 1 && slope(i, lv, in, path.get(k + 1))) {
                slide(i, lv, in, line);
                slid = true;
                continue;
            }
            column(i, lv, before, in, line, width, laid);
            if (land.state(i, lv + 1).is(Registry.LETS_THROUGH)) continue;   // (in a pipe)
            // and as wide as the stream, where the ground beside it is as high
            for (int dx = -reach; dx <= reach; dx++)
                for (int dz = -reach; dz <= reach; dz++) {
                    int n = i + dz * DamLand.SIZE + dx, a = i % DamLand.SIZE + dx, b = i / DamLand.SIZE + dz;
                    if (a < 1 || b < 1 || a >= DamLand.SIZE - 1 || b >= DamLand.SIZE - 1 || laid.containsKey(n) || onPath.contains(n) || still.contains(n)) continue;
                    double d = Math.min(line.get(k).distance(land.x(n) + 0.5, land.z(n) + 0.5), line.get(Math.max(0, k - 1)).distance(land.x(n) + 0.5, land.z(n) + 0.5));
                    // (the old bed's columns where the new line runs into its water)
                    boolean old = k == path.size() - 1 && on != null && land.goal(n, lv);
                    if (d > width / 2 || !old && !beside(n, lv)) continue;
                    int over = in != null && before > lv && laid.getOrDefault(next(n, in), lv) == before ? before : lv;
                    ends = old && !wet.test(n);
                    column(n, lv, over, in, line, width, laid);
                    ends = false;
                }
        }
    }

    /** Does a pipe end over a slope in column i, whose water (at y) then falls on past the pipe? */
    private boolean slope(int i, int y, Direction in, Detour.Step next) {
        return in != null && next.level() < y && land.state(i, y + 1).is(Registry.LETS_THROUGH) && !land.state(next.column(), y + 1).is(Registry.LETS_THROUGH)
            && land.open(i, y) && !land.state(i, y).is(Registry.LETS_THROUGH) && land.full(i, y - 1) && land.state(next(i, in), y).is(Registry.SLOPING);
    }

    /** The water down the slope under a pipe's end. */
    private void slide(int i, int y, Direction in, List<Network.Segment> line) {
        set(land.pos(i, y), Registry.STREAM_FALL.get().defaultBlockState().setValue(StreamFallBlock.FACING, in).setValue(StreamFallBlock.TOP, true),
            new Dams.Bed(Optional.empty(), pieces(i, line), 1));
    }

    private List<Float> pieces(int i, List<Network.Segment> line) {
        List<Float> pieces = new ArrayList<>();
        for (var s : line) if (s.x1() != s.x2() || s.z1() != s.z2()) Watershed.clip(s, land.x(i), land.z(i), pieces);
        return pieces;
    }

    private static Network.Segment segment(float[] a, float[] b, float width) {
        return new Network.Segment(a[0], a[1], b[0], b[1], width, 0, 0, 0);
    }

    /** May the bed beside the path take in column n: flat soil at its level, with no lower side to run out at? */
    private boolean beside(int n, int y) {
        if (!land.known(n) || land.shut(n) || land.bedLevel(n) != DamLand.NO_BED || land.water(n, y) || !land.soil(n, y) || !land.open(n, y + 1) || land.state(n, y + 1).is(Registry.LETS_THROUGH) || land.hidden(n, y)) return false;
        for (Direction d : Direction.Plane.HORIZONTAL) if (!land.known(next(n, d)) || !land.full(next(n, d), y)) return false;
        return true;
    }

    /** The water in column i at level y: a bed in soil, more water in an old bed, a film over anything else; falling in from level over. */
    private void column(int i, int y, int over, Direction in, List<Network.Segment> line, float width, Map<Integer, Integer> laid) {
        BlockPos b = land.pos(i, y);
        BlockState ground = land.state(i, y);
        laid.put(i, y);
        List<Float> pieces = pieces(i, line);
        boolean falls = over > y, film = false;
        if (ground.is(Registry.STREAM_BED.get())) {
            Dams.Bed old = bedWas.apply(b).orElse(new Dams.Bed(Optional.empty(), List.of(), 1));
            List<Float> all = new ArrayList<>(ends ? List.of() : old.pieces());
            all.addAll(pieces);
            set(b, ground, new Dams.Bed(old.host(), all, falls ? 2 : old.speed()));
        } else if (!ground.getFluidState().isEmpty() || land.water(i, y)) return;   // (the lake it ends in)
        else if (land.soil(i, y)) {
            if (over - y >= 2 || Shaper.rocky(ground) || ground.is(BlockTags.SNOW) || ground.is(BlockTags.ICE)) ground = Blocks.GRAVEL.defaultBlockState();
            set(b, Registry.STREAM_BED.get().defaultBlockState(), new Dams.Bed(Optional.of(ground), pieces, falls ? 2 : 1));
            clear(i, y + 1);
        } else if (land.open(i, y) && ground.getFluidState().isEmpty() && !ground.is(Registry.LETS_THROUGH) && land.state(i, y + 1).is(Registry.LETS_THROUGH)) {
            // (under a pipe over a gap: it has no floor of its own; Dams.made: it drops nothing)
            set(b, Registry.STREAM_BED.get().defaultBlockState(), new Dams.Bed(Optional.of(Blocks.GRAVEL.defaultBlockState()), pieces, 1));
        } else film = true;
        if (film && !falls && land.open(i, y + 1) && !DamLand.runs(land.state(i, y + 1)) && !land.state(i, y + 1).is(Registry.LETS_THROUGH)) {
            set(b.above(), pool(StreamPoolBlock.Part.FILM), null);
            clear(i, y + 2);
        }
        for (int f = y + 1; f <= over && land.open(i, f); f++) {
            if (land.state(i, f).is(Registry.STREAM_FALL.get()) || land.state(i, f).is(Registry.LETS_THROUGH)) continue;
            clear(i, f);
            set(land.pos(i, f), Registry.STREAM_FALL.get().defaultBlockState().setValue(StreamFallBlock.FACING, in).setValue(StreamFallBlock.TOP, f == over),
                new Dams.Bed(Optional.empty(), pieces, 1));
        }
    }

    private static int next(int i, Direction d) {
        return i + d.getStepZ() * DamLand.SIZE + d.getStepX();
    }

    private static Direction side(int i, int n) {
        for (Direction d : Direction.Plane.HORIZONTAL) if (next(i, d) == n) return d;
        throw new IllegalArgumentException("not side by side");
    }

    /** The point of the old water's middle line nearest column i's middle, also outside it; null if that is further than the water is wide. */
    private float[] onLine(int i, float width) {
        List<Float> p = bedWas.apply(land.pos(i, land.bedLevel(i))).map(Dams.Bed::pieces).orElse(List.of());
        float[] best = null;
        double bd = Math.max(1, width / 2);
        for (int k = 0; k + 4 < p.size(); k += 5) {
            double x = p.get(k), z = p.get(k + 1), dx = p.get(k + 2) - x, dz = p.get(k + 3) - z, l2 = dx * dx + dz * dz;
            double t = l2 == 0 ? 0 : Math.clamp(((0.5 - x) * dx + (0.5 - z) * dz) / l2, 0, 1), d = Math.hypot(x + t * dx - 0.5, z + t * dz - 0.5);
            if (d >= bd) continue;
            bd = d;
            best = new float[]{(float) (land.x(i) + x + t * dx), (float) (land.z(i) + z + t * dz)};
        }
        return best;
    }

    /** Where the line ends in column i: the point of its old water nearest the middle, or the middle. */
    private float[] middle(int i) {
        float[] best = {0.5f, 0.5f};
        int y = land.bedLevel(i);
        List<Float> p = y == DamLand.NO_BED ? List.of() : bedWas.apply(land.pos(i, y)).map(Dams.Bed::pieces).orElse(List.of());
        double bd = Double.MAX_VALUE;
        for (int k = 0; k + 4 < p.size(); k += 5) {
            double x = p.get(k), z = p.get(k + 1), dx = p.get(k + 2) - x, dz = p.get(k + 3) - z, l2 = dx * dx + dz * dz;
            double t = l2 == 0 ? 0 : Math.clamp(((0.5 - x) * dx + (0.5 - z) * dz) / l2, 0, 1);
            double a = Math.clamp(x + t * dx, 0, 1), b = Math.clamp(z + t * dz, 0, 1), d = Math.hypot(a - 0.5, b - 0.5);
            if (d < bd) {
                bd = d;
                best = new float[]{(float) a, (float) b};
            }
        }
        return new float[]{land.x(i) + best[0], land.z(i) + best[1]};
    }
}
