package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.erisia.watershed.core.Cells;
import org.erisia.watershed.core.Hydro;
import org.erisia.watershed.core.LakeSim;
import org.erisia.watershed.core.RainCells;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Living lakes (step 4, notes/hydro/STEP4-PLAN.md) on the server: the lakes near players are advanced (LakeSim, on a
 * worker thread) to the current epoch once a second; when a lake's water top (a whole block, with a 0.3 hysteresis)
 * changes, its loaded painted chunks are brought to it, and others when they load. Water only goes into air and comes
 * out of lake columns only; nothing else is replaced (Argon: player builds in a dried bed).
 */
public final class Lakes {
    private Lakes() {
    }

    static Hydro hy;
    static LakeSim sim;
    static RainCells simCells;
    static ExecutorService worker;
    static volatile boolean busy;
    /** Per lake: its stage as last computed (worker), and the water top the world is brought to (main thread). */
    static volatile double[] stage;
    static int[] top;
    /** Per lake: the chunks holding its cells (ChunkPos.pack). */
    static long[][] chunks;
    static Path dir;
    /** Test time: epochs added to the game's (/watershed lake advance). */
    static long offset;
    static final double MEAN_LEVEL = RainCells.meanLevel();
    /** How far round each player lakes are kept current (blocks). */
    static final int REACH = 192;
    static final java.util.ArrayDeque<Long> syncQueue = new java.util.ArrayDeque<>();
    static final Set<Long> syncQueued = new HashSet<>();
    /** Lakes asked about, and until when (server tick) they're kept current. */
    static final java.util.Map<Integer, Long> watched = new java.util.HashMap<>();
    /** Chunk sweeps per tick, and how often (ticks) the near lakes' chunks are swept regardless. */
    static final int SWEEPS_PER_TICK = 4, RESWEEP = 200;
    /** Sweep cost, for /watershed lake. */
    static long sweeps, sweepNanos;

    /** The lakes' water is kept by EA's reservoirs (LakeReservoirs; Baughn 2026-10-24); Watershed only prepares a lake's
     *  ground when it paints it (trees out, structures drowned). */
    static final boolean RESERVOIRS = true;

    static boolean active() {
        return hy != null;
    }

