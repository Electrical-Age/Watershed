package org.erisia.watershed;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.erisia.watershed.core.Detour;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Streams that somebody dams. A block placed across a stream's whole width holds the water back: it stands in a pond as high
 * as its lowest way out, runs from there back into its own bed or into other water (core.Detour), and the bed it no longer
 * uses is dry as far as the next side stream. Without the dam everything is as before.
 * <p>What is saved is the dams with the blocks their water claims, and a ledger of every block changed for them, as it was
 * and as we left it. What belongs at a position follows from those alone (target), so dams can come, change and go in any
 * order. A block that is neither as it was nor as we left it is somebody's, and stays. network.bin stays as computed.
 */
final class Dams {
    /** Ticks per step of the water (vanilla's pace), between looks at what waits, between plans of one dam after another, and of an undecided one. */
    private static final int PACE = 5, LOOK = 20, TURN = 200, RETRY = 100;
    /** Waiting blocks of one chunk, and chunks of streams, looked at at once. */
    private static final int WAITING = 512, CHUNKS = 32;
    /** The longest stretch of stream followed below a dam, in segments. */
    private static final int MAX_DRY = 20000;

    private Dams() {
    }

    // --- what is saved -------------------------------------------------------------------------------------------------

    /** A stream block's contents (StreamBedEntity). */
    record Bed(Optional<BlockState> host, List<Float> pieces, int speed) {
        static final Codec<Bed> CODEC = RecordCodecBuilder.create(i -> i.group(
            BlockState.CODEC.optionalFieldOf("host").forGetter(Bed::host),
            Codec.FLOAT.listOf().fieldOf("pieces").forGetter(Bed::pieces),
            Codec.INT.fieldOf("speed").forGetter(Bed::speed)).apply(i, Bed::new));

        static Optional<Bed> at(ServerLevel level, BlockPos p) {
            if (!(level.getBlockEntity(p) instanceof StreamBedEntity e)) return Optional.empty();
            List<Float> l = new ArrayList<>();
            for (float f : e.pieces) l.add(f);
            return Optional.of(new Bed(Optional.ofNullable(e.host), l, e.speed));
        }

        void put(ServerLevel level, BlockPos p) {
            if (!(level.getBlockEntity(p) instanceof StreamBedEntity e)) return;
            e.set(host.orElse(null), StreamBedEntity.floats(pieces));
            e.setSpeed(speed);
        }
    }

    /** A block and, for a stream's, what its entity holds. */
    record Cell(BlockState state, Optional<Bed> bed) {
        static final Codec<Cell> CODEC = RecordCodecBuilder.create(i -> i.group(
            BlockState.CODEC.fieldOf("state").forGetter(Cell::state),
            Bed.CODEC.optionalFieldOf("bed").forGetter(Cell::bed)).apply(i, Cell::new));

        static Cell at(ServerLevel level, BlockPos p) {
            return new Cell(level.getBlockState(p), Bed.at(level, p));
        }
    }

    /** What a dam's water makes of a block; the blocks of one step change together. */
    record Claim(int step, Cell cell) {
    }

    private record Claimed(BlockPos pos, Claim claim) {
        static final Codec<Claimed> CODEC = RecordCodecBuilder.create(i -> i.group(
            BlockPos.CODEC.fieldOf("pos").forGetter(Claimed::pos),
            Codec.INT.fieldOf("step").forGetter(c -> c.claim.step),
            Cell.CODEC.fieldOf("cell").forGetter(c -> c.claim.cell)).apply(i, (p, s, c) -> new Claimed(p, new Claim(s, c))));
    }

    /** A changed block: as it was, and as we left it. unsure: known from the journal only, so the world may be further on than put. */
    record Entry(BlockPos pos, Cell was, Cell put, boolean unsure) {
        static final Codec<Entry> CODEC = RecordCodecBuilder.create(i -> i.group(
            BlockPos.CODEC.fieldOf("pos").forGetter(Entry::pos),
            Cell.CODEC.fieldOf("was").forGetter(Entry::was),
            Cell.CODEC.fieldOf("put").forGetter(Entry::put),
            Codec.BOOL.optionalFieldOf("unsure", false).forGetter(Entry::unsure)).apply(i, Entry::new));
    }

    private static final Codec<Network.Segment> SEGMENT = Codec.FLOAT.listOf(8, 8).xmap(
        l -> new Network.Segment(l.get(0), l.get(1), l.get(2), l.get(3), l.get(4), l.get(5), l.get(6), l.get(7)),
        s -> List.of(s.x1(), s.z1(), s.x2(), s.z2(), s.width(), s.q(), s.y(), s.g()));

    /** Where the stream is cut: the segment under the dam, the dam's middle; and where the water is back: the segment and the column. */
    record Cut(Network.Segment here, double x, double z, Optional<Network.Segment> last, Optional<BlockPos> home) {
        static final Codec<Cut> CODEC = RecordCodecBuilder.create(i -> i.group(
            SEGMENT.fieldOf("here").forGetter(Cut::here),
            Codec.DOUBLE.fieldOf("x").forGetter(Cut::x),
            Codec.DOUBLE.fieldOf("z").forGetter(Cut::z),
            SEGMENT.optionalFieldOf("last").forGetter(Cut::last),
            BlockPos.CODEC.optionalFieldOf("home").forGetter(Cut::home)).apply(i, Cut::new));

        /** Does the stream still run at column (x, z) of a segment below the dam: above it, or from where the water is back? */
        boolean wet(Network.Segment s, int x, int z) {
            if (s.equals(here) && along(s, x + 0.5 - this.x, z + 0.5 - this.z) <= 0) return true;
            return home.isPresent() && along(last.orElse(s), x - home.get().getX(), z - home.get().getZ()) >= 0
                && (s.equals(last.orElse(null)) || Math.hypot(x - home.get().getX(), z - home.get().getZ()) <= Math.max(3, s.width()));
        }

        private static double along(Network.Segment s, double dx, double dz) {
            return dx * (s.x2() - s.x1()) + dz * (s.z2() - s.z1());
        }
    }

    private static final Codec<Detour.End> END = Codec.STRING.comapFlatMap(n -> {
        for (Detour.End e : Detour.End.values()) if (e.name().equals(n)) return DataResult.success(e);
        return DataResult.error(() -> "no such end: " + n);
    }, Detour.End::name);

