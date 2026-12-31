package org.erisia.watershed;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.erisia.watershed.core.Detour;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Streams that go round a dam (jrddunbr; design on board #27, not approved for the pack yet). A player blocks a stream's
 * whole width; the water finds its way (core.Detour) over the real ground back into its own bed further down, or nothing
 * changes. The new bed is laid block by block while the old one dries behind it; when the dam goes, every block goes back.
 * Only blocks in the world change: network.bin stays as computed.
 */
final class Diversions {
    /** Blocks on a stream that let it through (Trainmod's culverts). */
    static final TagKey<Block> LETS_THROUGH = TagKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath(Watershed.MODID, "lets_streams_through"));
    static final double MAX_WIDTH = 2.5;
    /** Ticks per step (vanilla water's pace), and between looks at the dams. */
    static final int PACE = 5, LOOK = 20;
    /** The window searched: SIZE columns square round the dam. */
    static final int HALF = 56, SIZE = 2 * HALF;

    private Diversions() {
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
            float[] a = new float[pieces.size()];
            for (int k = 0; k < a.length; k++) a[k] = pieces.get(k);
            e.set(host.orElse(null), a);
            e.setSpeed(speed);
        }
    }

    /** One block changed, as it was and as it becomes. step: the blocks of one step change together. */
    record Change(BlockPos pos, int step, BlockState was, Optional<Bed> wasBed, BlockState now, Optional<Bed> nowBed) {
        static final Codec<Change> CODEC = RecordCodecBuilder.create(i -> i.group(
            BlockPos.CODEC.fieldOf("pos").forGetter(Change::pos),
            Codec.INT.fieldOf("step").forGetter(Change::step),
            BlockState.CODEC.fieldOf("was").forGetter(Change::was),
            Bed.CODEC.optionalFieldOf("was_bed").forGetter(Change::wasBed),
            BlockState.CODEC.fieldOf("now").forGetter(Change::now),
            Bed.CODEC.optionalFieldOf("now_bed").forGetter(Change::nowBed)).apply(i, Change::new));
    }

    static final class Diversion {
        static final Codec<Diversion> CODEC = RecordCodecBuilder.create(i -> i.group(
            Codec.INT.fieldOf("id").forGetter(d -> d.id),
            Codec.STRING.fieldOf("by").forGetter(d -> d.by),
            Codec.LONG.fieldOf("time").forGetter(d -> d.time),
            BlockPos.CODEC.listOf().fieldOf("dam").forGetter(d -> d.dam),
            Change.CODEC.listOf().fieldOf("changes").forGetter(d -> d.changes),
            Codec.INT.fieldOf("done").forGetter(d -> d.done),
            Codec.INT.listOf().fieldOf("left").forGetter(d -> new ArrayList<>(d.left)),
            Codec.BOOL.fieldOf("undoing").forGetter(d -> d.undoing)).apply(i, Diversion::new));

        final int id;
        final String by;
        final long time;
        final List<BlockPos> dam;
        final List<Change> changes;
        /** Changes made so far, from the first; an undo counts back. */
        int done;
        /** Changes never made (somebody had built there), by number. */
        final Set<Integer> left;
        boolean undoing;

        Diversion(int id, String by, long time, List<BlockPos> dam, List<Change> changes, int done, List<Integer> left, boolean undoing) {
            this.id = id;
            this.by = by;
            this.time = time;
            this.dam = dam;
            this.changes = changes;
            this.done = done;
            this.left = new HashSet<>(left);
            this.undoing = undoing;
        }

        String describe() {
            BlockPos p = dam.getFirst();
            return "#" + id + " at " + p.toShortString() + " by " + by + ": " + (undoing ? "going back" : done < changes.size() ? "under way" : "done")
                + ", " + done + " of " + changes.size() + " blocks" + (left.isEmpty() ? "" : ", " + left.size() + " left alone");
        }
    }

    static final class Data extends SavedData {
        static final Codec<Data> CODEC = RecordCodecBuilder.create(i -> i.group(
            Codec.INT.fieldOf("next").forGetter(d -> d.next),
            Diversion.CODEC.listOf().fieldOf("diversions").forGetter(d -> d.all)).apply(i, Data::new));
        static final SavedDataType<Data> TYPE = new SavedDataType<>(Identifier.fromNamespaceAndPath(Watershed.MODID, "diversions"), Data::new, CODEC);

        int next = 1;
        final List<Diversion> all;

        Data() {
            all = new ArrayList<>();
        }

        Data(int next, List<Diversion> all) {
            this.next = next;
            this.all = new ArrayList<>(all);
        }

        static Data get(ServerLevel level) {
            return level.getDataStorage().computeIfAbsent(TYPE);
        }
    }

    // --- events --------------------------------------------------------------------------------------------------------

    private record Placed(BlockPos pos, java.util.UUID player, String name) {
    }

    /** Blocks just placed on or in a stream, looked at after the event (it may still be cancelled). */
    private static final ArrayDeque<Placed> placed = new ArrayDeque<>();

    static void register() {
        NeoForge.EVENT_BUS.addListener(BlockEvent.EntityPlaceEvent.class, e -> {
            if (Watershed.network == null || !(e.getLevel() instanceof ServerLevel sl) || sl.dimension() != Level.OVERWORLD) return;
            var who = e.getEntity();
            if (e instanceof BlockEvent.EntityMultiPlaceEvent m)
                for (var s : m.getReplacedBlockSnapshots()) note(sl, s.getPos(), who);
            else note(sl, e.getPos(), who);
        });
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> tick(e.getServer().overworld()));
        NeoForge.EVENT_BUS.addListener(ServerStoppedEvent.class, e -> {
            placed.clear();
            told.clear();
        });
    }

    private static void note(ServerLevel level, BlockPos p, net.minecraft.world.entity.Entity who) {
        if (placed.size() < 256 && Shaper.bedAt(Watershed.network, p.getX(), p.getZ()) != null)
            placed.add(new Placed(p.immutable(), who == null ? null : who.getUUID(), who == null ? "nobody" : who.getName().getString()));
    }

    private static void tick(ServerLevel level) {
        if (Watershed.network == null) return;
        Placed p = placed.poll();
        if (p != null && Watershed.loaded(level, p.pos)) {
            try {
                dam(level, p.pos, p.name, p.player == null ? null : level.getServer().getPlayerList().getPlayer(p.player));
            } catch (RuntimeException ex) {
                Watershed.LOG.error("Watershed: the dam at {} failed", p.pos, ex);
            }
        }
        long t = level.getServer().getTickCount();
        if (t % PACE != 0) return;
        Data data = Data.get(level);
        for (var it = data.all.iterator(); it.hasNext(); ) {
            Diversion d = it.next();
            if (!d.undoing && t % LOOK == 0 && broken(level, d)) {
                d.undoing = true;
                data.setDirty();
            }
            if (d.undoing ? d.done > 0 : d.done < d.changes.size()) {
                if (step(level, d)) data.setDirty();
            } else if (d.undoing) {
                it.remove();
                data.setDirty();
                long off = d.changes.stream().filter(c -> !d.dam.contains(c.pos) && Watershed.loaded(level, c.pos) && !(level.getBlockState(c.pos) == c.was
                    && Bed.at(level, c.pos).equals(c.wasBed))).count();
                Watershed.LOG.info("Watershed: diversion #{} is undone; {} of {} blocks aren't as they were (the dam's own not counted)", d.id, off, d.changes.size());
                // (what is left of a broken dam may still block the stream; one undone by command stays undone)
                if (broken(level, d)) for (BlockPos q : d.dam)
                    if (Watershed.loaded(level, q) && blocks(level, q)) {
                        placed.add(new Placed(q, null, d.by));
                        break;
                    }
            }
        }
    }

    // --- the dam -------------------------------------------------------------------------------------------------------

    /** Does the block at p hold a stream back: as wide as the block, at least half high, and not tagged as a culvert? */
    static boolean blocks(ServerLevel level, BlockPos p) {
        BlockState s = level.getBlockState(p);
        if (s.isAir() || s.is(LETS_THROUGH) || s.is(Registry.STREAM_BED.get())) return false;
        var c = s.getCollisionShape(level, p);
        return !c.isEmpty() && c.min(Direction.Axis.X) <= 0 && c.max(Direction.Axis.X) >= 1 && c.min(Direction.Axis.Z) <= 0
            && c.max(Direction.Axis.Z) >= 1 && c.min(Direction.Axis.Y) <= 0.5 && c.max(Direction.Axis.Y) >= 0.5;
    }

    private static boolean broken(ServerLevel level, Diversion d) {
        for (BlockPos p : d.dam) {
            if (!Watershed.loaded(level, p) || !StasisCompat.landRunning(level, p)) continue;
            // (a dam the water runs over holds a bed of ours)
            if (!blocks(level, p) && !level.getBlockState(p).is(Registry.STREAM_BED.get())) return true;
        }
        return false;
    }

    /** The streams round a dam, column by column (z * SIZE + x). */
    private static final class Window implements Detour.Land {
        static final int UNREAD = Integer.MIN_VALUE;
        final ServerLevel level;
        final int ox, oz;
        final Network.Segment[] owner = new Network.Segment[SIZE * SIZE];
        final int[] ground = new int[SIZE * SIZE], bedY = new int[SIZE * SIZE];
        final Set<Network.Segment> segs = new LinkedHashSet<>();
        final Map<Long, List<Network.Segment>> starts = new HashMap<>(), ends = new HashMap<>();
        Set<Network.Segment> up = Set.of(), down = Set.of();
        Network.Segment here;
        final Set<Integer> dam = new LinkedHashSet<>();
        double cx, cz, fx, fz;

        Window(ServerLevel level, int x, int z) {
            this.level = level;
            ox = x - HALF;
            oz = z - HALF;
            Arrays.fill(ground, UNREAD);
            Arrays.fill(bedY, UNREAD);
            for (int a = ox >> 4; a <= ox + SIZE - 1 >> 4; a++)
                for (int b = oz >> 4; b <= oz + SIZE - 1 >> 4; b++)
                    for (var s : Watershed.network.segmentsIn(a, b)) if (s.width() >= 0 && !Float.isNaN(s.y())) segs.add(s);
            double[] best = new double[SIZE * SIZE];
            Arrays.fill(best, Double.MAX_VALUE);
            for (var s : segs) {   // (as Shaper.bedAt)
                starts.computeIfAbsent(end(s.x1(), s.z1()), k -> new ArrayList<>()).add(s);
                ends.computeIfAbsent(end(s.x2(), s.z2()), k -> new ArrayList<>()).add(s);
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

        static long end(float x, float z) {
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

        static Set<Network.Segment> walk(Network.Segment from, java.util.function.Function<Network.Segment, List<Network.Segment>> next) {
            Set<Network.Segment> seen = new HashSet<>(Set.of(from));
            ArrayDeque<Network.Segment> q = new ArrayDeque<>(seen);
            while (!q.isEmpty())
                for (var n : next.apply(q.poll())) if (seen.add(n)) q.add(n);
            return seen;
        }

        List<Network.Segment> after(Network.Segment s) {
            return starts.getOrDefault(end(s.x2(), s.z2()), List.of());
        }

        List<Network.Segment> into(Network.Segment s) {
            return ends.getOrDefault(end(s.x2(), s.z2()), List.of());
        }

        /** The level of the network's bed in column i as it is in the world, or WALL where there is none. */
        int bedLevel(int i) {
            if (bedY[i] != UNREAD) return bedY[i];
            int r = Detour.WALL, x = x(i), z = z(i);
            if (owner[i] != null && Watershed.loaded(level, x >> 4, z >> 4))
                for (int y = (int) owner[i].y() + 3; y >= (int) owner[i].y() - 1; y--)
                    if (level.getBlockState(new BlockPos(x, y, z)).is(Registry.STREAM_BED.get())) {
                        r = y;
                        break;
                    }
            return bedY[i] = r;
        }

        boolean ours(int i) {
            return owner[i] != null && (up.contains(owner[i]) || down.contains(owner[i])) && bedLevel(i) != Detour.WALL;
        }

        /** How far column i lies down the stream from the dam. */
        double forward(int i) {
            return (x(i) + 0.5 - cx) * fx + (z(i) + 0.5 - cz) * fz;
        }

        double away(int i) {
            return Math.hypot(x(i) + 0.5 - cx, z(i) + 0.5 - cz);
        }

        boolean above(int i) {
            return ours(i) && !dam.contains(i) && up.contains(owner[i]) && forward(i) < 0;
        }

        @Override
        public boolean goal(int i) {
            return ours(i) && !dam.contains(i) && down.contains(owner[i]) && (forward(i) > 0 || owner[i] != here && away(i) > 12);
        }

        @Override
        public boolean bed(int i) {
            return owner[i] != null;
        }

        @Override
        public int ground(int i) {
            return ground[i] != UNREAD ? ground[i] : (ground[i] = read(i));
        }

        private int read(int i) {
            int x = x(i), z = z(i);
            LevelChunk c = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
            if (c == null) return Detour.WALL;
            if (!dam.contains(i) && bedLevel(i) != Detour.WALL) return ours(i) ? bedLevel(i) : Detour.WALL;
            int y = c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
            BlockPos p = new BlockPos(x, y, z);
            float lake = Watershed.network.lakeLevel(x, z);
            if (!Float.isNaN(lake) && y < lake || Lakes.active() && Lakes.lakeAt(x, z) >= 0) return Detour.WALL;
            return soil(level, p) && open(level.getBlockState(p.above())) && StasisCompat.landRunning(level, p) ? y : Detour.WALL;
        }

        @Override
        public boolean solid(int i, int y0, int y1) {
            for (int y = y0; y <= y1; y++) {
                BlockPos p = new BlockPos(x(i), y, z(i));
                BlockState s = level.getBlockState(p);
                if (!s.is(Registry.STREAM_BED.get()) && !s.isCollisionShapeFullBlock(level, p)) return false;
            }
            return true;
        }

        /** Does the water get from above the dam to below it through the stream's own columns, but for those shut? */
        boolean flows(Set<Integer> shut) {
            ArrayDeque<Integer> q = new ArrayDeque<>();
            Set<Integer> seen = new HashSet<>();
            for (int i = 0; i < owner.length; i++) if (owner[i] != null && above(i) && away(i) < 8 && seen.add(i)) q.add(i);
            while (!q.isEmpty()) {
                int i = q.poll();
                if (goal(i)) return true;
                if (away(i) > 12) continue;
                for (int n : new int[]{i + 1, i - 1, i + SIZE, i - SIZE}) if (!shut.contains(n) && ours(n) && seen.add(n)) q.add(n);
            }
            return false;
        }
    }

    /** Natural full ground a bed can be cut into. */
    static boolean soil(ServerLevel level, BlockPos p) {
        BlockState s = level.getBlockState(p);
        return Watershed.naturalBlock(s) && !s.is(BlockTags.LOGS) && !s.is(BlockTags.LEAVES) && !s.hasBlockEntity() && s.getFluidState().isEmpty()
            && s.isCollisionShapeFullBlock(level, p);
    }

    /** Nothing there, or a wild plant or thin snow. */
    static boolean open(BlockState s) {
        return s.isAir() || Watershed.clearable(s) && s.getFluidState().isEmpty() && !s.hasBlockEntity() && !s.is(BlockTags.CROPS);
    }

    /** The block in column i standing in the stream: on its bed, or as high as the placed one (at y0) where water falls into
     *  the column; null if none. (Other heights are the land's own: a cliff beside a fall.) */
    private static BlockPos obstacle(ServerLevel level, Window w, int i, int y0) {
        int y = w.bedLevel(i), x = w.x(i), z = w.z(i), top = y + 1;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            int n = w.at(x + d.getStepX(), z + d.getStepZ());
            if (w.owner[n] != null && w.bedLevel(n) != Detour.WALL) top = Math.max(top, w.bedLevel(n));
        }
        BlockPos on = new BlockPos(x, y + 1, z);
        if (blocks(level, on)) return on;
        return y0 > y && y0 <= top && blocks(level, on.atY(y0)) ? on.atY(y0) : null;
    }

    /** A block stands at pos: if it (with those beside it) shuts a stream's whole width, turn the stream. Says what it did. */
    static String dam(ServerLevel level, BlockPos pos, String by, ServerPlayer player) {
        int px = pos.getX(), pz = pos.getZ();
        long t0 = System.nanoTime();
        if (!blocks(level, pos)) return "That block doesn't hold water back.";
        if (!StasisCompat.landRunning(level, pos)) return "Time stands still there.";
        Window w = new Window(level, px, pz);
        int at = w.at(px, pz);
        if (w.owner[at] == null || w.bedLevel(at) == Detour.WALL) return "No stream there.";
        w.here = w.owner[at];
        w.up = Window.walk(w.here, s -> w.ends.getOrDefault(Window.end(s.x1(), s.z1()), List.of()));
        w.down = Window.walk(w.here, w::after);
        double l = Math.max(1e-6, Math.hypot(w.here.x2() - w.here.x1(), w.here.z2() - w.here.z1()));
        w.fx = (w.here.x2() - w.here.x1()) / l;
        w.fz = (w.here.z2() - w.here.z1()) / l;
        // the dam: this column and the blocked ones beside it
        List<BlockPos> dam = new ArrayList<>();
        ArrayDeque<Integer> q = new ArrayDeque<>(List.of(at));
        w.dam.add(at);
        while (!q.isEmpty()) {
            int i = q.poll();
            BlockPos p = obstacle(level, w, i, pos.getY());
            if (p == null) return "That block isn't in the water.";
            dam.add(p);
            for (int dx = -1; dx <= 1; dx++)
                for (int dz = -1; dz <= 1; dz++) {
                    int n = i + dz * SIZE + dx;
                    if (Math.abs(w.x(n) - px) <= 6 && Math.abs(w.z(n) - pz) <= 6 && !w.dam.contains(n) && w.ours(n) && obstacle(level, w, n, pos.getY()) != null) {
                        w.dam.add(n);
                        q.add(n);
                    }
                }
        }
        for (int i : w.dam) {
            w.cx += (w.x(i) + 0.5) / w.dam.size();
            w.cz += (w.z(i) + 0.5) / w.dam.size();
        }
        if (w.flows(w.dam)) return "The stream still gets past.";
        if (!w.flows(Set.of())) return "The stream was already cut here.";
        if (w.here.width() > MAX_WIDTH) return refuse(level, pos, player, "wide");
        int start = -1;
        for (int i = 0; i < w.owner.length; i++)
            if (w.owner[i] != null && w.above(i) && (start < 0 || w.away(i) < w.away(start))) start = i;
        if (start < 0) return "No stream above the dam.";
        Detour.Way way = Detour.find(w, SIZE, start, w.bedLevel(at));
        if (way.end() != Detour.End.HOME) return refuse(level, pos, player, way.end() == Detour.End.POOL_TOO_BIG ? "pool" : "none");
        List<Change> changes = plan(level, w, way);
        Data data = Data.get(level);
        Diversion d = new Diversion(data.next++, by, level.getGameTime(), dam, changes, 0, List.of(), false);
        data.all.add(d);
        data.setDirty();
        level.playSound(null, pos, SoundEvents.GENERIC_SPLASH, SoundSource.BLOCKS, 0.6f, 0.6f);
        level.sendParticles(ParticleTypes.SPLASH, px + 0.5, pos.getY() + 0.3, pz + 0.5, 30, 0.5, 0.2, 0.5, 0.1);
        Watershed.LOG.info("Watershed: diversion {} ({} columns, {} under a pool, planned in {} ms)", d.describe(), way.path().length,
            way.pool().size(), (System.nanoTime() - t0) / 1000000);
        return "The stream turns: diversion #" + d.id + ", " + (way.path().length - 2) + " columns, " + way.pool().size() + " under a pool, "
            + changes.size() + " blocks.";
    }

    /** When each player was last told why nothing happens: once in 10 s, not at every block of a wall. */
    private static final Map<java.util.UUID, Long> told = new HashMap<>();

    private static String refuse(ServerLevel level, BlockPos pos, ServerPlayer player, String why) {
        String said = "Nothing changes: " + why + ".";
        if (player != null) {
            long now = level.getServer().getTickCount();
            Long before = told.get(player.getUUID());
            if (before != null && now - before < 200) return said;
            told.put(player.getUUID(), now);
        }
        Component c = Component.translatable("message.watershed.dam." + why);
        level.playSound(null, pos, SoundEvents.GRAVEL_PLACE, SoundSource.BLOCKS, 0.8f, 0.5f);
        if (player != null) player.sendOverlayMessage(c);
        return said;
    }

    // --- the plan ------------------------------------------------------------------------------------------------------

    /** Changes by position while planning: a later change of the same block builds on the earlier one. */
    private static final class Plan {
        final ServerLevel level;
        final Map<BlockPos, Change> by = new LinkedHashMap<>();
        int step;

        Plan(ServerLevel level) {
            this.level = level;
        }

        BlockState state(BlockPos p) {
            Change c = by.get(p);
            return c != null ? c.now : level.getBlockState(p);
        }

        Optional<Bed> bed(BlockPos p) {
            Change c = by.get(p);
            return c != null ? c.nowBed : Bed.at(level, p);
        }

        void set(BlockPos p, BlockState now, Bed bed) {
            Change c = by.get(p);
            by.put(p, new Change(p, c != null ? c.step : step, c != null ? c.was : level.getBlockState(p), c != null ? c.wasBed : Bed.at(level, p),
                now, Optional.ofNullable(bed)));
        }

        /** The plant at p goes, both halves. */
        void clear(BlockPos p) {
            BlockState s = state(p);
            if (s.isAir() || !open(s)) return;
            set(p, Blocks.AIR.defaultBlockState(), null);
            if (s.getBlock() instanceof DoublePlantBlock) {
                BlockPos o = s.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.LOWER ? p.above() : p.below();
                if (state(o).is(s.getBlock())) set(o, Blocks.AIR.defaultBlockState(), null);
            }
        }
    }

    private static List<Change> plan(ServerLevel level, Window w, Detour.Way way) {
        Plan p = new Plan(level);
        int[] path = way.path();
        // the pool fills first, nearest the dam first
        List<Integer> pool = new ArrayList<>(way.pool().keySet());
        pool.sort(java.util.Comparator.comparingDouble(w::away));
        for (int i : pool) {
            int g = w.ground(i), lv = way.pool().get(i);
            for (int y = g + 1; y <= lv; y++) {
                BlockPos b = new BlockPos(w.x(i), y, w.z(i));
                if (!open(p.state(b))) break;
                p.clear(b);
                p.set(b, Registry.STREAM_POOL.get().defaultBlockState().setValue(StreamPoolBlock.TOP, y == lv), null);
            }
            p.clear(new BlockPos(w.x(i), lv + 1, w.z(i)));
            p.step++;
        }
        float width = Math.min(1, w.here.width());
        List<Integer> dry = dry(w, path);
        int dried = 0;
        for (int k = 0; k < path.length; k++) {
            int i = path[k], x = w.x(i), z = w.z(i), g = w.ground(i), lv = way.level(i, g);
            Direction in = k == 0 ? null : side(w, i, path[k - 1]), out = k == path.length - 1 ? null : side(w, i, path[k + 1]);
            int from = k == 0 ? lv : way.level(path[k - 1], w.ground(path[k - 1]));
            List<Float> piece = piece(in, out, width);
            BlockPos b = new BlockPos(x, g, z);
            if (lv == g) {   // (else it lies under the pool)
                boolean falls = from > g;
                Optional<Bed> old = p.bed(b);
                if (p.state(b).is(Registry.STREAM_BED.get()) && old.isPresent()) {
                    List<Float> all = new ArrayList<>(old.get().pieces);
                    // (from the old water itself: a column the stream only grazes has none in its middle)
                    float[] c = onto(all);
                    if (in != null) all.addAll(line(edge(in), c, width));
                    if (out != null) all.addAll(line(c, edge(out), width));
                    p.set(b, p.state(b), new Bed(old.get().host, all, falls ? 2 : old.get().speed));
                } else {
                    BlockState host = p.state(b);
                    if (from - g >= 2 || Shaper.rocky(host) || host.is(BlockTags.SNOW) || host.is(BlockTags.ICE)) host = Blocks.GRAVEL.defaultBlockState();
                    p.clear(b.above());
                    p.set(b, Registry.STREAM_BED.get().defaultBlockState(), new Bed(Optional.of(host), piece, falls ? 2 : 1));
                }
                for (int y = g + 1; y <= from && open(p.state(b.atY(y))); y++) {
                    BlockPos f = b.atY(y);
                    if (p.state(f).is(Registry.STREAM_FALL.get())) continue;
                    p.clear(f);
                    p.set(f, Registry.STREAM_FALL.get().defaultBlockState().setValue(StreamFallBlock.FACING, in).setValue(StreamFallBlock.TOP, y == from),
                        new Bed(Optional.empty(), piece, 1));
                }
            }
            if (k > 0 && dried < dry.size()) dry(p, w, dry.get(dried++));
            p.step++;
        }
        while (dried < dry.size()) {
            dry(p, w, dry.get(dried++));
            p.step++;
        }
        List<Change> all = new ArrayList<>(p.by.values());
        all.sort(java.util.Comparator.comparingInt(Change::step));
        return all;
    }

    private static Direction side(Window w, int i, int n) {
        return n == i + 1 ? Direction.EAST : n == i - 1 ? Direction.WEST : n == i + SIZE ? Direction.SOUTH : Direction.NORTH;
    }

    /** The stream's line through a new block, from the middle of one side to the middle of another. */
    private static List<Float> piece(Direction in, Direction out, float width) {
        return line(in == null ? new float[]{0.5f, 0.5f} : edge(in), out == null ? new float[]{0.5f, 0.5f} : edge(out), width);
    }

    private static float[] edge(Direction d) {
        return new float[]{0.5f + d.getStepX() * 0.5f, 0.5f + d.getStepZ() * 0.5f};
    }

    private static List<Float> line(float[] a, float[] b, float width) {
        return List.of(a[0], a[1], b[0], b[1], width);
    }

    /** The point of a bed's lines nearest the block's middle, kept in the block. */
    private static float[] onto(List<Float> p) {
        float[] best = {0.5f, 0.5f};
        double bd = Double.MAX_VALUE;
        for (int i = 0; i + 4 < p.size(); i += 5) {
            double x = p.get(i), z = p.get(i + 1), dx = p.get(i + 2) - x, dz = p.get(i + 3) - z, l2 = dx * dx + dz * dz;
            double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((0.5 - x) * dx + (0.5 - z) * dz) / l2));
            double a = Math.max(0, Math.min(1, x + t * dx)), b = Math.max(0, Math.min(1, z + t * dz)), d = Math.hypot(a - 0.5, b - 0.5);
            if (d < bd) {
                bd = d;
                best = new float[]{(float) a, (float) b};
            }
        }
        return best;
    }

    /** The old bed's columns that dry, nearest the dam first: down to where the water comes back or a side stream joins. */
    private static List<Integer> dry(Window w, int[] path) {
        int home = path[path.length - 1];
        Set<Network.Segment> chain = new LinkedHashSet<>();
        Network.Segment s = w.here, last = w.owner[home];
        while (s != null && chain.add(s) && s != last && w.into(s).size() == 1) {
            var n = w.after(s);
            s = n.isEmpty() ? null : n.getFirst();
        }
        Set<Integer> keep = new HashSet<>();
        for (int i : path) keep.add(i);
        boolean whole = chain.contains(last);
        double dx = last.x2() - last.x1(), dz = last.z2() - last.z1();
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < w.owner.length; i++) {
            if (w.owner[i] == null || !chain.contains(w.owner[i]) || w.dam.contains(i) || keep.contains(i) || !w.ours(i) || w.owner[i] == w.here && w.forward(i) <= 0)
                continue;
            // (level with the home column across the stream, or past it: wet)
            if (whole && (w.x(i) - w.x(home)) * dx + (w.z(i) - w.z(home)) * dz >= 0 && Math.hypot(w.x(i) - w.x(home), w.z(i) - w.z(home)) <= 3) continue;
            out.add(i);
        }
        out.sort(java.util.Comparator.comparingDouble(w::away));
        return out;
    }

    private static void dry(Plan p, Window w, int i) {
        BlockPos b = new BlockPos(w.x(i), w.bedLevel(i), w.z(i));
        Optional<Bed> bed = p.bed(b);
        if (!p.state(b).is(Registry.STREAM_BED.get()) || bed.isEmpty()) return;
        p.set(b, bed.get().host.orElse(Blocks.DIRT.defaultBlockState()), null);
        for (BlockPos f = b.above(); p.state(f).is(Registry.STREAM_FALL.get()); f = f.above()) p.set(f, Blocks.AIR.defaultBlockState(), null);
    }

    // --- laying it, and taking it back ---------------------------------------------------------------------------------

    /** The next step, or while undoing the last one back. False if it has to wait (not loaded, or time stands still). */
    private static boolean step(ServerLevel level, Diversion d) {
        int dir = d.undoing ? -1 : 1, k = d.undoing ? d.done - 1 : d.done, step = d.changes.get(k).step;
        int end = k;
        for (; end >= 0 && end < d.changes.size() && d.changes.get(end).step == step; end += dir) {
            BlockPos p = d.changes.get(end).pos;
            if (!Watershed.loaded(level, p) || !StasisCompat.landRunning(level, p)) return false;
        }
        for (int i = k; i != end; i += dir) {
            Change c = d.changes.get(i);
            if (!d.undoing) {
                if (alike(level.getBlockState(c.pos), c.was)) put(level, c.pos, c.now, c.nowBed);
                else d.left.add(i);
            } else if (!d.left.contains(i)) {
                if (alike(level.getBlockState(c.pos), c.now)) put(level, c.pos, c.was, c.wasBed);
            }
        }
        d.done += end - k;
        BlockPos p = d.changes.get(k).pos;
        if (level.getServer().getTickCount() % (4 * PACE) == 0)
            level.playSound(null, p, SoundEvents.WATER_AMBIENT, SoundSource.BLOCKS, 0.4f, 1.2f);
        return true;
    }

    /** The block expected there, give or take what grows by itself: grass on dirt, a plant or snow in the open. */
    private static boolean alike(BlockState is, BlockState expected) {
        if (is.is(expected.getBlock())) return true;
        if (open(is) && open(expected)) return !is.is(Registry.STREAM_FALL.get()) && !is.is(Registry.STREAM_POOL.get());
        return is.is(BlockTags.DIRT) && expected.is(BlockTags.DIRT) || (is.is(Blocks.GRASS_BLOCK) || is.is(BlockTags.DIRT))
            && (expected.is(Blocks.GRASS_BLOCK) || expected.is(BlockTags.DIRT));
    }

    private static void put(ServerLevel level, BlockPos p, BlockState s, Optional<Bed> bed) {
        level.setBlock(p, s, 2 | 16);   // (no neighbour updates, as the painter)
        bed.ifPresent(b -> {
            b.put(level, p);
            BlockState now = level.getBlockState(p);
            level.sendBlockUpdated(p, now, now, 2);   // (a bed that was there already: its new line)
        });
    }

    // --- commands ------------------------------------------------------------------------------------------------------

    /** /watershed dam X Y Z: as if a player had just placed the block that stands there. */
    static LiteralArgumentBuilder<CommandSourceStack> damCommand() {
        return Commands.literal("dam").then(Commands.argument("pos", BlockPosArgument.blockPos()).executes(c -> {
            BlockPos p = BlockPosArgument.getLoadedBlockPos(c, "pos");
            if (Watershed.network == null || c.getSource().getLevel().dimension() != Level.OVERWORLD) {
                c.getSource().sendFailure(Component.literal("No streams here."));
                return 0;
            }
            String s = dam(c.getSource().getLevel(), p, c.getSource().getTextName(), null);
            c.getSource().sendSuccess(() -> Component.literal(s), true);
            return 1;
        }));
    }

    /** /watershed diversions, and /watershed diversions undo ID. */
    static LiteralArgumentBuilder<CommandSourceStack> listCommand() {
        return Commands.literal("diversions").executes(c -> {
            var all = Data.get(c.getSource().getServer().overworld()).all;
            c.getSource().sendSuccess(() -> Component.literal(all.isEmpty() ? "No stream is diverted."
                : String.join("\n", all.stream().map(Diversion::describe).toList())), false);
            return all.size();
        }).then(Commands.literal("undo").then(Commands.argument("id", IntegerArgumentType.integer(1)).executes(c -> {
            Data data = Data.get(c.getSource().getServer().overworld());
            int id = IntegerArgumentType.getInteger(c, "id");
            for (Diversion d : data.all)
                if (d.id == id) {
                    d.undoing = true;
                    data.setDirty();
                    c.getSource().sendSuccess(() -> Component.literal("Diversion #" + id + " goes back."), true);
                    return 1;
                }
            c.getSource().sendFailure(Component.literal("No diversion #" + id + "."));
            return 0;
        })));
    }
}
