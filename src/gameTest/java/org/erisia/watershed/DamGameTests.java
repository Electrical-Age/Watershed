package org.erisia.watershed;

import com.mojang.serialization.JsonOps;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.FunctionGameTestInstance;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.TestData;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterGameTestsEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.registries.RegisterEvent;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;

/**
 * Dammed streams (Dams) on made-up land, painted by the painter itself. Each test has its own stream from west to east along
 * the middle of a 160 x 96 plot, with a side stream joining at SIDE, and turns the water's clock itself.
 */
@EventBusSubscriber(modid = Watershed.MODID)
final class DamGameTests {
    private static final int Y = 100, PLOT = 160, DEPTH = 96, MID = 48, DAM = 72, SIDE = 112;

    private static final Map<String, Consumer<Plot>> TESTS = new java.util.LinkedHashMap<>();

    static {
        TESTS.put("round_the_dam", DamGameTests::roundTheDam);
        TESTS.put("over_the_dam", DamGameTests::overTheDam);
        TESTS.put("at_a_fall", DamGameTests::atAFall);
        TESTS.put("a_dirt_dam", DamGameTests::aDirtDam);
        TESTS.put("a_dam_in_a_dry_stretch", DamGameTests::aDamInADryStretch);
        TESTS.put("forgotten", DamGameTests::forgotten);
        TESTS.put("a_crash", DamGameTests::aCrash);
        TESTS.put("no_way_then_a_culvert", DamGameTests::noWayThenACulvert);
        TESTS.put("blocks_in_the_water_stay", DamGameTests::blocksInTheWaterStay);
        TESTS.put("plants", DamGameTests::plants);
        TESTS.put("any_order_and_restarts", DamGameTests::anyOrderAndRestarts);
        TESTS.put("wide", DamGameTests::wide);
        TESTS.put("unpainted_land_waits", DamGameTests::unpaintedLandWaits);
        TESTS.put("turned_off", DamGameTests::turnedOff);
        TESTS.put("over_a_fall", p -> overAFall(p, false));
        TESTS.put("over_a_fall_and_its_lip", p -> overAFall(p, true));
        TESTS.put("a_spring_in_the_valley", DamGameTests::aSpringInTheValley);
        TESTS.put("a_trickle_into_a_pond", DamGameTests::aTrickleIntoAPond);
        TESTS.put("a_bed_drops_its_ground", DamGameTests::aBedDropsItsGround);
        TESTS.put("a_pond_at_unloaded_land", DamGameTests::aPondAtUnloadedLand);
    }

    @SubscribeEvent
    static void functions(RegisterEvent e) {
        int n = 0;
        for (var t : TESTS.entrySet()) {
            int plot = n++;
            e.register(Registries.TEST_FUNCTION, id(t.getKey()), () -> h -> {
                t.getValue().accept(new Plot(h, plot, t.getKey().equals("wide") ? 6 : 2, t.getKey().equals("round_the_dam") || t.getKey().equals("wide") || t.getKey().equals("any_order_and_restarts")));
                h.succeed();
            });
        }
    }

    @SubscribeEvent
    static void tests(RegisterGameTestsEvent e) {
        for (String t : TESTS.keySet())
            e.registerTest(id(t), new FunctionGameTestInstance(ResourceKey.create(Registries.TEST_FUNCTION, id(t)),
                new TestData<>(e.registerEnvironment(id(t)), Identifier.withDefaultNamespace("empty"), 400, 1, true)));
    }

    /** The world computes no network of its own. */
    @SubscribeEvent
    static void noCompute(LevelEvent.Load e) throws IOException {
        if (!(e.getLevel() instanceof ServerLevel l) || l.dimension() != Level.OVERWORLD) return;
        Path d = l.getServer().getWorldPath(LevelResource.ROOT).resolve("watershed");
        Files.createDirectories(d);
        Files.writeString(d.resolve("no-compute"), "");
    }

    private static Identifier id(String name) {
        return Identifier.fromNamespaceAndPath(Watershed.MODID, name);
    }

    /** The land and its streams; the network is this plot's alone while the test runs (each runs within one tick). */
    private static final class Plot {
        final GameTestHelper t;
        final ServerLevel level;
        final int x0, z0, width;
        final boolean flat;
        final Map<BlockPos, Dams.Cell> before = new HashMap<>();
        long clock = 20;
        /** Looked at in every tick of a run. */
        Consumer<BlockPos> watch = at -> { };
        BlockPos watched;