    static final class Dam {
        static final Codec<Dam> CODEC = RecordCodecBuilder.create(i -> i.group(
            Codec.INT.fieldOf("id").forGetter(d -> d.id),
            Codec.STRING.fieldOf("by").forGetter(d -> d.by),
            Codec.LONG.fieldOf("time").forGetter(d -> d.time),
            BlockPos.CODEC.listOf().fieldOf("blocks").forGetter(d -> d.blocks),
            END.fieldOf("end").forGetter(d -> d.end),
            Cut.CODEC.fieldOf("cut").forGetter(d -> d.cut),
            Claimed.CODEC.listOf().fieldOf("claims").forGetter(d -> d.claims.entrySet().stream().map(e -> new Claimed(e.getKey(), e.getValue())).toList()))
            .apply(i, (id, by, time, blocks, end, cut, claims) -> {
                Map<BlockPos, Claim> m = new LinkedHashMap<>();
                for (Claimed c : claims) m.put(c.pos, c.claim);
                return new Dam(id, by, time, blocks, end, cut, m);
            }));

        final int id;
        final String by;
        final long time;
        List<BlockPos> blocks;
        /** UNKNOWN: not decided yet; the stream runs on as if there were no dam. */
        Detour.End end;
        Cut cut;
        Map<BlockPos, Claim> claims;
        /** The stream below that has no water because of this dam; whether any reaches the dam itself (resolve). */
        Set<Network.Segment> dry = Set.of();
        private Cut dried;
        boolean fed = true;
        /** An undecided plan, or none since this start: tried again. */
        boolean open = true;
        /** The columns where a change may change the water's way (since this start's first plan). */
        Set<Long> seen = Set.of();
        private Set<Long> watched = Set.of();
        /** What an open one waits for. */
        private String waits = "";

        Dam(int id, String by, long time, List<BlockPos> blocks, Detour.End end, Cut cut, Map<BlockPos, Claim> claims) {
            this.id = id;
            this.by = by;
            this.time = time;
            this.blocks = blocks;
            this.end = end;
            this.cut = cut;
            this.claims = claims;
        }

        String describe() {
            long ponds = claims.values().stream().filter(c -> c.cell.state.is(Registry.STREAM_POOL.get()) && c.cell.state.getValue(StreamPoolBlock.PART) == StreamPoolBlock.Part.TOP).count();
            return "#" + id + " at " + blocks.getFirst().toShortString() + " by " + by + ": " + switch (end) {
                case HOME -> "back in its bed at " + cut.home.map(BlockPos::toShortString).orElse("?");
                case OTHER -> "runs into other water";
                case NONE -> "no way out";
                case UNKNOWN -> "not decided yet";
            } + ", pond of " + ponds + " columns, " + claims.size() + " blocks, " + dry.size() + " segments dry" + (fed ? "" : "; no water reaches it") + (open && !waits.isEmpty() ? "; waits for " + waits : "");
        }
    }

    private static final Codec<Collection<BlockPos>> POSITIONS = Codec.LONG_STREAM.xmap(
        l -> l.mapToObj(BlockPos::of).toList(), c -> c.stream().mapToLong(BlockPos::asLong));

    static final class Data extends SavedData {
        static final Codec<Data> CODEC = RecordCodecBuilder.create(i -> i.group(
            Codec.INT.optionalFieldOf("version", 1).forGetter(d -> 1),
            Codec.INT.fieldOf("next").forGetter(d -> d.next),
            Dam.CODEC.listOf().fieldOf("dams").forGetter(d -> d.dams),
            Entry.CODEC.listOf().fieldOf("ledger").forGetter(d -> List.copyOf(d.ledger.values())),
            POSITIONS.optionalFieldOf("placed", List.of()).forGetter(d -> d.placed),
            POSITIONS.optionalFieldOf("lost", List.of()).forGetter(d -> d.lost),
            POSITIONS.optionalFieldOf("forgotten", List.of()).forGetter(d -> d.forgotten),
            Codec.LONG.optionalFieldOf("journal", 0L).forGetter(d -> Journal.id),
            Codec.INT.optionalFieldOf("journaled", 0).forGetter(d -> Journal.written))
            .apply(i, (version, next, dams, ledger, placed, lost, forgotten, journal, journaled) -> {
                Data d = new Data();
                d.next = next;
                d.dams.addAll(dams);
                for (Entry e : ledger) d.ledger.put(e.pos, e);
                d.placed.addAll(placed);
                d.lost.addAll(lost);
                d.forgotten.addAll(forgotten);
                d.journal = journal;
                d.journaled = journaled;
                return d;
            }));
        static final SavedDataType<Data> TYPE = new SavedDataType<>(Identifier.fromNamespaceAndPath(Watershed.MODID, "dams"), Data::new, CODEC);

        int next = 1;
        /** Oldest first: where two claim a block, the older dam's claim counts. */
        final List<Dam> dams = new ArrayList<>();
        final Map<BlockPos, Entry> ledger = new HashMap<>();
        /** Natural blocks and plants somebody placed near streams, the newest last: no land of the water's. (A wall is often there before its dam is one.) */
        final Set<BlockPos> placed = new LinkedHashSet<>();
        /** Blocks that were a dam's when the server crashed, until their land is there; and a dam's that was forgotten by command. */
        final Set<BlockPos> lost = new LinkedHashSet<>(), forgotten = new HashSet<>();
        /** The journal, and how many of its lines this has in it. */
        long journal;
        int journaled;

        static Data get(ServerLevel level) {
            return level.getDataStorage().computeIfAbsent(TYPE);
        }
    }

    // --- this run ------------------------------------------------------------------------------------------------------

    /** sure: somebody placed it just now; else it may be the land's own. */
    private record Placed(BlockPos pos, UUID player, String name, boolean sure) {
    }

    /** Blocks just placed on or in a stream, looked at after the event (it may still be cancelled). */
    private static final ArrayDeque<Placed> placed = new ArrayDeque<>();
    /** Columns with a dam's water or beside it, and the dams to plan again; when each was last planned. */
    private static final Map<Long, Set<Integer>> watch = new HashMap<>();
    private static final Set<Integer> changed = new LinkedHashSet<>();
    /** Blocks being broken (it may still be cancelled). */
    private static final Set<BlockPos> broken = new HashSet<>();
    private static final Map<Integer, Long> planned = new HashMap<>();
    /** Blocks to bring up to date: in steps, or once their chunk is there and time runs. */
    private static final List<ArrayDeque<List<BlockPos>>> jobs = new ArrayList<>();
    private static final Map<Long, Set<BlockPos>> waiting = new HashMap<>();
    /** Chunks where the stream below a dam dries or runs again, done once they are there and painted. */
    private static final Set<Long> streams = new HashSet<>();
    private static boolean loaded, failed;
    private static int turn;
    private static final int PLACED = 16384;
    private static final Map<Long, List<Network.Segment>> segments = new HashMap<>();

