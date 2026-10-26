package org.erisia.watershed;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import org.erisia.watershed.core.Cells;
import org.erisia.watershed.core.Climate;
import org.erisia.watershed.core.NetCells;
import org.erisia.watershed.core.Profile;
import org.erisia.watershed.core.Offline;
import org.erisia.watershed.core.Tracer;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The network computed by the mod (notes/hydro/STEP2-PLAN.md, step 2a: a bordered domain), on a background thread,
 * without loading chunks:
 * <ol>
 *   <li>terrain: per region, the loaded chunks' heightmaps copied on the main thread; the rest from saved chunks
 *       through the server's own IO worker (only Heightmaps and Status read); chunks never generated from the
 *       generator's noise height (a fallback, not refreshed later). Biomes from the biome source at the ground.
 *       Block heights go to a memory-mapped scratch file (off the heap), cells to {@link Cells};</li>
 *   <li>the cell pipeline (core.Offline.run: climate, prep, routing, swallow holes, basins, classification);</li>
 *   <li>tracing every chain piece at block resolution (core.Tracer), from the block heights held to 8 above the
 *       cell's routing height (rift debris);</li>
 *   <li>world/watershed/network.bin (WSH1, as tools/hydro/export.py wrote it), with exclusion circles round the
 *       players' logout positions.</li>
 * </ol>
 */
final class Compute implements Runnable {
    enum Phase {SCAN, ROUTE, TRACE, WRITE, DONE, FAILED}

    volatile Phase phase = Phase.SCAN;
    volatile String message = "";
    final AtomicInteger done = new AtomicInteger();
    volatile int total;
    volatile long startedAt = System.currentTimeMillis();

    final MinecraftServer server;
    final ServerLevel level;
    final Path dir;
    final int half, minY;
    final Map<String, Climate.BiomeClimate> climateByName = new HashMap<>();
    final Map<String, Boolean> wateryByName = new HashMap<>();
    final Set<String> ignorePlayers;
    final double radius;

    Compute(MinecraftServer server, ServerLevel level, Path dir, int half, Set<String> ignorePlayers, double radius) {
        this.server = server;
        this.level = level;
        this.dir = dir;
        this.half = half;
        this.minY = level.getMinY();
        this.ignorePlayers = ignorePlayers;
        this.radius = radius;
        // the biomes' climate, from the registry (main thread): temperature, downfall, precipitation
        var ops = level.registryAccess().createSerializationContext(JsonOps.INSTANCE);
        level.registryAccess().lookupOrThrow(Registries.BIOME).listElements().forEach(h -> {
            String name = h.key().identifier().toString();
            float t = 0.8f, d = 0.4f;
            boolean p = true;
            try {
                var j = Biome.NETWORK_CODEC.encodeStart(ops, h.value()).getOrThrow();
                if (j instanceof JsonObject o) {
                    if (o.has("temperature")) t = o.get("temperature").getAsFloat();
                    if (o.has("downfall")) d = o.get("downfall").getAsFloat();
                    if (o.has("has_precipitation")) p = o.get("has_precipitation").getAsBoolean();
                }
            } catch (RuntimeException ex) {
                Watershed.LOG.debug("Watershed: no climate for {}", name, ex);
            }
            climateByName.put(name, new Climate.BiomeClimate(t, d * (p ? 1 : 0.15f), name.contains("ocean")));
            wateryByName.put(name, name.contains("ocean") || name.contains("river") || name.contains("beach"));
        });
    }

    String status() {
        long s = (System.currentTimeMillis() - startedAt) / 1000;
        return "Watershed compute: " + phase + (phase == Phase.SCAN || phase == Phase.TRACE ? " " + done.get() + "/" + total : "")
            + "; " + s + " s; " + message + "; heap used " + (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1 << 20) + " MB";
    }