        Plot(GameTestHelper t, int n, int width, boolean flat) {
            this.t = t;
            this.level = t.getLevel();
            this.width = width;
            this.flat = flat;
            x0 = 4096 + n * 512;
            z0 = 4096;
            Dams.reset();
            try {
                Files.deleteIfExists(Watershed.dir.resolve("dams-journal.txt"));
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
            Dams.Data d = Dams.Data.get(level);
            d.dams.clear();
            d.ledger.clear();
            Watershed.painted.clear();
            for (int x = 0; x < PLOT; x++)
                for (int z = 0; z < DEPTH; z++) {
                    if ((x & 15) == 0 && (z & 15) == 0) level.setChunkForced(x0 + x >> 4, z0 + z >> 4, true);
                    if ((x & 15) == 0 && (z & 15) == 0) level.getChunk(x0 + x >> 4, z0 + z >> 4);
                    int g = ground(x, z);
                    for (int y = Y - 12; y <= g; y++) level.setBlock(at(x, y, z), (y == g ? Blocks.GRASS_BLOCK : Blocks.DIRT).defaultBlockState(), 2 | 16);
                    if (flat && (x * 7 + z * 13) % 11 == 0) level.setBlock(at(x, g + 1, z), Blocks.SHORT_GRASS.defaultBlockState(), 2 | 16);
                }
            try {
                Path p = Files.createTempFile("dams", ".bin");
                Files.write(p, network());
                Watershed.network = Network.load(p);
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
            for (int x = 0; x < PLOT; x += 16) for (int z = 0; z < DEPTH; z += 16) Watershed.paint(level, level.getChunk(x0 + x >> 4, z0 + z >> 4));
            each(p -> before.put(p, Dams.Cell.at(level, p)));
            check(before.values().stream().filter(c -> c.state().is(Registry.STREAM_BED.get())).count() > PLOT, "the streams are painted");
        }

        /** The bed falls a block every 16; in a valley the land stands 8 over it beyond 4 blocks each side. */
        int bed(int x) {
            return Y - x / 16;
        }

        int ground(int x, int z) {
            if (flat) return bed(x);
            return Math.abs(z - MID) <= 4 || Math.abs(x - SIDE) <= 4 && z < MID ? bed(Math.min(x, SIDE)) + (x > SIDE ? bed(x) - bed(SIDE) : 0) : Y + 8;
        }

        byte[] network() {
            List<float[]> s = new ArrayList<>();
            for (int x = 8; x < PLOT - 8; x++) s.add(new float[]{x0 + x, z0 + MID + .5f, x0 + x + 1, z0 + MID + .5f, width, 1, bed(x), bed(x)});
            for (int z = 8; z < MID; z++) s.add(new float[]{x0 + SIDE, z0 + z + .5f, x0 + SIDE, z0 + z + 1.5f, 1.5f, 1, bed(SIDE), bed(SIDE)});
            ByteBuffer b = ByteBuffer.allocate(16 + s.size() * 32 + 12).order(ByteOrder.LITTLE_ENDIAN);
            b.put("WSH2".getBytes()).putInt(16384).putInt(4).putInt(s.size());
            for (float[] f : s) for (float v : f) b.putFloat(v);
            return b.putInt(0).putInt(0).putInt(0).array();
        }

        BlockPos at(int x, int y, int z) {
            return new BlockPos(x0 + x, y, z0 + z);
        }

        void each(Consumer<BlockPos> c) {
            for (int x = 0; x < PLOT; x++) for (int z = 0; z < DEPTH; z++) for (int y = Y - 12; y < Y + 12; y++) c.accept(at(x, y, z));
        }

        void check(boolean ok, String what) {
            t.assertTrue(ok, what);
        }

        void set(BlockPos p, Block b) {
            level.setBlock(p, b.defaultBlockState(), 3);
        }

        /** Somebody places it, as the game tells it (the event comes after the block). */
        void place(BlockPos p, Block b) {
            BlockState was = level.getBlockState(p);
            level.setBlock(p, b.defaultBlockState(), 2 | 16);
            Dams.note(level, p, was, null);
        }

        /** Breaks a wall; what grew there before is put back. */
        void gone(List<BlockPos> wall) {
            for (BlockPos p : wall) {
                BlockState was = before.get(p).state();
                level.setBlock(p, was.is(Registry.STREAM_FALL.get()) ? Blocks.AIR.defaultBlockState() : was, 2 | 16);
                Dams.touched(level, p);
            }
        }

        /** A wall across the stream at x, from z1 to z2 each side of it, high blocks up from the bed; placed as a dam. */
        List<BlockPos> wall(int x, int side, int high, Block b) {
            List<BlockPos> out = new ArrayList<>();
            for (int z = MID - side; z <= MID + side; z++)
                for (int y = bed(x) + 1; y <= bed(x) + high; y++) {
                    BlockPos p = at(x, y, z);
                    place(p, b);
                    out.add(p);
                }
            return out;
        }

        String dam(int x) {
            return Dams.place(level, at(x, bed(x) + 1, MID), "test");
        }

        private void tick() {
            Dams.tick(level, clock++);
            watch.accept(watched);
        }

        void run() {
            long until = clock + 20000;
            do tick(); while (clock < until && (clock % 20 != 1 || !Dams.settled()));
            for (int i = 0; i < 60 || !Dams.settled() && clock < until; i++) tick();
            check(clock < until, "the water comes to rest");
        }

        BlockState state(int x, int y, int z) {
            return level.getBlockState(at(x, y, z));
        }

        boolean bedAt(int x) {
            return state(x, bed(x), MID).is(Registry.STREAM_BED.get());
        }

        Dams.Dam only() {
            var all = Dams.Data.get(level).dams;
            check(all.size() == 1, "one dam, not " + all.size());
            return all.getFirst();
        }

        void asBefore(String when) {
            int[] off = {0};
            StringBuilder first = new StringBuilder();
            each(p -> {
                Dams.Cell now = Dams.Cell.at(level, p);
                if (!now.equals(before.get(p)) && off[0]++ < 3) first.append(' ').append(p.getX() - x0).append(',').append(p.getY()).append(',').append(p.getZ() - z0).append(": ")
                    .append(now.state()).append(" was ").append(before.get(p).state());
            });
            check(off[0] == 0, when + ": " + off[0] + " blocks differ:" + first);
            check(Dams.Data.get(level).ledger.isEmpty(), when + ": the ledger is empty");
        }

        /** What is built stands, the land is as before but for the water, and no water hangs beside open air. */
        void sound(java.util.Map<BlockPos, BlockState> built) {
            built.forEach((p, b) -> check(level.getBlockState(p) == b, "built: " + why(p)));
            each(p -> {
                BlockState s = level.getBlockState(p), was = before.get(p).state();
                if (built.containsKey(p)) return;
                boolean water = s.is(Registry.STREAM_BED.get()) || s.is(Registry.STREAM_FALL.get()) || s.is(Registry.STREAM_POOL.get());
                if (s != was && !water && !was.is(Registry.STREAM_BED.get()) && !(s.isAir() && DamLand.open(was))) check(false, "changed: " + why(p));
                if (s.is(Registry.STREAM_POOL.get()) && s.getValue(StreamPoolBlock.PART) != StreamPoolBlock.Part.FILM)
                    for (var d : net.minecraft.core.Direction.Plane.HORIZONTAL) check(!level.getBlockState(p.relative(d)).isAir(), "a pond's open side at " + why(p.relative(d)));
            });
        }

        /** The blocks as they stand now. */
        Map<BlockPos, BlockState> now(List<BlockPos> wall) {
            Map<BlockPos, BlockState> m = new HashMap<>();
            for (BlockPos p : wall) m.put(p, level.getBlockState(p));
            return m;
        }

        String why(BlockPos p) {
            StringBuilder b = new StringBuilder(p.getX() - x0 + "," + p.getY() + "," + (p.getZ() - z0));
            for (int y = p.getY() - 2; y <= p.getY() + 1; y++) b.append("; ").append(y).append(' ').append(level.getBlockState(p.atY(y))).append(" was ").append(before.get(p.atY(y)).state());
            return b.append("; claimed ").append(Dams.Data.get(level).dams.stream().map(d -> String.valueOf(d.claims.get(p))).toList()).append(" ledger ").append(Dams.Data.get(level).ledger.get(p)).toString();
        }

        void restart() {
            var ops = RegistryOps.create(JsonOps.INSTANCE, level.registryAccess());
            var saved = Dams.Data.CODEC.encodeStart(ops, Dams.Data.get(level)).getOrThrow();
            level.getDataStorage().set(Dams.Data.TYPE, Dams.Data.CODEC.parse(ops, saved).getOrThrow());
            Dams.reset();
        }
    }

    private static void roundTheDam(Plot p) {
        var wall = p.wall(DAM, 1, 1, Blocks.STONE_BRICKS);
        var built = p.now(wall);
        p.check(p.dam(DAM) == null, "a dam");
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME, p.only().describe());
        p.check(p.bedAt(DAM - 2) && p.bedAt(DAM + 12), "the stream runs above and further down");
        p.check(p.only().claims.values().stream().filter(c -> c.cell().state().is(Registry.STREAM_BED.get())).count() > 4, "a new fall");
        p.sound(built);
        p.gone(wall);
        p.run();
        p.asBefore("the dam gone");
    }

