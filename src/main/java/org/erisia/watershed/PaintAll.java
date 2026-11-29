package org.erisia.watershed;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.erisia.watershed.core.RegionScan;
import org.erisia.watershed.core.RegionScan.Region;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * /watershed paintall: paints every chunk the overworld has generated and not yet painted, a few per tick, gently
 * enough to run with players online (Baughn: "a rate-limited pregen command seems useful regardless"). It never
 * generates terrain: the work list comes from the region files' headers (chunks on disk), each candidate's saved status
 * and its neighbours' are read through the server's own chunk IO worker, and a chunk is loaded only where vanilla can
 * load it from disk alone (RegionScan.decide); the rest are skipped and counted.
 *
 * Each server tick (at its end) it paints the chunks whose loads have finished, then starts up to N more loads (a
 * ticket of our own, the chunk alone or with its 8 neighbours at full, so the painter sees the same world as at
 * auto-paint), within a 10 ms budget, and starts none while the server's average tick is over 40 ms (until it falls
 * under 30). A painted chunk's ticket is dropped a few seconds later (so the next row's neighbours are still loaded),
 * and the chunk unloads and saves as usual. Order: region by region, nearest the origin first; within a region row by
 * row. Progress is the painted set itself (world/watershed/painted.txt) plus the current region and state in
 * world/watershed/paintall.txt, so a restart resumes where it was (a running run starts again by itself).
 *
 * -Dwatershed.paintall=N starts it at N chunks per tick when the server starts (for a lab clone without a console).
 */
final class PaintAll {
    private PaintAll() {
    }

    enum State { STOPPED, INDEXING, RUNNING, PAUSED, DONE }

    static final long BUDGET_NS = 10_000_000L;
    static final double BACKOFF_MSPT = 40, RESUME_MSPT = 30;
    static final int MAX_SCANS = 32;
    static final int LOG_EVERY = 600;
    /** A load not done after this many ticks is given up (counted as failed). */
    static final int LOAD_TIMEOUT = 1200;
    static final byte ABSENT = -1;

    static State state = State.STOPPED;
    static int rate = 2;
    static boolean backingOff;
    static int lastTick = -1;

    /** The regions (in RegionScan.ORDER) and the chunks each had on disk when the run started. */
    record Index(List<Region> regions, Map<Region, BitSet> present) {
    }

    static volatile Index pendingIndex;
    static Index index;
    static Region resumeAt;
    static int regionIdx;
    static Region region;
    static BitSet regionPresent;
    static int cursor;

    /** Saved statuses (ChunkStatus index, ABSENT) of the chunks round the current region's candidates. */
    static final Long2ByteOpenHashMap status = new Long2ByteOpenHashMap();
    static final LongArrayFIFOQueue scanQueue = new LongArrayFIFOQueue();
    static final LongOpenHashSet queued = new LongOpenHashSet();
    static int outstanding;

    record ScanResult(long key, String status, boolean error) {
    }

    static final ConcurrentLinkedQueue<ScanResult> results = new ConcurrentLinkedQueue<>();

    record Job(long key, int radius, CompletableFuture<?> future, int startTick) {
    }

    static final List<Job> loading = new ArrayList<>();
    /** Painted chunks' tickets, to drop: {key, radius, tick}. */
    static final ArrayDeque<long[]> lingering = new ArrayDeque<>();
    /** Chunks our tickets hold at full (key -> count): auto-paint leaves them to us. */
    static final Long2IntOpenHashMap held = new Long2IntOpenHashMap();

    // statistics
    static long total, remaining, paintedRun, skippedPartial, skippedEdge, alone, withNeighbours, failed;
    static long paintNs, paintMaxNs, paintN;
    static final ArrayDeque<long[]> samples = new ArrayDeque<>();
    static String lastMessage = "";

    static Path stateFile() {
        return Watershed.dir.resolve("paintall.txt");
    }

    static Path regionFolder(MinecraftServer server) {
        return DimensionType.getStorageFolder(Level.OVERWORLD, server.getWorldPath(LevelResource.ROOT)).resolve("region");
    }