    @Override
    public void run() {
        Path tmp = dir.resolve("tmp-blockh.bin");
        try {
            Files.createDirectories(dir);
            int N = 2 * half;
            BlockHeights bh = new BlockHeights(tmp, N);
            Cells cells = new Cells(half);
            scan(cells, bh);
            int raised = raiseDry(cells);
            Watershed.LOG.info("Watershed compute: {} structure boxes; {} cells raised {} for the routing to bend round", dry.size(), raised, DRY_RAISE);
            if (Files.exists(dir.resolve("dump"))) {   // (tests: the cells, to compare with tools/hydro/extract.py's)
                Path d = dir.resolve("dump");
                Offline.Npy.writeShorts(d.resolve("ground.npy"), cells.n, cells.ground);
                Offline.Npy.writeShorts(d.resolve("surf.npy"), cells.n, cells.surf);
                Offline.Npy.writeShorts(d.resolve("floor.npy"), cells.n, cells.floor);
                Offline.Npy.writeShorts(d.resolve("biome.npy"), cells.n, cells.biome);
                Files.write(d.resolve("biomes.txt"), cells.biomeNames);
            }
            phase = Phase.ROUTE;
            message = "cells";
            Climate.BiomeClimate[] table = new Climate.BiomeClimate[cells.biomeNames.size()];
            boolean[] watery = new boolean[table.length];
            for (int i = 0; i < table.length; i++) {
                String nm = cells.biomeNames.get(i);
                table[i] = climateByName.getOrDefault(nm, new Climate.BiomeClimate(0.8f, 0.4f, nm.contains("ocean")));
                watery[i] = wateryByName.getOrDefault(nm, false);
            }
            Set<Long> rift = riftChunks();
            Offline.Result r = Offline.run(cells, table, watery, rift, level.getSeed(), m -> {
                message = m;
                Watershed.LOG.info("Watershed compute: {}", m);
            });
            Weather.save(dir.resolve("climate.bin"), r.climate(), half);
            // rift debris and other floaters: block heights held to 8 above the cell's routing height
            float[] hc = r.prep().height;
            int n = cells.n;
            for (int z = 0; z < N; z++)
                for (int x = 0; x < N; x++) {
                    int v = bh.get(x, z);
                    if (v == Short.MIN_VALUE) continue;
                    float c = hc[(z / Cells.CELL) * n + x / Cells.CELL];
                    if (!Float.isNaN(c) && v > (int) (c + 8)) bh.set(x, z, (short) (int) (c + 8));
                }
            // the lakes as a water balance (step 4): outlets, beds, stage tables (from the block columns), catchments
            org.erisia.watershed.core.Hydro.build(cells.n, half, r.prep().height, r.routing(), r.basins(), r.climate().runoff,
                r.climate().rain, r.climate().evap, r.climate().nc, bh::get).save(dir.resolve("hydro.bin"));
            phase = Phase.TRACE;
            NetCells net = r.net();
            List<float[]> segs = trace(net, bh, n);
            phase = Phase.WRITE;
            List<float[]> circles = logoutCircles();
            Path out = dir.resolve("network.bin");
            write(dir.resolve("network.bin.tmp"), net, segs, circles);
            Files.move(dir.resolve("network.bin.tmp"), out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            bh.close();
            Files.deleteIfExists(tmp);
            message = "wrote " + out.getFileName() + " (" + Files.size(out) / 1024 + " KB)";
            Watershed.LOG.info("Watershed compute done in {} s: {}", (System.currentTimeMillis() - startedAt) / 1000, message);
            phase = Phase.DONE;
            server.execute(() -> Watershed.computed(out));
        } catch (Throwable t) {
            phase = Phase.FAILED;
            message = t.toString();
            Watershed.LOG.error("Watershed compute failed", t);
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    /** Heights of a chunk's 256 columns (index z * 16 + x): top block y of MOTION_BLOCKING_NO_LEAVES and OCEAN_FLOOR. */
    record Columns(int[] mbnl, int[] floor) {
    }

    void scan(Cells cells, BlockHeights bh) throws Exception {
        int c0 = Math.floorDiv(-half, 16), c1 = Math.floorDiv(half - 1, 16);
        int r0 = c0 >> 5, r1 = c1 >> 5;
        total = (c1 - c0 + 1) * (c1 - c0 + 1);
        var source = level.getChunkSource();
        var gen = source.getGenerator();
        var rs = source.randomState();
        BiomeResolver biomes = gen.getBiomeSource().createUncachedResolver(rs);
        int bits = net.minecraft.util.Mth.ceillog2(level.getHeight() + 1);
        int estimated = 0, loadedN = 0;
        for (int rz = r0; rz <= r1; rz++)
            for (int rx = r0; rx <= r1; rx++) {
                final int frx = rx, frz = rz;
                // loaded chunks first, on the main thread: their heightmaps may be newer than what's saved
                Map<Long, Columns> loaded = server.submit(() -> snapshotLoaded(frx, frz)).join();
                loadedN += loaded.size();
                ArrayDeque<Object[]> inflight = new ArrayDeque<>();
                for (int lz = 0; lz < 32; lz++)
                    for (int lx = 0; lx < 32; lx++) {
                        int cx = rx * 32 + lx, cz = rz * 32 + lz;
                        if (cx < c0 || cx > c1 || cz < c0 || cz > c1) continue;
                        Columns col = loaded.get(NetCells.key(cx, cz));
                        if (col != null) {
                            add(cells, bh, biomes, cx, cz, col);
                            continue;
                        }
                        CollectFields v = new CollectFields(new FieldSelector(CompoundTag.TYPE, "Heightmaps"), new FieldSelector(StringTag.TYPE, "Status"),
                            new FieldSelector(CompoundTag.TYPE, "structures"));
                        CompletableFuture<Void> f = source.chunkScanner().scanChunk(new ChunkPos(cx, cz), v);
                        inflight.add(new Object[]{cx, cz, v, f});
                        if (inflight.size() >= 64) estimated += finish(inflight.poll(), cells, bh, biomes, bits);
                    }
                while (!inflight.isEmpty()) estimated += finish(inflight.poll(), cells, bh, biomes, bits);
                message = loadedN + " loaded, " + estimated + " estimated chunks";
            }
    }

    int finish(Object[] e, Cells cells, BlockHeights bh, BiomeResolver biomes, int bits) {
        int cx = (int) e[0], cz = (int) e[1];
        CollectFields v = (CollectFields) e[2];
        ((CompletableFuture<?>) e[3]).join();
        Columns col = null;
        if (v.getResult() instanceof CompoundTag ts) startsFromNbt(ts.getCompoundOrEmpty("structures").getCompoundOrEmpty("starts"));
        if (v.getResult() instanceof CompoundTag t && t.getStringOr("Status", "").endsWith("full")) {
            CompoundTag hm = t.getCompoundOrEmpty("Heightmaps");
            long[] a = hm.getLongArray("MOTION_BLOCKING_NO_LEAVES").orElse(null), b = hm.getLongArray("OCEAN_FLOOR").orElse(null);
            if (a != null && b != null) {
                try {
                    col = new Columns(unpack(a, bits), unpack(b, bits));
                } catch (RuntimeException ex) {
                    col = null;   // (a malformed heightmap: estimated below)
                }
            }
        }
        int est = 0;
        if (col == null) {
            col = estimate(cx, cz);
            est = 1;
        }
        add(cells, bh, biomes, cx, cz, col);
        return est;
    }

    int[] unpack(long[] data, int bits) {
        SimpleBitStorage s = new SimpleBitStorage(bits, 256, data);
        int[] out = new int[256];
        for (int i = 0; i < 256; i++) out[i] = s.get(i) + minY - 1;
        return out;
    }

    /** A chunk never generated: the generator's noise surface at each 4x4 cell's centre. */
    Columns estimate(int cx, int cz) {
        var source = level.getChunkSource();
        int[] a = new int[256], b = new int[256];
        for (int qz = 0; qz < 4; qz++)
            for (int qx = 0; qx < 4; qx++) {
                int x = cx * 16 + qx * 4 + 2, z = cz * 16 + qz * 4 + 2;
                int g = source.getGenerator().getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, level, source.randomState()) - 1;
                int f = source.getGenerator().getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, source.randomState()) - 1;
                for (int dz = 0; dz < 4; dz++)
                    for (int dx = 0; dx < 4; dx++) {
                        a[(qz * 4 + dz) * 16 + qx * 4 + dx] = g;
                        b[(qz * 4 + dz) * 16 + qx * 4 + dx] = f;
                    }
            }
        return new Columns(a, b);
    }

    Map<Long, Columns> snapshotLoaded(int rx, int rz) {
        Map<Long, Columns> out = new HashMap<>();
        for (int lz = 0; lz < 32; lz++)
            for (int lx = 0; lx < 32; lx++) {
                int cx = rx * 32 + lx, cz = rz * 32 + lz;
                LevelChunk c = level.getChunkSource().getChunkNow(cx, cz);
                if (c == null) continue;
                for (var st : c.getAllStarts().values())
                    if (st.isValid()) {
                        for (var bb : Watershed.keepDry(st)) dry.add(new int[]{bb.minX(), bb.minY(), bb.minZ(), bb.maxX(), bb.maxY(), bb.maxZ()});
                        var all = st.getBoundingBox().inflatedBy(3);
                        if (st.getPieces().size() >= 8) dry.add(new int[]{all.minX(), all.minY(), all.minZ(), all.maxX(), all.maxY(), all.maxZ()});
                    }
                int[] a = new int[256], b = new int[256];
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++) {
                        a[z * 16 + x] = c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                        b[z * 16 + x] = c.getHeight(Heightmap.Types.OCEAN_FLOOR, x, z);
                    }
                out.put(NetCells.key(cx, cz), new Columns(a, b));
            }
        return out;
    }