    /** A bed drops its ground block once, whoever breaks it; a bed the dams laid over nothing drops nothing. */
    private static void aBedDropsItsGround(Plot p) {
        List<ItemStack> dropped = new ArrayList<>();
        Consumer<BlockDropsEvent> see = e -> {
            for (var i : e.getDrops()) dropped.add(i.getItem().copy());   // (whatever state it is for: a second drop may come as the ground's)
        };
        NeoForge.EVENT_BUS.addListener(BlockDropsEvent.class, see);
        try {
            BlockPos b = p.at(DAM, p.bed(DAM), MID);
            var drops = Block.getDrops(p.level.getBlockState(b), p.level, b, p.level.getBlockEntity(b));
            p.check(drops.size() == 1 && drops.getFirst().is(Items.DIRT), "a machine's drops: " + drops);
            drops = Block.getDrops(p.level.getBlockState(b), p.level, b, null);
            p.check(drops.size() == 1 && drops.getFirst().is(Items.DIRT), "without its entity given: " + drops);
            p.level.destroyBlock(b, true);
            p.check(dropped.size() == 1 && dropped.getFirst().is(Items.DIRT) && dropped.getFirst().getCount() == 1, "broken by the world: " + dropped);
            dropped.clear();
            ServerPlayer player = p.t.makeMockServerPlayerInLevel();
            try {
                player.gameMode.changeGameModeForPlayer(GameType.SURVIVAL);
                BlockPos c = p.at(DAM - 2, p.bed(DAM - 2), MID);
                player.setPos(c.getX() + 0.5, c.getY() + 2, c.getZ() + 0.5);
                p.check(player.gameMode.destroyBlock(c), "the player breaks it");
                p.check(dropped.size() == 1 && dropped.getFirst().is(Items.DIRT) && dropped.getFirst().getCount() == 1, "broken by a player: " + dropped);
            } finally {
                p.level.getServer().getPlayerList().remove(player);
            }
            BlockPos m = p.at(DAM - 4, p.bed(DAM - 4), MID);
            Dams.Data.get(p.level).ledger.put(m, new Dams.Entry(m, new Dams.Cell(Blocks.AIR.defaultBlockState(), java.util.Optional.empty()), Dams.Cell.at(p.level, m), false));
            drops = Block.getDrops(p.level.getBlockState(m), p.level, m, p.level.getBlockEntity(m));
            p.check(drops.isEmpty(), "laid over nothing: " + drops);
        } finally {
            NeoForge.EVENT_BUS.unregister(see);
            Dams.Data.get(p.level).ledger.clear();
        }
    }

