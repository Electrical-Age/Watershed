package org.erisia.watershed;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Watershed, prototype (notes/hydro/PLAN.md, Baughn's challenge 2026-10-21): paints the precomputed river network
 * (world/watershed/network.bin from tools/hydro) into the overworld with vanilla water, to judge the layout in the
 * lab: a bed one block deep along each channel at its width (2.5 sqrt(Q)), lakes filled to their spill level; nothing
 * inside the exclusion circles. /watershed auto on|off paints chunks as they load (a few per tick); /watershed paint R
 * paints the loaded chunks within R chunks of the caller. Painted chunks are remembered (world/watershed/painted.txt).
 * /watershed paintall start [N] | pause | stop | status | memory H R S (op level 3) paints every chunk already
 * generated (on disk), N per tick (default 2, at most 8), without generating any, backing off while the server is slow; it resumes by itself after a restart
 * until stopped (PaintAll).
 */
@Mod(Watershed.MODID)
public final class Watershed {
    public static final String MODID = "watershed";
    static final Logger LOG = LogUtils.getLogger();

    static Network network;
    static final Set<Long> painted = new HashSet<>();
    static final ArrayDeque<Long> queue = new ArrayDeque<>();
    /**
     * Lakes lowered so they don't drown a structure in their basin (Baughn: a village in a valley stood among sheer water
     * walls, its columns kept dry and the rest filled): lake (Network.lakeAt) -> the highest water block. Saved in
     * world/watershed/lake-caps.txt.
     */
    static final java.util.Map<Long, Integer> caps = new java.util.HashMap<>();
    static boolean auto;
    static Path dir;
    static Compute compute;
    /** How far a structure or exclusion circle may lower a lake (blocks); deeper in its basin it is left dry. */
    static final int MAX_CAP_DROP = 2;

    /** Exclusion radius round each logout position (blocks). */
    static final double RADIUS = 96;

    public Watershed(IEventBus modBus, net.neoforged.fml.ModContainer container) {
        container.registerConfig(net.neoforged.fml.config.ModConfig.Type.LOCAL, Config.SPEC);
        Registry.register(modBus);
        LakeReservoirs.register();
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, Watershed::started);
        NeoForge.EVENT_BUS.addListener(RegisterCommandsEvent.class, Watershed::commands);
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Load.class, Watershed::chunkLoaded);
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Load.class, PaintAll::chunkLoaded);
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Load.class, Watershed::trackLoad);
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Unload.class, Watershed::trackUnload);
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, Watershed::tick);
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> Weather.tick(e.getServer()));
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> PaintAll.tick(e.getServer()));
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.server.ServerStoppingEvent.class, e -> {
            Lakes.stop();
            PaintAll.stopping();
            loadedChunks.clear();
        });
        modBus.addListener(net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent.class, e ->
            e.registrar("2").optional().playToClient(Weather.Feed.TYPE, Weather.Feed.CODEC, (p, ctx) -> WeatherHooks.feedSink.accept(p)));
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent.class, Watershed::loggedOut);
        // EA's wind turbine and wind sensor read the wind here (Baughn): the speed (m/s) in the overworld, NaN elsewhere
        modBus.addListener(net.neoforged.fml.event.lifecycle.InterModEnqueueEvent.class, e -> {
            java.util.function.ToDoubleBiFunction<Level, net.minecraft.core.BlockPos> wind = (lvl, pos) -> {
                if (!(lvl instanceof ServerLevel sl) || sl.dimension() != Level.OVERWORLD) return Double.NaN;
                double[] w = Weather.windAt(sl, pos.getX() + 0.5, pos.getZ() + 0.5);
                return w == null ? Double.NaN : Math.hypot(w[0], w[1]);
            };
            net.neoforged.fml.InterModComms.sendTo("eln", "wind", () -> wind);
            // and the rain and thunder there for its solar panels, weather sensor and the like (Baughn): {rain, thunder}
            // 0..1, null where Watershed doesn't model the weather
            java.util.function.BiFunction<Level, net.minecraft.core.BlockPos, double[]> weather = (lvl, pos) -> {
                double r = org.erisia.watershed.api.WatershedApi.rain(lvl, pos);
                return Double.isNaN(r) ? null : new double[]{r, org.erisia.watershed.api.WatershedApi.thunder(lvl, pos)};
            };
            net.neoforged.fml.InterModComms.sendTo("eln", "weather", () -> weather);
        });
    }

    static void started(ServerStartedEvent e) {
        paintFailures = 0;
        dir = e.getServer().getWorldPath(LevelResource.ROOT).resolve("watershed");
        Path p = dir.resolve("network.bin");
        try {
            if (Files.exists(p)) {
                network = Network.load(p);
                LOG.info("Watershed: {} segments, {} lake cells, {} exclusion circles", network.segmentCount, network.lakeKeys.length,
                    network.exclusions.size());
                loadExtraExclusions();
                Weather.load(dir, e.getServer().overworld().getSeed());
                Lakes.load(dir, e.getServer().overworld().getSeed());
            } else {
                LOG.info("Watershed: no network at {}", p);
                // the world computes its own (step 2a), unless world/watershed/no-compute exists
                if (!Files.exists(dir.resolve("no-compute"))) startCompute(e.getServer());
            }
            // (a line torn by a hard kill, or garbage, is skipped with a warning rather than losing the rest of the start)
            readLines(dir.resolve("painted.txt"), f -> painted.add(Long.parseLong(f[0])));
            readLines(dir.resolve("lake-caps.txt"), f -> {
                if (f.length == 2) caps.merge(Long.parseLong(f[0]), Integer.parseInt(f[1]), Math::min);
            });
            Path a = dir.resolve("auto");
            auto = Files.exists(a);
        } catch (IOException | RuntimeException ex) {
            LOG.error("Watershed: could not load {}", p, ex);
        }
        PaintAll.started(e.getServer());
    }

    /**
     * Each non-blank line of a file of ours (split on whitespace) to use; a line it can't parse (torn by a hard kill,
     * or garbage) is skipped with a warning rather than losing the rest. Read as Latin-1, so bad bytes can't throw.
     */
    static void readLines(Path p, java.util.function.Consumer<String[]> use) throws IOException {
        if (!Files.exists(p)) return;
        for (String l : Files.readAllLines(p, java.nio.charset.StandardCharsets.ISO_8859_1)) {
            if (l.isBlank()) continue;
            try {
                use.accept(l.trim().split("\\s+"));
            } catch (RuntimeException ex) {
                LOG.warn("Watershed: {}: skipping a bad line \"{}\"", p.getFileName(), l.trim());
            }
        }
    }

    /**
     * paint, but a paint that throws doesn't take the server down: logged, and the chunk goes on PaintAll's failed list
     * (paintall-failed.txt), which auto-paint, /watershed paint and the lakes skip too. Errors, stack overflows and
     * linkage errors are caught; running out of memory isn't. True if it painted.
     */
    static boolean safePaint(ServerLevel level, LevelChunk c) {
        try {
            paint(level, c);
            return true;
        } catch (RuntimeException | StackOverflowError | LinkageError ex) {
            PaintAll.recordFailure(c, ex);
            // (something wrong everywhere, not in one chunk: auto-paint goes off for this run rather than listing every
            // chunk round the players as failed)
            if (++paintFailures == MAX_PAINT_FAILURES && auto) {
                auto = false;
                LOG.warn("Watershed: {} chunks failed to paint this run; auto-paint is off until the server restarts", paintFailures);
            }
            return false;
        }
    }

    /** Paints failed outside paintall this server run (safePaint). */
    static int paintFailures;
    static final int MAX_PAINT_FAILURES = 20;

    /** A tick job on one chunk that threw: logged, and the tick goes on. */
    static void tickFailed(String what, long k, Throwable ex) {
        LOG.error("Watershed: {} of chunk [{}, {}] failed; skipped", what, ChunkPos.getX(k), ChunkPos.getZ(k), ex);
    }

    /** The domain: the world border's square (centred on 0), at most 16384 blocks from it either way. */
    static int domainHalf(net.minecraft.server.MinecraftServer server) {
        var b = server.overworld().getWorldBorder();
        double m = Math.max(Math.max(Math.abs(b.getMinX()), Math.abs(b.getMaxX())), Math.max(Math.abs(b.getMinZ()), Math.abs(b.getMaxZ())));
        int h = (int) Math.ceil(Math.min(16384, m) / 4) * 4;
        return Math.max(64, h);
    }

    static int spawnCell(net.minecraft.commands.CommandSourceStack src, boolean thunder) {
        if (Weather.cells == null) {
            src.sendFailure(Component.literal("No rain cells (no climate.bin)."));
            return 0;
        }
        var pos = src.getPosition();
        Weather.spawn(src.getServer().overworld(), pos.x, pos.z, thunder);
        src.sendSuccess(() -> Component.literal("A test " + (thunder ? "thunder cell" : "shower") + " over you for 5 minutes."), true);
        return 1;
    }

    static boolean startCompute(net.minecraft.server.MinecraftServer server) {
        if (compute != null && compute.phase != Compute.Phase.DONE && compute.phase != Compute.Phase.FAILED) return false;
        Set<String> ignore = new HashSet<>();
        try {
            Path ig = dir.resolve("ignore-players.txt");
            if (Files.exists(ig)) for (String l : Files.readAllLines(ig)) if (!l.isBlank()) ignore.add(l.trim());
        } catch (IOException ex) {
            LOG.warn("Watershed: ignore-players.txt", ex);
        }
        Config.apply();
        compute = new Compute(server, server.overworld(), dir, domainHalf(server), ignore, RADIUS);
        Thread t = new Thread(compute, "Watershed-compute");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
        LOG.info("Watershed: computing the network for the domain +-{} on a background thread", compute.half);
        return true;
    }

    /** The background compute finished (main thread). */
    static void computed(Path p) {
        try {
            network = Network.load(p);
            loadExtraExclusions();
            Weather.load(dir, compute != null ? compute.level.getSeed() : 0);
            Lakes.load(dir, compute != null ? compute.level.getSeed() : 0);
            LOG.info("Watershed: computed network: {} segments, {} lake cells, {} exclusion circles", network.segmentCount, network.lakeKeys.length,
                network.exclusions.size());
        } catch (IOException | RuntimeException ex) {
            LOG.error("Watershed: could not load the computed {}", p, ex);
        }
    }

    /** Circles added as players log out after the network was made (world/watershed/exclusions.txt: x z r). */
    static void loadExtraExclusions() {
        Path p = dir.resolve("exclusions.txt");
        if (network == null || !Files.exists(p)) return;
        try {
            for (String l : Files.readAllLines(p)) {
                String[] s = l.trim().split("\\s+");
                if (s.length >= 3) network.exclusions.add(new Network.Circle(Float.parseFloat(s[0]), Float.parseFloat(s[1]), Float.parseFloat(s[2])));
            }
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Watershed: exclusions.txt", ex);
        }
    }

    /** A player logging out in the overworld adds an exclusion circle there (Baughn: log off in your base). */
    static void loggedOut(net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent e) {
        if (network == null || dir == null || !(e.getEntity().level() instanceof ServerLevel sl) || sl.dimension() != Level.OVERWORLD) return;
        try {
            Path ig = dir.resolve("ignore-players.txt");
            if (Files.exists(ig) && Files.readAllLines(ig).stream().anyMatch(l -> l.trim().equals(e.getEntity().getStringUUID()))) return;
            double x = e.getEntity().getX(), z = e.getEntity().getZ();
            if (network.excluded(x, z) && network.exclusions.stream().anyMatch(c -> Math.hypot(c.x() - x, c.z() - z) < RADIUS / 4)) return;
            network.exclusions.add(new Network.Circle((float) x, (float) z, (float) RADIUS));
            Files.writeString(dir.resolve("exclusions.txt"), (float) x + " " + (float) z + " " + (float) RADIUS + "\n",
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ex) {
            LOG.warn("Watershed: exclusions.txt", ex);
        }
    }

    static void chunkLoaded(ChunkEvent.Load e) {
        if (!auto || network == null || !(e.getLevel() instanceof ServerLevel sl) || sl.dimension() != Level.OVERWORLD) return;
        long k = e.getChunk().getPos().pack();
        // (loaded by /watershed paintall, which paints it in its own time; a painted one is only passing through, and its
        // lake check, with its blocking structure lookup, waits for the next time it loads)
        if (PaintAll.holds(k)) return;
        if (!painted.contains(k)) {
            if (!PaintAll.failedKeys.contains(k)) queue.add(k);
        }
        else drainQueue.add(k);
    }

    static void tick(ServerTickEvent.Post e) {
        if (network == null) return;
        ServerLevel level = e.getServer().overworld();
        Lakes.tick(e.getServer());
        // auto: the loaded chunks round each player, nearest first (ChunkEvent.Load alone missed them)
        if (auto && queue.isEmpty() && e.getServer().getTickCount() % 10 == 0)
            for (var p : level.players()) {
                int pcx = p.getBlockX() >> 4, pcz = p.getBlockZ() >> 4;
                for (int r = 0; r <= 10 && queue.size() < 16; r++)
                    for (int dx = -r; dx <= r; dx++)
                        for (int dz = -r; dz <= r; dz++) {
                            if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                            long k = ChunkPos.pack(pcx + dx, pcz + dz);
                            if (!PaintAll.done(k) && !queue.contains(k) && loaded(level, pcx + dx, pcz + dz)) queue.add(k);
                        }
            }
        while (!drainQueue.isEmpty()) {
            long k = drainQueue.poll();
            LevelChunk c = level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k));
            if (c == null) continue;
            try {
                capLakes(level, c, structureBoxes(level, c));
                if (Lakes.active()) Lakes.loaded(c);
                else drain(level, c);
            } catch (RuntimeException | StackOverflowError | LinkageError ex) {
                tickFailed("the lake check", k, ex);
            }
        }
        if (queue.isEmpty()) return;
        for (int i = 0; i < 4 && !queue.isEmpty(); i++) {
            long k = queue.poll();
            LevelChunk c = level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k));
            if (c != null && !PaintAll.done(k)) safePaint(level, c);
        }
    }

    static void commands(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("watershed").requires(s -> s.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER))
            .then(Commands.literal("auto").then(Commands.literal("on").executes(c -> setAuto(c.getSource(), true)))
                .then(Commands.literal("off").executes(c -> setAuto(c.getSource(), false))))
            .then(Commands.literal("paint").then(Commands.argument("radius", IntegerArgumentType.integer(0, 16)).executes(c -> {
                var src = c.getSource();
                if (network == null) {
                    src.sendFailure(Component.literal("No network loaded (world/watershed/network.bin)."));
                    return 0;
                }
                int r = IntegerArgumentType.getInteger(c, "radius"), n = 0;
                ServerLevel level = src.getServer().overworld();
                BlockPos at = BlockPos.containing(src.getPosition());
                for (int dx = -r; dx <= r; dx++)
                    for (int dz = -r; dz <= r; dz++) {
                        LevelChunk ch = level.getChunkSource().getChunkNow((at.getX() >> 4) + dx, (at.getZ() >> 4) + dz);
                        if (ch != null && !PaintAll.done(ch.getPos().pack()) && safePaint(level, ch)) n++;
                    }
                int fn = n;
                src.sendSuccess(() -> Component.literal("Painted " + fn + " chunks."), true);
                return n;
            })))
            .then(PaintAll.command())
            .then(Commands.literal("wet").executes(c -> {
                var src = c.getSource();
                var pos = src.getPosition();
                float[] g = Weather.wetGrid(src.getServer().overworld(), pos.x, pos.z, src.getServer().overworld().getGameTime());
                double w = g[4 + (Weather.WET_N / 2) * Weather.WET_N + Weather.WET_N / 2];
                src.sendSuccess(() -> Component.literal(String.format("Stream wetness here %.2f (mean 1; %s); a 1-block bed runs %.0f%% full, a 2-block bed %.0f%%",
                    w, Weather.wetOverride != null ? "overridden" : "from the rain", 100 * org.erisia.watershed.core.FlowStats.waterWidth(1, w),
                    100 * org.erisia.watershed.core.FlowStats.waterWidth(2, w))), false);
                return 1;
            }).then(Commands.literal("set").then(Commands.argument("wetness", com.mojang.brigadier.arguments.DoubleArgumentType.doubleArg(0, 100)).executes(c -> {
                double v = com.mojang.brigadier.arguments.DoubleArgumentType.getDouble(c, "wetness");
                Weather.wetOverride = v;
                Weather.wet.clear();
                c.getSource().sendSuccess(() -> Component.literal("Stream wetness set to " + v + " everywhere (test; /watershed wet clear to go back to the rain)."), true);
                return 1;
            }))).then(Commands.literal("clear").executes(c -> {
                Weather.wetOverride = null;
                Weather.wet.clear();
                c.getSource().sendSuccess(() -> Component.literal("Stream wetness follows the rain again."), true);
                return 1;
            })))
            .then(Commands.literal("lake").executes(c -> {
                var src = c.getSource();
                BlockPos at = BlockPos.containing(src.getPosition());
                String msg = Lakes.describe(src.getServer().overworld(), at.getX(), at.getZ());
                src.sendSuccess(() -> Component.literal(msg), false);
                return 1;
            }).then(Commands.literal("set").then(Commands.argument("stage", com.mojang.brigadier.arguments.DoubleArgumentType.doubleArg(-64, 320)).executes(c -> {
                var src = c.getSource();
                BlockPos at = BlockPos.containing(src.getPosition());
                String msg = Lakes.setStage(src.getServer().overworld(), at.getX(), at.getZ(), com.mojang.brigadier.arguments.DoubleArgumentType.getDouble(c, "stage"));
                src.sendSuccess(() -> Component.literal(msg), true);
                return 1;
            }))).then(Commands.literal("advance").then(Commands.argument("days", IntegerArgumentType.integer(1, 60)).executes(c -> {
                int d = IntegerArgumentType.getInteger(c, "days");
                Lakes.offset += d * 20L;
                c.getSource().sendSuccess(() -> Component.literal("Lakes run " + d + " game days ahead (" + Lakes.offset / 20 + " in all; the rain of those days)."), true);
                return d;
            }))))
            .then(Commands.literal("why").executes(c -> {   // (what the painter sees at the caller's column)
                var src = c.getSource();
                if (network == null) return 0;
                ServerLevel level = src.getServer().overworld();
                BlockPos at = BlockPos.containing(src.getPosition());
                int x = at.getX(), z = at.getZ();
                LevelChunk ch = level.getChunkAt(at);
                int hm = ch.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15), top = ground(level, x, z, hm);
                BlockState g = level.getBlockState(new BlockPos(x, top, z));
                StringBuilder sb = new StringBuilder("(" + x + "," + z + ") hm " + hm + " ground " + top + " " + g + " full "
                    + g.isCollisionShapeFullBlock(level, new BlockPos(x, top, z)) + "; excluded " + network.excluded(x + 0.5, z + 0.5)
                    + "; lake " + network.lakeLevel(x, z) + "; marsh " + network.marsh(x, z) + "; painted " + painted.contains(ch.getPos().pack())
                    + "; biome " + level.getBiome(new BlockPos(x, top + 1, z)).unwrapKey().map(k -> k.identifier().toString()).orElse("?") + " frozen " + frozen(level, x, top + 1, z));
                for (var st : level.structureManager().startsForStructure(ch.getPos().x(), ch.getPos().z(), s0 -> true)) {
                    sb.append("; structure ").append(level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE)
                        .getKey(st.getStructure())).append(" ").append(st.getPieces().size()).append(" pieces ").append(st.getBoundingBox())
                        .append(inStructure(keepDry(st), x, top, z) ? " (keeps it dry)" : "");
                }
                double near = 1e9, w = 0;
                for (Network.Segment s : network.segmentsIn(ch.getPos().x(), ch.getPos().z()))
                    if (s.distance(x + 0.5, z + 0.5) < near) { near = s.distance(x + 0.5, z + 0.5); w = s.width(); }
                sb.append("; nearest segment ").append(String.format("%.2f", near)).append(" w ").append(String.format("%.2f", w));
                String why = skips.get(BlockPos.asLong(x, 0, z));
                if (why != null) sb.append("; left alone: ").append(why);
                Shaper.Bed b = Shaper.bedAt(network, x, z);
                if (b != null) sb.append("; bed ").append(b.y()).append(" (compute ground ").append(b.g()).append(")");
                src.sendSuccess(() -> Component.literal(sb.toString()), false);
                return 1;
            }))
            .then(Commands.literal("weather").executes(c -> {
                var src = c.getSource();
                if (Weather.cells == null) {
                    src.sendFailure(Component.literal("No rain cells (no climate.bin)."));
                    return 0;
                }
                ServerLevel level = src.getServer().overworld();
                var pos = src.getPosition();
                long t = level.getGameTime();
                var cs = Weather.near(t, pos.x, pos.z, 1536);
                BlockPos top = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, BlockPos.containing(pos));
                StringBuilder sb = new StringBuilder(String.format("Rain level here %.2f (climate x%.2f); server: raining on the ground here %s, thunder %s; "
                        + "precipitation %s; snow/ice ticks under showers %d, dry %d, vanilla %d; "
                        + "vanilla weather cycle %s; wind %.1f, %.1f m/s; for other mods (WatershedApi): rain %.2f, thunder %.2f; %d cells within 1.5 km:",
                    Weather.levelAt(level, pos.x, pos.z), Weather.cells.climate(pos.x, pos.z), level.isRainingAt(top),
                    Weather.thunderAt(level, top.getX() >> 4, top.getZ() >> 4), level.precipitationAt(top),
                    Weather.precipitationTicks[1], Weather.precipitationTicks[2], Weather.precipitationTicks[0],
                    level.getGameRules().get(net.minecraft.world.level.gamerules.GameRules.ADVANCE_WEATHER) ? "on" : "off",
                    Weather.sample(Weather.windU, pos.x, pos.z), Weather.sample(Weather.windV, pos.x, pos.z),
                    org.erisia.watershed.api.WatershedApi.rain(level, top), org.erisia.watershed.api.WatershedApi.thunder(level, top), cs.size()));
                for (var cell : cs) {
                    double[] p = cell.pos(t), v = cell.velocity(t);
                    sb.append(String.format("%n %s r %.0f at %.0f %.0f (%.0f blocks), moving %.1f b/s, %.0f%% through its life, peak %.2f",
                        cell.thunder() ? "THUNDER" : "shower", cell.radius(), p[0], p[1], Math.hypot(p[0] - pos.x, p[1] - pos.z),
                        Math.hypot(v[0], v[1]) * 20, 100.0 * (t - cell.birth()) / cell.life(), cell.peak()));
                }
                src.sendSuccess(() -> Component.literal(sb.toString()), false);
                return 1;
            }).then(Commands.literal("spawn").executes(c -> spawnCell(c.getSource(), false))
                .then(Commands.literal("thunder").executes(c -> spawnCell(c.getSource(), true)))))
            .then(Commands.literal("status").executes(c -> {
                c.getSource().sendSuccess(() -> Component.literal(compute == null ? "No compute has run." : compute.status()), false);
                return 1;
            }))
            .then(Commands.literal("compute").executes(c -> {
                var src = c.getSource();
                if (!painted.isEmpty()) {
                    src.sendFailure(Component.literal(painted.size() + " chunks are already painted with the current network; not recomputing."));
                    return 0;
                }
                boolean ok = startCompute(src.getServer());
                src.sendSuccess(() -> Component.literal(ok ? "Computing the network in the background (/watershed status)." : "A compute is already running."), true);
                return ok ? 1 : 0;
            }))
            .then(Commands.literal("info").executes(c -> {
                var src = c.getSource();
                src.sendSuccess(() -> Component.literal(network == null ? "No network." : "Network: " + network.segmentCount + " segments, "
                    + network.lakeKeys.length + " lake cells; " + painted.size() + " chunks painted; auto " + auto), false);
                return 1;
            })));
    }

    static int setAuto(net.minecraft.commands.CommandSourceStack src, boolean on) {
        auto = on;
        try {
            Files.createDirectories(dir);
            if (on) Files.writeString(dir.resolve("auto"), "on\n");
            else Files.deleteIfExists(dir.resolve("auto"));
        } catch (IOException ex) {
            LOG.warn("Watershed: auto flag", ex);
        }
        src.sendSuccess(() -> Component.literal("Watershed auto-paint " + (on ? "on" : "off")), true);
        return 1;
    }

    /**
     * Is the column at the ground natural, as far as painting reaches (4 down to 4 up): air, fluids, plants, ground and
     * rock, trees, snow and ice; nothing built (planks, wool, cobblestone, bricks, fences, glass...)?
     */
    static boolean natural(ServerLevel level, int x, int top, int z) {
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int y = top - 4; y <= top + 4; y++) {
            BlockState s = level.getBlockState(p.set(x, y, z));
            if (s.isAir() || !s.getFluidState().isEmpty() || clearable(s) || s.hasBlockEntity() && s.getBlock() instanceof StreamBedBlock) continue;
            if (s.is(net.minecraft.tags.BlockTags.DIRT) || s.is(net.minecraft.tags.BlockTags.BASE_STONE_OVERWORLD) || s.is(net.minecraft.tags.BlockTags.SAND)
                || s.is(net.minecraft.tags.BlockTags.LOGS) || s.is(net.minecraft.tags.BlockTags.LEAVES) || s.is(net.minecraft.tags.BlockTags.SNOW)
                || s.is(net.minecraft.tags.BlockTags.ICE) || s.is(net.minecraft.tags.BlockTags.TERRACOTTA) || s.is(net.minecraft.tags.BlockTags.STONE_ORE_REPLACEABLES)
                || s.is(net.minecraft.tags.BlockTags.DEEPSLATE_ORE_REPLACEABLES) || s.is(net.neoforged.neoforge.common.Tags.Blocks.ORES)
                || s.is(Blocks.GRAVEL) || s.is(Blocks.CLAY) || s.is(Blocks.MOSS_BLOCK) || s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.SANDSTONE)
                || s.is(Blocks.RED_SANDSTONE) || s.is(Blocks.CALCITE) || s.is(Blocks.DRIPSTONE_BLOCK) || s.is(Blocks.POWDER_SNOW)
                || s.is(Registry.STREAM_BED.get()) || s.getBlock() instanceof StreamBedBlock)
                continue;
            return false;
        }
        return true;
    }

    static boolean clearable(BlockState s) {
        return s.isAir() || s.canBeReplaced() || s.is(net.minecraft.tags.BlockTags.FLOWERS) || s.is(net.minecraft.tags.BlockTags.REPLACEABLE);
    }

    /**
     * The real ground under (x, z), from the heightmap's top block down: floating blocks (rift debris, AdventurAgent saw
     * a stream run over riftstone at y 207 and pour 140 blocks; or an overhang) are skipped where 3+ blocks of air or
     * fluid lie under them within 48 blocks; at most 4 such hops.
     */
    /** Why the painter left stream columns alone (column key -> reason; for /watershed why, this session). */
    static final java.util.Map<Long, String> skips = new java.util.HashMap<>();

    /** A tree's leaves over column (x, z) a few blocks up: the compute's heightmap may have stood on its trunk or canopy. */
    static boolean treeTop(ServerLevel level, int x, int z, int top) {
        for (int y = top + 1; y <= top + 12; y++) {
            BlockState s = level.getBlockState(new BlockPos(x, y, z));
            if (Lakes.wildLeaves(s) || Lakes.woody(s)) return true;
        }
        return false;
    }

    static int ground(ServerLevel level, int x, int z, int top) {
        int y = top;
        int min = level.getMinY();
        for (int hop = 0; hop < 4; hop++) {
            int gap = 0, yy = y - 1;
            boolean found = false;
            for (; yy > Math.max(min, y - 48); yy--) {
                BlockState s = level.getBlockState(new BlockPos(x, yy, z));
                if (s.isAir() || !s.getFluidState().isEmpty() && s.getFluidState().isSource() == false) gap++;
                else if (gap >= 3) { found = true; break; }
                else break;
            }
            if (!found) return y;
            y = yy;
        }
        return y;
    }

    /**
     * The part of a trickle (under a block wide) that touches block (x, z): the segment clipped to the block's square
     * grown by its half-width (so neighbouring beds' grooves meet), in block-local coordinates, appended as
     * (x1, z1, x2, z2, width).
     */
    static void clip(Network.Segment s, int x, int z, java.util.List<Float> out) {
        if (s == null) return;
        double r = Math.max(1.0 / 16, s.width() / 2);
        double ax = s.x1() - x, az = s.z1() - z, bx = s.x2() - x, bz = s.z2() - z;
        double t0 = 0, t1 = 1, dx = bx - ax, dz = bz - az;
        double[][] lim = {{-dx, ax - (-r)}, {dx, (1 + r) - ax}, {-dz, az - (-r)}, {dz, (1 + r) - az}};
        for (double[] l : lim) {
            if (l[0] == 0) {
                if (l[1] < 0) return;
                continue;
            }
            double t = l[1] / l[0];
            if (l[0] < 0) t0 = Math.max(t0, t);
            else t1 = Math.min(t1, t);
            if (t0 > t1) return;
        }
        out.add((float) (ax + t0 * dx));
        out.add((float) (az + t0 * dz));
        out.add((float) (ax + t1 * dx));
        out.add((float) (az + t1 * dz));
        out.add(s.width());
    }

    /**
     * Would a water source at (x, y, z) stay put: every side at that height solid ground or water (AdventurAgent: a
     * source painted at a knoll's foot or a terrace's edge poured down the slope as a cascade or a dome)? Unloaded
     * neighbours count as open.
     */
    static boolean contained(ServerLevel level, int x, int y, int z) {
        for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            BlockPos n = new BlockPos(x + d.getStepX(), y, z + d.getStepZ());
            if (!Watershed.loaded(level, n)) return false;
            BlockState s = level.getBlockState(n);
            if (s.getFluidState().isSource() || s.is(Registry.STREAM_BED.get())) continue;
            if (!s.isCollisionShapeFullBlock(level, n)) return false;
        }
        return true;
    }

    /**
     * The boxes a structure keeps dry: its pieces' boxes grown by 4; a town's (8+ pieces) whole box too, grown by 3
     * (AdventurAgent: a modded town's plaza lay between its pieces and got wet; but a small ruin's whole box, 56 x 61,
     * cut a brook off dead on open grass).
     */
    static List<net.minecraft.world.level.levelgen.structure.BoundingBox> keepDry(net.minecraft.world.level.levelgen.structure.StructureStart st) {
        List<net.minecraft.world.level.levelgen.structure.BoundingBox> out = new java.util.ArrayList<>();
        // (only the pieces: a big structure's whole box kept a river that had no way round it dry across a whole illager
        // camp; Baughn: "the Pillagers had it coming". The routing bends round the whole box where it can: Compute.dry)
        for (var pc : st.getPieces())
            if (!(pc instanceof mods.eln.oil.OilLakePiece))   // (EA's buried oil lakes: their box reaches valley floors)
                out.add(pc.getBoundingBox().inflatedBy(4));
        return out;
    }

    /** In a structure's box, at the ground's height band (a mineshaft's box deep below doesn't count)? */
    static boolean inStructure(List<net.minecraft.world.level.levelgen.structure.BoundingBox> boxes, int x, int top, int z) {
        for (var b : boxes)
            if (x >= b.minX() && x <= b.maxX() && z >= b.minZ() && z <= b.maxZ() && b.maxY() >= top - 2 && b.minY() <= top + 4) return true;
        return false;
    }

    /** A stream bed in place of the ground block at (x, y, z) (a full block, no block entity), the plant over it gone. */
    static void streamBed(ServerLevel level, int x, int y, int z, java.util.List<Float> pieces) {
        BlockPos p = new BlockPos(x, y, z);
        BlockState host = level.getBlockState(p);
        if (host.is(Registry.STREAM_BED.get()) || host.hasBlockEntity() || !host.getFluidState().isEmpty()
            || !host.isCollisionShapeFullBlock(level, p)) return;
        if (Shaper.rocky(host) || host.is(net.minecraft.tags.BlockTags.SNOW) || host.is(net.minecraft.tags.BlockTags.ICE))
            host = Blocks.GRAVEL.defaultBlockState();   // (Baughn: carving bare stone looked wrong; a groove in snow too)
        level.setBlock(p, Registry.STREAM_BED.get().defaultBlockState(), 2 | 16);
        float[] arr = new float[pieces.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = pieces.get(i);
        if (level.getBlockEntity(p) instanceof StreamBedEntity e) e.set(host, arr);
        BlockPos above = p.above();
        if (!level.getBlockState(above).isAir() && clearable(level.getBlockState(above))) level.setBlock(above, Blocks.AIR.defaultBlockState(), 2 | 16);
    }

    /**
     * A lake over a structure's (or an exclusion circle's) ground drops to that ground, here and in every loaded chunk already painted (Baughn: a
     * valley village stood among sheer water walls). Runs as a chunk is painted, and again whenever a painted chunk loads.
     */
    static void capLakes(ServerLevel level, LevelChunk c, List<net.minecraft.world.level.levelgen.structure.BoundingBox> boxes) {
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ();
        boolean lowered = false;
        for (int x = x0; x < x0 + 16; x++)
            for (int z = z0; z < z0 + 16; z++) {
                int hl = Lakes.lakeAt(x, z);
                long lake = Lakes.active() ? (hl < 0 ? 0 : Lakes.id(hl)) : network.lakeAt(x, z);
                if (lake == 0) continue;
                int top = ground(level, x, z, c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15));
                // (an exclusion circle, round a base or a logout spot, too: Baughn saw a wall at one's edge)
                int wt = Lakes.active() ? Lakes.waterTop(hl) : waterTop(lake, network.lakeLevel(x, z));
                // (exclusion circles only: structures drown, Baughn 2026-10-24)
                if (!network.excluded(x + 0.5, z + 0.5) || wt <= top) continue;
                // (already under water there, as generated: an ocean ruin or shipwreck in a sea-level lake. Capping the
                // lake at its floor drained a whole bay 16 blocks down, Baughn at (2130, -1784))
                if (level.getBlockState(new BlockPos(x, top + 1, z)).is(Blocks.WATER)) continue;
                // (a base at the shore lowers the lake a block or two; deeper in its basin it is left dry instead of the
                // lake going: Baughn saw a 140k m² lake vanish 16 blocks down, a second after he arrived)
                int natural = Lakes.active() ? Lakes.top[hl] : (int) Math.floor(network.lakeLevel(x, z));
                if (natural - top > MAX_CAP_DROP) continue;
                caps.put(lake, top);
                lowered = true;
                try {
                    Files.createDirectories(dir);
                    Files.writeString(dir.resolve("lake-caps.txt"), lake + " " + top + "\n", java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
                } catch (IOException ex) {
                    LOG.warn("Watershed: lake-caps.txt", ex);
                }
            }
        // (the loaded painted chunks only, from the index of loaded chunks: walking all of painted, a million keys, took
        // tens of ms)
        if (lowered && Lakes.active()) {
            for (long k : loadedChunks.toLongArray())
                if (k != c.getPos().pack() && painted.contains(k) && loaded(level, ChunkPos.getX(k), ChunkPos.getZ(k)))
                    Lakes.loaded(level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k)));
        } else if (lowered)
            for (long k : loadedChunks.toLongArray()) {
                if (!painted.contains(k)) continue;
                LevelChunk o = level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k));
                if (o != null && o != c) drain(level, o, PaintAll.inPaint);
            }
    }

    /**
     * The overworld chunks loaded now (ChunkEvent.Load / Unload): capLakes' walk, which tests painted itself (so the
     * chunks loaded before started() read painted.txt are in it too). Cleared when the server stops.
     */
    static final it.unimi.dsi.fastutil.longs.LongOpenHashSet loadedChunks = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

    static void trackLoad(ChunkEvent.Load e) {
        if (e.getLevel() instanceof ServerLevel sl && sl.dimension() == Level.OVERWORLD) loadedChunks.add(e.getChunk().getPos().pack());
    }

    static void trackUnload(ChunkEvent.Unload e) {
        if (e.getLevel() instanceof ServerLevel sl && sl.dimension() == Level.OVERWORLD) loadedChunks.remove(e.getChunk().getPos().pack());
    }

    static List<net.minecraft.world.level.levelgen.structure.BoundingBox> structureBoxes(ServerLevel level, LevelChunk c) {
        List<net.minecraft.world.level.levelgen.structure.BoundingBox> boxes = new java.util.ArrayList<>();
        for (var st : level.structureManager().startsForStructure(c.getPos().x(), c.getPos().z(), s0 -> true)) boxes.addAll(keepDry(st));
        return boxes;
    }

    /** structureBoxes from the starts loaded now only (an unloaded start is left out). */
    static List<net.minecraft.world.level.levelgen.structure.BoundingBox> loadedStructureBoxes(ServerLevel level, LevelChunk c) {
        List<net.minecraft.world.level.levelgen.structure.BoundingBox> boxes = new java.util.ArrayList<>();
        for (var e : c.getAllReferences().entrySet())
            for (long k : e.getValue()) {
                // (a full chunk loaded now, or a start paintall loaded and holds: anything else could be loaded, or
                // generated, by the lookup even without asking it to load, where some ticket covers its chunk)
                if (!loaded(level, ChunkPos.getX(k), ChunkPos.getZ(k)) && !PaintAll.startLoaded(k)) continue;
                var start = level.getChunkSource().getChunk(ChunkPos.getX(k), ChunkPos.getZ(k), net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS, false);
                if (start == null) continue;
                var st = level.structureManager().getStartForStructure(e.getKey(), start);
                if (st != null && st.isValid()) boxes.addAll(keepDry(st));
            }
        return boxes;
    }

    static final ArrayDeque<Long> drainQueue = new ArrayDeque<>();

    /** The highest water block of a lake at level lv, lowered or not. */
    static int waterTop(long lake, float lv) {
        int to = (int) Math.floor(lv);
        Integer cap = caps.get(lake);
        return cap == null ? to : Math.min(to, cap);
    }

    /** A painted chunk's lake water above its lake's (new) cap goes (sources only: what the painter put there). */
    static void drain(ServerLevel level, LevelChunk c) {
        drain(level, c, false);
    }

    /** loadedStarts: only the structure starts loaded now count (paintall: a lookup of another would load it on the spot,
     *  or generate it). */
    static void drain(ServerLevel level, LevelChunk c, boolean loadedStarts) {
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ(), n = 0;
        List<net.minecraft.world.level.levelgen.structure.BoundingBox> boxes = null;
        for (int x = x0; x < x0 + 16; x++)
            for (int z = z0; z < z0 + 16; z++) {
                long lake = network.lakeAt(x, z);
                Integer cap = lake == 0 ? null : caps.get(lake);
                if (cap == null || network.excluded(x + 0.5, z + 0.5)) continue;   // (never painted: a base's own water stays)
                if (boxes == null) boxes = loadedStarts ? loadedStructureBoxes(level, c) : structureBoxes(level, c);
                int top = ground(level, x, z, c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15));
                if (inStructure(boxes, x, top, z)) continue;   // (nor a structure's: its well stays)
                int to = (int) Math.floor(network.lakeLevel(x, z));
                for (int y = to; y > cap; y--) {
                    BlockPos p = new BlockPos(x, y, z);
                    if (level.getBlockState(p).is(Blocks.WATER) && level.getFluidState(p).isSource()) {
                        level.setBlock(p, Blocks.AIR.defaultBlockState(), 2 | 16);
                        n++;
                    }
                }
            }
        if (n > 0) c.markUnsaved();
    }

    /** A painted chunk's stream beds in ice or snow biomes (painted before Baughn ruled them out) back to their ground. */
    static void thaw(ServerLevel level, LevelChunk c) {
        List<BlockPos> beds = new java.util.ArrayList<>();
        for (var be : c.getBlockEntities().values())
            if (be instanceof StreamBedEntity sb && frozen(level, sb.getBlockPos().getX(), sb.getBlockPos().getY() + 1, sb.getBlockPos().getZ()))
                beds.add(sb.getBlockPos());
        for (BlockPos p : beds)
            if (level.getBlockEntity(p) instanceof StreamBedEntity sb)
                level.setBlock(p, sb.host != null ? sb.host : Blocks.DIRT.defaultBlockState(), 2 | 16);
        if (!beds.isEmpty()) c.markUnsaved();
    }

    /** Cold enough for snow here (an ice or snow biome): no streams or lakes at all (Baughn: a lake up there froze; there
     *  shouldn't be one). */
    static boolean frozen(ServerLevel level, int x, int y, int z) {
        BlockPos p = new BlockPos(x, y, z);
        if (coldBiome(level, x, y, z)) return true;
        // (not loaded: the biome alone; reading its blocks would load the chunk on the spot, generating it if it isn't
        // full: Lakes.frozen asks at a lake's cell, which may lie many chunks from the one being painted)
        if (!loaded(level, x >> 4, z >> 4)) return false;
        // snowy ground in a biome that isn't (Terralith's rocky mountains: AdventurAgent found streams down their snow)
        BlockState g = level.getBlockState(p.below()), a = level.getBlockState(p);
        if (g.getBlock() instanceof StreamBedBlock && level.getBlockEntity(p.below()) instanceof StreamBedEntity sb && sb.host != null) g = sb.host;
        return g.is(net.minecraft.tags.BlockTags.SNOW) || g.is(net.minecraft.tags.BlockTags.ICE) || a.is(Blocks.SNOW) || a.is(Blocks.POWDER_SNOW);
    }

    /** Is p's chunk loaded at full now? (hasChunkAt only asks whether a ticket covers it: reading a chunk that is covered
     *  but not loaded yet loads it on the spot, generating it if it isn't full.) */
    static boolean loaded(ServerLevel level, BlockPos p) {
        return loaded(level, p.getX() >> 4, p.getZ() >> 4);
    }

    /** Chunk (cx, cz) loaded at full now (false off the server thread). */
    static boolean loaded(ServerLevel level, int cx, int cz) {
        return level.getChunkSource().getChunkNow(cx, cz) != null;
    }

    /** An ice or snow biome at (x, y, z). (level.getBiome reads a loaded chunk's biomes, and can block on one being
     *  loaded in a ticket's ring: for a chunk that isn't loaded, coldGeneratedBiome.) */
    static boolean coldBiome(ServerLevel level, int x, int y, int z) {
        BlockPos p = new BlockPos(x, y, z);
        return level.getBiome(p).value().coldEnoughToSnow(p, level.getSeaLevel());
    }

    /** As generated: the world generator's biome at (x, y, z), from the level's uncached biome resolver (the biome
     *  source and its climate sampler; 26.3 has no getNoiseBiome(..., sampler) on the source itself), never touching a
     *  chunk. */
    static boolean coldGeneratedBiome(ServerLevel level, int x, int y, int z) {
        var b = level.getUncachedNoiseBiome(net.minecraft.core.QuartPos.fromBlock(x), net.minecraft.core.QuartPos.fromBlock(y),
            net.minecraft.core.QuartPos.fromBlock(z));
        BlockPos p = new BlockPos(x, y, z);
        return b.value().coldEnoughToSnow(p, level.getSeaLevel());
    }

    /**
     * Plants left hanging after the painting (Baughn: floating tall grass and peonies: a bed or a lake took the ground or
     * the lower half of a tall plant, flags 2 | 16 send no updates): near each column's ground, a plant that can't stay
     * goes (not inside the exclusion circles). Returns the blocks removed.
     */
    static int unfloat(ServerLevel level, LevelChunk c) {
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ(), n = 0;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int x = x0; x < x0 + 16; x++)
            for (int z = z0; z < z0 + 16; z++) {
                if (network.excluded(x + 0.5, z + 0.5)) continue;
                // (the heightmap stops under a stream bed, which has no collision: a tall plant's top can stand 5 above)
                int top = c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
                for (int y = top - 3, end = top + 4; y <= end; y++) {
                    BlockState s = level.getBlockState(p.set(x, y, z));
                    if (s.isAir() || !s.getFluidState().isEmpty() || !clearable(s) || s.canSurvive(level, p)) continue;
                    level.setBlock(p, Blocks.AIR.defaultBlockState(), 2 | 16);
                    n++;
                    end = Math.max(end, y + 2);   // (what stood on it)
                }
            }
        if (n > 0) c.markUnsaved();
        return n;
    }

    /** The last paint's phases (ns): structures, lake caps, columns, lakes' sync, the rest (PaintAll logs slow paints). */
    static final long[] paintPhases = new long[5];

    /** Paint one chunk: lakes up to their level, then the channels' beds. Flags 2 | 16: no neighbour shape updates. */
    static void paint(ServerLevel level, LevelChunk c) {
        long t0 = System.nanoTime(), t1, t2, t3, t4;
        painted.add(c.getPos().pack());
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ();
        BlockState water = Blocks.WATER.defaultBlockState();
        List<Network.Segment> segs = network.segmentsIn(c.getPos().x(), c.getPos().z());
        // structures' pieces (AdventurAgent: a modded town's plaza between its pieces got wet; now only where a river has no way round)
        List<net.minecraft.world.level.levelgen.structure.BoundingBox> boxes = new java.util.ArrayList<>();
        for (var st : level.structureManager().startsForStructure(c.getPos().x(), c.getPos().z(), s0 -> true)) boxes.addAll(keepDry(st));
        int changed = 0, skipped = 0;
        t1 = System.nanoTime();
        capLakes(level, c, boxes);
        t2 = System.nanoTime();
        for (int x = x0; x < x0 + 16; x++)
            for (int z = z0; z < z0 + 16; z++) {
                if (network.excluded(x + 0.5, z + 0.5)) continue;
                int top = ground(level, x, z, c.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15));
                // into a structure's piece (the routing bends round them where it can) only through natural ground (Baughn:
                // "only where the painting is through natural materials"); elsewhere the stream goes underground there
                // (AdventurAgent: a marsh flooded a desert village's plaza)
                if (inStructure(boxes, x, top, z) && !natural(level, x, top, z)) {
                    if (skips.size() < 100000) skips.put(BlockPos.asLong(x, 0, z), "underground: a structure's built blocks");
                    continue;
                }
                // ice and snow: no lakes, marsh or springs here; streams were left out of frozen ground by the
                // network (per basin: per column they came and went on snowy mountains, Baughn)
                boolean cold = frozen(level, x, top + 1, z);
                if (Lakes.active() && Lakes.lakeAt(x, z) >= 0) continue;   // (the lakes' own: Lakes.syncChunk, below)
                float lv = network.lakeLevel(x, z);
                if (!Float.isNaN(lv) && waterTop(network.lakeAt(x, z), lv) <= top && (int) Math.floor(lv) > top) continue;   // (a lowered lake's dry bed)
                if (!Float.isNaN(lv) && (int) Math.floor(lv) > top && !cold) {   // (a dry shore column: the inflowing brook's bed goes on)
                    int to = waterTop(network.lakeAt(x, z), lv);
                    for (int y = top + 1; y <= to; y++) {
                        BlockPos p = new BlockPos(x, y, z);
                        if (clearable(level.getBlockState(p))) {
                            level.setBlock(p, water, 2 | 16);
                            changed++;
                        }
                    }
                    continue;
                }
                // every stream is a bed, at any width, and a spring only where its brook tapers in: vanilla water in a
                // stream spilled once a neighbouring column was dug a step lower (Baughn saw floods); lakes alone are water
                java.util.List<Float> pieces = new java.util.ArrayList<>();
                for (Network.Segment s : segs) if (s.width() >= 0) clip(s, x, z, pieces);
                // wetland round the brooks, not over them (AdventurAgent: a groove stopped short where it entered a marsh)
                if (pieces.isEmpty()) {
                    if (network.marsh(x, z) && !cold) changed += Wetland.paint(level, x, top, z);
                    else if (!cold && !segs.isEmpty()) changed += Shaper.bank(level, network, x, top, z);
                    continue;
                }
                // the bed's level from the profile, the ground dug or filled to it; only where the stream's line passes
                // (a column the groove only grazed kept its own height: water on top of the bank, Baughn's staircase)
                Shaper.Bed pb = Shaper.bedAt(segs, x, z);
                if (pb == null) continue;
                int top0 = top;
                top = Shaper.untree(level, network, x, z, top);   // (a tree on the stream's line: leaned aside or taken out)
                // (a tree's old top, or the compute's ground under a tree, differs from the ground now: Shaper.shape)
                int yb = Shaper.shape(level, x, z, top, pb, top != top0 || treeTop(level, x, z, top));
                if (yb == Integer.MIN_VALUE) {
                    if (skips.size() < 100000) skips.put(BlockPos.asLong(x, 0, z), Shaper.skip);
                    skipped++;
                    continue;
                }
                changed++;
                Shaper.Fall fall = yb == pb.y() ? Shaper.cascadeIn(network, x, z, pb) : null;
                if (fall != null && fall.top() - yb >= 2) level.setBlock(new BlockPos(x, yb, z), Blocks.GRAVEL.defaultBlockState(), 2 | 16);
                streamBed(level, x, yb, z, pieces);
                if (level.getBlockEntity(new BlockPos(x, yb, z)) instanceof StreamBedEntity e) e.setSpeed(fall != null ? 2 : Shaper.speed(network, x, z, pb));
                if (fall != null) Shaper.fall(level, network, x, yb, z, fall, pieces);   // (under a drop: the falling water over the bed)
            }
        if (changed > 0) c.markUnsaved();
        if (skipped > 0) LOG.debug("Watershed: chunk {}: {} stream columns left alone (the ground changed since the compute)", c.getPos(), skipped);
        t3 = System.nanoTime();
        if (Lakes.active()) Lakes.syncChunk(level, c);
        t4 = System.nanoTime();
        if (changed > 0 || Lakes.active()) unfloat(level, c);
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("painted.txt"), c.getPos().pack() + "\n", java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ex) {
            LOG.warn("Watershed: painted.txt", ex);
        }
        long t5 = System.nanoTime();
        paintPhases[0] = t1 - t0;
        paintPhases[1] = t2 - t1;
        paintPhases[2] = t3 - t2;
        paintPhases[3] = t4 - t3;
        paintPhases[4] = t5 - t4;
    }
}