    /**
     * Structures' boxes for the routing (Watershed.keepDry's pieces grown by 4, and the whole of a big one by 3), from loaded chunks
     * and the saved starts. The painter puts no water there, so a stream crossing one vanished at its edge and came back
     * past it (Baughn at an illager camp, 6545 6350): the routing treats them as high ground instead (raiseDry).
     */
    final List<int[]> dry = java.util.Collections.synchronizedList(new ArrayList<>());

    /** A saved chunk's structure starts (structures.starts: id, Children with BB [minX minY minZ maxX maxY maxZ]). */
    void startsFromNbt(CompoundTag starts) {
        for (String k : starts.keySet()) {
            CompoundTag st = starts.getCompoundOrEmpty(k);
            if (st.getStringOr("id", "INVALID").equals("INVALID")) continue;
            ListTag ch = st.getListOrEmpty("Children");
            int[] all = null;
            for (int i = 0; i < ch.size(); i++) {
                // (EA's buried oil lakes don't count: their box reaches valley floors, Watershed.keepDry)
                if (ch.getCompoundOrEmpty(i).getStringOr("id", "").equals("eln:oil_lake")) continue;
                int[] bb = ch.getCompoundOrEmpty(i).getIntArray("BB").orElse(null);
                if (bb == null || bb.length != 6) continue;
                dry.add(new int[]{bb[0] - 4, bb[1] - 4, bb[2] - 4, bb[3] + 4, bb[4] + 4, bb[5] + 4});
                if (all == null) all = bb.clone();
                else for (int a = 0; a < 3; a++) {
                    all[a] = Math.min(all[a], bb[a]);
                    all[a + 3] = Math.max(all[a + 3], bb[a + 3]);
                }
            }
            if (all != null && ch.size() >= 8) dry.add(new int[]{all[0] - 3, all[1] - 3, all[2] - 3, all[3] + 3, all[4] + 3, all[5] + 3});
        }
    }