    static void register() {
        NeoForge.EVENT_BUS.addListener(BlockEvent.EntityPlaceEvent.class, e -> {
            if (e instanceof BlockEvent.EntityMultiPlaceEvent m)
                for (var s : m.getReplacedBlockSnapshots()) note(e.getLevel(), s.getPos(), s.getState(), e.getEntity());
            else note(e.getLevel(), e.getPos(), e.getBlockSnapshot().getState(), e.getEntity());
        });
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.level.block.BreakBlockEvent.class, e -> {
            if (touched(e.getLevel(), e.getPos())) broken.add(e.getPos().immutable());
        });
        // (a spring's trickle beside a pond made sources of its own, and they stayed when the pond went)
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.level.block.CreateFluidSourceEvent.class, e -> {
            if (e.getState().is(Registry.STREAM_POOL.get())) e.setCanConvert(false);
        });
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> tick(e.getServer().overworld(), e.getServer().getTickCount()));
        NeoForge.EVENT_BUS.addListener(ServerStoppedEvent.class, e -> reset());
    }

    static void reset() {
        placed.clear();
        watch.clear();
        changed.clear();
        broken.clear();
        planned.clear();
        jobs.clear();
        waiting.clear();
        streams.clear();
        segments.clear();
        Journal.close();
        loaded = failed = false;
    }

    static void note(LevelAccessor in, BlockPos p, BlockState replaced, Entity who) {
        if (!touched(in, p) || !Config.DAMS.get()) return;
        Data data = Data.get((ServerLevel) in);
        data.forgotten.remove(p);
        // (a fence or a slab placed in a pond isn't a spring, which would run on without the dam)
        BlockState now = in.getBlockState(p);
        if (replaced.is(Registry.STREAM_POOL.get()) && now.getOptionalValue(BlockStateProperties.WATERLOGGED).orElse(false)) in.setBlock(p, now.setValue(BlockStateProperties.WATERLOGGED, false), 2 | 16);
        if (DamLand.told(in.getBlockState(p)) && !Watershed.network.segmentsIn(p.getX() >> 4, p.getZ() >> 4).isEmpty()) somebodys(data, p.immutable());
        Shaper.Bed b = Shaper.bedAt(Watershed.network, p.getX(), p.getZ());
        if (b == null || placed.size() >= 256 || p.getY() < b.y() - 1 || p.getY() > b.y() + 48) return;
        if (replaced.is(Registry.STREAM_FALL.get())) keepFall((ServerLevel) in, p.immutable(), replaced, b.y());
        placed.add(new Placed(p.immutable(), who == null ? null : who.getUUID(), who == null ? "nobody" : who.getName().getString(), true));
    }

    private static void somebodys(Data data, BlockPos p) {
        data.placed.remove(p);
        data.placed.add(p);
        if (data.placed.size() > PLACED) data.placed.remove(data.placed.iterator().next());
        data.setDirty();
    }

    /** A painted fall's block that somebody's block replaces comes back when that one goes. */
    private static void keepFall(ServerLevel level, BlockPos p, BlockState fall, int bed) {
        Data data = Data.get(level);
        if (data.ledger.containsKey(p)) return;
        for (int y = Math.min(bed + Shaper.BED_ABOVE, p.getY() - 1); y >= bed - Shaper.BED_BELOW; y--) {
            var below = bedWas(level, data, p.atY(y));
            if (below.isEmpty() || below.get().host.isEmpty()) continue;
            write(data, new Entry(p, new Cell(fall, Optional.of(new Bed(Optional.empty(), below.get().pieces, 1))), new Cell(Blocks.AIR.defaultBlockState(), Optional.empty()), false));
            later(p);   // (in case the placing is cancelled)
            return;
        }
    }

    /** A block at p changes: the dams whose water it could touch are planned again. False where there are no streams. */
    static boolean touched(LevelAccessor in, BlockPos p) {
        if (Watershed.network == null || !(in instanceof ServerLevel sl) || sl.dimension() != Level.OVERWORLD) return false;
        changed.addAll(watch.getOrDefault(column(p.getX(), p.getZ()), Set.of()));
        if (Data.get(sl).ledger.containsKey(p)) later(p.immutable());
        return true;
    }

    private static long column(int x, int z) {
        return ChunkPos.pack(x, z);
    }

    static void tick(ServerLevel level, long t) {
        if (Watershed.network == null || failed) return;
        try {
            run(level, Data.get(level), t);
        } catch (RuntimeException ex) {
            failed = true;   // (rather no dams until the next start than no server)
            Watershed.LOG.error("Watershed: the dammed streams stand still until the next start", ex);
        }
        Journal.flush(t);
    }

    private static void run(ServerLevel level, Data data, long t) {
        if (!loaded) load(level, data);
        if (!Config.DAMS.get()) {
            placed.clear();
            if (!data.dams.isEmpty()) forget(data, List.copyOf(data.dams));
        }
        for (BlockPos b : broken)
            if (data.placed.contains(b) && !DamLand.told(level.getBlockState(b))) {
                data.placed.remove(b);
                data.setDirty();
            }
        broken.clear();
        Placed p = placed.poll();
        if (p != null && Watershed.loaded(level, p.pos) && !data.forgotten.contains(p.pos)) {
            if (p.sure && DamLand.natural(level.getBlockState(p.pos))) somebodys(data, p.pos);
            guarded(p.pos, () -> plan(level, data, null, p.pos, p.name, p.player == null ? null : level.getServer().getPlayerList().getPlayer(p.player)));
        }
        if (t % TURN == 0 && !data.dams.isEmpty()) changed.add(data.dams.get(turn++ % data.dams.size()).id);
        for (Iterator<Integer> it = changed.iterator(); it.hasNext(); ) {
            int id = it.next();
            if (t - planned.getOrDefault(id, t - LOOK) < LOOK) continue;
            it.remove();
            planned.put(id, t);
            data.dams.stream().filter(d -> d.id == id).findFirst().ifPresent(d -> guarded(d.blocks.getFirst(), () -> {
                d.open = false;   // (also if it fails)
                again(level, data, d);
            }));
            break;   // (one a tick)
        }
        if (t % LOOK == 0) {
            for (Dam d : data.dams) {
                if (!ready(level, d.blocks.getFirst())) continue;
                // (one that waits for land or time; and a dam can go without anybody breaking it)
                if (d.open && t - planned.getOrDefault(d.id, t - RETRY) >= RETRY) changed.add(d.id);
                for (BlockPos q : d.blocks) if (ready(level, q) && !DamLand.blocks(level, q)) changed.add(d.id);
            }
            look(level, data);
            for (Iterator<BlockPos> it = data.lost.iterator(); it.hasNext(); ) {
                BlockPos q = it.next();
                if (!ready(level, q) || !Watershed.painted.contains(ChunkPos.pack(q.getX() >> 4, q.getZ() >> 4))) continue;
                it.remove();
                data.setDirty();
                if (data.dams.stream().noneMatch(d -> d.blocks.contains(q))) placed.add(new Placed(q, null, "nobody", true));
            }
        }
        if (t % PACE != 0) return;
        for (Iterator<ArrayDeque<List<BlockPos>>> it = jobs.iterator(); it.hasNext(); ) {
            var job = it.next();
            var step = job.poll();
            if (step == null) it.remove();
            else for (BlockPos q : step) bring(level, data, q);
            if (step != null && t % (4 * PACE) == 0 && Watershed.loaded(level, step.getFirst()))
                level.playSound(null, step.getFirst(), SoundEvents.WATER_AMBIENT, SoundSource.BLOCKS, 0.4f, 1.2f);
        }
    }

    /** The first tick of a run: what a crash kept from being saved, and everything that isn't as it belongs. */
    private static void load(ServerLevel level, Data data) {
        loaded = true;
        Journal.open(level, data);
        resolve(data);
        data.ledger.keySet().forEach(Dams::later);
        for (Dam d : data.dams) {
            d.claims.keySet().forEach(Dams::later);
            streams(d.dry);
            watch(d);
        }
    }

    private static void guarded(BlockPos p, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException ex) {
            Watershed.LOG.error("Watershed: the dam at {} failed", p, ex);
        }
    }

    private static void later(BlockPos p) {
        waiting.computeIfAbsent(ChunkPos.pack(p.getX() >> 4, p.getZ() >> 4), k -> new LinkedHashSet<>()).add(p);
    }

    /** What had to wait for its chunk or for time, if it needn't any more. */
    private static void look(ServerLevel level, Data data) {
        for (long k : List.copyOf(waiting.keySet())) {
            if (!Watershed.loaded(level, ChunkPos.getX(k), ChunkPos.getZ(k))) continue;
            // (time may run in a part of the chunk only: those that still wait go to the end)
            Set<BlockPos> wait = waiting.get(k);
            List<BlockPos> some = new ArrayList<>();
            for (Iterator<BlockPos> it = wait.iterator(); it.hasNext() && some.size() < WAITING; it.remove()) some.add(it.next());
            if (wait.isEmpty()) waiting.remove(k);
            for (BlockPos p : some) bring(level, data, p);
        }
        // the streams' columns in all chunks that are there, the nearest to a dam first
        TreeMap<Double, List<BlockPos>> steps = new TreeMap<>();
        int chunks = 0;
        for (Iterator<Long> it = streams.iterator(); it.hasNext() && chunks < CHUNKS; ) {
            long k = it.next();
            if (!Watershed.loaded(level, ChunkPos.getX(k), ChunkPos.getZ(k)) || !Watershed.painted.contains(k)) continue;
            it.remove();
            chunks++;
            var segs = Watershed.network.segmentsIn(ChunkPos.getX(k), ChunkPos.getZ(k));
            for (int x = ChunkPos.getX(k) << 4, x0 = x; x < x0 + 16; x++)
                for (int z = ChunkPos.getZ(k) << 4, z0 = z; z < z0 + 16; z++) {
                    Shaper.Bed b = Shaper.bedAt(segs, x, z);
                    if (b == null) continue;
                    List<BlockPos> here = streamBlocks(level, data, x, z, b.y());
                    if (here.isEmpty()) continue;
                    double near = 1e9;
                    for (Dam d : data.dams) near = Math.min(near, Math.hypot(x + 0.5 - d.cut.x, z + 0.5 - d.cut.z));
                    steps.computeIfAbsent(Math.floor(near), n -> new ArrayList<>()).addAll(here);
                }
        }
        if (!steps.isEmpty()) jobs.add(new ArrayDeque<>(steps.values()));
    }

    /** The painted stream's blocks in a column, as it was: the bed and the fall over it. */
    private static List<BlockPos> streamBlocks(ServerLevel level, Data data, int x, int z, int bed) {
        List<BlockPos> out = new ArrayList<>();
        int y = Shaper.bedLevel(bed, at -> was(data, new BlockPos(x, at, z), level.getBlockState(new BlockPos(x, at, z))).is(Registry.STREAM_BED.get()));
        if (y == Integer.MIN_VALUE) return out;
        BlockPos p = new BlockPos(x, y, z);
        out.add(p);
        for (BlockPos f = p.above(); was(data, f, level.getBlockState(f)).is(Registry.STREAM_FALL.get()); f = f.above()) out.add(f);
        return out;
    }

    // --- planning ------------------------------------------------------------------------------------------------------

    /** A dam that is there already, after something changed. */
    private static void again(ServerLevel level, Data data, Dam d) {
        for (BlockPos p : d.blocks)
            if (!ready(level, p)) {
                d.open = true;
                d.waits = "its land to be there, and time to run on it";
                return;
            }
        for (BlockPos p : d.blocks) if (DamLand.blocks(level, p) && plan(level, data, d, p, d.by, null) == null) return;
        Watershed.LOG.info("Watershed: dam {} is open", d.describe());
        List<BlockPos> left = d.blocks;
        remove(data, List.of(d));
        // (what is left of it may still hold another stream back)
        for (BlockPos p : left) if (DamLand.blocks(level, p)) placed.add(new Placed(p, null, d.by, false));
    }

    /** Plans the water behind the dam the block at pos belongs to: dam d, or a new one. Null, or why there is none. */
    private static String plan(ServerLevel level, Data data, Dam d, BlockPos pos, String by, ServerPlayer player) {
        long t0 = System.nanoTime();
        Set<BlockPos> natural = new HashSet<>();
        // (what a piston, an explosion or a dug out floor took away is nobody's any more)
        if (data.placed.removeIf(p -> !data.ledger.containsKey(p) && Watershed.loaded(level, p) && !DamLand.told(level.getBlockState(p)))) data.setDirty();
        for (BlockPos p : data.placed)
            if (Math.abs(p.getX() - pos.getX()) < DamLand.HALF && Math.abs(p.getZ() - pos.getZ()) < DamLand.HALF) natural.add(p);
        DamLand land = new DamLand(level, pos, (p, s) -> was(data, p, s), natural);
        String no = land.dam(pos);
        if (no != null) return no;
        // (a block added to a dam, or two dams grown together: the oldest goes on)
        Set<BlockPos> blocks = new HashSet<>(land.blocks);
        boolean isNew = d == null;
        for (Dam o : List.copyOf(data.dams)) {
            if (o == d || o.blocks.stream().noneMatch(blocks::contains)) continue;
            if (d == null) d = o;
            else {
                Dam younger = o.id > d.id ? o : d;
                d = o.id > d.id ? d : o;
                remove(data, List.of(younger));
            }
            isNew = false;
        }
        int start = land.start();
        if (start < 0) return "No stream above the dam.";
        Detour.Way way = StasisCompat.landRunning(level, pos) ? Detour.find(land, DamLand.SIZE, start, land.bedLevel(start))
            : Detour.Way.undecided(Set.of(), "time to run there");
        if (isNew) {
            d = new Dam(data.next++, by, level.getGameTime(), List.copyOf(land.blocks), Detour.End.UNKNOWN,
                new Cut(land.here, land.cx, land.cz, Optional.empty(), Optional.empty()), Map.of());
            data.dams.add(d);
        }
        for (BlockPos p : land.blocks) if (isNew || !d.blocks.contains(p)) Journal.note("dam", p);
        d.blocks = List.copyOf(land.blocks);
        d.seen = new HashSet<>();
        for (int i : way.seen()) d.seen.add(column(land.x(i), land.z(i)));
        d.open = way.end() == Detour.End.UNKNOWN;
        d.waits = way.why();
        data.setDirty();
        if (d.open) {
            watch(d);
            return null;
        }
        int home = way.end() == Detour.End.HOME ? way.path().getLast().column() : -1;
        Cut cut = new Cut(land.here, land.cx, land.cz, home < 0 ? Optional.empty() : Optional.of(land.owner[home]),
            home < 0 ? Optional.empty() : Optional.of(land.pos(home, land.bedLevel(home))));
        Set<Network.Segment> dried = below(cut, Set.of());
        Map<BlockPos, Claim> claims = DamWater.lay(land, way, p -> bedWas(level, data, p), i -> !dried.contains(land.owner[i]) || cut.wet(land.owner[i], land.x(i), land.z(i)));
        boolean first = d.end == Detour.End.UNKNOWN, stuck = way.end() == Detour.End.NONE && d.end != Detour.End.NONE;
        if (!first && d.end == way.end() && d.cut.equals(cut) && d.claims.equals(claims)) {
            watch(d);
            // (water that went without anybody taking it)
            if (d.fed) claims.forEach((p, c) -> {
                if (Watershed.loaded(level, p) && level.getBlockState(p) != c.cell.state) later(p);
            });
            return null;
        }
        Map<BlockPos, Claim> before = d.claims;
        d.end = way.end();
        d.cut = cut;
        d.claims = claims;
        watch(d);
        flow(before, claims);
        resolve(data);
        Watershed.LOG.info("Watershed: dam {}{} (planned in {} ms)", d.describe(), way.why().isEmpty() ? "" : ": " + way.why(), (System.nanoTime() - t0) / 1000000);
        if (first) {
            level.playSound(null, pos, SoundEvents.GENERIC_SPLASH, SoundSource.BLOCKS, 0.6f, 0.6f);
            level.sendParticles(ParticleTypes.SPLASH, pos.getX() + 0.5, pos.getY() + 0.3, pos.getZ() + 0.5, 30, 0.5, 0.2, 0.5, 0.1);
        }
        if (stuck && player != null) player.sendOverlayMessage(Component.translatable("message.watershed.dam.none"));
        return null;
    }

    /** The water leaves the blocks it no longer claims, the last first, and comes to those it does. */
    private static void flow(Map<BlockPos, Claim> before, Map<BlockPos, Claim> now) {
        TreeMap<Integer, List<BlockPos>> steps = new TreeMap<>();
        before.forEach((p, c) -> {
            if (!now.containsKey(p)) steps.computeIfAbsent(-1 - c.step, k -> new ArrayList<>()).add(p);
        });
        now.forEach((p, c) -> {
            if (!before.containsKey(p) || !before.get(p).cell.equals(c.cell)) steps.computeIfAbsent(c.step, k -> new ArrayList<>()).add(p);
        });
        if (!steps.isEmpty()) jobs.add(new ArrayDeque<>(steps.values()));
    }

    private static void remove(Data data, List<Dam> gone) {
        for (Dam d : gone) {
            data.dams.remove(d);
            for (BlockPos p : d.blocks) Journal.note("open", p);
            unwatch(d);
            flow(d.claims, Map.of());
            d.blocks.forEach(Dams::later);
            streams(d.dry);
        }
        data.setDirty();
        resolve(data);
    }

    /** As if they weren't dams, though they stand. */
    static void forget(Data data, List<Dam> dams) {
        for (Dam d : dams) data.forgotten.addAll(d.blocks);
        remove(data, dams);
    }

    private static void unwatch(Dam d) {
        for (long k : d.watched) watch.computeIfPresent(k, (c, ids) -> ids.remove(d.id) && ids.isEmpty() ? null : ids);
        d.watched = Set.of();
    }

    private static void watch(Dam d) {
        Set<Long> all = new HashSet<>(d.seen), round = new HashSet<>();
        for (BlockPos p : d.blocks) all.add(column(p.getX(), p.getZ()));
        for (BlockPos p : d.claims.keySet()) all.add(column(p.getX(), p.getZ()));
        for (long k : all)
            for (int dx = -1; dx <= 1; dx++)
                for (int dz = -1; dz <= 1; dz++) round.add(column(ChunkPos.getX(k) + dx, ChunkPos.getZ(k) + dz));
        if (round.equals(d.watched)) return;
        unwatch(d);
        d.watched = round;
        for (long k : round) watch.computeIfAbsent(k, c -> new HashSet<>()).add(d.id);
    }

    // --- which streams are dry -----------------------------------------------------------------------------------------

    /** Works out anew which stretches of stream have no water, and which dams therefore have none to hold. */
    private static void resolve(Data data) {
        // a dam in a stretch another one dries holds nothing and dries nothing: the water is back where the other's comes back.
        // Which those are depends on what is dry: again until it stays the same (upstream dams settle first).
        Set<Dam> fed = new HashSet<>(data.dams);
        Map<Dam, Set<Network.Segment>> dry = Map.of();
        for (int i = 0; i <= data.dams.size(); i++) {
            dry = dry(data, fed);
            Set<Dam> now = new HashSet<>();
            for (Dam d : data.dams) if (!driedByAnother(d, dry)) now.add(d);
            if (now.equals(fed)) break;
            fed = now;
        }
        for (Dam d : data.dams) {
            Set<Network.Segment> now = dry.getOrDefault(d, Set.of());
            if (!now.equals(d.dry) || !d.cut.equals(d.dried)) {
                streams(d.dry);
                streams(now);
                d.dry = now;
                d.dried = d.cut;
            }
            if (fed.contains(d) != d.fed) {
                d.fed = !d.fed;
                flow(d.fed ? Map.of() : d.claims, d.fed ? d.claims : Map.of());
            }
        }
    }

    private static boolean driedByAnother(Dam d, Map<Dam, Set<Network.Segment>> dry) {
        for (var e : dry.entrySet())
            if (e.getKey() != d && e.getValue().contains(d.cut.here) && !e.getKey().cut.wet(d.cut.here, (int) Math.floor(d.cut.x), (int) Math.floor(d.cut.z))) return true;
        return false;
    }

    /** What each of the dams dries. Below a confluence it is dry only if the other branch is: again until nothing changes. */
    private static Map<Dam, Set<Network.Segment>> dry(Data data, Set<Dam> dams) {
        Map<Dam, Set<Network.Segment>> dry = new LinkedHashMap<>();
        Set<Network.Segment> all = new HashSet<>();
        for (boolean more = true; more; ) {
            more = false;
            for (Dam d : data.dams) {
                if (d.end == Detour.End.UNKNOWN || !dams.contains(d)) continue;
                Set<Network.Segment> s = below(d.cut, all);
                if (!s.equals(dry.put(d, s))) more = true;
                for (var x : s) if (!x.equals(d.cut.last.orElse(null))) all.add(x);
            }
        }
        return dry;
    }

    /** The stream from a dam down to where the water is back, or to where a side stream that isn't dry joins. */
    private static Set<Network.Segment> below(Cut cut, Set<Network.Segment> dry) {
        Set<Network.Segment> out = new LinkedHashSet<>();
        for (Network.Segment s = cut.here; s != null && out.size() < MAX_DRY && out.add(s); ) {
            if (cut.last.isPresent() && s.equals(cut.last.get())) break;
            Network.Segment next = null;
            for (var n : segments.computeIfAbsent(ChunkPos.pack((int) Math.floor(s.x2()) >> 4, (int) Math.floor(s.z2()) >> 4),
                k -> Watershed.network.segmentsIn(ChunkPos.getX(k), ChunkPos.getZ(k)))) {
                if (n.width() < 0) continue;
                if (n.x1() == s.x2() && n.z1() == s.z2()) next = n;
                else if (n.x2() == s.x2() && n.z2() == s.z2() && !n.equals(s) && !dry.contains(n)) return out;
            }
            s = next;
        }
        return out;
    }

    /** The segments' chunks: their stream blocks are looked at again. */
    private static void streams(Collection<Network.Segment> segs) {
        for (var s : segs) {
            double r = s.reach();
            for (int a = (int) Math.floor(Math.min(s.x1(), s.x2()) - r) >> 4; a <= (int) Math.floor(Math.max(s.x1(), s.x2()) + r) >> 4; a++)
                for (int b = (int) Math.floor(Math.min(s.z1(), s.z2()) - r) >> 4; b <= (int) Math.floor(Math.max(s.z1(), s.z2()) + r) >> 4; b++)
                    streams.add(ChunkPos.pack(a, b));
        }
    }

    private static boolean dry(Data data, int x, int z) {
        Shaper.Bed b = null;
        for (Dam d : data.dams) {
            if (d.dry.isEmpty()) continue;
            if (b == null && (b = Shaper.bedAt(Watershed.network, x, z)) == null) return false;
            if (d.dry.contains(b.seg()) && !d.cut.wet(b.seg(), x, z)) return true;
        }
        return false;
    }

    // --- the ledger ----------------------------------------------------------------------------------------------------

    /** The block that was at p, where cur is now: what we left there stands for what was there before. */
    private static BlockState was(Data data, BlockPos p, BlockState cur) {
        Entry e = data.ledger.get(p);
        return e != null && ours(cur, e) ? e.was.state : cur.is(Registry.STREAM_POOL.get()) ? Blocks.AIR.defaultBlockState() : cur;
    }

    private static Optional<Bed> bedWas(ServerLevel level, Data data, BlockPos p) {
        Entry e = data.ledger.get(p);
        return e != null && ours(level.getBlockState(p), e) ? e.was.bed : Bed.at(level, p);
    }

    /** Did we leave the block that stands where e was written? Our own kinds always; where the ledger is unsure, a dried bed's ground too. */
    private static boolean ours(BlockState cur, Entry e) {
        return alike(cur, e.put.state) || ponds(cur, e) || cur.is(Registry.STREAM_POOL.get()) || cur.is(Registry.STREAM_BED.get()) || cur.is(Registry.STREAM_FALL.get())
            || e.unsure && e.was.bed.flatMap(Bed::host).filter(h -> alike(cur, h)).isPresent();
    }

    /** Did a pond stand there, as far as the ledger knows? */
    private static boolean pooled(Entry e) {
        return e.put.state.is(Registry.STREAM_POOL.get());
    }

    /** Water in a pond that isn't our block: from a bucket, kelp, or what a broken block leaves. It is the pond's, and goes with it. */
    private static boolean ponds(BlockState cur, Entry e) {
        return pooled(e) && !cur.is(Registry.STREAM_POOL.get()) && cur.getFluidState().is(FluidTags.WATER) && !cur.hasProperty(BlockStateProperties.WATERLOGGED);
    }

    /** Is the block at p one of the water's where nothing was before? Then it drops nothing. */
    static boolean made(ServerLevel level, BlockPos p) {
        if (level.dimension() != Level.OVERWORLD || Watershed.network == null) return false;
        Entry e = Data.get(level).ledger.get(p);
        return e != null && DamLand.open(e.was.state);
    }

    private static void write(Data data, Entry e) {
        data.ledger.put(e.pos, e);
        data.setDirty();
        Journal.entry(e);
    }

    private static void strike(Data data, BlockPos p) {
        if (data.ledger.remove(p) == null) return;
        data.setDirty();
        Journal.gone.put(p, null);
    }

    /** What belongs at p, where was is what was there before any dam. */
    private static Cell target(Data data, BlockPos p, Cell was) {
        for (Dam d : data.dams) {
            Claim c = d.fed ? d.claims.get(p) : null;
            if (c != null) return c.cell;
        }
        if (was.state.is(Registry.STREAM_BED.get()) && dry(data, p.getX(), p.getZ()))
            return new Cell(was.bed.flatMap(Bed::host).orElse(Blocks.DIRT.defaultBlockState()), Optional.empty());
        if (was.state.is(Registry.STREAM_FALL.get()) && dry(data, p.getX(), p.getZ())) return new Cell(Blocks.AIR.defaultBlockState(), Optional.empty());
        return was;
    }

    private static boolean ready(ServerLevel level, BlockPos p) {
        return Watershed.loaded(level, p) && StasisCompat.landRunning(level, p);
    }

    /** Brings the block at p to what belongs there, unless it is somebody's. */
    private static void bring(ServerLevel level, Data data, BlockPos p) {
        if (!ready(level, p)) {
            later(p);
            return;
        }
        Entry e = data.ledger.get(p);
        BlockState cur = level.getBlockState(p);
        Cell was = e != null ? e.was : cur.is(Registry.STREAM_POOL.get()) ? new Cell(Blocks.AIR.defaultBlockState(), Optional.empty()) : Cell.at(level, p), to = target(data, p, was);
        if (e != null && e.unsure ? Cell.at(level, p).equals(to) : e == null ? to.equals(was) && cur == was.state : to.equals(e.put) && cur == to.state) {
            if (to.equals(was)) strike(data, p);
            else if (e.unsure) write(data, new Entry(p, was, to, false));
            return;
        }
        // (running water comes back after the pond beside it: from that it would fill up and spread)
        if (to.equals(was) && DamLand.runs(to.state) && Direction.Plane.HORIZONTAL.stream().map(p::relative).anyMatch(n -> data.ledger.get(n) instanceof Entry o && !DamLand.runs(o.was.state)
            && !target(data, n, o.was).state.is(Registry.STREAM_POOL.get()) && (!Watershed.loaded(level, n) || level.getBlockState(n).is(Registry.STREAM_POOL.get())))) {
            later(p);
            return;
        }
        boolean water = e != null && ponds(cur, e);
        if (water && to.state.is(Registry.STREAM_POOL.get()) && !cur.is(Blocks.WATER)) return;   // (kelp, for as long as the pond stands)
        boolean keep = DamLand.planted(level::getBlockState, p, cur, data.placed) || (e != null ? !ours(cur, e) && !alike(cur, was.state) : !yields(cur, to.state));
        if (keep) {
            // (a fall waits under the block that replaced it)
            if (to.equals(was) && !was.state.is(Registry.STREAM_FALL.get())) strike(data, p);
            // (waterlogged by something that fell in)
            if (e != null && pooled(e) && cur.getOptionalValue(BlockStateProperties.WATERLOGGED).orElse(false))
                level.setBlock(p, cur.setValue(BlockStateProperties.WATERLOGGED, false), 2 | 16);
            return;
        }
        // (a pond's block waits for the chunks beside it: water that runs there has to be told when it goes)
        if (cur.is(Registry.STREAM_POOL.get()) && !to.state.is(Registry.STREAM_POOL.get()) && Direction.Plane.HORIZONTAL.stream().anyMatch(d -> !Watershed.loaded(level, p.relative(d)))) {
            later(p);
            return;
        }
        if (to.equals(was)) strike(data, p);
        else write(data, new Entry(p, was, to, false));
        // (no neighbour updates, as the painter; but water that ran from a bucket or beside a pond dries up)
        boolean told = water || cur.is(Registry.STREAM_POOL.get()) && Direction.Plane.HORIZONTAL.stream().map(p::relative).anyMatch(n -> Watershed.loaded(level, n) && DamLand.runs(level.getBlockState(n)));
        level.setBlock(p, to.state, told ? 3 : 2 | 16);
        if (e != null && pooled(e)) for (BlockPos pad : List.of(p, p.above()))
            if (level.getBlockState(pad).is(Blocks.LILY_PAD) && !level.getBlockState(pad).canSurvive(level, pad)) level.destroyBlock(pad, true);
        // (a pad that lay on a pond since gone)
        if (to.state.is(Blocks.LILY_PAD) && !to.state.canSurvive(level, p)) level.destroyBlock(p, true);
        to.bed.ifPresent(b -> {
            b.put(level, p);
            level.sendBlockUpdated(p, to.state, to.state, 2);   // (a bed that was there already: its new line)
        });
        // (water again under a block that was put there while it was dry)
        if (to.equals(was) && to.state.is(Registry.STREAM_BED.get()) && DamLand.blocks(level, p.above()) && data.dams.stream().noneMatch(d -> d.blocks.contains(p.above())))
            placed.add(new Placed(p.above(), null, "nobody", false));
    }

    /** May the water have this block, which it never had before? */
    private static boolean yields(BlockState cur, BlockState to) {
        if (to.is(Registry.STREAM_BED.get())) return cur.is(Registry.STREAM_BED.get()) || DamLand.natural(cur) || DamLand.open(cur) && !cur.is(Registry.LETS_THROUGH);
        return DamLand.open(cur) && !cur.is(Registry.LETS_THROUGH) || cur.is(Registry.STREAM_BED.get());
    }

    /** The block expected there, give or take what grows by itself: grass on dirt, a plant or snow in the open. */
    private static boolean alike(BlockState is, BlockState expected) {
        if (is.is(expected.getBlock())) return true;
        if (DamLand.open(is) && DamLand.open(expected))
            return !is.is(Registry.STREAM_FALL.get()) && !is.is(Registry.STREAM_POOL.get()) && !is.is(Registry.LETS_THROUGH);
        return DamLand.earth(is) && DamLand.earth(expected);
    }

    // --- commands ------------------------------------------------------------------------------------------------------

    /** /watershed dam X Y Z: as if a player had just placed the block that stands there. */
    static LiteralArgumentBuilder<CommandSourceStack> damCommand() {
        return Commands.literal("dam").then(Commands.argument("pos", BlockPosArgument.blockPos()).executes(c -> {
            BlockPos p = BlockPosArgument.getLoadedBlockPos(c, "pos");
            ServerLevel level = c.getSource().getLevel();
            if (Watershed.network == null || level.dimension() != Level.OVERWORLD || !Config.DAMS.get()) {
                c.getSource().sendFailure(Component.literal("No streams here, or dams are off."));
                return 0;
            }
            String no = place(level, p, c.getSource().getTextName());
            if (no != null) {
                c.getSource().sendFailure(Component.literal(no));
                return 0;
            }
            c.getSource().sendSuccess(() -> Component.literal("The stream is dammed: "
                + Data.get(level).dams.stream().filter(d -> d.blocks.contains(p)).map(Dam::describe).findFirst().orElse("?")), true);
            return 1;
        }));
    }

    /** As if the block at p had just been placed. Null, or why it is no dam. */
    static String place(ServerLevel level, BlockPos p, String by) {
        Data data = Data.get(level);
        data.forgotten.remove(p);
        if (DamLand.natural(level.getBlockState(p))) somebodys(data, p.immutable());
        return plan(level, data, null, p, by, null);
    }

    /** Is no water on its way, and nothing to plan? */
    static boolean settled() {
        return placed.isEmpty() && changed.isEmpty() && jobs.isEmpty();
    }

    /** /watershed dams, and /watershed dams forget ID. */
    static LiteralArgumentBuilder<CommandSourceStack> listCommand() {
        return Commands.literal("dams").executes(c -> {
            var all = Data.get(c.getSource().getServer().overworld());
            c.getSource().sendSuccess(() -> Component.literal(all.dams.isEmpty() && all.ledger.isEmpty() ? "No stream is dammed."
                : String.join("\n", all.dams.stream().map(Dam::describe).toList()) + "\n" + all.ledger.size() + " blocks changed in all, "
                    + all.ledger.keySet().stream().filter(p -> !ready(c.getSource().getServer().overworld(), p)).count() + " of them where time stands still or nobody is" + (settled() ? "." : "; water is moving.")), false);
            return all.dams.size();
        }).then(Commands.literal("forget").then(Commands.argument("id", IntegerArgumentType.integer(1)).executes(c -> {
            Data data = Data.get(c.getSource().getServer().overworld());
            int id = IntegerArgumentType.getInteger(c, "id");
            for (Dam d : List.copyOf(data.dams))
                if (d.id == id) {
                    forget(data, List.of(d));
                    c.getSource().sendSuccess(() -> Component.literal("Dam #" + id + " is forgotten: the stream runs as if it weren't there."), true);
                    return 1;
                }
            c.getSource().sendFailure(Component.literal("No dam #" + id + "."));
            return 0;
        })));
    }

    // --- the journal ---------------------------------------------------------------------------------------------------

    /**
     * What the water does, written down before a chunk with it can be saved: chunks are saved within seconds, the ledger with
     * the world every few minutes. The saved data knows how many lines it has in it; those after them are what a crash lost.
     */
    private static final class Journal {
        static long id;
        static int written;
        private record Line(String what, BlockPos pos, Cell was, boolean pool) {
        }

        /** Not written yet. */
        private static final List<Line> lines = new ArrayList<>();
        private static boolean ready;
        /** Blocks as they were again, and since when: told only once the chunk is saved with them, or a crash would bring the water back for good. */
        private static final Map<BlockPos, Long> gone = new LinkedHashMap<>();
        private static final int SAVED = 1200;

        private static Path file() {
            return Watershed.dir.resolve("dams-journal.txt");
        }

        static void entry(Entry e) {
            gone.remove(e.pos);
            lines.add(new Line("was", e.pos, e.was, pooled(e)));
        }

        /** what: gone (as it was again), dam, or open (no dam any more); was, with the cell, is an entry's. */
        static void note(String what, BlockPos p) {
            lines.add(new Line(what, p, null, false));
        }

        private static RegistryOps<JsonElement> ops;

        /** Brings the data up to the journal's end, and starts a new one if it lacked nothing. */
        static void open(ServerLevel level, Data data) {
            ops = RegistryOps.create(JsonOps.INSTANCE, level.registryAccess());
            ready = true;
            id = 0;
            written = 0;
            List<String> all = List.of();
            try {
                if (Files.exists(file())) all = Files.readAllLines(file(), StandardCharsets.ISO_8859_1);
                if (!all.isEmpty()) id = Long.parseLong(all.getFirst());
            } catch (IOException | NumberFormatException ex) {
                Watershed.LOG.warn("Watershed: dams-journal.txt", ex);
            }
            int from = id != 0 && id == data.journal ? data.journaled : 0;
            written = Math.max(0, all.size() - 1);
            for (int i = from + 1; i < all.size(); i++) {
                try {
                    replay(data, JsonParser.parseString(all.get(i)).getAsJsonObject());
                } catch (RuntimeException torn) {
                    Watershed.LOG.warn("Watershed: dams-journal.txt: skipping a bad line");
                }
            }
            try {
                if (written > from) {
                    Watershed.LOG.info("Watershed: {} lines of dams-journal.txt were newer than the world's save", written - from);
                    byte[] raw = Files.readAllBytes(file());
                    if (raw[raw.length - 1] != '\n') Files.writeString(file(), "\n", StandardOpenOption.APPEND);   // (the last is torn)
                } else {
                    id = System.currentTimeMillis();
                    written = 0;
                    Files.writeString(file(), id + "\n");
                }
            } catch (IOException ex) {
                Watershed.LOG.warn("Watershed: dams-journal.txt", ex);
            }
            data.setDirty();
        }

        private static void replay(Data data, JsonObject o) {
            if (o.has("was")) {
                BlockPos p = BlockPos.of(o.get("was").getAsLong());
                Cell was = Cell.CODEC.parse(ops, o.get("cell")).getOrThrow();
                // (the world may be from before the last line: water, if any line said so)
                Entry e = data.ledger.get(p);
                boolean pool = o.has("pool") || e != null && pooled(e);
                data.ledger.put(p, new Entry(p, was, pool ? new Cell(Registry.STREAM_POOL.get().defaultBlockState(), Optional.empty()) : was, true));
            } else if (o.has("gone")) data.ledger.remove(BlockPos.of(o.get("gone").getAsLong()));
            else if (o.has("dam")) data.lost.add(BlockPos.of(o.get("dam").getAsLong()));
            else if (o.has("open")) {
                BlockPos p = BlockPos.of(o.get("open").getAsLong());
                data.lost.remove(p);
                data.dams.removeIf(d -> d.blocks.contains(p));
            }
        }

        static void flush(long t) {
            if (!ready) return;
            gone.replaceAll((p, since) -> since == null ? t : since);
            for (var it = gone.entrySet().iterator(); it.hasNext(); ) {
                var e = it.next();
                if (t - e.getValue() < SAVED) break;   // (the oldest first)
                it.remove();
                note("gone", e.getKey());
            }
            if (lines.isEmpty()) return;
            StringBuilder b = new StringBuilder();
            for (Line l : lines) {
                JsonObject o = new JsonObject();
                o.addProperty(l.what, l.pos.asLong());
                if (l.was != null) o.add("cell", Cell.CODEC.encodeStart(ops, l.was).getOrThrow());
                if (l.pool) o.addProperty("pool", true);
                b.append(o).append('\n');
            }
            try {
                Files.writeString(file(), b, StandardCharsets.ISO_8859_1, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                written += lines.size();
            } catch (IOException ex) {
                Watershed.LOG.warn("Watershed: dams-journal.txt", ex);
            }
            lines.clear();
        }

        static void close() {
            lines.clear();
            gone.clear();
            ready = false;
        }
    }
}
