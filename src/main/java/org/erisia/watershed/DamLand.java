package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.AttachedStemBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.PitcherCropBlock;
import net.minecraft.world.level.block.StemBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.erisia.watershed.core.Detour;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * The land round a dam as Detour sees it: a window of columns numbered z * SIZE + x, with every block the dams' water changed
 * (Dams' ledger) as it was before. Also finds what blocks the stream there.
 */
public final class DamLand implements Detour.Land {
    static final int HALF = 56, SIZE = 2 * HALF;
    /** No stream bed in the column. */
    static final int NO_BED = Integer.MIN_VALUE;
    private static final int UNREAD = NO_BED + 1;
    /** How far along the stream and across it blocks still belong to one dam. */
    private static final int REACH = 16;
    /** How many times larger than a shut-in pocket the rest of the stream is at least. */
    private static final int POCKET = 2;
    /** Water cells in the 5 x 5 round a column that make it a lake, a river or the sea, not somebody's bucket. */
    private static final int OPEN_WATER = 12;

    final ServerLevel level;
    private final BiFunction<BlockPos, BlockState, BlockState> was;
    /** Natural blocks known to be somebody's. */
    private final Set<BlockPos> placed;
    final int ox, oz;
    private final int cx0, cz0, chunksWide;
    private final LevelChunk[] chunks;
    /** The structures' boxes by chunk, looked up where the water gets. */
    private final Map<LevelChunk, List<BoundingBox>> structures = new HashMap<>();
    final Network.Segment[] owner = new Network.Segment[SIZE * SIZE];
    private final int[] bedY = new int[SIZE * SIZE];
    private final byte[] known = new byte[SIZE * SIZE], shut = new byte[SIZE * SIZE];
    /** What the cells from cellY up are, read on demand: OPEN, FULL, FRAIL, OTHER, a culvert along x or z, or water that RUNS there; 0 not read yet. */
    private final byte[] cells = new byte[SIZE * SIZE * CELLS_HIGH];
    private final int cellY;
    private static final int CELLS_HIGH = 64;
    private static final byte OPEN = 1, FULL = 2, FRAIL = 3, OTHER = 4, PIPE_X = 5, PIPE_Z = 6, RUNS = 7;
    private final Map<Long, List<Network.Segment>> starts = new HashMap<>(), ends = new HashMap<>();
    private Set<Network.Segment> up = Set.of(), down = Set.of();
    /** The segment the dam stands on, its blocked columns and the blocks in them, and the dam's middle and the way downstream. */
    Network.Segment here;
    final Set<Integer> columns = new LinkedHashSet<>();
    final List<BlockPos> blocks = new ArrayList<>();
    double cx, cz, fx, fz;

    /** was: the block that was at a position whose block is now the second argument. */
    DamLand(ServerLevel level, BlockPos mid, BiFunction<BlockPos, BlockState, BlockState> was, Set<BlockPos> placed) {
        this.level = level;
        this.was = was;
        this.placed = placed;
        ox = mid.getX() - HALF;
        oz = mid.getZ() - HALF;
        cellY = mid.getY() - CELLS_HIGH / 2;
        cx0 = ox >> 4;
        cz0 = oz >> 4;
        chunksWide = SIZE / 16 + 1;
        chunks = new LevelChunk[chunksWide * chunksWide];
        Arrays.fill(bedY, UNREAD);
        Set<Network.Segment> segs = new LinkedHashSet<>();
        for (int a = 0; a < chunksWide; a++)
            for (int b = 0; b < chunksWide; b++) {
                chunks[b * chunksWide + a] = level.getChunkSource().getChunkNow(cx0 + a, cz0 + b);
                for (var s : Watershed.network.segmentsIn(cx0 + a, cz0 + b)) if (s.width() >= 0 && !Float.isNaN(s.y())) segs.add(s);
            }
        double[] best = new double[SIZE * SIZE];
        Arrays.fill(best, Double.MAX_VALUE);
        for (var s : segs) {   // (as Shaper.bedAt)
            starts.computeIfAbsent(key(s.x1(), s.z1()), k -> new ArrayList<>()).add(s);
            ends.computeIfAbsent(key(s.x2(), s.z2()), k -> new ArrayList<>()).add(s);
            double r = Math.max(0.75, s.width() / 2);
            for (int a = Math.max(ox, (int) Math.floor(Math.min(s.x1(), s.x2()) - r)); a <= Math.min(ox + SIZE - 1, Math.max(s.x1(), s.x2()) + r); a++)
                for (int b = Math.max(oz, (int) Math.floor(Math.min(s.z1(), s.z2()) - r)); b <= Math.min(oz + SIZE - 1, Math.max(s.z1(), s.z2()) + r); b++) {
                    double d = s.distance(a + 0.5, b + 0.5);
                    int i = at(a, b);
                    if (d <= r && d < best[i]) {
                        best[i] = d;
                        owner[i] = s;
                    }
                }
        }
    }

    static long key(float x, float z) {
        return (long) Float.floatToIntBits(x) << 32 | Float.floatToIntBits(z) & 0xffffffffL;
    }

    int at(int x, int z) {
        return (z - oz) * SIZE + x - ox;
    }

    int x(int i) {
        return i % SIZE + ox;
    }

    int z(int i) {
        return i / SIZE + oz;
    }

    BlockPos pos(int i, int y) {
        return new BlockPos(x(i), y, z(i));
    }

    private LevelChunk chunk(int i) {
        return chunks[((z(i) >> 4) - cz0) * chunksWide + (x(i) >> 4) - cx0];
    }

    /** The block in column i at y, without the dams' water. */
    BlockState state(int i, int y) {
        LevelChunk c = chunk(i);
        if (c == null) return Blocks.VOID_AIR.defaultBlockState();
        BlockPos p = pos(i, y);
        return was.apply(p, c.getBlockState(p));
    }

    // --- the stream ----------------------------------------------------------------------------------------------------

    /** The level of the network's bed in column i as it is in the world, or NO_BED. */
    int bedLevel(int i) {
        if (bedY[i] != UNREAD) return bedY[i];
        int r = NO_BED;
        if (owner[i] != null && chunk(i) != null)
            for (int y = (int) owner[i].y() + 3; y >= (int) owner[i].y() - 1; y--)
                if (state(i, y).is(Registry.STREAM_BED.get())) {
                    r = y;
                    break;
                }
        return bedY[i] = r;
    }

    private boolean ours(int i) {
        return owner[i] != null && (up.contains(owner[i]) || down.contains(owner[i])) && bedLevel(i) != NO_BED;
    }

    /** How far column i lies down the stream from the dam. */
    double forward(int i) {
        return (x(i) + 0.5 - cx) * fx + (z(i) + 0.5 - cz) * fz;
    }

    double away(int i) {
        return Math.hypot(x(i) + 0.5 - cx, z(i) + 0.5 - cz);
    }

    private boolean above(int i) {
        return ours(i) && !columns.contains(i) && up.contains(owner[i]) && forward(i) < 0;
    }

    private boolean below(int i) {
        return ours(i) && !columns.contains(i) && down.contains(owner[i]) && (forward(i) > 0 || owner[i] != here && away(i) > 12);
    }

    private static Set<Network.Segment> walk(Network.Segment from, Function<Network.Segment, List<Network.Segment>> next) {
        Set<Network.Segment> seen = new HashSet<>(Set.of(from));
        ArrayDeque<Network.Segment> q = new ArrayDeque<>(seen);
        while (!q.isEmpty())
            for (var n : next.apply(q.poll())) if (seen.add(n)) q.add(n);
        return seen;
    }

    // --- the dam -------------------------------------------------------------------------------------------------------

    /** Does the block at p hold a stream back: as wide as the block, at least half high, and not tagged as a culvert? */
    static boolean blocks(ServerLevel level, BlockPos p) {
        BlockState s = level.getBlockState(p);
        if (s.isAir() || s.is(Registry.LETS_THROUGH) || s.is(Registry.STREAM_BED.get())) return false;
        var c = s.getCollisionShape(level, p);
        return !c.isEmpty() && c.min(Direction.Axis.X) <= 0 && c.max(Direction.Axis.X) >= 1 && c.min(Direction.Axis.Z) <= 0
            && c.max(Direction.Axis.Z) >= 1 && c.min(Direction.Axis.Y) <= 0.5 && c.max(Direction.Axis.Y) >= 0.5;
    }

    /** The block in column i standing in the stream: on its bed, or as high as the placed one (at y0) where water falls into
     *  the column; null if none. (Other heights are the land's own: a cliff beside a fall.) */
    private BlockPos obstacle(int i, int y0) {
        int y = bedLevel(i), top = y + 1;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            int n = i + d.getStepZ() * SIZE + d.getStepX();
            if (owner[n] != null && bedLevel(n) != NO_BED) top = Math.max(top, bedLevel(n));
        }
        if (blocks(level, pos(i, y + 1))) return pos(i, y + 1);
        return y0 > y && y0 <= top && blocks(level, pos(i, y0)) ? pos(i, y0) : null;
    }

    /** Finds the dam the block at p belongs to. Null if it holds the stream back, or why not. */
    String dam(BlockPos p) {
        if (!blocks(level, p)) return "That block doesn't hold water back.";
        int at = at(p.getX(), p.getZ());
        if (owner[at] == null || bedLevel(at) == NO_BED) return "No stream there.";
        columns.clear();
        blocks.clear();
        cx = cz = 0;
        here = owner[at];
        up = walk(here, s -> ends.getOrDefault(key(s.x1(), s.z1()), List.of()));
        down = walk(here, s -> starts.getOrDefault(key(s.x2(), s.z2()), List.of()));
        double l = Math.max(1e-6, Math.hypot(here.x2() - here.x1(), here.z2() - here.z1()));
        fx = (here.x2() - here.x1()) / l;
        fz = (here.z2() - here.z1()) / l;
        ArrayDeque<Integer> q = new ArrayDeque<>(List.of(at));
        columns.add(at);
        while (!q.isEmpty()) {
            int i = q.poll();
            BlockPos b = obstacle(i, p.getY());
            if (b == null) return "That block isn't in the water.";
            blocks.add(b);
            for (int dx = -1; dx <= 1; dx++)
                for (int dz = -1; dz <= 1; dz++) {
                    int n = i + dz * SIZE + dx;
                    if (Math.abs(x(n) - p.getX()) <= REACH && Math.abs(z(n) - p.getZ()) <= REACH && !columns.contains(n) && ours(n) && obstacle(n, p.getY()) != null) {
                        columns.add(n);
                        q.add(n);
                    }
                }
        }
        for (int i : columns) {
            cx += (x(i) + 0.5) / columns.size();
            cz += (z(i) + 0.5) / columns.size();
        }
        if (flows(columns)) return "The stream still gets past.";
        // (a bed can run under a ledge of the land's own: that is no dam)
        Set<Integer> natural = new HashSet<>();
        for (BlockPos b : blocks) if (!placed.contains(b) && natural(level.getBlockState(b))) natural.add(at(b.getX(), b.getZ()));
        return flows(natural) ? null : "The stream was already cut here.";
    }

    /** Does the water get from above the dam to below it through the stream's own columns, but for those closed? */
    private boolean flows(Set<Integer> closed) {
        int far = REACH + 4;
        ArrayDeque<Integer> q = new ArrayDeque<>();
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < owner.length; i++) if (owner[i] != null && above(i) && away(i) < far && seen.add(i)) q.add(i);
        while (!q.isEmpty()) {
            int i = q.poll();
            if (below(i)) return true;
            if (away(i) > far) continue;
            for (int n : new int[]{i + 1, i - 1, i + SIZE, i - SIZE}) if (!closed.contains(n) && ours(n) && seen.add(n)) q.add(n);
        }
        return false;
    }

    /**
     * The column of the stream just above the dam, or -1. Not one that its water no longer gets to: a fall with the dam built over it,
     * but not in it, is a pocket of its own, much smaller than the stream.
     */
    int start() {
        int[] part = new int[owner.length];
        List<Integer> sizes = new ArrayList<>(List.of(0));
        Set<Integer> shut = new HashSet<>();   // (the parts below such a lid)
        int most = 0;
        for (int i = 0; i < owner.length; i++) {
            if (owner[i] == null || part[i] != 0 || !above(i)) continue;
            int id = sizes.size(), size = 0;
            ArrayDeque<Integer> q = new ArrayDeque<>(List.of(i));
            part[i] = id;
            while (!q.isEmpty()) {
                int c = q.poll();
                size++;
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    int n = c + d.getStepZ() * SIZE + d.getStepX();
                    if (n < 0 || n >= owner.length || owner[n] == null || Math.abs(n % SIZE - c % SIZE) > 1) continue;
                    if (chunk(n) == null) size += SIZE;   // (it goes on there)
                    else if (bedLevel(n) != NO_BED && lid(c, n)) {
                        if (bedLevel(c) < bedLevel(n)) shut.add(id);
                    } else if (part[n] == 0 && above(n)) {
                        part[n] = id;
                        q.add(n);
                    }
                }
            }
            sizes.add(size);
            most = Math.max(most, size);
        }
        int start = -1;
        for (int i = 0; i < owner.length; i++)
            if (part[i] != 0 && !(shut.contains(part[i]) && sizes.get(part[i]) * POCKET < most) && (start < 0 || away(i) < away(start))) start = i;
        return start;
    }

    /** Did somebody build over the fall between two columns of the stream, so that no water gets down it? */
    private boolean lid(int a, int b) {
        int low = bedLevel(a) < bedLevel(b) ? a : b, y = Math.max(bedLevel(a), bedLevel(b)) + 1;
        return y > bedLevel(low) + 1 && !open(low, y) && (placed.contains(pos(low, y)) || !natural(state(low, y)));
    }

    // --- Detour.Land ---------------------------------------------------------------------------------------------------

    @Override
    public boolean known(int i) {
        if (known[i] == 0) {
            LevelChunk c = chunk(i);
            known[i] = (byte) (c != null && Watershed.painted.contains(c.getPos().pack()) && StasisCompat.landRunning(level, pos(i, top(i)))
                && structures(c) != null ? 1 : 2);
        }
        return known[i] == 1;
    }

    /** The land's top, without the dams' ponds (the heightmap counts water). */
    private int top(int i) {
        LevelChunk c = chunk(i);
        int y = c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x(i) & 15, z(i) & 15);
        while (c.getBlockState(pos(i, y)).is(Registry.STREAM_POOL.get())) y--;
        return y;
    }

    private byte cell(int i, int y) {
        int at = y < cellY || y >= cellY + CELLS_HIGH ? -1 : (y - cellY) * SIZE * SIZE + i;
        if (at >= 0 && cells[at] != 0) return cells[at];
        BlockState s = state(i, y);
        byte c = s.is(Registry.LETS_THROUGH) && s.hasProperty(BlockStateProperties.HORIZONTAL_AXIS) ? s.getValue(BlockStateProperties.HORIZONTAL_AXIS) == Direction.Axis.X ? PIPE_X : PIPE_Z
            : runs(s) ? RUNS : open(s) && !(planted(b -> state(i, b.getY()), pos(i, y), s, placed)) ? OPEN : !s.getFluidState().isEmpty() ? OTHER : s.getCollisionShape(level, pos(i, y)).isEmpty() ? FRAIL : FULL;
        if (at >= 0) cells[at] = c;
        return c;
    }

    @Override
    public boolean open(int i, int y) {
        byte c = cell(i, y);
        return c == OPEN || c >= PIPE_X;
    }

    /** Water that runs there from a spring or a bucket: a pond takes its place, and it comes back after it. */
    static boolean runs(BlockState s) {
        return s.is(Blocks.WATER) && !s.getFluidState().isSource();
    }

    /** Nothing there, a wild plant or thin snow, our own water, a spring's trickle, or a culvert. */
    public static boolean open(BlockState s) {
        return s.isAir() || runs(s) || s.is(Registry.LETS_THROUGH) || s.is(Registry.STREAM_FALL.get()) || s.is(Registry.STREAM_POOL.get())
            || (Watershed.clearable(s) || wild(s)) && s.getFluidState().isEmpty() && !s.hasBlockEntity() && !s.is(BlockTags.CROPS);
    }

    /** A plant that grows by itself: gives way to the water (and comes back after it), unless somebody was seen planting it. */
    static boolean wild(BlockState s) {
        Block b = s.getBlock();
        return (b instanceof VegetationBlock || b instanceof SugarCaneBlock) && s.getFluidState().isEmpty() && !s.is(BlockTags.CROPS)
            && !(b instanceof CropBlock || b instanceof StemBlock || b instanceof AttachedStemBlock || b instanceof NetherWartBlock || b instanceof PitcherCropBlock);
    }

    @Override
    public boolean full(int i, int y) {
        return cell(i, y) == FULL;
    }

    @Override
    public boolean frail(int i, int y) {
        return cell(i, y) == FRAIL;
    }

    @Override
    public boolean wall(int i, int y, boolean x) {
        return cell(i, y) == (x ? PIPE_Z : PIPE_X);
    }

    @Override
    public boolean solid(int i, int y0, int y1) {
        for (int y = y0; y <= y1; y++) if (!full(i, y)) return false;
        return true;
    }

    @Override
    public boolean hidden(int i, int y) {
        if (state(i, y + 1).is(Registry.LETS_THROUGH)) return false;
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++) {
                int a = i % SIZE + dx, b = i / SIZE + dz, n = b * SIZE + a;
                if (a >= 0 && b >= 0 && a < SIZE && b < SIZE && full(n, y + 1) && state(n, y + 1).is(Registry.SLOPING)) return true;
            }
        return false;
    }

    /** Ground a bed can be cut into: natural, and nobody's. (Dirt built before we looked can't be told from the land.) */
    boolean soil(int i, int y) {
        BlockState s = state(i, y);
        return !columns.contains(i) && !placed.contains(pos(i, y)) && natural(s) && !s.is(BlockTags.LOGS) && !s.is(BlockTags.LEAVES) && !s.hasBlockEntity()
            && s.getFluidState().isEmpty() && (s.isCollisionShapeFullBlock(level, pos(i, y)) || s.is(Blocks.MUD));   // (mud: the painter's own banks)
    }

    static boolean natural(BlockState s) {
        return Watershed.naturalBlock(s) || earth(s);
    }

    /** Was somebody seen planting it, or what it grew from? */
    static boolean planted(Function<BlockPos, BlockState> at, BlockPos p, BlockState s, Set<BlockPos> placed) {
        if (!wild(s)) return false;
        for (BlockPos b = p; at.apply(b).is(s.getBlock()); b = b.below()) {
            if (placed.contains(b)) return true;
            if (!(s.getBlock() instanceof SugarCaneBlock || s.getBlock() instanceof DoublePlantBlock)) break;
        }
        return false;
    }

    /** What could be the land's own, so that it has to be remembered when somebody puts it there. */
    static boolean told(BlockState s) {
        return natural(s) || wild(s);
    }

    /** Soil that turns into another by itself. */
    static boolean earth(BlockState s) {
        return s.is(BlockTags.DIRT) || s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.MUD) || s.is(Blocks.PODZOL) || s.is(Blocks.MYCELIUM);
    }

    /** The boxes round chunk c's structures, or null while the start of one on the surface isn't loaded (reading it from disk took 200 ms). */
    private List<BoundingBox> structures(LevelChunk c) {
        if (structures.containsKey(c)) return structures.get(c);
        List<BoundingBox> out = new ArrayList<>();
        for (var e : c.getAllReferences().entrySet())
            for (long k : e.getValue()) {
                LevelChunk start = level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k));
                var st = start == null ? null : start.getStartForStructure(e.getKey());
                if (st != null && st.isValid()) out.addAll(Watershed.keepDry(st));
                else if (start == null && e.getKey().step() == GenerationStep.Decoration.SURFACE_STRUCTURES) out = null;
                if (out == null) {
                    structures.put(c, null);
                    return null;
                }
            }
        structures.put(c, out);
        return out;
    }

    @Override
    public String name(int i) {
        return x(i) + ", " + z(i);
    }

    /** A generated structure's ground, but for a stream that runs through it. */
    @Override
    public boolean shut(int i) {
        if (shut[i] == 0) shut[i] = (byte) (bedLevel(i) == NO_BED
            && Watershed.inStructure(structures(chunk(i)), x(i), top(i), z(i)) ? 1 : 2);
        return shut[i] == 1;
    }

    @Override
    public boolean bed(int i) {
        return ours(i);
    }

    @Override
    public boolean goal(int i, int y) {
        return below(i) && bedLevel(i) == y;
    }

    @Override
    public boolean water(int i, int y) {
        byte c = cell(i, y);
        if (c == OTHER || c == RUNS) return state(i, y).getFluidState().is(FluidTags.WATER) && openWater(i, y);
        if (c != FULL || !open(i, y + 1)) return false;
        return state(i, y).is(Registry.STREAM_BED.get()) ? !ours(i) : Lakes.active() && Lakes.lakeAt(x(i), z(i)) >= 0;
    }

    private boolean openWater(int i, int y) {
        int n = 0;
        for (int dx = -2; dx <= 2; dx++)
            for (int dz = -2; dz <= 2; dz++) {
                int a = i % SIZE + dx, b = i / SIZE + dz;
                if (a >= 0 && b >= 0 && a < SIZE && b < SIZE && state(b * SIZE + a, y).getFluidState().is(FluidTags.WATER)) n++;
            }
        return n >= OPEN_WATER;
    }
}