    /** How much higher a structure's cells stand for the routing (blocks): streams bend round them where they can. */
    static final int DRY_RAISE = 4;

    /** Cells under a keep-dry box at the ground's band (as Watershed.inStructure: maxY >= ground - 2, minY <= ground + 4)
     *  raised by DRY_RAISE. Returns the cells raised. */
    int raiseDry(Cells cells) {
        int n = cells.n;
        boolean[] hit = new boolean[n * n];
        synchronized (dry) {
            for (int[] b : dry) {
                int x0 = Math.max(0, Math.floorDiv(b[0] + half, Cells.CELL)), x1 = Math.min(n - 1, Math.floorDiv(b[3] + half, Cells.CELL));
                int z0 = Math.max(0, Math.floorDiv(b[2] + half, Cells.CELL)), z1 = Math.min(n - 1, Math.floorDiv(b[5] + half, Cells.CELL));
                for (int z = z0; z <= z1; z++)
                    for (int x = x0; x <= x1; x++) {
                        int i = z * n + x;
                        if (!cells.valid(i)) continue;
                        int g = cells.ground[i];
                        if (b[4] >= g - 2 && b[1] <= g + 4) hit[i] = true;
                    }
            }
        }
        int k = 0;
        for (int i = 0; i < hit.length; i++)
            if (hit[i]) {
                cells.ground[i] += DRY_RAISE;
                k++;
            }
        return k;
    }