    /** A pond's block at the edge of what is loaded neither loads the chunk next to it nor leaves the water running there behind. */
    private static void aPondAtUnloadedLand(Plot p) {
        int cx = (p.x0 >> 4) + 4, cz = (p.z0 >> 4) + 64;   // (far from any plot's forced chunks)
        p.level.getChunk(cx, cz);
        BlockPos b = new BlockPos((cx << 4) + 15, Y, (cz << 4) + 8), n = b.east();
        p.check(Watershed.loaded(p.level, b) && !Watershed.loaded(p.level, n), "the edge of what is loaded");
        BlockState pool = Registry.STREAM_POOL.get().defaultBlockState();
        p.level.setBlock(b, pool, 2 | 16);
        Dams.Data.get(p.level).ledger.put(b, new Dams.Entry(b, new Dams.Cell(Blocks.AIR.defaultBlockState(), java.util.Optional.empty()), new Dams.Cell(pool, java.util.Optional.empty()), false));
        Dams.touched(p.level, b);
        for (int i = 0; i < 100; i++) p.tick();
        p.check(!Watershed.loaded(p.level, n), "the chunk next to it isn't loaded");
        p.check(p.level.getBlockState(b) == pool, "the pond waits");
        p.level.getChunk(cx + 1, cz);
        p.level.setBlock(n, Blocks.WATER.defaultBlockState().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 1), 2 | 16);
        p.level.getFluidTicks().clearArea(new net.minecraft.world.level.levelgen.structure.BoundingBox(n));   // (from being placed)
        p.check(!p.level.getFluidTicks().hasScheduledTick(n, p.level.getFluidState(n).getType()), "the water there rests");
        for (int i = 0; i < 100; i++) p.tick();
        p.check(p.level.getBlockState(b).isAir(), "the pond goes");
        p.check(p.level.getFluidTicks().hasScheduledTick(n, p.level.getFluidState(n).getType()), "and the water there is told");
    }

