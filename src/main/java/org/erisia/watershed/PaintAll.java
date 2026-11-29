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
 * and its neighbours' are read through the server's own chunk IO worker, and a chunk is painted only where it and its 8
 * neighbours are full on disk and vanilla can load them all from disk alone (RegionScan.decide); the rest (the rim of
 * the generated land, and round the holes rift regeneration left) are skipped and counted, for auto-paint to do when
 * players get there. The structure starts a chunk refers to are checked and loaded off the tick as well (wantStarts).
 *
 * Each server tick (at its end) it paints the chunks whose loads have finished, then starts up to N more loads (a
 * ticket of our own, the chunk with its 8 neighbours at full, so the painter sees the same world as at auto-paint and
 * never reaches into an unloaded chunk), within a 10 ms budget, and starts none while the server's average tick is over 40 ms (until it falls
 * under 30). A painted chunk's ticket is dropped a few seconds later (so the next row's neighbours are still loaded),
 * and the chunk unloads and saves as usual. Order: region by region, nearest the origin first; within a region row by
 * row. Progress is the painted set itself (world/watershed/painted.txt) plus the current region and state in
 * world/watershed/paintall.txt, so a restart resumes where it was (a running run starts again by itself).
 *
 * Memory (Baughn: loading chunks sometimes leaks a bit): the heap's use right after the last collection (the old
 * generation's collection usage; it never calls System.gc) holds new loads back over 75 % of its max until it is under
 * 65 % again, and over 85 % for a minute pauses the run ("paused: memory", logged as a warning; start resumes it).
 * /watershed paintall memory HOLD RESUME STOP sets those percentages (kept in paintall.txt), as do
 * -Dwatershed.paintall.memHold / memResume / memStop / memStopSeconds. Status and the 30 s log line show the heap after
 * the last GC and its trend over the last 10 minutes.
 *
 * -Dwatershed.paintall=N starts it at N chunks per tick when the server starts (for a lab clone without a console);
 * -Dwatershed.paintall.delay=S holds its loads back for the server's first S seconds (status lines are still logged
 * every 30 s: an idle baseline to compare against).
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
    static final org.erisia.watershed.core.MemoryGuard memory = memoryGuard();

    static org.erisia.watershed.core.MemoryGuard memoryGuard() {
        try {
            return new org.erisia.watershed.core.MemoryGuard(Integer.getInteger("watershed.paintall.memHold", 75) / 100.0,
                Integer.getInteger("watershed.paintall.memResume", 65) / 100.0, Integer.getInteger("watershed.paintall.memStop", 85) / 100.0,
                1000L * Integer.getInteger("watershed.paintall.memStopSeconds", 60));
        } catch (IllegalArgumentException ex) {
            Watershed.LOG.warn("Watershed paintall: -Dwatershed.paintall.mem* need resume <= hold <= stop; using 75/65/85 %");
            return new org.erisia.watershed.core.MemoryGuard(0.75, 0.65, 0.85, 60_000);
        }
    }
    static boolean memHold;
    static String pauseReason = "";
    /** The heap after GC (MB), a sample a minute, the last 11 (for the 10-minute trend). */
    static final ArrayDeque<Long> heapTrend = new ArrayDeque<>();
    static int rate = 2;
    static boolean backingOff;
    static int lastTick = -1;
    /** No loads before this server tick (-Dwatershed.paintall.delay). */
    static int holdUntil;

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

    /** A chunk being loaded for painting; then the structure starts it refers to (starts: their keys), loaded off the tick. */
    static final class Job {
        final long key;
        final int radius, startTick;
        final CompletableFuture<?> future;
        long[] starts;
        int startsFrom;

        Job(long key, int radius, CompletableFuture<?> future, int startTick) {
            this.key = key;
            this.radius = radius;
            this.future = future;
            this.startTick = startTick;
        }

        long key() {
            return key;
        }

        int radius() {
            return radius;
        }
    }

    static final List<Job> loading = new ArrayList<>();
    /** Painted chunks' tickets, to drop: {key, radius, tick}. */
    static final ArrayDeque<long[]> lingering = new ArrayDeque<>();
    /**
     * Structure start chunks the painted chunks referred to (key -> the tick to let go): kept loaded at
     * structure_starts, so the painter's structure lookup (StructureManager.startsForStructure, a blocking load of each
     * start chunk) costs once per structure instead of once per chunk of it (one big town's start, loaded again for each
     * of its chunks, took 100-400 ms a chunk).
     */
    static final Long2IntOpenHashMap starts = new Long2IntOpenHashMap();
    /** Each start chunk's state: SCANNING (its saved status being read), MISSING (not on disk at structure_starts: to look
     *  it up would generate it, so the chunks referring to it are left to auto-paint), LOADING (ticket and load). */
    static final Long2ByteOpenHashMap startState = new Long2ByteOpenHashMap();
    static final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<CompletableFuture<?>> startLoads = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    static final ConcurrentLinkedQueue<ScanResult> startResults = new ConcurrentLinkedQueue<>();
    static final byte SCANNING = 0, MISSING = 1, LOADING = 2;
    static final int KEEP_STARTS = 1200;
    static long skippedStructure;
    /** Chunks whose paint threw: never tried again by paintall (world/watershed/paintall-failed.txt, one key a line). */
    static final LongOpenHashSet failedKeys = new LongOpenHashSet();
    static long errors;
    static final int MAX_ERRORS = Integer.getInteger("watershed.paintall.maxErrors", 20);
    static final int MAX_RATE = 8;
    /** A pause asked for where it can't be done at once (inside an event): done at the end of the tick. */
    static String pauseRequest;
    static long generatedBeside, generatedOther;
    /** Chunks generated to full (not loaded as full from disk) while running, and while inside one of our paints. */
    static long generated, generatedInPaint;   // (generated: in our own chunks or inside a paint, which pauses the run)
    static boolean inPaint;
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
        failedKeys.clear();
        try {
            Path ff = Watershed.dir.resolve("paintall-failed.txt");
            if (Files.exists(ff))
                for (String l : Files.readAllLines(ff, java.nio.charset.StandardCharsets.ISO_8859_1))
                    try {
                        if (!l.isBlank()) failedKeys.add(Long.parseLong(l.trim().split("\\s+")[0]));
                    } catch (NumberFormatException ex) {
                        Watershed.LOG.warn("Watershed paintall: paintall-failed.txt: skipping a bad line \"{}\"", l.trim());
                    }
        } catch (IOException ex) {
            Watershed.LOG.warn("Watershed paintall: paintall-failed.txt", ex);
        }
        try {
            Path f = stateFile();
            if (Files.exists(f)) {
                String st = "";
                for (String l : Files.readAllLines(f)) {
                    String[] w = l.trim().split("\\s+");
                    if (w.length >= 2 && w[0].equals("state")) st = w[1];
                    if (w.length >= 2 && w[0].equals("rate")) rate = Math.max(1, Math.min(MAX_RATE, Integer.parseInt(w[1])));
                    if (w.length >= 3 && w[0].equals("region")) resumeAt = new Region(Integer.parseInt(w[1]), Integer.parseInt(w[2]));
                    if (w.length >= 4 && w[0].equals("memory"))
                        memory.set(Integer.parseInt(w[1]) / 100.0, Integer.parseInt(w[2]) / 100.0, Integer.parseInt(w[3]) / 100.0, memory.stopMillis);
                }
                if (st.equals("running")) begin(server, rate);
                else if (st.equals("paused")) state = State.PAUSED;
            }
        } catch (IOException | RuntimeException ex) {
            Watershed.LOG.warn("Watershed paintall: could not read {}", stateFile(), ex);
        }
        holdUntil = server.getTickCount() + 20 * Integer.getInteger("watershed.paintall.delay", 0);
        int prop = Math.min(MAX_RATE, Integer.getInteger("watershed.paintall", 0));
        if (prop > 0 && state != State.RUNNING && state != State.INDEXING) {
            Watershed.LOG.info("Watershed paintall: starting at {} chunks per tick (-Dwatershed.paintall)", prop);
            begin(server, prop);
        }
    }

    /**
     * ChunkEvent.Load: a chunk that reached full without having been full on disk was generated. In one of our own
     * chunks or inside one of our paints, paintall caused it, and it pauses (it should never happen). Beside our
     * chunks, it's most likely another mod's code reacting to our loads (Stasis Delvers' crystal sweep did, in the lab):
     * counted and the first few traced, no pause. Elsewhere: counted only.
     */
    static void chunkLoaded(net.neoforged.neoforge.event.level.ChunkEvent.Load e) {
        if (!e.isNewChunk() || state != State.RUNNING || !(e.getLevel() instanceof ServerLevel sl) || sl.dimension() != Level.OVERWORLD) return;
        long k = e.getChunk().getPos().pack();
        if (inPaint || held.containsKey(k)) {
            generated++;
            if (inPaint) generatedInPaint++;
            Watershed.LOG.warn("Watershed paintall: chunk {} was generated by paintall{}; pausing", e.getChunk().getPos(), inPaint ? " (inside a paint)" : "",
                new Throwable("where"));
            pauseRequest = "it generated chunk " + e.getChunk().getPos();
            return;
        }
        boolean beside = false;
        int x = ChunkPos.getX(k), z = ChunkPos.getZ(k);
        for (int dx = -1; dx <= 1 && !beside; dx++)
            for (int dz = -1; dz <= 1; dz++)
                if (held.containsKey(ChunkPos.pack(x + dx, z + dz))) {
                    beside = true;
                    break;
                }
        if (!beside) {
            generatedOther++;
            if (generatedOther <= 3)
                Watershed.LOG.info("Watershed paintall: chunk {} was generated, away from paintall's chunks (not pausing)", e.getChunk().getPos(),
                    new Throwable("where"));
            return;
        }
        generatedBeside++;
        if (generatedBeside <= 5)
            Watershed.LOG.warn("Watershed paintall: chunk {}, beside one paintall holds, was generated (by other code; not pausing)", e.getChunk().getPos(),
                new Throwable("where"));
    }

    static void pause(ServerLevel level, String reason) {
        state = State.PAUSED;
        pauseReason = reason;
        releaseAll(level);
        save("paused");
    }

    static boolean done(long k) {
        return Watershed.painted.contains(k) || failedKeys.contains(k);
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
        memHold = false;
        memory.reset();
        pauseReason = "";
        paintedRun = skippedPartial = skippedEdge = skippedStructure = alone = withNeighbours = failed = generated = generatedInPaint = 0;
        errors = generatedBeside = generatedOther = 0;
        pauseRequest = null;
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
        for (int i = RegionScan.next(region, regionPresent, 0, PaintAll::done); i < RegionScan.CHUNKS;
             i = RegionScan.next(region, regionPresent, i + 1, PaintAll::done)) {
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
        // (painted doesn't mean full on disk: rift regeneration deleted painted chunks, and some are back as proto chunks)
        else if (level.getChunkSource().getChunkNow(x, z) != null) status.put(k, (byte) ChunkStatus.FULL.getIndex());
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

    /** addTicketWithRadius's radius for a ticket at structure_starts' level (negative: beyond full). */
    static int startsRadius() {
        return net.minecraft.server.level.ChunkLevel.byStatus(ChunkStatus.FULL) - net.minecraft.server.level.ChunkLevel.byStatus(ChunkStatus.STRUCTURE_STARTS);
    }

    /**
     * The structure starts chunk c refers to, to load before painting it without blocking the tick (the painter's
     * structure lookup, StructureManager.startsForStructure, loads each start chunk with a blocking call: a big town's
     * start, perhaps upgraded from an old version on the way, held the tick 100-1400 ms). Each start's saved status is
     * read first (a start chunk not on disk, deleted by a regen while its neighbours still refer to it, would be
     * generated by the lookup); then it gets a ticket of ours at structure_starts, kept a minute so a structure's other
     * chunks find it loaded, and is requested through getChunkFuture from a pool thread (on the server thread that call
     * blocks until the chunk is there).
     */
    static long[] wantStarts(ServerLevel level, LevelChunk c, int tick) {
        it.unimi.dsi.fastutil.longs.LongArrayList out = new it.unimi.dsi.fastutil.longs.LongArrayList();
        for (var refs : c.getAllReferences().values())
            for (long k : refs) {
                out.add(k);
                boolean known = starts.containsKey(k);
                starts.put(k, tick + KEEP_STARTS);
                if (known) continue;
                startState.put(k, SCANNING);
                CollectFields cf = new CollectFields(new FieldSelector(StringTag.TYPE, "Status"));
                level.getChunkSource().chunkMap.chunkScanner().scanChunk(new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)), cf).whenComplete((v, ex) -> {
                    String st = null;
                    if (ex == null && cf.getResult() instanceof CompoundTag t) st = t.getStringOr("Status", "");
                    startResults.add(new ScanResult(k, st, ex != null));
                });
            }
        return out.toLongArray();
    }

    static void startScanned(ServerLevel level, ScanResult r) {
        if (!starts.containsKey(r.key())) return;
        var cache = level.getChunkSource();
        int x = ChunkPos.getX(r.key()), z = ChunkPos.getZ(r.key());
        if (cache.getChunkNow(x, z) == null && statusOf(r) < ChunkStatus.STRUCTURE_STARTS.getIndex()) {
            startState.put(r.key(), MISSING);
            return;
        }
        startState.put(r.key(), LOADING);
        cache.addTicketWithRadius(Registry.PAINT_TICKET.get(), new ChunkPos(x, z), startsRadius());
        startLoads.put(r.key(), CompletableFuture.supplyAsync(() -> cache.getChunkFuture(x, z, ChunkStatus.STRUCTURE_STARTS, true)).thenCompose(f -> f));
    }

    /** 1: all of a job's starts are loaded; 0: still waiting; -1: one is missing. */
    static int startsReady(Job j) {
        int out = 1;
        for (long k : j.starts) {
            byte st = startState.getOrDefault(k, MISSING);
            if (st == MISSING) return -1;
            if (st == SCANNING) out = 0;
            else {
                CompletableFuture<?> f = startLoads.get(k);
                if (f != null && !f.isDone()) out = 0;
            }
        }
        return out;
    }

    static void dropStarts(ServerLevel level, int tick) {
        for (var it = starts.long2IntEntrySet().fastIterator(); it.hasNext(); ) {
            var e = it.next();
            if (e.getIntValue() > tick) continue;
            long k = e.getLongKey();
            if (level != null && startState.get(k) == LOADING)
                level.getChunkSource().removeTicketWithRadius(Registry.PAINT_TICKET.get(), new ChunkPos(ChunkPos.getX(k), ChunkPos.getZ(k)), startsRadius());
            startState.remove(k);
            startLoads.remove(k);
            it.remove();
        }
    }

    static void releaseAll(ServerLevel level) {
        if (level != null) {
            for (Job j : loading) release(level, j.key(), j.radius());
            for (long[] l : lingering) release(level, l[0], (int) l[1]);
        }
        dropStarts(level, Integer.MAX_VALUE);
        loading.clear();
        lingering.clear();
        held.clear();
    }

    static int linger() {
        return 20 + 64 / Math.max(1, rate);
    }

    /** End of each server tick. */
    static void tick(MinecraftServer server) {
        try {
            tickInner(server);
            if (pauseRequest != null && state == State.RUNNING) {
                Watershed.LOG.warn("Watershed paintall: PAUSED: {}; /watershed paintall start resumes it", pauseRequest);
                pause(server.overworld(), pauseRequest);
            }
            pauseRequest = null;
        } catch (RuntimeException ex) {
            // (never take the server down: paintall resumes by itself after a restart, so a crash would loop)
            Watershed.LOG.error("Watershed paintall: PAUSED: an error in its tick", ex);
            try {
                pause(server.overworld(), "error: " + ex);
            } catch (RuntimeException ex2) {
                state = State.PAUSED;
            }
        }
    }

    static void tickInner(MinecraftServer server) {
        while (!results.isEmpty()) {
            ScanResult r = results.poll();
            outstanding--;
            if (queued.contains(r.key())) status.put(r.key(), statusOf(r));
        }
        while (!startResults.isEmpty()) {
            ScanResult r = startResults.poll();
            if (state == State.RUNNING) startScanned(server.overworld(), r);
        }
        if (state == State.INDEXING && pendingIndex != null && Watershed.network != null) {
            Index ix = pendingIndex;
            pendingIndex = null;
            indexed(server.overworld(), ix);
        }
        if (state == State.RUNNING || state == State.PAUSED) watchMemory(server, server.getTickCount());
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
        if (tick % 20 == 0) dropStarts(level, tick);

        double mspt = server.getAverageTickTimeNanos() / 1e6;
        if (backingOff ? mspt < RESUME_MSPT : mspt > BACKOFF_MSPT) {
            backingOff = !backingOff;
            Watershed.LOG.info("Watershed paintall: {} (average tick {} ms)", backingOff ? "backing off" : "going on", String.format("%.1f", mspt));
        }

        // paint the chunks whose loads are done (and their structures' starts)
        for (Iterator<Job> it = loading.iterator(); it.hasNext() && System.nanoTime() - t0 < BUDGET_NS; ) {
            Job j = it.next();
            if (!j.future.isDone()) {
                if (tick - j.startTick > LOAD_TIMEOUT) {
                    it.remove();
                    release(level, j.key, j.radius);
                    failed++;
                }
                continue;
            }
            LevelChunk c = level.getChunkSource().getChunkNow(ChunkPos.getX(j.key), ChunkPos.getZ(j.key));
            if (c == null) {
                it.remove();
                release(level, j.key, j.radius);
                failed++;
                continue;
            }
            int ready;
            try {
                if (j.starts == null) {
                    j.starts = wantStarts(level, c, tick);
                    j.startsFrom = tick;
                }
                ready = startsReady(j);
            } catch (RuntimeException ex) {
                it.remove();
                fail(level, j, c, ex, tick);
                if (state != State.RUNNING) return;   // (paused: the job lists were cleared under the iterator)
                continue;
            }
            if (ready == 0 && tick - j.startsFrom < LOAD_TIMEOUT) continue;
            it.remove();
            // (a start still not loaded after the timeout: painting would look it up with a blocking load, which can
            // generate it; skipped like a missing one)
            if (ready <= 0) {
                skippedStructure++;
                lingering.add(new long[]{j.key, j.radius, tick + linger()});
                continue;
            }
            if (!Watershed.painted.contains(j.key)) {
                long p0 = System.nanoTime();
                inPaint = true;
                try {
                    Watershed.paint(level, c);
                } catch (RuntimeException ex) {
                    inPaint = false;
                    fail(level, j, c, ex, tick);
                    if (state != State.RUNNING) return;
                    continue;
                } finally {
                    inPaint = false;
                }
                long dt = System.nanoTime() - p0;
                paintNs += dt;
                paintN++;
                paintMaxNs = Math.max(paintMaxNs, dt);
                if (dt > 100_000_000L) {
                    long[] ph = Watershed.paintPhases;
                    Watershed.LOG.info("Watershed paintall: chunk {} took {} ms to paint (structures {}, lake caps {}, columns {}, lakes {}, the rest {} ms)",
                        c.getPos(), dt / 1_000_000, ph[0] / 1_000_000, ph[1] / 1_000_000, ph[2] / 1_000_000, ph[3] / 1_000_000, ph[4] / 1_000_000);
                }
                paintedRun++;
                remaining--;
            }
            lingering.add(new long[]{j.key, j.radius, tick + linger()});
        }

        // start more
        int started = 0;
        while (!backingOff && !memHold && tick >= holdUntil && started < rate && loading.size() < 4 * rate && System.nanoTime() - t0 < BUDGET_NS) {
            if (region == null) {
                finish(level);
                return;
            }
            cursor = RegionScan.next(region, regionPresent, cursor, PaintAll::done);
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
                // (not alone either: the painter reads up to 2 blocks past its chunk unguarded, BlockEntity.setChanged's
                // comparator update from a stream bed for one, and a neighbour loaded that way, not full on disk,
                // was generated, and then auto-painted, generating its own neighbours: 13 new chunks in the lab)
                case ALONE -> alone++;
                case WITH_NEIGHBOURS -> {
                    int r = 1;
                    withNeighbours++;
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

    /** A chunk whose starts or paint threw: logged, never tried again, and after MAX_ERRORS of them the run pauses. */
    static void fail(ServerLevel level, Job j, LevelChunk c, RuntimeException ex, int tick) {
        errors++;
        failed++;
        Watershed.LOG.error("Watershed paintall: painting chunk {} failed ({} so far); it won't be tried again (paintall-failed.txt)", c.getPos(), errors, ex);
        // (paint marks painted first and writes painted.txt last: undone, so the set matches the file)
        Watershed.painted.remove(j.key);
        Watershed.loadedPainted.remove(j.key);
        failedKeys.add(j.key);
        try {
            Files.writeString(Watershed.dir.resolve("paintall-failed.txt"), j.key + " " + c.getPos().x() + " " + c.getPos().z() + "\n",
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e2) {
            Watershed.LOG.warn("Watershed paintall: paintall-failed.txt", e2);
        }
        lingering.add(new long[]{j.key, j.radius, tick + linger()});
        if (errors >= MAX_ERRORS) {
            Watershed.LOG.warn("Watershed paintall: PAUSED: {} chunks failed to paint; /watershed paintall start resumes it", errors);
            pause(level, errors + " chunks failed to paint");
        }
    }

    /** A structure start paintall loaded and holds (Watershed.loadedStructureBoxes). */
    static boolean startLoaded(long k) {
        if (startState.get(k) != LOADING) return false;
        CompletableFuture<?> f = startLoads.get(k);
        return f != null && f.isDone() && !f.isCompletedExceptionally();
    }

    static void finish(ServerLevel level) {
        if (!loading.isEmpty() || !lingering.isEmpty()) return;   // (the last ones first)
        state = State.DONE;
        releaseAll(level);
        resumeAt = null;
        save("done");
        lastMessage = "finished: painted " + paintedRun + " this run";
        Watershed.LOG.info("Watershed paintall: done; painted {} chunks this run, skipped {} not fully generated, {} at the edge of the generated land, "
            + "{} beside a chunk not full, {} for a missing structure start", paintedRun, skippedPartial, skippedEdge, alone, skippedStructure);
    }

    /** The heap's use right after the last collection, {used, max} in bytes: the old generation's collection usage
     *  (G1 Old Gen and the like; the heap's max where the pool has none), or null before any collection. */
    static long[] heapAfterGc() {
        java.util.Set<String> heapPools = new java.util.HashSet<>();
        for (var pool : java.lang.management.ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() != java.lang.management.MemoryType.HEAP) continue;
            heapPools.add(pool.getName());
            String n = pool.getName();
            if (!pool.isCollectionUsageThresholdSupported() || !(n.contains("Old") || n.contains("Tenured"))) continue;
            memorySource = "old generation";
            var u = pool.getCollectionUsage();
            if (u == null || u.getUsed() <= 0) return null;
            long max = u.getMax() > 0 ? u.getMax() : Runtime.getRuntime().maxMemory();
            return new long[]{u.getUsed(), max};
        }
        // (no old generation: ZGC, Shenandoah: the whole heap after the latest collection, from the collectors' last GC info)
        com.sun.management.GcInfo last = null;
        for (var gc : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans())
            if (gc instanceof com.sun.management.GarbageCollectorMXBean sgc) {
                var info = sgc.getLastGcInfo();
                if (info != null && (last == null || info.getEndTime() > last.getEndTime())) last = info;
            }
        if (last == null) {
            memorySource = heapPools.isEmpty() ? null : memorySource;
            return null;
        }
        memorySource = "whole heap";
        long used = 0;
        for (var en : last.getMemoryUsageAfterGc().entrySet()) if (heapPools.contains(en.getKey())) used += en.getValue().getUsed();
        return used > 0 ? new long[]{used, Runtime.getRuntime().maxMemory()} : null;
    }

    /** Where heapAfterGc's figure comes from ("old generation", "whole heap"), null while there's nothing to read. */
    static String memorySource;

    static double heapFraction(long[] h) {
        return h == null ? Double.NaN : (double) h[0] / h[1];
    }

    /** Every 20 ticks: the memory back-off; every minute: a trend sample. */
    static void watchMemory(MinecraftServer server, int tick) {
        if (tick % 20 != 0) return;
        long[] h = heapAfterGc();
        if (tick % 1200 == 0 && h != null) {
            heapTrend.add(h[0] >> 20);
            while (heapTrend.size() > 11) heapTrend.poll();
        }
        if (state != State.RUNNING) return;
        var v = memory.update(heapFraction(h), System.currentTimeMillis());
        boolean hold = v != org.erisia.watershed.core.MemoryGuard.Verdict.GO;
        if (hold != memHold) {
            memHold = hold;
            Watershed.LOG.info("Watershed paintall: {} (heap after GC {})", hold ? "holding back: memory" : "going on: memory is fine", memoryText());
        }
        if (v == org.erisia.watershed.core.MemoryGuard.Verdict.STOP) {
            state = State.PAUSED;
            pauseReason = "memory";
            releaseAll(server.overworld());
            save("paused");
            Watershed.LOG.warn("Watershed paintall: PAUSED: the heap after GC stayed over {} % for {} s ({}); /watershed paintall start resumes it",
                Math.round(memory.stop * 100), memory.stopMillis / 1000, memoryText());
        }
    }

    static String memoryText() {
        long[] h = heapAfterGc();
        String now = h == null ? (memorySource == null ? "memory guard: off, no old-gen pool or GC info yet" : "not measured yet")
            : String.format("%d MB of %d (%.0f %%, %s)", h[0] >> 20, h[1] >> 20, 100.0 * h[0] / h[1], memorySource);
        String trend = heapTrend.size() < 2 ? "" : String.format(", trend %+d MB over %d min", heapTrend.peekLast() - heapTrend.peekFirst(), heapTrend.size() - 1);
        return now + trend;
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
            + skippedEdge + " at the edge of the generated land, " + alone + " beside a chunk not full, " + skippedStructure + " for a missing structure start.";
        if (state == State.INDEXING) return "paintall: reading the region files' headers...";
        double cps = chunksPerSecond();
        long[] times = server.getTickTimesNanos();
        long max = 0;
        for (long t : times) max = Math.max(max, t);
        // (the skipped share so far taken out of what's left)
        long tried = paintedRun + skippedPartial + skippedEdge + alone + skippedStructure + failed;
        double share = tried > 0 ? (double) paintedRun / tried : 1;
        String eta = cps > 0 ? duration((long) (Math.max(0, remaining) * share / cps)) : "?";
        return String.format("paintall %s at %d per tick%s: region %s (%d of %d), painted %d this run, about %d of %d generated chunks left; "
                + "%.1f chunks/s, ETA %s; skipped %d not fully generated, %d at the generated edge, %d beside a chunk not full, %d for a missing structure start; %d loaded, %d failed; chunks generated: %d by paintall (%d inside a paint), %d beside its chunks, %d elsewhere; %d paint errors; "
                + "tick avg %.1f ms max %.1f ms; paint avg %.1f ms max %.1f ms; %d loads in flight, %d tickets lingering, %d structure starts kept (%d tickets held), %d chunks loaded; "
                + "heap after GC %s (holds over %d %%, resumes under %d %%, pauses over %d %% for %d s)",
            state == State.PAUSED ? "paused" + (pauseReason.isEmpty() ? "" : ": " + pauseReason) : "running", rate,
            memHold ? " (holding back: memory)" : backingOff ? " (backing off: the server is slow)" : server.getTickCount() < holdUntil
                ? " (held back for " + (holdUntil - server.getTickCount()) / 20 + " s more)" : "",
            region == null ? "-" : "r." + region.x() + "." + region.z(), index == null ? 0 : Math.min(regionIdx + 1, index.regions().size()),
            index == null ? 0 : index.regions().size(), paintedRun, Math.max(0, remaining), total, cps, eta, skippedPartial, skippedEdge, alone, skippedStructure,
            withNeighbours, failed, generated, generatedInPaint, generatedBeside, generatedOther, errors, server.getAverageTickTimeNanos() / 1e6, max / 1e6, paintN == 0 ? 0 : paintNs / 1e6 / paintN, paintMaxNs / 1e6,
            loading.size(), lingering.size(), starts.size(), loading.size() + lingering.size() + startState.values().intStream().filter(b -> b == LOADING).count(),
            server.overworld().getChunkSource().getLoadedChunksCount(), memoryText(), Math.round(memory.hold * 100), Math.round(memory.resume * 100),
            Math.round(memory.stop * 100), memory.stopMillis / 1000);
    }

    static String duration(long s) {
        return s >= 86400 ? s / 86400 + "d " + (s % 86400) / 3600 + "h" : s >= 3600 ? s / 3600 + "h " + (s % 3600) / 60 + "m" : s / 60 + "m " + s % 60 + "s";
    }

    static void save(String st) {
        if (Watershed.dir == null) return;
        try {
            Files.createDirectories(Watershed.dir);
            if (st == null) Files.deleteIfExists(stateFile());
            else {
                Path tmp = stateFile().resolveSibling("paintall.txt.tmp");
                Files.writeString(tmp, "state " + st + "\nrate " + rate + "\n"
                + (resumeAt != null ? "region " + resumeAt.x() + " " + resumeAt.z() + "\n" : "")
                + "memory " + Math.round(memory.hold * 100) + " " + Math.round(memory.resume * 100) + " " + Math.round(memory.stop * 100) + "\n");
                try {
                    Files.move(tmp, stateFile(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                    Files.move(tmp, stateFile(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException ex) {
            Watershed.LOG.warn("Watershed paintall: {}", stateFile(), ex);
        }
    }

    static LiteralArgumentBuilder<CommandSourceStack> command() {
        return Commands.literal("paintall").requires(s -> s.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_ADMIN))
            .then(Commands.literal("start").executes(c -> start(c.getSource(), rate))
                .then(Commands.argument("chunksPerTick", IntegerArgumentType.integer(1, MAX_RATE))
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
            .then(Commands.literal("memory").then(Commands.argument("hold", IntegerArgumentType.integer(10, 99))
                .then(Commands.argument("resume", IntegerArgumentType.integer(5, 99)).then(Commands.argument("stop", IntegerArgumentType.integer(10, 100)).executes(c -> {
                    int h = IntegerArgumentType.getInteger(c, "hold"), r = IntegerArgumentType.getInteger(c, "resume"), st = IntegerArgumentType.getInteger(c, "stop");
                    if (!(r <= h && h <= st)) {
                        c.getSource().sendFailure(Component.literal("Need resume <= hold <= stop."));
                        return 0;
                    }
                    memory.set(h / 100.0, r / 100.0, st / 100.0, memory.stopMillis);
                    if (state == State.RUNNING || state == State.INDEXING) save("running");
                    else if (state == State.PAUSED) save("paused");
                    c.getSource().sendSuccess(() -> Component.literal("paintall holds back over " + h + " % heap after GC, resumes under " + r
                        + " %, pauses over " + st + " % for " + memory.stopMillis / 1000 + " s (now " + memoryText() + ")."), true);
                    return 1;
                })))))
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
