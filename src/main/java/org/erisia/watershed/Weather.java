package org.erisia.watershed;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import org.erisia.watershed.core.Cells;
import org.erisia.watershed.core.Climate;
import org.erisia.watershed.core.RainCells;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Rain cells and wind on the server (notes/hydro/STEP3-PLAN.md): the climate's wind and rain maps
 * (world/watershed/climate.bin, from the compute), the cells (core.RainCells), test cells from /watershed weather
 * spawn, and the feed: once a second each overworld player gets the cells within FEED blocks, the climate factor and
 * the wind where they stand.
 */
public final class Weather {
    static final double FEED = 1536;
    static RainCells cells;
    static int nc, half, step;
    static float[] windU, windV, rain, ground;
    /** Rain level per loaded chunk near players (centre of the chunk, cells x climate), rebuilt once a second: what the
     *  server's rain checks read (one lookup, Argon: isRainingAt runs per entity per tick). */
    static it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap chunkRain = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap();
    static it.unimi.dsi.fastutil.longs.LongOpenHashSet chunkThunder = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    static final double WET = 0.06;
    /** The spot whose snow and ice the chunk tick is doing (server thread), else null. */
    public static volatile net.minecraft.core.BlockPos precipitationSpot;
    /** Debug: the chunk tick's precipitation checks so far: vanilla, under a shower, dry. */
    public static final long[] precipitationTicks = new long[3];
    /** How far round each player the server's rain is worked out (blocks). */
    static final double SERVER_REACH = 320;

    /** Test cells (/watershed weather spawn): kept apart from the pure cells (Argon), dropped when they end. */
    static final List<RainCells.Cell> forced = new java.util.concurrent.CopyOnWriteArrayList<>();   // (the API reads it off the server thread)

    private Weather() {
    }

