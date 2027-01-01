package org.erisia.watershed.client;

import net.minecraft.client.Minecraft;
import org.erisia.watershed.Weather;
import org.erisia.watershed.WeatherHooks;
import org.erisia.watershed.core.RainCells;

/**
 * The client's local weather from the server's feed (Weather.Feed): the cells near the player, moved on between
 * feeds by their drift. The rain level is the strongest within REACH blocks of the camera (Argon: else the rain round
 * you vanished a block outside a cell), eased per tick; columns not under a cell stay dry (ClientLevelMixin). Thunder
 * follows thunder cells.
 */
public final class ClientWeather {
    static final double REACH = 16;
    public static final double WET = 0.06;
    static volatile Weather.Feed feed;
    static long receivedAt;
    static float rain, oRain, thunder, oThunder;

    private ClientWeather() {
    }

    static void init() {
        WeatherHooks.feedSink = ClientWeather::receive;
        org.erisia.watershed.StreamBedEntity.wetNow = ClientWeather::wetAt;
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.client.event.ClientTickEvent.Post.class, e -> {
            tick();
            WindFx.tick();
            RoofRain.tick();
            streams();
        });
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent.class, CellRenderer::submit);
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.client.event.ViewportEvent.RenderFog.class, WindFx::fog);
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.client.event.ViewportEvent.ComputeFogColor.class, WindFx::fogColor);
        WeatherHooks.client = new WeatherHooks.Client() {
            @Override
            public boolean active() {
                return ClientWeather.active();
            }

            @Override
            public float rain(float partial) {
                return oRain + (rain - oRain) * partial;
            }

            @Override
            public float thunder(float partial) {
                return (oThunder + (thunder - oThunder) * partial) * rain(partial);
            }
        };
    }

    public static void receive(Weather.Feed f) {
        var mc = Minecraft.getInstance();
        receivedAt = mc.level != null ? mc.level.getGameTime() : f.time();
        feed = f;
    }

    /** Fed recently, in the overworld? */
    public static boolean active() {
        var mc = Minecraft.getInstance();
        Weather.Feed f = feed;
        return f != null && mc.level != null && mc.level.dimension() == net.minecraft.world.level.Level.OVERWORLD
            && mc.level.getGameTime() - receivedAt < 100;
    }

    /** Once a second: stream beds whose wetness step changed get rebuilt (their water widens or narrows). */
    static void streams() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.level == null || mc.level.getGameTime() % 20 != 0) return;
        java.util.List<org.erisia.watershed.StreamBedEntity> list;
        synchronized (org.erisia.watershed.StreamBedEntity.CLIENT) {
            list = new java.util.ArrayList<>(org.erisia.watershed.StreamBedEntity.CLIENT);
        }
        // re-mesh each section once, in the background (Baughn: an immediate update per bed, 27 sections each, hitched
        // the frame 100-150 ms every second or two)
        it.unimi.dsi.fastutil.longs.LongOpenHashSet sections = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (var be : list) {
            if (be.isRemoved() || be.getLevel() != mc.level) {
                org.erisia.watershed.StreamBedEntity.CLIENT.remove(be);
                continue;
            }
            var p = be.getBlockPos();
            int step = org.erisia.watershed.StreamBedEntity.wetStep(wetAt(p.getX() + 0.5, p.getZ() + 0.5));
            if (step == be.wetStep) continue;
            be.wetStep = step;
            be.requestModelDataUpdate();
            sections.add(net.minecraft.core.SectionPos.asLong(p));
        }
        for (long sp : sections)
            mc.levelExtractor.setSectionDirty(net.minecraft.core.SectionPos.x(sp), net.minecraft.core.SectionPos.y(sp), net.minecraft.core.SectionPos.z(sp));
    }

    /** The streams' wetness at block (x, z) (mean 1), from the feed's grid, bilinear; 1 without a feed. */
    public static double wetAt(double x, double z) {
        Weather.Feed f = feed;
        if (f == null || f.wet() == null || f.wet().length < 5) return 1;
        float[] w = f.wet();
        int n = (int) w[3];
        double fx = (x - w[0]) / w[2], fz = (z - w[1]) / w[2];
        fx = Math.max(0, Math.min(n - 1, fx));
        fz = Math.max(0, Math.min(n - 1, fz));
        int x0 = (int) Math.min(n - 2, Math.floor(fx)), z0 = (int) Math.min(n - 2, Math.floor(fz));
        double u = fx - x0, v = fz - z0;
        return (w[4 + z0 * n + x0] * (1 - u) + w[4 + z0 * n + x0 + 1] * u) * (1 - v) + (w[4 + (z0 + 1) * n + x0] * (1 - u) + w[4 + (z0 + 1) * n + x0 + 1] * u) * v;
    }

    /** The level at block (x, z) now: the cells, moved on since the feed, x the climate factor. */
    public static double level(double x, double z) {
        Weather.Feed f = feed;
        var mc = Minecraft.getInstance();
        if (f == null || mc.level == null) return 0;
        long dt = mc.level.getGameTime() - receivedAt;
        float[] a = f.cells();
        double sum = 0;
        for (int i = 0; i + Weather.Feed.PER <= a.length; i += Weather.Feed.PER) {
            double cx = a[i] + a[i + 2] * dt, cz = a[i + 1] + a[i + 3] * dt, r = a[i + 4];
            double d = Math.hypot(cx - x, cz - z);
            if (d >= r) continue;
            sum += a[i + 5] * envelope(a[i + 8] + dt, a[i + 7]) * RainCells.falloff(d / r);
        }
        return sum * f.climate();
    }

    /** The strongest thunder cell's share over (x, z), 0..1. */
    static double thunderAt(double x, double z) {
        Weather.Feed f = feed;
        var mc = Minecraft.getInstance();
        if (f == null || mc.level == null) return 0;
        long dt = mc.level.getGameTime() - receivedAt;
        float[] a = f.cells();
        double best = 0;
        for (int i = 0; i + Weather.Feed.PER <= a.length; i += Weather.Feed.PER) {
            if (a[i + 6] == 0) continue;
            double cx = a[i] + a[i + 2] * dt, cz = a[i + 1] + a[i + 3] * dt, r = a[i + 4];
            double d = Math.hypot(cx - x, cz - z);
            if (d < r * 1.5) best = Math.max(best, envelope(a[i + 8] + dt, a[i + 7]) * RainCells.falloff(d / (r * 1.5)));
        }
        return best;
    }

    static double envelope(double age, double life) {
        double a = age / life;
        if (a <= 0 || a >= 1) return 0;
        if (a < 0.2) return Math.pow(Math.sin(Math.PI / 2 * a / 0.2), 2);
        if (a > 0.7) return Math.pow(Math.sin(Math.PI / 2 * (1 - a) / 0.3), 2);
        return 1;
    }

    /** How opaque rain and snow streaks are, against vanilla's (Baughn: more transparent). */
    public static final float RAIN_ALPHA = 0.5f;

    /** The rain's slant (horizontal blocks per block of fall, x and z, pointing downwind): the wind at the camera over a
     *  drop's fall speed (~9 m/s), at most 0.75. */
    public static float[] slant() {
        var mc = Minecraft.getInstance();
        if (mc.gameRenderer == null) return new float[]{0, 0};
        var cam = mc.gameRenderer.mainCamera().position();
        double[] w = WindFx.windAt(cam.x, cam.z);   // (blocks per tick)
        double sx = w[0] * 20 / 9, sz = w[1] * 20 / 9, m = Math.hypot(sx, sz);
        if (m > 0.75) {
            sx *= 0.75 / m;
            sz *= 0.75 / m;
        }
        return new float[]{(float) sx, (float) sz};
    }

    /** A column that no shower covers. */
    public static boolean dry(int x, int z) {
        return level(x + 0.5, z + 0.5) < WET;
    }

    /** Each client tick: the rain level eases towards the strongest within REACH of the camera. */
    static void tick() {
        oRain = rain;
        oThunder = thunder;
        var mc = Minecraft.getInstance();
        if (!active() || mc.gameRenderer == null) {
            rain = Math.max(0, rain - 0.02f);
            thunder = Math.max(0, thunder - 0.02f);
            return;
        }
        var cam = mc.gameRenderer.mainCamera().position();
        double best = level(cam.x, cam.z);
        for (int k = 0; k < 8; k++) {
            double ang = k * Math.PI / 4;
            best = Math.max(best, level(cam.x + REACH * Math.cos(ang), cam.z + REACH * Math.sin(ang)) * 0.85);
        }
        float target = (float) Math.min(1, best < WET ? 0 : best);
        rain += Math.max(-0.01f, Math.min(0.01f, target - rain));
        float tt = (float) thunderAt(cam.x, cam.z);
        thunder += Math.max(-0.01f, Math.min(0.01f, tt - thunder));
    }
}