    /** Server started (after Watershed.started): resume a run that was going, or start one from -Dwatershed.paintall. */
    static void started(MinecraftServer server) {
        state = State.STOPPED;
        resumeAt = null;
        try {
            Path f = stateFile();
            if (Files.exists(f)) {
                String st = "";
                for (String l : Files.readAllLines(f)) {
                    String[] w = l.trim().split("\\s+");
                    if (w.length >= 2 && w[0].equals("state")) st = w[1];
                    if (w.length >= 2 && w[0].equals("rate")) rate = Math.max(1, Math.min(50, Integer.parseInt(w[1])));
                    if (w.length >= 3 && w[0].equals("region")) resumeAt = new Region(Integer.parseInt(w[1]), Integer.parseInt(w[2]));
                }
                if (st.equals("running")) begin(server, rate);
                else if (st.equals("paused")) state = State.PAUSED;
            }
        } catch (IOException | RuntimeException ex) {
            Watershed.LOG.warn("Watershed paintall: could not read {}", stateFile(), ex);
        }
        int prop = Integer.getInteger("watershed.paintall", 0);
        if (prop > 0 && state != State.RUNNING && state != State.INDEXING) {
            Watershed.LOG.info("Watershed paintall: starting at {} chunks per tick (-Dwatershed.paintall)", prop);
            begin(server, prop);
        }
    }

    static void stopping() {
        if (state == State.RUNNING || state == State.INDEXING) save("running");
        releaseAll(null);
    }

    /** Start (or resume) at n chunks per tick: the regions' headers are read on a background thread first. */
    static void begin(MinecraftServer server, int n) {
        rate = n;
        if (state == State.RUNNING || state == State.INDEXING) return;
        state = State.INDEXING;
        backingOff = false;
        paintedRun = skippedPartial = skippedEdge = alone = withNeighbours = failed = 0;
        paintNs = paintMaxNs = paintN = 0;
        samples.clear();
        Path folder = regionFolder(server);
        pendingIndex = null;
        Thread t = new Thread(() -> {
            try {
                List<Region> regions = RegionScan.list(folder);
                Map<Region, BitSet> present = new HashMap<>();
                for (Region r : regions) present.put(r, RegionScan.present(folder.resolve("r." + r.x() + "." + r.z() + ".mca")));
                pendingIndex = new Index(regions, present);
            } catch (IOException | RuntimeException ex) {
                Watershed.LOG.error("Watershed paintall: could not list {}", folder, ex);
                pendingIndex = new Index(List.of(), Map.of());
            }
        }, "Watershed-paintall-index");
        t.setDaemon(true);
        t.start();
        save("running");
    }

    static void indexed(ServerLevel level, Index ix) {
        index = ix;
        total = 0;
        for (BitSet b : ix.present().values()) total += b.cardinality();
        long done = 0;
        for (long k : Watershed.painted) {
            BitSet b = ix.present().get(new Region(Math.floorDiv(ChunkPos.getX(k), 32), Math.floorDiv(ChunkPos.getZ(k), 32)));
            if (b != null && b.get(RegionScan.index(ChunkPos.getX(k), ChunkPos.getZ(k)))) done++;
        }
        remaining = total - done;
        regionIdx = RegionScan.resumeIndex(ix.regions(), resumeAt);
        state = State.RUNNING;
        Watershed.LOG.info("Watershed paintall: {} regions, {} chunks on disk, {} not painted; starting at region {} ({} per tick)", ix.regions().size(),
            total, remaining, regionIdx < ix.regions().size() ? ix.regions().get(regionIdx) : "(none)", rate);
        enterRegion(level);
    }

    static void enterRegion(ServerLevel level) {
        status.clear();
        scanQueue.clear();
        queued.clear();
        cursor = 0;
        if (regionIdx >= index.regions().size()) {
            region = null;
            regionPresent = null;
            return;
        }
        region = index.regions().get(regionIdx);
        // (fresh: chunks generated since the run started count too)
        regionPresent = RegionScan.present(regionFolder(level.getServer()).resolve("r." + region.x() + "." + region.z() + ".mca"));
        resumeAt = region;
        save("running");
        for (int i = RegionScan.next(region, regionPresent, 0, Watershed.painted::contains); i < RegionScan.CHUNKS;
             i = RegionScan.next(region, regionPresent, i + 1, Watershed.painted::contains)) {
            int cx = region.chunkX(i), cz = region.chunkZ(i);
            for (int dx = -2; dx <= 2; dx++)
                for (int dz = -2; dz <= 2; dz++) need(level, cx + dx, cz + dz);
        }
    }