    void add(Cells cells, BlockHeights bh, BiomeResolver biomes, int cx, int cz, Columns col) {
        cells.addChunk(cx, cz, col.mbnl(), col.floor(), (qx, qy, qz) ->
            biomes.getNoiseBiome(cx * 4 + qx, qy, cz * 4 + qz).unwrapKey().map(k -> k.identifier().toString()).orElse(null));
        for (int z = 0; z < 16; z++)
            for (int x = 0; x < 16; x++) {
                int bx = cx * 16 + x + half, bz = cz * 16 + z + half;
                if (bx >= 0 && bz >= 0 && bx < bh.N && bz < bh.N) {
                    bh.set(bx, bz, (short) col.mbnl()[z * 16 + x]);
                    if (col.mbnl()[z * 16 + x] > col.floor()[z * 16 + x]) bh.setWater(bx, bz);
                }
            }
        done.incrementAndGet();
    }

    /** world/stasisdelvers-regen-plan.txt (Stasis's rift chunks, from /stasis regenrifts plan), if there. */
    Set<Long> riftChunks() {
        Path p = dir.getParent().resolve("stasisdelvers-regen-plan.txt");
        if (!Files.exists(p)) return null;
        Set<Long> out = new HashSet<>();
        try {
            for (String l : Files.readAllLines(p)) {
                if (l.startsWith("#") || l.isBlank()) continue;
                String[] s = l.trim().split("\\s+");
                out.add(NetCells.key(Integer.parseInt(s[0]), Integer.parseInt(s[1])));
            }
        } catch (IOException | RuntimeException ex) {
            Watershed.LOG.warn("Watershed: {}", p, ex);
        }
        return out;
    }