    /** climate.bin: "WSC2", nc, half, block step of the grid, then u, v (m/s), rain (mm/year) and mean ground height as
     *  floats ("WSC1": no ground). */
    static void save(Path p, Climate c, int half) throws IOException {
        try (DataOutputStream o = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(p), 1 << 16))) {
            o.writeInt(0x57534332);
            o.writeInt(c.nc);
            o.writeInt(half);
            o.writeInt(Cells.CELL * Climate.F);
            for (double[] a : new double[][]{c.windU, c.windV, c.rain, c.ground}) for (double v : a) o.writeFloat((float) (Double.isNaN(v) ? 0 : v));
        }
    }

    static void load(Path dir, long seed) {
        Path p = dir.resolve("climate.bin");
        cells = null;
        ground = null;   // (a world without climate.bin, or a failed read, mustn't keep the last world's ground heights)
        if (!Files.exists(p)) {
            Watershed.LOG.info("Watershed: no climate.bin, so no rain cells (recompute the network to get one)");
            return;
        }
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(p), 1 << 16))) {
            int magic = in.readInt();
            if (magic != 0x57534331 && magic != 0x57534332) throw new IOException("not WSC1/2");
            nc = in.readInt();
            half = in.readInt();
            step = in.readInt();
            windU = new float[nc * nc];
            windV = new float[nc * nc];
            rain = new float[nc * nc];
            ground = new float[nc * nc];
            java.util.Arrays.fill(ground, 64);
            for (float[] a : magic == 0x57534332 ? new float[][]{windU, windV, rain, ground} : new float[][]{windU, windV, rain})
                for (int i = 0; i < a.length; i++) a[i] = in.readFloat();
            cells = new RainCells(seed, field());
            Watershed.LOG.info("Watershed: rain cells on ({}x{} climate grid)", nc, nc);
        } catch (IOException | RuntimeException ex) {
            ground = null;
            Watershed.LOG.error("Watershed: could not load {}", p, ex);
        }
    }

    /** The climate as the rain cells see it (wind, rain). */
    static RainCells.Field field() {
        return new RainCells.Field() {
            @Override
            public double[] wind(double x, double z) {
                return new double[]{sample(windU, x, z), sample(windV, x, z)};
            }

            @Override
            public double rain(double x, double z) {
                return sample(rain, x, z);
            }
        };
    }

    /** A coarse field at block (x, z), bilinear, edges held. */
    static double sample(float[] a, double x, double z) {
        double fx = (x + half) / step - 0.5, fz = (z + half) / step - 0.5;
        fx = Math.max(0, Math.min(nc - 1, fx));
        fz = Math.max(0, Math.min(nc - 1, fz));
        int x0 = (int) fx, z0 = (int) fz, x1 = Math.min(nc - 1, x0 + 1), z1 = Math.min(nc - 1, z0 + 1);
        double u = fx - x0, v = fz - z0;
        return (a[z0 * nc + x0] * (1 - u) + a[z0 * nc + x1] * u) * (1 - v) + (a[z1 * nc + x0] * (1 - u) + a[z1 * nc + x1] * u) * v;
    }

    /** The cells near (x, z) at time t, test cells included. */
    static List<RainCells.Cell> near(long t, double x, double z, double range) {
        List<RainCells.Cell> out = cells.active(t, x, z, range);
        forced.removeIf(c -> t > c.birth() + c.life());
        for (RainCells.Cell c : forced) {
            double[] p = c.pos(t);
            if (p != null && Math.hypot(p[0] - x, p[1] - z) <= range + c.radius()) out.add(c);
        }
        return out;
    }

    /** Gusts: a factor round 1 on the map's wind, slowly varying in space and time (game ticks); the client's too. */
    public static double gust(double x, double z, double t) {
        // (mean 1: the map's wind is the mean, gusts go a third above and below it)
        return 1.0 + 0.3 * Math.sin(t / 37.0 + x / 90.0) * Math.sin(t / 23.0 - z / 70.0) + 0.12 * Math.sin(t / 6.1 + (x + z) / 25.0);
    }

    /**
     * The wind (m/s, east and south) at (x, z) now, as the client shows it (WindFx.windAt): the map's wind with gusts,
     * plus the outflow round showers (~3 m/s) and thunder cells (~11 m/s). Null without a climate. EA's wind turbine
     * reads it (Baughn), through Utils.windSource.
     */
    public static double[] windAt(ServerLevel level, double x, double z) {
        if (windU == null) return null;
        long t = level.getGameTime();
        double g = gust(x, z, t);
        double u = sample(windU, x, z) * g, v = sample(windV, x, z) * g;
        if (cells != null)
            for (RainCells.Cell c : near(t, x, z, 300)) {
                double[] p = c.pos(t);
                if (p == null) continue;
                double reach = c.radius() * 1.6, dx = x - p[0], dz = z - p[1], d = Math.hypot(dx, dz);
                if (d >= reach || d < 1e-3) continue;
                double str = c.peak() * c.envelope(t) * (c.thunder() ? 11 : 3);
                double m = str * Math.sin(Math.PI * d / reach) * (0.8 + 0.4 * gust(x * 1.7, z * 1.7, t * 1.9));
                u += dx / d * m;
                v += dz / d * m;
            }
        return new double[]{u, v};
    }

    /** Per player: the last wetness grid sent (ox, oz, step, n, then n x n values). */
    static final java.util.Map<java.util.UUID, float[]> wet = new java.util.HashMap<>();
    public static final int WET_N = 5, WET_STEP = 192;
    /** The streams' wetness: rain over the last half hour or so (a 10-minute lag, game minutes back), as a multiple of
     *  the long-run mean, with a baseflow: 0.3 + 0.7 x the smoothed rain. Mean 1. */
    public static final double WET_TAU = 600, WET_BASE = 0.3;

    /** Test override of the wetness everywhere (/watershed wet set), or null. */
    static volatile Double wetOverride;

    static float[] wetGrid(ServerLevel level, double px, double pz, long t) {
        int n = WET_N, st = WET_STEP;
        Double ov = wetOverride;
        int ox = (int) Math.floor(px / st) * st - (n / 2) * st, oz = (int) Math.floor(pz / st) * st - (n / 2) * st;
        float[] out = new float[4 + n * n];
        out[0] = ox;
        out[1] = oz;
        out[2] = st;
        out[3] = n;
        double d = Math.exp(-60 / WET_TAU), mean = RainCells.meanLevel();
        int K = 30;
        for (int j = 0; j < n; j++)
            for (int i = 0; i < n; i++) {
                if (ov != null) {
                    out[4 + j * n + i] = ov.floatValue();
                    continue;
                }
                double x = ox + i * st, z = oz + j * st, acc = 0, wsum = 0;
                // stopped land (Stasis): its streams stand still at their usual flow (the land rule at the ground surface:
                // this grid is kept for 10 s, so no eddies)
                if (!StasisCompat.landRunsAtSurface(level, x, z, level.getSeaLevel())) {
                    out[4 + j * n + i] = 1;
                    continue;
                }
                for (int k = 0; k < K; k++) {
                    long tk = t - k * 1200L;
                    double l = 0;
                    for (RainCells.Cell c : near(tk, x, z, 96)) {
                        for (double[] q : new double[][]{{x, z}, {x + 64, z}, {x - 64, z}, {x, z + 64}, {x, z - 64}}) {
                            double[] pos = c.pos(tk);
                            if (pos == null) continue;
                            double dd = Math.hypot(pos[0] - q[0], pos[1] - q[1]);
                            if (dd < c.radius()) l += c.level(dd, tk) / 5;
                        }
                    }
                    double wk = Math.pow(d, k);
                    acc += wk * l / mean;
                    wsum += wk;
                }
                out[4 + j * n + i] = (float) (WET_BASE + (1 - WET_BASE) * acc / wsum);
            }
        return out;
    }

    /** The rain level at (x, z) now (cells x climate factor). */
    public static double levelAt(ServerLevel level, double x, double z) {
        if (cells == null) return 0;
        long t = level.getGameTime();
        return cells.levelAt(near(t, x, z, 0), x, z, t);
    }

    /** The rain 0..1 at (x, z) now, as the client shows it: nothing under WET, the level capped at 1. NaN without rain
     *  cells (WatershedApi). */
    public static double rainAt(ServerLevel level, double x, double z) {
        if (cells == null) return Double.NaN;
        double lv = levelAt(level, x, z);
        return lv < WET ? 0 : Math.min(1, lv);
    }

    /** The strongest thunder cell's share over (x, z) now, 0..1, as the client's (ClientWeather.thunderAt); NaN without
     *  rain cells. */
    public static double thunderAt(ServerLevel level, double x, double z) {
        if (cells == null) return Double.NaN;
        long t = level.getGameTime();
        double best = 0;
        for (RainCells.Cell c : near(t, x, z, 600)) {
            if (!c.thunder()) continue;
            double[] p = c.pos(t);
            if (p == null) continue;
            double d = Math.hypot(p[0] - x, p[1] - z), r = c.radius() * 1.5;
            if (d < r) best = Math.max(best, c.envelope(t) * RainCells.falloff(d / r));
        }
        return best;
    }

    /** A test cell over (x, z): born now, 5 minutes, drifting with the wind. */
    static RainCells.Cell spawn(ServerLevel level, double x, double z, boolean thunder) {
        long t = level.getGameTime();
        int life = 6000, steps = life / RainCells.STEP + 2;
        float[] path = new float[2 * steps];
        // (born a fifth of a life ago, so it's at full strength now: started upwind, to be over (x, z) now; AdventurAgent
        // found it 150 blocks downwind)
        double px = x, pz = z;
        for (int k = 0; k < 4; k++) {
            double u = sample(windU, px, pz) * RainCells.DRIFT / 20, v = sample(windV, px, pz) * RainCells.DRIFT / 20, m = Math.hypot(u, v);
            if (m > RainCells.VMAX) {
                u *= RainCells.VMAX / m;
                v *= RainCells.VMAX / m;
            }
            px = x - u * life / 5;
            pz = z - v * life / 5;
        }
        for (int k = 0; k < steps; k++) {
            path[2 * k] = (float) px;
            path[2 * k + 1] = (float) pz;
            double u = sample(windU, px, pz) * RainCells.DRIFT / 20, v = sample(windV, px, pz) * RainCells.DRIFT / 20, m = Math.hypot(u, v);
            if (m > RainCells.VMAX) {
                u *= RainCells.VMAX / m;
                v *= RainCells.VMAX / m;
            }
            px += u * RainCells.STEP;
            pz += v * RainCells.STEP;
        }
        RainCells.Cell c = new RainCells.Cell(-1 - forced.size(), t - life / 5, life, thunder ? 110 : 70, thunder ? 1.5f : 1f, thunder, path);
        forced.add(c);
        return c;
    }

    /** Is a shower over pos (server, overworld)? null: no rain cells here, vanilla's weather decides. */
    public static Boolean rainingAt(ServerLevel level, net.minecraft.core.BlockPos pos) {
        if (cells == null || level.dimension() != net.minecraft.world.level.Level.OVERWORLD) return null;
        return chunkRain.get(net.minecraft.world.level.ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4)) >= WET;
    }

    /** Is a thunder cell over chunk (cx, cz)? null: vanilla decides. */
    public static Boolean thunderAt(ServerLevel level, int cx, int cz) {
        if (cells == null || level.dimension() != net.minecraft.world.level.Level.OVERWORLD) return null;
        return chunkThunder.contains(net.minecraft.world.level.ChunkPos.pack(cx, cz));
    }

    /** Vanilla's weather cycle off, and clear (Baughn: off; the cells are the weather). */
    static void vanillaOff(MinecraftServer server) {
        ServerLevel level = server.overworld();
        if (level.getGameRules().get(net.minecraft.world.level.gamerules.GameRules.ADVANCE_WEATHER))
            level.getGameRules().set(net.minecraft.world.level.gamerules.GameRules.ADVANCE_WEATHER, false, server);
        if (level.isRaining() || level.isThundering()) level.resetWeatherCycle();
    }

    static void rebuild(ServerLevel level, long t) {
        var rain = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap();
        var thunder = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (ServerPlayer p : level.players()) {
            List<RainCells.Cell> cs = near(t, p.getX(), p.getZ(), SERVER_REACH);
            for (RainCells.Cell c : cs) {
                double[] pos = c.pos(t);
                int r = (int) Math.ceil(c.radius() / 16) + 1;
                int ccx = (int) Math.floor(pos[0]) >> 4, ccz = (int) Math.floor(pos[1]) >> 4;
                for (int dx = -r; dx <= r; dx++)
                    for (int dz = -r; dz <= r; dz++) {
                        int cx = ccx + dx, cz = ccz + dz;
                        long k = net.minecraft.world.level.ChunkPos.pack(cx, cz);
                        if (rain.containsKey(k)) continue;
                        double x = cx * 16 + 8, z = cz * 16 + 8;
                        if (Math.hypot(x - p.getX(), z - p.getZ()) > SERVER_REACH + 16) continue;
                        double lv = cells.levelAt(cs, x, z, t);
                        if (lv > 0) rain.put(k, (float) lv);
                        // thunder where a thunder cell is strong overhead
                        for (RainCells.Cell q : cs) {
                            if (!q.thunder()) continue;
                            double[] qp = q.pos(t);
                            if (qp != null && Math.hypot(qp[0] - x, qp[1] - z) < q.radius() * 0.8 && q.envelope(t) > 0.3) {
                                thunder.add(k);
                                break;
                            }
                        }
                    }
            }
        }
        chunkRain = rain;
        chunkThunder = thunder;
        strikes(level, t);
    }

    /** Thunder cells strike: each near a player about once in STRIKE_EVERY seconds at its height, somewhere under its
     *  core, by vanilla's targeting (rods first) and only in loaded, running chunks (vanilla's own per-chunk odds are
     *  too rare to notice: AdventurAgent saw none in 4 minutes). */
    static final double STRIKE_EVERY = 12;

    static void strikes(ServerLevel level, long t) {
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (ServerPlayer p : level.players())
            for (RainCells.Cell c : near(t, p.getX(), p.getZ(), SERVER_REACH)) {
                if (!c.thunder() || !seen.add(c.id())) continue;
                double e = c.envelope(t);
                if (e < 0.3 || level.getRandom().nextDouble() > e / STRIKE_EVERY) continue;
                double[] pos = c.pos(t);
                double a = level.getRandom().nextDouble() * 2 * Math.PI, r = Math.sqrt(level.getRandom().nextDouble()) * c.radius() * 0.6;
                int x = (int) Math.floor(pos[0] + r * Math.cos(a)), z = (int) Math.floor(pos[1] + r * Math.sin(a));
                if (!level.hasChunk(x >> 4, z >> 4) || !level.isPositionEntityTicking(new net.minecraft.core.BlockPos(x, level.getSeaLevel(), z)))
                    continue;
                // (stopped land: no strike. A strike is of the moment, so with eddies; asked at the top block, where a bolt
                // lands, which the hasChunk check above makes safe to read)
                if (!StasisCompat.running(level, new net.minecraft.core.BlockPos(x, level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z), z)))
                    continue;
                net.minecraft.core.BlockPos target = ((org.erisia.watershed.mixin.ServerLevelInvoker) level)
                    .watershed$lightningTarget(new net.minecraft.core.BlockPos(x, 0, z));
                if (!level.isRainingAt(target) && level.precipitationAt(target) == net.minecraft.world.level.biome.Biome.Precipitation.NONE) continue;
                var bolt = net.minecraft.world.entity.EntityTypes.LIGHTNING_BOLT.create(level, net.minecraft.world.entity.EntitySpawnReason.EVENT);
                if (bolt != null) {
                    bolt.snapTo(net.minecraft.world.phys.Vec3.atBottomCenterOf(target));
                    level.addFreshEntity(bolt);
                }
            }
    }

    static void tick(MinecraftServer server) {
        if (cells == null || server.getTickCount() % 20 != 0) return;
        ServerLevel level = server.overworld();
        long t = level.getGameTime();
        if (server.getTickCount() % 200 == 0) vanillaOff(server);
        rebuild(level, t);
        for (ServerPlayer p : level.players()) {
            List<RainCells.Cell> cs = near(t, p.getX(), p.getZ(), FEED);
            float[] data = new float[cs.size() * Feed.PER];
            int k = 0;
            for (RainCells.Cell c : cs) {
                double[] pos = c.pos(t), vel = c.velocity(t);
                data[k++] = (float) pos[0];
                data[k++] = (float) pos[1];
                data[k++] = (float) vel[0];
                data[k++] = (float) vel[1];
                data[k++] = c.radius();
                data[k++] = c.peak();
                data[k++] = c.thunder() ? 1 : 0;
                data[k++] = c.life();
                data[k++] = t - c.birth();
                data[k++] = (float) (c.id() & 0xFFFFF);   // (an id for its look; exact as a float)
                data[k++] = (float) sample(ground, pos[0], pos[1]);
            }
            double[] w = {sample(windU, p.getX(), p.getZ()), sample(windV, p.getX(), p.getZ())};
            // the streams' wetness round the player, every 10 s (world-aligned, so it doesn't jump as you walk)
            float[] wg = wet.get(p.getUUID());
            if (wg == null || server.getTickCount() % 200 == 0) {
                wg = wetGrid(level, p.getX(), p.getZ(), t);
                wet.put(p.getUUID(), wg);
            }
            Feed f = new Feed(t, (float) cells.climate(p.getX(), p.getZ()), (float) w[0], (float) w[1], data, wg);
            if (p.connection != null && p.connection.hasChannel(f)) PacketDistributor.sendToPlayer(p, f);
        }
    }

    /** What a client needs for local weather: cells (PER floats each: x, z, vx, vz per tick, radius, peak, thunder,
     *  life, age, id bits, mean ground height under it), the climate factor and the wind (m/s) at the player, at game
     *  time t. */
    public record Feed(long time, float climate, float windU, float windV, float[] cells, float[] wet) implements CustomPacketPayload {
        public static final int PER = 11;
        public static final Type<Feed> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Watershed.MODID, "weather"));
        public static final StreamCodec<ByteBuf, Feed> CODEC = StreamCodec.of((buf, f) -> {
            buf.writeLong(f.time);
            buf.writeFloat(f.climate);
            buf.writeFloat(f.windU);
            buf.writeFloat(f.windV);
            buf.writeInt(f.cells.length);
            for (float v : f.cells) buf.writeFloat(v);
            buf.writeInt(f.wet.length);
            for (float v : f.wet) buf.writeFloat(v);
        }, buf -> {
            long t = buf.readLong();
            float c = buf.readFloat(), u = buf.readFloat(), v = buf.readFloat();
            int n = buf.readInt();
            if (n < 0 || n > PER * 4096) throw new IllegalArgumentException("weather feed too long: " + n);
            float[] a = new float[n];
            for (int i = 0; i < n; i++) a[i] = buf.readFloat();
            int nw = buf.readInt();
            if (nw < 0 || nw > 4 + 64 * 64) throw new IllegalArgumentException("wetness grid too big: " + nw);
            float[] w = new float[nw];
            for (int i = 0; i < nw; i++) w[i] = buf.readFloat();
            return new Feed(t, c, u, v, a, w);
        });

        @Override
        public Type<Feed> type() {
            return TYPE;
        }
    }
}