    static void load(Path d, long seed) {
        stop();
        dir = d;
        hy = null;
        frozenLakes.clear();   // (lake indices renumber with a new hydro.bin)
        coldLakes.clear();
        Path p = d.resolve("hydro.bin");
        if (!Files.exists(p) || Weather.cells == null) return;
        try {
            Hydro h = Hydro.load(p);
            LakeSim s = new LakeSim(h);
            s.load(d.resolve("lakes-state.dat"));
            int n = h.lakes.length;
            double[] st = new double[n];
            int[] tp = new int[n];
            for (int i = 0; i < n; i++) {
                st[i] = s.stage(i);
                tp[i] = topOf(st[i], h.lakes[i].spill());
            }
            Path of = d.resolve("lake-offset.txt");
            offset = Files.exists(of) ? Long.parseLong(Files.readString(of).trim()) : 0;
            Path tf = d.resolve("lake-tops.dat");
            if (Files.exists(tf))
                try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(tf)))) {
                    if (in.readInt() == n) for (int i = 0; i < n; i++) tp[i] = in.readInt();
                }
            // the chunks per lake
            List<Set<Long>> cs = new ArrayList<>();
            for (int i = 0; i < n; i++) cs.add(new HashSet<>());
            for (int k = 0; k < h.cellKeys.length; k++) {
                int cx = (int) (h.cellKeys[k] >> 32), cz = (int) h.cellKeys[k];
                int bx = cx * Cells.CELL - h.half, bz = cz * Cells.CELL - h.half;
                cs.get(h.cellLake[k]).add(ChunkPos.pack(bx >> 4, bz >> 4));
            }
            long[][] ch = new long[n][];
            for (int i = 0; i < n; i++) ch[i] = cs.get(i).stream().mapToLong(Long::longValue).toArray();
            simCells = new RainCells(seed, Weather.field());
            sim = s;
            stage = st;
            top = tp;
            chunks = ch;
            hy = h;
            worker = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "Watershed-lakes");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
            int full = 0, part = 0, dry = 0;
            double drop = 0;
            for (int i = 0; i < n; i++) {
                double gap = h.lakes[i].spill() - h.eqStage[i];
                if (gap <= 0.25) full++;
                else if (h.eqStage[i] - h.lakes[i].bed() < 0.5) dry++;
                else {
                    part++;
                    drop += gap;
                }
            }
            Watershed.LOG.info("Watershed: {} lakes ({} run before): at equilibrium {} full, {} lower (mean {} blocks under the spill), {} dry beds",
                n, java.util.Arrays.stream(s.epoch).filter(e -> e != Long.MIN_VALUE).count(), full, part, String.format("%.1f", part > 0 ? drop / part : 0), dry);
        } catch (IOException | RuntimeException ex) {
            Watershed.LOG.error("Watershed: could not load the lakes", ex);
            hy = null;
        }
    }

    /** Save and stop the worker (server stopping). */
    static void stop() {
        if (worker == null) return;
        ExecutorService w = worker;
        worker = null;
        w.submit(Lakes::saveNow);
        w.shutdown();
        try {
            w.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void saveNow() {
        try {
            sim.save(dir.resolve("lakes-state.dat"));
            int[] tp = top;
            Path tf = dir.resolve("lake-tops.dat"), tmp = dir.resolve("lake-tops.dat.tmp");
            try (DataOutputStream o = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(tmp)))) {
                o.writeInt(tp.length);
                for (int v : tp) o.writeInt(v);
            }
            Files.move(tmp, tf, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            // (the test clock too: lakes run ahead stay ahead, or they'd wait for the game to catch up)
            Files.writeString(dir.resolve("lake-offset.txt"), Long.toString(offset));
        } catch (IOException ex) {
            Watershed.LOG.warn("Watershed: could not save the lakes", ex);
        }
    }

    static long epochNow(ServerLevel level) {
        return Math.floorDiv(level.getGameTime(), LakeSim.EPOCH) + offset;
    }

    /** The lake over block column (x, z), or -1. */
    static int lakeAt(int x, int z) {
        Hydro h = hy;
        if (h == null) return -1;
        return h.lakeAtCell(Math.floorDiv(x + h.half, Cells.CELL), Math.floorDiv(z + h.half, Cells.CELL));
    }

    /** The water top (highest water block) lake L's columns are brought to, capped (structures, exclusions). */
    static int waterTop(int lake) {
        Integer cap = Watershed.caps.get(id(lake));
        return cap == null ? top[lake] : Math.min(top[lake], cap);
    }

    /** The lake's id for caps (lake-caps.txt): stable per hydro.bin. */
    static long id(int lake) {
        return lake | 1L << 61;
    }

    /** Once a second: advance the lakes near players on the worker; then bring changed tops into the world. */
    static void tick(MinecraftServer server) {
        if (hy == null) return;
        ServerLevel level = server.overworld();
        // a few chunks' columns synced per tick
        for (int i = 0; i < SWEEPS_PER_TICK && !syncQueue.isEmpty(); i++) {
            long k = syncQueue.poll();
            syncQueued.remove(k);
            LevelChunk c = level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k));
            if (c != null) {
                long t0 = System.nanoTime();
                try {
                    syncChunk(level, c, false);
                } catch (RuntimeException | StackOverflowError | LinkageError ex) {
                    Watershed.tickFailed("the lake sync", k, ex);
                }
                sweepNanos += System.nanoTime() - t0;
                sweeps++;
            }
        }
        if (RESERVOIRS && LakeReservoirs.res == null) LakeReservoirs.init(level, hy, stage);
        if (server.getTickCount() % 20 != 0 || busy) return;
        Set<Integer> want = new HashSet<>();
        for (var p : level.players()) {
            for (int dx = -REACH; dx <= REACH; dx += 8)
                for (int dz = -REACH; dz <= REACH; dz += 8) {
                    int l = lakeAt(p.getBlockX() + dx, p.getBlockZ() + dz);
                    if (l >= 0) want.add(l);
                }
        }
        // lakes asked about (/watershed lake) are kept current for 10 minutes, players or not
        long nowT = server.getTickCount();
        watched.values().removeIf(until -> until < nowT);
        want.addAll(watched.keySet());
        if (want.isEmpty()) return;
        // every 10 s the near lakes' loaded chunks are swept again, changed or not (as EA's oil reservoirs: Baughn saw
        // spots missed): water let out or blocks taken away since are put right
        if (!RESERVOIRS && server.getTickCount() % RESWEEP == 0)
            for (int l : want)
                for (long k : chunks[l])
                    if (level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k)) != null && Watershed.painted.contains(k)
                        && syncQueued.add(k)) syncQueue.add(k);
        long e = epochNow(level);
        // stopped lakes (Stasis), read here on the main thread: by the land rule (no eddies or drifting deeps: the lake's
        // storage is kept, and mustn't stall as weather drifts by), at the lake's own surface (its spill height, at its cell)
        Set<Integer> stopped = new HashSet<>();
        for (int l : want) {
            Hydro.Lake lk = hy.lakes[l];
            int bx = lk.cx() * Cells.CELL - hy.half, bz = lk.cz() * Cells.CELL - hy.half;
            if (!StasisCompat.landRunning(level, new BlockPos(bx, (int) Math.floor(lk.spill()), bz))) stopped.add(l);
        }
        // rain over stopped land doesn't run off (Stasis): the share of each lake's catchment points where the land runs,
        // each asked at the ground surface there (StasisCompat.landRunsAtSurface), where the rain falls
        java.util.Map<Integer, Double> runs = new java.util.HashMap<>();
        for (int l : want) {
            Hydro.Lake lk = hy.lakes[l];
            float[] pt = lk.pts();
            double w = 0, wr = 0;
            for (int i = 0; i + 2 < pt.length; i += 3) {
                w += pt[i + 2];
                if (StasisCompat.landRunsAtSurface(level, pt[i], pt[i + 1], lk.spill())) wr += pt[i + 2];
            }
            runs.put(l, w > 0 ? wr / w : 1);
        }
        List<RainCells.Cell> forced = new ArrayList<>(Weather.forced);
        busy = true;
        worker.submit(() -> {
            try {
                LakeSim.Rain rain = (i, l, ep) -> ratio(l, ep, forced) * runs.getOrDefault(i, 1.0);
                LakeSim.Stopped stop = (i, l) -> stopped.contains(i);
                double[] st = stage.clone();
                for (int l : want) sim.advance(l, e, rain, stop);
                for (int l : want) st[l] = sim.stage(l);
                for (int i = 0; i < st.length; i++) if (sim.epoch[i] != Long.MIN_VALUE) st[i] = sim.stage(i);
                stage = st;
                if (server.getTickCount() % 1200 < 20) saveNow();
                // (bucket and pump takes from the reservoirs: out of the storage too)
                for (double[] m; (m = LakeReservoirs.moved.poll()) != null; ) {
                    int l = (int) m[0];
                    if (sim.epoch[l] != Long.MIN_VALUE) sim.storage[l] = Math.max(0, sim.storage[l] + m[1]);
                }
                if (RESERVOIRS) server.execute(() -> {
                    for (int l : want) LakeReservoirs.follow(level, l, frozen(level, l) ? Double.NEGATIVE_INFINITY : st[l]);
                });
                else server.execute(() -> applyTops(level, st));
            } catch (Throwable t) {
                Watershed.LOG.error("Watershed: lake step failed", t);
            } finally {
                busy = false;
            }
        });
    }

    /** Rain over a lake's catchment in an epoch, as a multiple of the long-run mean: its quadrature points against the
     *  rain cells (without the climate factor: that's in its mean inflow already). */
    static double ratio(Hydro.Lake l, long epoch, List<RainCells.Cell> forced) {
        long t = epoch * LakeSim.EPOCH + LakeSim.EPOCH / 2;
        float[] p = l.pts();
        double cx = p[0], cz = p[1], range = 0;
        for (int i = 0; i + 2 < p.length; i += 3) range = Math.max(range, Math.hypot(p[i] - cx, p[i + 1] - cz));
        List<RainCells.Cell> cs = simCells.active(t, cx, cz, range);
        for (RainCells.Cell c : forced) {
            double[] q = c.pos(t);
            if (q != null && Math.hypot(q[0] - cx, q[1] - cz) <= range + c.radius()) cs.add(c);
        }
        double sum = 0, wsum = 0;
        for (int i = 0; i + 2 < p.length; i += 3) {
            double s = 0;
            for (RainCells.Cell c : cs) {
                double[] q = c.pos(t);
                if (q == null) continue;
                double d = Math.hypot(q[0] - p[i], q[1] - p[i + 1]);
                if (d < c.radius()) s += c.level(d, t);
            }
            sum += p[i + 2] * s;
            wsum += p[i + 2];
        }
        return wsum > 0 ? sum / wsum / MEAN_LEVEL : 1;
    }

    /**
     * The highest water block at stage s (stages in the heights' units: a ground block's y, water in blocks y <= s):
     * block y holds water once the stage is half way up it (AdventurAgent: with floor, a 1 m³ lake showed a full
     * layer), except at the spill, where a full lake reaches its rim.
     */
    static int topOf(double s, double spill) {
        return s >= spill - 0.1 ? (int) Math.floor(s) : (int) Math.floor(s - 0.5);
    }

    /** New tops (with a 0.3 block hysteresis round each step) and their loaded chunks queued. */
    static void applyTops(ServerLevel level, double[] st) {
        for (int i = 0; i < st.length; i++) {
            int cur = top[i], nt = cur;
            double s = st[i], sp = hy.lakes[i].spill();
            int want = topOf(s, sp);
            if (want > cur && topOf(s - 0.3, sp) > cur) nt = topOf(s - 0.3, sp);
            else if (want < cur && topOf(s + 0.3, sp) < cur) nt = topOf(s + 0.3, sp);
            if (nt == cur) continue;
            top[i] = nt;
            for (long k : chunks[i])
                if (level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k)) != null && Watershed.painted.contains(k)
                    && syncQueued.add(k)) syncQueue.add(k);
        }
    }

    /** A painted chunk that loads: its lake columns to their lakes' tops. */
    static void loaded(LevelChunk c) {
        if (RESERVOIRS) return;   // (EA's sweeper: a chunk that loads)
        long k = c.getPos().pack();
        if (hy != null && syncQueued.add(k)) syncQueue.add(k);
    }

    /** Per lake: in an ice or snow biome (at its bed's point), so it has no water (Watershed.frozen). */
    static final java.util.Map<Integer, Boolean> frozenLakes = new java.util.concurrent.ConcurrentHashMap<>();

    /** Per lake, while its cell's chunk isn't loaded: in an ice or snow biome as generated (that doesn't change). */
    static final java.util.Map<Integer, Boolean> coldLakes = new java.util.concurrent.ConcurrentHashMap<>();

    static boolean frozen(ServerLevel level, int l) {
        Boolean known = frozenLakes.get(l);
        if (known != null) return known;
        Hydro.Lake lk = hy.lakes[l];
        int bx = lk.cx() * Cells.CELL - hy.half, bz = lk.cz() * Cells.CELL - hy.half, y = (int) Math.floor(lk.spill()) + 1;
        // (its cell's chunk not loaded, or off the server thread: the generated biome alone, from the biome source (no
        // chunk touched), kept apart, so the ground decides once the chunk is loaded; reading the ground now would load
        // the chunk on the spot, generating it if it isn't full)
        if (!Watershed.loaded(level, bx >> 4, bz >> 4)) return coldLakes.computeIfAbsent(l, k -> Watershed.coldGeneratedBiome(level, bx, y, bz));
        boolean f = Watershed.frozen(level, bx, y, bz);
        frozenLakes.put(l, f);
        return f;
    }

    static boolean waterPlant(BlockState s) {
        // (bubble columns too: magma and geysers under a lake make them, and they stood in the air when it fell, Baughn)
        return s.is(Blocks.SEAGRASS) || s.is(Blocks.TALL_SEAGRASS) || s.is(Blocks.KELP) || s.is(Blocks.KELP_PLANT)
            || s.is(Blocks.BUBBLE_COLUMN);
    }

    /**
     * A structure's block as it is under a lake (Baughn 2026-10-24): torches, lanterns, candles, bamboo and doors give way
     * to water, and so do doors (they can't be waterlogged); whatever can be waterlogged is; the rest stays.
     */
    static BlockState drowned(BlockState s) {
        if (s.is(net.minecraft.tags.BlockTags.CANDLES) || s.is(Blocks.TORCH) || s.is(Blocks.WALL_TORCH) || s.is(Blocks.SOUL_TORCH)
            || s.is(Blocks.SOUL_WALL_TORCH) || s.is(Blocks.LANTERN) || s.is(Blocks.SOUL_LANTERN) || s.is(Blocks.BAMBOO)
            || s.is(Blocks.REDSTONE_TORCH) || s.is(Blocks.REDSTONE_WALL_TORCH) || s.is(Blocks.CAMPFIRE) || s.is(Blocks.SOUL_CAMPFIRE)
            || s.is(Blocks.COPPER_TORCH) || s.is(Blocks.COPPER_WALL_TORCH) || s.is(net.minecraft.tags.BlockTags.FIRE)
            || s.is(net.minecraft.tags.BlockTags.DOORS))   // (doors can't be waterlogged, so they go: Baughn)
            return Blocks.WATER.defaultBlockState();
        var wl = net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED;
        if (s.hasProperty(wl) && !s.getValue(wl)) return s.setValue(wl, true);
        return s;
    }

    /** Leaves that grew (not placed by a player): a lake takes them like plants. */
    static boolean wildLeaves(BlockState s) {
        // (leaves with no persistent flag, as some mods' are, count as grown: Baughn saw leaves left behind)
        return s.is(net.minecraft.tags.BlockTags.LEAVES) && !(s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.PERSISTENT)
            && s.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.PERSISTENT));
    }

    /** What a lake cell may hold and still be the lake's: water, ice, plants, wild leaves, air. Anything else (lava and
     *  waterlogged blocks too) is a dam. */
    static boolean lakeContent(BlockState s) {
        return s.isAir() || s.is(Blocks.WATER) || waterPlant(s) || s.is(Blocks.ICE) || wildLeaves(s)
            || s.getFluidState().isEmpty() && Watershed.clearable(s) && !s.hasBlockEntity();
    }

    /** A tree's trunk or the like: logs, bamboo, huge mushrooms' stems and caps. */
    static boolean woody(BlockState s) {
        return s.is(net.minecraft.tags.BlockTags.LOGS) || s.is(Blocks.BAMBOO) || s.is(Blocks.MUSHROOM_STEM)
            || s.is(Blocks.RED_MUSHROOM_BLOCK) || s.is(Blocks.BROWN_MUSHROOM_BLOCK);
    }

    /**
     * A tree standing in a lake (Baughn 2026-10-24: trees in a lake), taken out when the lake is painted: the logs and
     * wild leaves (and bamboo, huge mushrooms: woody) joined to the log at p (26-neighbours), at most 4000 blocks, in loaded chunks.
     */
    static int clearTree(ServerLevel level, BlockPos start) {
        java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
        // per block: steps since the last woody block (leaves farther than LEAF_REACH are the next tree's canopy: a
        // dark forest's canopy is one connected sheet)
        java.util.Map<BlockPos, Integer> seen = new java.util.HashMap<>();
        q.add(start.immutable());
        seen.put(start.immutable(), 0);
        int n = 0;
        while (!q.isEmpty() && n < 4000) {
            BlockPos p = q.poll();
            BlockState s = level.getBlockState(p);
            boolean log = woody(s);
            if (!log && !wildLeaves(s)) continue;
            int dist = log ? 0 : seen.get(p);
            level.setBlock(p, Blocks.AIR.defaultBlockState(), 2 | 16);
            n++;
            for (int dx = -1; dx <= 1; dx++)
                for (int dy = -1; dy <= 1; dy++)
                    for (int dz = -1; dz <= 1; dz++) {
                        BlockPos o = p.offset(dx, dy, dz);
                        if (!Watershed.loaded(level, o) || seen.containsKey(o)) continue;
                        BlockState os = level.getBlockState(o);
                        // from leaves only to more leaves (not into the next tree's trunk), and not too far
                        if (woody(os) && log || wildLeaves(os) && dist < LEAF_REACH) {
                            seen.put(o, dist + 1);
                            q.add(o);
                        }
                    }
        }
        // what hung on the tree and can't stay without it (Baughn: glow lichen floating in mid-air): lichen, vines,
        // cocoa..., and what hung on those
        java.util.ArrayDeque<BlockPos> loose = new java.util.ArrayDeque<>();
        for (BlockPos p : seen.keySet())
            if (level.getBlockState(p).isAir())
                for (Direction d : Direction.values()) loose.add(p.relative(d));
        int k = 0;
        while (!loose.isEmpty() && k < 4000) {
            BlockPos o = loose.poll();
            if (!Watershed.loaded(level, o)) continue;
            BlockState os = level.getBlockState(o);
            if (os.isAir() || !os.getFluidState().isEmpty() || os.canSurvive(level, o)) continue;
            level.setBlock(o, Blocks.AIR.defaultBlockState(), 2 | 16);
            k++;
            for (Direction d : Direction.values()) loose.add(o.relative(d));
        }
        return n;
    }

    /** Leaves as far as vanilla's decay distance (7) from the tree's wood go with it. */
    static final int LEAF_REACH = 7;

    /** Each lake column in the chunk to its lake's top: water above it out (and water plants and ice), air below it
     *  down to the bed filled; nothing else touched. Excluded columns are left alone; structures drown. */
    static void syncChunk(ServerLevel level, LevelChunk c) {
        syncChunk(level, c, true);
    }

    /**
     * As EA's oil reservoirs (Baughn: spots missed): every cell of a lake column, from its ceiling down to its floor (the
     * first block that isn't lake content: ground, or a player's dam), set to what it should be, water up to the top and
     * air above, whatever it held. paint: the lake is new here, so trees standing in it go first.
     */
    static void syncChunk(ServerLevel level, LevelChunk c, boolean paint) {
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ();
        List<net.minecraft.world.level.levelgen.structure.BoundingBox> boxes = Watershed.structureBoxes(level, c);
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        BlockState water = Blocks.WATER.defaultBlockState(), air = Blocks.AIR.defaultBlockState();
        int changed = 0;
        for (int x = x0; x < x0 + 16; x++)
            for (int z = z0; z < z0 + 16; z++) {
                int l = lakeAt(x, z);
                if (l < 0 || Watershed.network.excluded(x + 0.5, z + 0.5)) continue;
                Hydro.Lake lk = hy.lakes[l];
                int t = waterTop(l), ceil = (int) Math.floor(lk.spill()) + 1, bed = (int) Math.floor(lk.bed()) - 2;
                // structures in a lake drown (Baughn 2026-10-24: rather drowned versions of themselves than holes in the
                // lake): when the lake is painted, the air in them fills too, down to the lake's bed
                boolean drown = paint && Watershed.inStructure(boxes, x, t, z);
                if (frozen(level, l)) t = bed - 1;   // (a lake in an ice or snow biome: none, its water taken out, Baughn)
                if (paint)
                    for (int y = ceil; y > bed; y--) {
                        BlockState s = level.getBlockState(p.set(x, y, z));
                        if (woody(s)) changed += clearTree(level, p);
                        else if (wildLeaves(s)) {
                            level.setBlock(p, air, 2 | 16);
                            changed++;
                        }
                    }
                // a lake cell whose ground stands at the water's top block (the shallow rim, under an eighth or so of water):
                // that block goes, so the lake's water reaches it (Baughn: a strip of grass between a river and its lake)
                if (paint && !drown) {
                    int lv = (int) Math.floor(Watershed.network.lakeLevel(x, z)), gy = ceil;
                    while (gy > bed && lakeContent(level.getBlockState(p.set(x, gy, z)))) gy--;
                    if (gy > bed && gy >= lv && Watershed.natural(level, x, gy, z) && level.getBlockState(p.set(x, gy - 1, z)).isSolid()) {
                        level.setBlock(p.set(x, gy, z), air, 2 | 16);
                        changed++;
                        // and what grew on it (Baughn: floating tall grass and peonies; tall plants are two blocks)
                        for (int y = gy + 1; y <= gy + 2; y++) {
                            BlockState up = level.getBlockState(p.set(x, y, z));
                            if (!up.isAir() && up.getFluidState().isEmpty() && Watershed.clearable(up)) level.setBlock(p, air, 2 | 16);
                        }
                    }
                }
                if (RESERVOIRS) {
                    // the water is the reservoir's; a drowned structure loses its doors, lights and bamboo now, and EA's
                    // sweep waterlogs what can be
                    if (drown)
                        for (int y = ceil; y > bed; y--) {
                            BlockState s = level.getBlockState(p.set(x, y, z));
                            if (!lakeContent(s) && drowned(s).is(Blocks.WATER)) {
                                level.setBlock(p, air, 2 | 16);
                                changed++;
                            }
                        }
                    continue;
                }
                for (int y = Math.max(t + 1, bed); y <= ceil; y++) {
                    BlockState s = level.getBlockState(p.set(x, y, z));
                    // (flowing water too: a lowered lake left trickles behind)
                    if (s.is(Blocks.WATER) || waterPlant(s) || s.is(Blocks.ICE) && y == t + 1) {
                        level.setBlock(p, air, 2 | 16);
                        changed++;
                    }
                }
                for (int y = t; y > bed; y--) {
                    BlockState s = level.getBlockState(p.set(x, y, z));
                    // air, flowing water, land plants and wild leaves (flooded: they go silently, Argon); a dam (anything
                    // built) ends the column, as EA's reservoirs
                    if (s.is(Blocks.WATER) && s.getFluidState().isSource() || waterPlant(s) || s.is(Blocks.ICE)) continue;
                    if (!lakeContent(s)) {
                        if (!drown) break;
                        // past its roofs and floors; what can hold water does, lights and bamboo go (Baughn)
                        BlockState d = drowned(s);
                        if (d != s) {
                            level.setBlock(p, d, 2 | 16);
                            changed++;
                        }
                        continue;
                    }
                    level.setBlock(p, water, 2 | 16);
                    changed++;
                }
            }
        if (changed > 0) c.markUnsaved();
    }

    /** /watershed lake set <stage> (tests): the lake under (x, z) gets the storage of that stage now. */
    static String setStage(ServerLevel level, int x, int z, double st) {
        if (hy == null) return "No lakes.";
        int l = lakeAt(x, z);
        if (l < 0) return "No lake here.";
        watched.put(l, (long) level.getServer().getTickCount() + 12000);
        long e = epochNow(level);
        MinecraftServer server = level.getServer();
        worker.submit(() -> {
            sim.advance(l, e, (i, lk, ep) -> ratio(lk, ep, List.of()), null);
            sim.storage[l] = hy.lakes[l].volume(st);
            double[] s2 = stage.clone();
            s2[l] = sim.stage(l);
            stage = s2;
            server.execute(() -> applyTops(level, s2));
        });
        return String.format("Lake %d set to stage %.2f.", l, st);
    }

    /** /watershed lake: the lake under the caller. */
    static String describe(ServerLevel level, int x, int z) {
        if (hy == null) return "No lakes (no hydro.bin).";
        int l = lakeAt(x, z);
        if (l < 0) return "No lake here.";
        watched.put(l, (long) level.getServer().getTickCount() + 12000);
        Hydro.Lake lk = hy.lakes[l];
        double s = stage[l];
        double v = lk.volume(s), vs = lk.spillVolume();
        String cost = sweeps == 0 ? "" : String.format(" Sweeps: %d, %.0f us each.", sweeps, sweepNanos / 1000.0 / sweeps);
        if (RESERVOIRS && LakeReservoirs.res != null && LakeReservoirs.res[l] != null)
            cost += " EA " + LakeReservoirs.res[l] + "; " + mods.eln.reservoir.Reservoirs.debug() + ".";
        return String.format("Lake %d: stage %.2f (top %d, applied %d), bed %.1f, spill %.1f, equilibrium %.2f; storage %.0f of %.0f m³ (%.0f%%); "
                + "area %.0f m²; mean inflow %.4f m³/s (local %.4f), evaporation %.5f m³/s now; drains to %s; epoch %s (now %d)",
            l, s, topOf(s, lk.spill()), waterTop(l), lk.bed(), lk.spill(), hy.eqStage[l], v, vs, 100 * v / Math.max(1, vs), lk.areaAt(s),
            hy.meanIn[l], lk.qLocal(), lk.evaporation(s), lk.down() < 0 ? "the sea" : "lake " + lk.down(),
            sim.epoch[l] == Long.MIN_VALUE ? "never run" : String.valueOf(sim.epoch[l]), epochNow(level)) + cost;
    }
}