    /**
     * Traces every chain (pieces in order, per chain), then gives each its bed levels (core.Profile), tributaries before
     * the chain they join: that starts no higher than the lowest of their ends; a lake's outflow starts no higher than the
     * lake. (Pinned the other way, a tributary held up to the trunk's level where their lines met was filled for blocks
     * where the trunk's line ran on the higher bank; held no lower than a lake or the sea it enters, its last columns were
     * filled up to it; the painter instead never digs beside water.)
     */
    @SuppressWarnings("unchecked")
    List<float[]> trace(NetCells net, BlockHeights bh, int n) throws InterruptedException {
        int threads = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 4));
        ExecutorService ex = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "Watershed-trace");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        int nc = net.chains.size();
        List<float[]>[] per = new List[nc];
        done.set(0);
        total = nc;
        Tracer.Heights H = (x, z) -> {
            int ax = x + half, az = z + half;
            if (ax < 0 || az < 0 || ax >= bh.N || az >= bh.N) return Integer.MIN_VALUE;
            short v = bh.get(ax, az);
            return v == Short.MIN_VALUE ? Integer.MIN_VALUE : v;
        };
        for (int ci = 0; ci < nc; ci++) {
            int c = ci;
            int[] ch = net.chains.get(ci);
            float[] w = net.widths.get(ci);
            boolean spring = net.springs.get(ci);
            ex.submit(() -> {
                List<float[]> ps = new ArrayList<>();
                try {
                    int[] pins = Tracer.pins(ch.length);
                    for (int k = 0; k + 1 < pins.length; k++) ps.add(Tracer.trace(ch, w, pins, k, n, half, H, spring));
                    per[c] = ps;
                } catch (Throwable t) {
                    int hd = ch[0];
                    Watershed.LOG.warn("Watershed: chain {} ({} cells, head cell {},{}) failed to trace: {}", c, ch.length, hd % n, hd / n, t.toString());
                }
                done.incrementAndGet();
            });
        }
        ex.shutdown();
        ex.awaitTermination(1, TimeUnit.DAYS);
        message = "profiles";
        // (over water, a vanilla river or a pond the line crosses, the bed is free: nothing is painted there)
        Tracer.Heights P = (x, z) -> {
            int ax = x + half, az = z + half;
            if (ax >= 0 && az >= 0 && ax < bh.N && az < bh.N && bh.water(ax, az)) return Profile.WATER;
            return H.h(x, z);
        };
        int[] down = net.down();
        int[] inflow = new int[nc];
        for (int c = 0; c < nc; c++) if (down[c] >= 0) inflow[down[c]]++;
        // upstream first: a chain starts no higher than the lowest end of the chains flowing into it
        int[] cap = new int[nc];
        java.util.Arrays.fill(cap, Integer.MAX_VALUE);
        java.util.ArrayDeque<Integer> work = new java.util.ArrayDeque<>();
        for (int c = 0; c < nc; c++) if (inflow[c] == 0) work.add(c);
        long[] cut = new long[5], fill = new long[4], drops = new long[4];
        long cols = 0;
        List<float[]> out = new ArrayList<>();
        while (!work.isEmpty()) {
            int c = work.poll();
            int d = down[c];
            int[] chn = net.chains.get(c);
            int startMax = cap[c];
            if (net.lakeLed(c)) startMax = Math.min(startMax, (int) Math.floor(net.lakeLevel(chn[0] % n, chn[0] / n)));
            if (per[c] == null) {
                if (d >= 0 && --inflow[d] == 0) work.add(d);
                continue;
            }
            Profile.Result r = Profile.run(per[c], P, startMax, Integer.MIN_VALUE);
            if (d >= 0) {
                if (r.level.length > 0) cap[d] = Math.min(cap[d], r.level[r.level.length - 1]);
                if (--inflow[d] == 0) work.add(d);
            }
            out.addAll(r.pieces);
            cols += r.bx.length;
            for (int i = 0; i < 5; i++) cut[i] += r.cut[i];
            for (int i = 0; i < 4; i++) {
                fill[i] += r.fill[i];
                drops[i] += r.drops[i];
            }
        }
        String st = String.format("profiles: %d columns; dug by 1/2/3/4+: %d/%d/%d/%d; filled by 1/2/3+: %d/%d/%d; drops of 1/2/3+: %d/%d/%d",
            cols, cut[1], cut[2], cut[3], cut[4], fill[1], fill[2], fill[3], drops[1], drops[2], drops[3]);
        Watershed.LOG.info("Watershed compute: {}", st);
        message = st;
        return out;
    }

    /** Logout positions in the overworld (Baughn: the exclusion is a circle round each logged-out player). */
    List<float[]> logoutCircles() {
        List<float[]> out = new ArrayList<>();
        Path pd = dir.getParent().resolve("players").resolve("data");
        if (!Files.isDirectory(pd)) pd = dir.getParent().resolve("playerdata");
        if (!Files.isDirectory(pd)) return out;
        try (var files = Files.list(pd)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                String fn = f.getFileName().toString();
                if (!fn.endsWith(".dat")) continue;
                if (ignorePlayers.contains(fn.substring(0, fn.length() - 4))) continue;
                try {
                    CompoundTag t = NbtIo.readCompressed(f, NbtAccounter.unlimitedHeap());
                    if (!t.getStringOr("Dimension", "minecraft:overworld").equals("minecraft:overworld")) continue;
                    ListTag pos = t.getListOrEmpty("Pos");
                    if (pos.size() < 3) continue;
                    out.add(new float[]{(float) pos.getDoubleOr(0, 0), (float) pos.getDoubleOr(2, 0), (float) radius});
                } catch (IOException | RuntimeException ex) {
                    Watershed.LOG.warn("Watershed: player data {}", f, ex);
                }
            }
        } catch (IOException ex) {
            Watershed.LOG.warn("Watershed: player data", ex);
        }
        return out;
    }

    /** network.bin, WSH2: WSH1 (tools/hydro/export.py's format) with 8 floats a segment (core.Profile: + bed level, ground). */
    void write(Path p, NetCells net, List<float[]> segs, List<float[]> circles) throws IOException {
        try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(p), 1 << 20))) {
            ByteBuffer b = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);
            b.put("WSH2".getBytes()).putInt(half).putInt(Cells.CELL);
            int ns = 0;
            for (float[] s : segs) ns += s.length / Profile.STRIDE;
            b.putInt(ns);
            for (float[] s : segs)
                for (float v : s) {
                    if (b.remaining() < 4) flush(o, b);
                    b.putFloat(v);
                }
            if (b.remaining() < 4) flush(o, b);
            b.putInt(net.lakeKeys.length);
            for (int i = 0; i < net.lakeKeys.length; i++) {
                if (b.remaining() < 12) flush(o, b);
                b.putInt((int) (net.lakeKeys[i] >> 32)).putInt((int) net.lakeKeys[i]).putFloat(net.lakeLevels[i]);
            }
            if (b.remaining() < 4) flush(o, b);
            b.putInt(circles.size());
            for (float[] c : circles) {
                if (b.remaining() < 12) flush(o, b);
                b.putFloat(c[0]).putFloat(c[1]).putFloat(c[2]);
            }
            if (b.remaining() < 4) flush(o, b);
            b.putInt(net.marshKeys.length);
            for (long k : net.marshKeys) {
                if (b.remaining() < 8) flush(o, b);
                b.putInt((int) (k >> 32)).putInt((int) k);
            }
            flush(o, b);
        }
    }

    static void flush(DataOutputStream o, ByteBuffer b) throws IOException {
        o.write(b.array(), 0, b.position());
        b.clear();
    }

    /** N x N block heights (int16) in a memory-mapped scratch file, in bands of rows (a map is at most 2 GB). */
    static final class BlockHeights implements AutoCloseable {
        /** Columns whose top is a fluid (MOTION_BLOCKING_NO_LEAVES above OCEAN_FLOOR). */
        final java.util.BitSet water = new java.util.BitSet();

        synchronized void setWater(int x, int z) {
            water.set(z * N + x);
        }

        synchronized boolean water(int x, int z) {
            return water.get(z * N + x);
        }

        final int N, rowsPerBand;
        final MappedByteBuffer[] bands;
        final FileChannel ch;

        BlockHeights(Path p, int N) throws IOException {
            this.N = N;
            rowsPerBand = Math.max(1, (1 << 30) / (2 * N));
            ch = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            int nb = (N + rowsPerBand - 1) / rowsPerBand;
            bands = new MappedByteBuffer[nb];
            for (int i = 0; i < nb; i++) {
                long off = (long) i * rowsPerBand * N * 2;
                long len = (long) Math.min(rowsPerBand, N - i * rowsPerBand) * N * 2;
                bands[i] = ch.map(FileChannel.MapMode.READ_WRITE, off, len);
                bands[i].order(ByteOrder.LITTLE_ENDIAN);
                for (int k = 0; k < len; k += 2) bands[i].putShort(k, Short.MIN_VALUE);
            }
        }

        short get(int x, int z) {
            return bands[z / rowsPerBand].getShort(((z % rowsPerBand) * N + x) * 2);
        }

        void set(int x, int z, short v) {
            bands[z / rowsPerBand].putShort(((z % rowsPerBand) * N + x) * 2, v);
        }

        @Override
        public void close() throws IOException {
            ch.close();
        }
    }
}