    private static void overTheDam(Plot p) {
        var wall = p.wall(DAM, 4, 2, Blocks.STONE_BRICKS);
        var built = p.now(wall);
        p.dam(DAM);
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME, p.only().describe());
        p.check(wall.stream().allMatch(b -> p.level.getBlockState(b).is(Blocks.STONE_BRICKS)), "the dam stands");
        p.check(p.state(DAM - 1, p.bed(DAM) + 2, MID).is(Registry.STREAM_POOL.get()), "a pond to the brim");
        p.check(p.state(DAM - 1, p.bed(DAM) + 3, MID).isAir(), "and no higher");
        p.sound(built);
        p.gone(wall);
        p.run();
        p.asBefore("the dam gone");
    }

    /** Dirt is the land's own, unless somebody was seen placing it: a wall built a block at a time, doubled, and half taken down. */
    private static void aDirtDam(Plot p) {
        List<BlockPos> first = new ArrayList<>(), second = new ArrayList<>();
        Map<BlockPos, BlockState> built = new HashMap<>();
        for (int dx = 0; dx < 2; dx++)
            for (int z = MID - 4; z <= MID + 4; z++) {
                BlockPos b = p.at(DAM + dx, p.bed(DAM) + 1, z);
                p.place(b, Blocks.DIRT);
                built.put(b, p.level.getBlockState(b));
                p.run();
                (dx == 0 ? first : second).add(b);
            }
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME, p.only().describe());
        p.sound(built);
        // (higher in the stream, so the water runs over the wall beside it)
        List<BlockPos> more = new ArrayList<>();
        for (int dx = 0; dx < 2; dx++) for (int z = MID - 2; z <= MID + 2; z++) {
            BlockPos b = p.at(DAM + dx, p.bed(DAM) + 2, z);
            p.place(b, Blocks.DIRT);
            built.put(b, p.level.getBlockState(b));
            more.add(b);
        }
        p.run();
        p.sound(built);
        p.check(p.only().claims.keySet().stream().anyMatch(c -> c.getX() == p.x0 + DAM && Math.abs(c.getZ() - p.z0 - MID) > 2), "over the wall's low part");
        p.gone(more);
        for (int i = 0; i < second.size(); i++) {
            p.gone(List.of(first.get(i)));
            p.run();
            p.only();
        }
        p.gone(List.of(second.get(4)));
        p.run();
        p.check(Dams.Data.get(p.level).dams.isEmpty(), "open in the middle");
        p.gone(second);
        p.run();
        p.asBefore("the dam gone");
    }

    /** A railway across a stretch another dam dried, with no way past it, dries nothing itself: the water is back further down. */
    private static void aDamInADryStretch(Plot p) {
        // the old bed between walls with rails on them, from the first dam on; the water runs beside them
        var walls = new ArrayList<BlockPos>();
        Consumer<BlockPos> railed = b -> {
            for (int y = 0; y < 3; y++) {
                p.place(b.above(y), Blocks.STONE_BRICKS);
                walls.add(b.above(y));
            }
            p.level.setBlock(b.above(3), Blocks.RAIL.defaultBlockState(), 2 | 16);
            walls.add(b.above(3));
        };
        for (int x = DAM + 1; x <= DAM + 7; x++) for (int z : new int[]{MID - 2, MID + 2}) railed.accept(p.at(x, p.bed(DAM) + 1, z));
        for (int z = MID - 2; z <= MID + 2; z++) railed.accept(p.at(DAM, p.bed(DAM) + 1, z));
        p.run();
        int home = p.only().cut.home().orElseThrow().getX() - p.x0;
        p.check(home > DAM + 7, "back in its bed at " + home);
        var second = new ArrayList<BlockPos>();
        for (int z = MID - 1; z <= MID + 1; z++) for (int y = 1; y <= 3; y++) {
            p.place(p.at(DAM + 6, p.bed(DAM) + y, z), Blocks.STONE_BRICKS);
            second.add(p.at(DAM + 6, p.bed(DAM) + y, z));
        }
        for (int z = MID - 1; z <= MID + 1; z++) {
            p.level.setBlock(p.at(DAM + 6, p.bed(DAM) + 4, z), Blocks.RAIL.defaultBlockState(), 2 | 16);
            second.add(p.at(DAM + 6, p.bed(DAM) + 4, z));
        }
        p.run();
        var dams = Dams.Data.get(p.level).dams;
        p.check(dams.size() == 2 && dams.getLast().end == org.erisia.watershed.core.Detour.End.NONE && !dams.getLast().fed, "the second holds nothing: " + dams.getLast().describe());
        for (int x = home + 1; x < PLOT - 10; x++) p.check(p.bedAt(x), "runs on at " + x);
        p.gone(second);
        p.gone(walls);
        p.run();
        p.asBefore("both gone");
    }

    private static void forgotten(Plot p) {
        var wall = p.wall(DAM, 4, 2, Blocks.STONE_BRICKS);
        wall.addAll(p.wall(DAM + 1, 4, 2, Blocks.STONE_BRICKS));
        p.run();
        Dams.forget(Dams.Data.get(p.level), List.of(p.only()));
        p.run();
        p.check(Dams.Data.get(p.level).dams.isEmpty() && Dams.Data.get(p.level).ledger.isEmpty(), "forgotten");
        p.check(p.bedAt(DAM + 5), "the stream runs");
        p.gone(wall);
        p.run();
        p.asBefore("the dam gone");
    }

    /** The world is saved with the water in it, the dams aren't: what the journal is for. */
    private static void aCrash(Plot p) {
        // an older dam that is opened again: the journal's later lines count
        var old = p.wall(DAM, 4, 2, Blocks.STONE_BRICKS);
        p.run();
        p.gone(old);
        p.run();
        var wall = p.wall(DAM, 4, 2, Blocks.STONE_BRICKS);
        p.run();
        int changed = Dams.Data.get(p.level).ledger.size();
        p.check(changed > 50, "the water is there");
        BlockPos kelp = BlockPos.ZERO;
        for (var e : Dams.Data.get(p.level).ledger.values()) if (e.put().state().is(Registry.STREAM_POOL.get()) && e.was().state().isAir()) kelp = e.pos();
        p.check(kelp != BlockPos.ZERO, "a pond");
        p.set(kelp, Blocks.KELP);
        // lava a player poured in place of a new fall is theirs, crash or not
        BlockPos fall = BlockPos.ZERO;
        for (var e : Dams.Data.get(p.level).ledger.values()) if (e.was().state().isAir() && e.put().state().is(Registry.STREAM_FALL.get())) fall = e.pos();
        p.check(fall != BlockPos.ZERO, "a new fall");
        for (boolean opened : new boolean[]{false, true}) {
            p.level.getDataStorage().set(Dams.Data.TYPE, new Dams.Data());
            Dams.reset();
            if (!opened) for (int i = 0; i < 30; i++) Dams.tick(p.level, p.clock++);   // (and again in the middle of the repair)
        }
        for (int i = 0; i < 40; i++) Dams.tick(p.level, p.clock++);
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME && Dams.Data.get(p.level).ledger.size() == changed, "the dam is known again: " + p.only().describe());
        Dams.Cell stream = Dams.Cell.at(p.level, fall);
        p.level.setBlock(fall, Blocks.LAVA.defaultBlockState(), 2 | 16);
        p.level.getDataStorage().set(Dams.Data.TYPE, new Dams.Data());
        Dams.reset();
        for (int i = 0; i < 40; i++) Dams.tick(p.level, p.clock++);
        p.run();
        p.check(p.level.getBlockState(fall).is(Blocks.LAVA), "the lava stays: " + p.why(fall));
        p.level.setBlock(fall, stream.state(), 2 | 16);
        stream.bed().orElseThrow().put(p.level, fall);
        p.set(kelp, Blocks.KELP);   // (the repair takes the water out and lays it again, and what grew there with it)
        // opened, and a crash before the chunks are saved again: on disk the water is still there
        Map<BlockPos, Dams.Cell> disk = new HashMap<>();
        for (BlockPos b : Dams.Data.get(p.level).ledger.keySet()) disk.put(b, Dams.Cell.at(p.level, b));
        p.gone(wall);
        p.run();
        disk.forEach((b, c) -> {
            p.level.setBlock(b, c.state(), 2 | 16);
            c.bed().ifPresent(w -> w.put(p.level, b));
        });
        p.level.getDataStorage().set(Dams.Data.TYPE, new Dams.Data());
        Dams.reset();
        for (int i = 0; i < 40; i++) Dams.tick(p.level, p.clock++);
        p.run();
        p.asBefore("the dam gone");
    }

    private static void atAFall(Plot p) {
        int x = 64;
        p.check(p.state(x, p.bed(x) + 1, MID).is(Registry.STREAM_FALL.get()), "a fall");
        var wall = p.wall(x, 4, 2, Blocks.STONE_BRICKS);
        var built = p.now(wall);
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME, p.only().describe());
        p.sound(built);
        p.restart();
        p.gone(wall);
        p.run();
        p.asBefore("the dam gone");
    }

    /** An embankment built over a fall without filling it: the stream is held back above the fall, not in what is shut in there. */
    private static void overAFall(Plot p, boolean lip) {   // (lip: over the bed above it too, and a part of the fall filled)
        int x = 64, top = p.bed(x) + 2;
        List<BlockPos> wall = new ArrayList<>();
        for (int dx = lip ? -1 : 0; dx <= 2; dx++)
            for (int z = MID - 4; z <= MID + 4; z++)
                for (int y = p.bed(x) + 1; y <= top; y++) {
                    BlockPos b = p.at(x + dx, y, z);
                    BlockState there = p.level.getBlockState(b);
                    if (there.is(Registry.STREAM_FALL.get()) && !(lip && z < MID) || dx < 0 && y <= p.bed(x - 1)) continue;
                    p.place(b, Blocks.STONE_BRICKS);
                    wall.add(b);
                }
        p.check(p.state(x, p.bed(x) + 1, MID).is(Registry.STREAM_FALL.get()), "the fall is still there");
        var built = p.now(wall);
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME, p.only().describe());
        p.check(p.state(x - (lip ? 2 : 1), top, MID).is(Registry.STREAM_POOL.get()), "a pond to the brim: " + p.only().describe());
        p.sound(built);
        p.restart();
        p.gone(wall);
        p.run();
        p.asBefore("the dam gone");
    }

    /** Water that runs across the valley above the dam is no wall: the pond takes its place, and it is back after that. */
    private static void aSpringInTheValley(Plot p) {
        for (int z = MID - 4; z <= MID + 4; z++)
            for (int y = p.bed(DAM) + 1; y <= p.bed(DAM) + 3; y++) {
                BlockPos b = p.at(DAM - 3, y, z);
                p.level.setBlock(b, Blocks.WATER.defaultBlockState().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 8), 2 | 16);
                p.before.put(b, Dams.Cell.at(p.level, b));
            }
        var wall = p.wall(DAM, 4, 1, Blocks.STONE_BRICKS);
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME, p.only().describe());
        p.watch = at -> {
            for (var d : List.of(net.minecraft.core.Direction.EAST, net.minecraft.core.Direction.WEST))
                if (p.level.getBlockState(at.relative(d)).is(Registry.STREAM_POOL.get())) p.check(!DamLand.runs(p.level.getBlockState(at)), "it runs again beside the pond");
        };
        p.watched = p.at(DAM - 3, p.bed(DAM) + 1, MID + 3);
        p.check(p.state(DAM - 3, p.bed(DAM) + 1, MID + 3).is(Registry.STREAM_POOL.get()), "the pond where it ran");
        p.gone(wall);
        p.run();
        p.asBefore("the dam gone");
    }

    /** Running water between two ponds' cells makes no source, which would stay when they go; between two real sources it does. */
    private static void aTrickleIntoAPond(Plot p) {
        BlockPos at = p.at(20, Y + 20, 20);
        for (boolean pond : new boolean[]{true, false}) {
            BlockState beside = pond ? Registry.STREAM_POOL.get().defaultBlockState() : Blocks.WATER.defaultBlockState();
            p.level.setBlock(at.below(), Blocks.STONE.defaultBlockState(), 2 | 16);
            p.level.setBlock(at.east(), beside, 2 | 16);
            p.level.setBlock(at.west(), beside, 2 | 16);
            p.level.setBlock(at, Blocks.WATER.defaultBlockState().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 1), 2 | 16);
            p.level.getFluidState(at).tick(p.level, at, p.level.getBlockState(at));
            p.check(p.level.getFluidState(at).isSource() != pond, (pond ? "pond" : "sources") + ": " + p.level.getBlockState(at));
        }
        for (BlockPos b : List.of(at, at.east(), at.west(), at.below())) p.level.setBlock(b, Blocks.AIR.defaultBlockState(), 2 | 16);
    }

    private static void noWayThenACulvert(Plot p) {
        var wall = p.wall(DAM, 4, 14, Blocks.STONE_BRICKS);
        for (int z = 0; z < DEPTH; z++) if (Math.abs(z - MID) > 4) for (int y = Y + 9; y <= p.bed(DAM) + 14; y++) {   // (and along the hills)
            p.set(p.at(DAM, y, z), Blocks.STONE_BRICKS);
            wall.add(p.at(DAM, y, z));
        }
        var built = p.now(wall);
        p.dam(DAM);
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.NONE, p.only().describe());
        for (int x = DAM + 1; x < SIDE - 2; x++) p.check(!p.bedAt(x), "dry below the dam at " + x);
        for (int x = SIDE + 2; x < PLOT - 10; x++) p.check(p.bedAt(x), "the side stream runs on at " + x);
        p.sound(built);
        BlockPos hole = p.at(DAM, p.bed(DAM) + 1, MID + 3);
        p.gone(List.of(hole));
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME, "through the hole: " + p.only().describe());
        p.check(p.only().claims.values().stream().noneMatch(c -> c.cell().state().is(Registry.STREAM_POOL.get()) && c.cell().state().getValue(StreamPoolBlock.PART) == StreamPoolBlock.Part.FULL), "the pond sinks");
        p.check(p.bedAt(SIDE - 6), "the stream runs again");
        p.gone(wall);
        p.run();
        p.asBefore("the dam gone");
    }

    /** Wild plants give way and come back; planted ones and crops keep the water out. */
    private static void plants(Plot p) {
        Block[] kinds = {Blocks.SUGAR_CANE, Blocks.BROWN_MUSHROOM, Blocks.SWEET_BERRY_BUSH, Blocks.OAK_SAPLING, Blocks.POPPY};
        for (Block planted : new Block[]{null, Blocks.SWEET_BERRY_BUSH, Blocks.SUGAR_CANE, Blocks.WHEAT}) {
                        Map<BlockPos, BlockState> green = new HashMap<>();
            for (int x = DAM - 14; x < DAM; x++)
                for (int z = MID - 12; z <= MID + 12; z++) {
                    BlockPos b = p.at(x, p.ground(x, z) + 1, z);
                    if (!p.level.getBlockState(b).isAir() || p.level.getBlockState(b.below()).is(Registry.STREAM_BED.get())) continue;
                    if (planted == null) p.level.setBlock(b, kinds[(x + z) % kinds.length].defaultBlockState(), 2 | 16);
                    else if (planted == Blocks.WHEAT) p.level.setBlock(b, planted.defaultBlockState(), 2 | 16);
                    else p.place(b, planted);
                    for (BlockPos g : p.level.getBlockState(b).is(Blocks.SUGAR_CANE) ? List.of(b, b.above(), b.above(2)) : List.of(b)) {   // (reeds grow)
                        p.level.setBlock(g, p.level.getBlockState(b), 2 | 16);
                        p.before.put(g, Dams.Cell.at(p.level, g));
                        green.put(g, p.level.getBlockState(g));
                    }
                }
            var wall = p.wall(DAM, 4, 2, Blocks.STONE_BRICKS);
            p.dam(DAM);
            p.run();
            String what = planted + ": " + p.only().describe();
            for (BlockPos g : green.keySet())
                p.check(!p.level.getBlockState(g).is(Blocks.SUGAR_CANE) || !p.level.getBlockState(g.below()).canBeReplaced(), "no reed in the air at " + g);
            long gone = green.entrySet().stream().filter(e -> p.level.getBlockState(e.getKey()) != e.getValue()).count();
            if (planted == null) p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME && gone > 0, what + ", plants under water " + gone);
            else p.check(gone == 0, what + ", plants gone " + gone);
            p.gone(wall);
            p.run();
            p.asBefore("the dam gone, " + what);
            green.keySet().forEach(b -> {
                p.level.setBlock(b, Blocks.AIR.defaultBlockState(), 2 | 16);
                p.before.put(b, Dams.Cell.at(p.level, b));
                Dams.touched(p.level, b);
            });
            p.run();
        }
    }

    private static void blocksInTheWaterStay(Plot p) {
        var wall = p.wall(DAM, 4, 2, Blocks.STONE_BRICKS);
        p.dam(DAM);
        p.run();
        BlockPos pole = p.at(DAM - 3, p.bed(DAM) + 2, MID + 2);
        p.check(p.level.getBlockState(pole).is(Registry.STREAM_POOL.get()), "in the pond: " + p.why(pole) + "; " + p.only().describe());
        p.check(p.level.getFluidState(pole).is(net.minecraft.tags.FluidTags.WATER), "water to swim in");
        BlockPos fence = pole.north();
        BlockState was = p.level.getBlockState(fence);
        p.check(was.is(Registry.STREAM_POOL.get()), "in the pond too: " + p.why(fence));
        p.level.setBlock(fence, Blocks.OAK_FENCE.defaultBlockState().setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true), 2 | 16);
        Dams.note(p.level, fence, was, null);
        p.check(p.level.getBlockState(fence).is(Blocks.OAK_FENCE) && p.level.getFluidState(fence).isEmpty(), "a fence in a pond is no spring");
        p.set(fence, Blocks.AIR);
        BlockPos kelp = p.at(DAM - 3, p.bed(DAM) + 1, MID + 1), bucket = p.at(DAM - 4, p.bed(DAM) + 1, MID);
        for (BlockPos b : List.of(kelp, bucket)) p.check(p.level.getBlockState(b).is(Registry.STREAM_POOL.get()), "in the pond as well: " + p.why(b));
        p.set(kelp, Blocks.KELP);
        p.set(bucket, Blocks.WATER);
        p.set(pole, Blocks.OAK_PLANKS);
        for (int i = 0; i < 300; i++) Dams.tick(p.level, p.clock++);
        p.run();
        p.check(p.level.getBlockState(kelp).is(Blocks.KELP) && p.level.getBlockState(bucket).is(Registry.STREAM_POOL.get()), "kelp stays, a bucket's water is the pond's: " + p.why(bucket));
        p.check(p.level.getBlockState(pole).is(Blocks.OAK_PLANKS), "the plank stays in the pond");
        BlockPos pad = BlockPos.ZERO;
        for (var c : p.only().claims.entrySet()) if (c.getValue().cell().state().is(Registry.STREAM_POOL.get()) && p.level.getBlockState(c.getKey().above()).isAir()) pad = c.getKey().above();
        p.check(pad != BlockPos.ZERO, "room for a lily pad");
        p.set(pad, Blocks.LILY_PAD);
        p.gone(wall);
        p.run();
        p.check(p.level.getBlockState(pad).isAir(), "no lily pad in the air");
        p.check(p.level.getBlockState(pole).is(Blocks.OAK_PLANKS), "and without it");
        p.set(pole, Blocks.AIR);
        p.asBefore("the dam and the plank gone");
    }

    /** Dams come and go at random in one stream, with a restart now and then, the water never given the time to settle. */
    private static void anyOrderAndRestarts(Plot p) {
        Random r = new Random(7);
        int[] places = {40, 43, 50, 64, 66, 80, 100};
        Map<Integer, List<BlockPos>> up = new HashMap<>();
        for (int i = 0; i < 60; i++) {
            int x = places[r.nextInt(places.length)];
            if (up.containsKey(x)) p.gone(up.remove(x));
            else {
                up.put(x, p.wall(x, 1 + r.nextInt(3), 1 + r.nextInt(2), Blocks.STONE_BRICKS));
                p.dam(x);
            }
            for (int k = r.nextInt(120); k > 0; k--) Dams.tick(p.level, p.clock++);
            if (r.nextInt(5) == 0) p.restart();
        }
        for (var w : up.values()) p.gone(w);
        for (int i = 0; i < 400 * places.length; i++) Dams.tick(p.level, p.clock++);
        p.run();
        p.asBefore("all dams gone");
    }

    private static void wide(Plot p) {
        var wall = p.wall(DAM, 4, 1, Blocks.STONE_BRICKS);
        var built = p.now(wall);
        p.check(p.dam(DAM) == null, "a dam");
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME, p.only().describe());
        long across = 0;
        for (int z = MID + 5; z < MID + 16; z++) if (p.state(DAM, p.bed(DAM), z).is(Registry.STREAM_BED.get())) across++;
        for (int z = MID - 5; z > MID - 16; z--) if (p.state(DAM, p.bed(DAM), z).is(Registry.STREAM_BED.get())) across++;
        p.check(across >= 3, "the new bed is " + across + " wide");
        p.sound(built);
        p.gone(wall);
        p.run();
        p.asBefore("the dam gone");
    }

    private static void unpaintedLandWaits(Plot p) {
        long k = ChunkPos.pack(p.x0 + DAM - 1 >> 4, p.z0 + MID >> 4);
        Watershed.painted.remove(k);
        var wall = p.wall(DAM, 4, 2, Blocks.STONE_BRICKS);
        p.dam(DAM);
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.UNKNOWN, p.only().describe());
        p.check(Dams.Data.get(p.level).ledger.isEmpty() && p.bedAt(DAM + 3), "nothing changes");
        Watershed.painted.add(k);
        for (int i = 0; i < 300; i++) Dams.tick(p.level, p.clock++);
        p.run();
        p.check(p.only().end == org.erisia.watershed.core.Detour.End.HOME, p.only().describe());
        p.gone(wall);
        p.run();
        p.asBefore("the dam gone");
    }

    private static void turnedOff(Plot p) {
        var wall = p.wall(DAM, 4, 2, Blocks.STONE_BRICKS);
        p.dam(DAM);
        p.run();
        p.only();
        Config.DAMS.set(false);
        try {
            p.run();
            p.check(Dams.Data.get(p.level).dams.isEmpty(), "no dams");
        } finally {
            Config.DAMS.set(true);
        }
        p.gone(wall);
        p.asBefore("turned off");
    }
}