    /** Learn chunk (x, z)'s saved status: at once where it's known, else queue a scan. */
    static void need(ServerLevel level, int x, int z) {
        long k = ChunkPos.pack(x, z);
        if (status.containsKey(k) || !queued.add(k)) return;
        Region r = new Region(Math.floorDiv(x, 32), Math.floorDiv(z, 32));
        BitSet b = r.equals(region) ? regionPresent : index.present().get(r);
        if (b == null || !b.get(RegionScan.index(x, z))) status.put(k, ABSENT);
        else if (Watershed.painted.contains(k) || level.getChunkSource().getChunkNow(x, z) != null) status.put(k, (byte) ChunkStatus.FULL.getIndex());
        else scanQueue.enqueue(k);
    }

    static byte statusOf(ScanResult r) {
        if (r.error() || r.status() == null || r.status().isEmpty()) return ABSENT;
        ChunkStatus s = ChunkStatus.byName(r.status());
        return s == null ? ABSENT : (byte) s.getIndex();
    }

    static void pumpScans(ServerLevel level) {
        while (outstanding < MAX_SCANS && !scanQueue.isEmpty()) {
            long k = scanQueue.dequeueLong();
            CollectFields cf = new CollectFields(new FieldSelector(StringTag.TYPE, "Status"));
            outstanding++;
            level.getChunkSource().chunkMap.chunkScanner().scanChunk(new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)), cf).whenComplete((v, ex) -> {
                String s = null;
                if (ex == null && cf.getResult() instanceof CompoundTag t) s = t.getStringOr("Status", "");
                results.add(new ScanResult(k, s, ex != null));
            });
        }
    }

    static void hold(long k, int radius, int d) {
        int x = ChunkPos.getX(k), z = ChunkPos.getZ(k);
        for (int dx = -radius; dx <= radius; dx++)
            for (int dz = -radius; dz <= radius; dz++) {
                long n = ChunkPos.pack(x + dx, z + dz);
                if (held.addTo(n, d) + d <= 0) held.remove(n);
            }
    }

    static boolean holds(long k) {
        return held.containsKey(k);
    }

    static void release(ServerLevel level, long k, int radius) {
        level.getChunkSource().removeTicketWithRadius(Registry.PAINT_TICKET.get(), new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)), radius);
        hold(k, radius, -1);
    }

    static void releaseAll(ServerLevel level) {
        if (level != null) {
            for (Job j : loading) release(level, j.key(), j.radius());
            for (long[] l : lingering) release(level, l[0], (int) l[1]);
        }
        loading.clear();
        lingering.clear();
        held.clear();
    }

    static int linger() {
        return 20 + 64 / Math.max(1, rate);
    }

    /** End of each server tick. */
    static void tick(MinecraftServer server) {
        while (!results.isEmpty()) {
            ScanResult r = results.poll();
            outstanding--;
            if (queued.contains(r.key())) status.put(r.key(), statusOf(r));
        }
        if (state == State.INDEXING && pendingIndex != null && Watershed.network != null) {
            Index ix = pendingIndex;
            pendingIndex = null;
            indexed(server.overworld(), ix);
        }
        if (state != State.RUNNING || Watershed.network == null) return;
        int tick = server.getTickCount();
        if (tick == lastTick) return;   // (only once per real tick)
        lastTick = tick;
        ServerLevel level = server.overworld();
        long t0 = System.nanoTime();

        while (!lingering.isEmpty() && lingering.peek()[2] <= tick) {
            long[] l = lingering.poll();
            release(level, l[0], (int) l[1]);
        }

        double mspt = server.getAverageTickTimeNanos() / 1e6;
        if (backingOff ? mspt < RESUME_MSPT : mspt > BACKOFF_MSPT) {
            backingOff = !backingOff;
            Watershed.LOG.info("Watershed paintall: {} (average tick {} ms)", backingOff ? "backing off" : "going on", String.format("%.1f", mspt));
        }

        // paint the chunks whose loads are done
        for (Iterator<Job> it = loading.iterator(); it.hasNext() && System.nanoTime() - t0 < BUDGET_NS; ) {
            Job j = it.next();
            if (!j.future().isDone()) {
                if (tick - j.startTick() > LOAD_TIMEOUT) {
                    it.remove();
                    release(level, j.key(), j.radius());
                    failed++;
                }
                continue;
            }
            it.remove();
            LevelChunk c = level.getChunkSource().getChunkNow(ChunkPos.getX(j.key()), ChunkPos.getZ(j.key()));
            if (c == null) {
                release(level, j.key(), j.radius());
                failed++;
                continue;
            }
            if (!Watershed.painted.contains(j.key())) {
                long p0 = System.nanoTime();
                Watershed.paint(level, c);
                long dt = System.nanoTime() - p0;
                paintNs += dt;
                paintN++;
                paintMaxNs = Math.max(paintMaxNs, dt);
                paintedRun++;
                remaining--;
            }
            lingering.add(new long[]{j.key(), j.radius(), tick + linger()});
        }

        // start more
        int started = 0;
        while (!backingOff && started < rate && loading.size() < 4 * rate && System.nanoTime() - t0 < BUDGET_NS) {
            if (region == null) {
                finish(level);
                return;
            }
            cursor = RegionScan.next(region, regionPresent, cursor, Watershed.painted::contains);
            if (cursor >= RegionScan.CHUNKS) {
                regionIdx++;
                enterRegion(level);
                continue;
            }
            int cx = region.chunkX(cursor), cz = region.chunkZ(cursor);
            long k = ChunkPos.pack(cx, cz);
            if (!status.containsKey(k)) break;   // (waiting for its scan)
            RegionScan.Mode mode;
            if (status.get(k) < ChunkStatus.FULL.getIndex()) mode = RegionScan.Mode.SKIP_PARTIAL;
            else {
                boolean known = true;
                for (int dx = -2; dx <= 2 && known; dx++)
                    for (int dz = -2; dz <= 2; dz++)
                        if (!status.containsKey(ChunkPos.pack(cx + dx, cz + dz))) {
                            known = false;
                            break;
                        }
                if (!known) break;
                mode = RegionScan.decide((dx, dz) -> status.get(ChunkPos.pack(cx + dx, cz + dz)), ChunkStatus.FULL.getIndex(),
                    ChunkStatus.INITIALIZE_LIGHT.getIndex());
            }
            cursor++;
            switch (mode) {
                case SKIP_PARTIAL -> skippedPartial++;
                case SKIP_EDGE -> skippedEdge++;
                default -> {
                    int r = mode == RegionScan.Mode.WITH_NEIGHBOURS ? 1 : 0;
                    if (r == 1) withNeighbours++;
                    else alone++;
                    hold(k, r, 1);
                    CompletableFuture<?> f = level.getChunkSource().addTicketAndLoadWithRadius(Registry.PAINT_TICKET.get(), new ChunkPos(cx, cz), r);
                    loading.add(new Job(k, r, f, tick));
                    started++;
                }
            }
        }
        pumpScans(level);

        if (tick % 20 == 0) {
            samples.add(new long[]{System.nanoTime(), paintedRun});
            while (samples.size() > 61) samples.poll();
        }
        if (tick % LOG_EVERY == 0) {
            Watershed.LOG.info("Watershed paintall: {}", describe(server));
            paintNs = paintMaxNs = paintN = 0;
        }
    }

    static void finish(ServerLevel level) {
        if (!loading.isEmpty() || !lingering.isEmpty()) return;   // (the last ones first)
        state = State.DONE;
        releaseAll(level);
        resumeAt = null;
        save("done");
        lastMessage = "finished: painted " + paintedRun + " this run";
        Watershed.LOG.info("Watershed paintall: done; painted {} chunks this run, skipped {} not fully generated and {} at the edge of the generated land",
            paintedRun, skippedPartial, skippedEdge);
    }

    static double chunksPerSecond() {
        if (samples.size() < 2) return 0;
        long[] a = samples.peekFirst(), b = samples.peekLast();
        double s = (b[0] - a[0]) / 1e9;
        return s <= 0 ? 0 : (b[1] - a[1]) / s;
    }

    static String describe(MinecraftServer server) {
        if (state == State.STOPPED) return "paintall is stopped" + (lastMessage.isEmpty() ? "" : " (" + lastMessage + ")") + ".";
        if (state == State.DONE) return "paintall finished: painted " + paintedRun + " chunks; skipped " + skippedPartial + " not fully generated, "
            + skippedEdge + " at the edge of the generated land.";
        if (state == State.INDEXING) return "paintall: reading the region files' headers...";
        double cps = chunksPerSecond();
        long[] times = server.getTickTimesNanos();
        long max = 0;
        for (long t : times) max = Math.max(max, t);
        String eta = cps > 0 ? duration((long) (Math.max(0, remaining) / cps)) : "?";
        return String.format("paintall %s at %d per tick%s: region %s (%d of %d), painted %d this run, about %d of %d generated chunks left; "
                + "%.1f chunks/s, ETA %s; skipped %d not fully generated, %d at the generated edge; %d loaded alone, %d with neighbours, %d failed; "
                + "tick avg %.1f ms max %.1f ms; paint avg %.1f ms max %.1f ms; %d loads in flight, %d tickets lingering, %d chunks loaded",
            state == State.PAUSED ? "paused" : "running", rate, backingOff ? " (backing off: the server is slow)" : "",
            region == null ? "-" : "r." + region.x() + "." + region.z(), index == null ? 0 : Math.min(regionIdx + 1, index.regions().size()),
            index == null ? 0 : index.regions().size(), paintedRun, Math.max(0, remaining), total, cps, eta, skippedPartial, skippedEdge, alone,
            withNeighbours, failed, server.getAverageTickTimeNanos() / 1e6, max / 1e6, paintN == 0 ? 0 : paintNs / 1e6 / paintN, paintMaxNs / 1e6,
            loading.size(), lingering.size(), server.overworld().getChunkSource().getLoadedChunksCount());
    }

    static String duration(long s) {
        return s >= 86400 ? s / 86400 + "d " + (s % 86400) / 3600 + "h" : s >= 3600 ? s / 3600 + "h " + (s % 3600) / 60 + "m" : s / 60 + "m " + s % 60 + "s";
    }

    static void save(String st) {
        if (Watershed.dir == null) return;
        try {
            Files.createDirectories(Watershed.dir);
            if (st == null) Files.deleteIfExists(stateFile());
            else Files.writeString(stateFile(), "state " + st + "\nrate " + rate + "\n"
                + (resumeAt != null ? "region " + resumeAt.x() + " " + resumeAt.z() + "\n" : ""));
        } catch (IOException ex) {
            Watershed.LOG.warn("Watershed paintall: {}", stateFile(), ex);
        }
    }

    static LiteralArgumentBuilder<CommandSourceStack> command() {
        return Commands.literal("paintall")
            .then(Commands.literal("start").executes(c -> start(c.getSource(), rate))
                .then(Commands.argument("chunksPerTick", IntegerArgumentType.integer(1, 50))
                    .executes(c -> start(c.getSource(), IntegerArgumentType.getInteger(c, "chunksPerTick")))))
            .then(Commands.literal("pause").executes(c -> {
                if (state != State.RUNNING && state != State.INDEXING) {
                    c.getSource().sendFailure(Component.literal("paintall isn't running."));
                    return 0;
                }
                state = State.PAUSED;
                releaseAll(c.getSource().getServer().overworld());
                save("paused");
                c.getSource().sendSuccess(() -> Component.literal("paintall paused at region " + region + "; /watershed paintall start resumes it."), true);
                return 1;
            }))
            .then(Commands.literal("stop").executes(c -> {
                state = State.STOPPED;
                releaseAll(c.getSource().getServer().overworld());
                resumeAt = null;
                lastMessage = "stopped after painting " + paintedRun;
                save(null);
                c.getSource().sendSuccess(() -> Component.literal("paintall stopped (painted " + paintedRun + " chunks this run; the next start begins again, "
                    + "skipping what's painted)."), true);
                return 1;
            }))
            .then(Commands.literal("status").executes(c -> {
                String s = describe(c.getSource().getServer());
                c.getSource().sendSuccess(() -> Component.literal(s), false);
                return 1;
            }));
    }

    static int start(CommandSourceStack src, int n) {
        if (Watershed.network == null) {
            src.sendFailure(Component.literal("No network loaded (world/watershed/network.bin)."));
            return 0;
        }
        boolean was = state == State.RUNNING || state == State.INDEXING;
        rate = n;
        if (was) {
            save("running");
            src.sendSuccess(() -> Component.literal("paintall now paints " + n + " chunks per tick."), true);
            return 1;
        }
        begin(src.getServer(), n);
        src.sendSuccess(() -> Component.literal("paintall started at " + n + " chunks per tick" + (resumeAt != null ? ", resuming at region " + resumeAt : "")
            + " (/watershed paintall status)."), true);
        return 1;
    }
}
