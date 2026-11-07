package org.erisia.watershed.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import org.erisia.watershed.Registry;
import org.erisia.watershed.Weather;

/**
 * Wind you can feel (notes/hydro/STEP3-PLAN.md): the wind at the player from the feed, with gusts (a smooth noise in
 * time and space), blows bits about (GustParticle: leaves under trees, dust in dry land, snow in cold land; capped a
 * few a tick, outdoors only) and plays a looped wind sound whose volume and pitch follow the speed outdoors.
 */
public final class WindFx {
    private WindFx() {
    }

    static double gust(double x, double z, double t) {
        return Weather.gust(x, z, t);
    }

    /** Wind (blocks per tick) at (x, z) now: the feed's wind at the player (smooth over hundreds of blocks) with gusts,
     *  plus the outflow of nearby showers (Baughn: too understated for a thunderstorm): air rushing out from under a
     *  cell, strongest round its rim, ~3 m/s from a shower and ~11 from a thunder cell at full strength. */
    static double[] windAt(double x, double z) {
        Weather.Feed f = ClientWeather.feed;
        var mc = Minecraft.getInstance();
        if (f == null || mc.level == null || !ClientWeather.active()) return new double[]{0, 0};
        double g = gust(x, z, mc.level.getGameTime());
        double u = f.windU() * g, v = f.windV() * g;
        long dt = mc.level.getGameTime() - ClientWeather.receivedAt;
        float[] a = f.cells();
        for (int i = 0; i + Weather.Feed.PER <= a.length; i += Weather.Feed.PER) {
            double cx = a[i] + a[i + 2] * dt, cz = a[i + 1] + a[i + 3] * dt, reach = a[i + 4] * 1.6;
            double dx = x - cx, dz = z - cz, d = Math.hypot(dx, dz);
            if (d >= reach || d < 1e-3) continue;
            double str = a[i + 5] * ClientWeather.envelope(a[i + 8] + dt, a[i + 7]) * (a[i + 6] != 0 ? 11 : 3);
            double m = str * Math.sin(Math.PI * d / reach) * (0.8 + 0.4 * gust(x * 1.7, z * 1.7, mc.level.getGameTime() * 1.9));
            u += dx / d * m;
            v += dz / d * m;
        }
        return new double[]{u / 20.0, v / 20.0};
    }

    /** Dry land (sand blows): no precipitation, or hot. */
    static boolean dry(net.minecraft.world.level.biome.Biome b) {
        return !b.hasPrecipitation() || b.getBaseTemperature() >= 1.5f;
    }

    /** The sandstorm's strength now, 0..1 (eased): dry land outdoors in wind over ~9 m/s. */
    static float storm, oStorm;
    static double steady;
    static WindSound sand;
    static double sandWander = 1;

    static WindSound sound;

    /** Sandstorm fog: the view closes in to ~20 blocks and turns sandy. */
    static void fog(net.neoforged.neoforge.client.event.ViewportEvent.RenderFog e) {
        float s = oStorm + (storm - oStorm) * (float) e.getPartialTick();
        if (s <= 0.001f) return;
        var mc = Minecraft.getInstance();
        if (mc.level != null) {   // (gentle breathing with the gusts, not on and off)
            var cam = mc.gameRenderer.mainCamera().position();
            s *= (float) Math.min(1, 0.55 + 0.4 * gust(cam.x, cam.z, mc.level.getGameTime() + e.getPartialTick()));
        }
        // all the fog distances close in (AdventurAgent: the environmental ones alone left land visible 60+ blocks off)
        var d = e.getFogData();
        d.environmentalStart *= 1 - s;
        d.environmentalEnd += (20 - d.environmentalEnd) * s;
        d.renderDistanceStart *= 1 - s;
        d.renderDistanceEnd += (28 - d.renderDistanceEnd) * s;
        d.skyEnd += (24 - d.skyEnd) * s;
        d.cloudEnd += (32 - d.cloudEnd) * s;
    }

    static void fogColor(net.neoforged.neoforge.client.event.ViewportEvent.ComputeFogColor e) {
        float s = oStorm + (storm - oStorm) * (float) e.getPartialTick();
        if (s <= 0.001f) return;
        e.setRed(e.getRed() + (0.76f - e.getRed()) * s);
        e.setGreen(e.getGreen() + (0.64f - e.getGreen()) * s);
        e.setBlue(e.getBlue() + (0.44f - e.getBlue()) * s);
    }

    static void tick() {
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || !ClientWeather.active() || mc.isPaused()) return;
        Weather.Feed f = ClientWeather.feed;
        var cam = mc.gameRenderer.mainCamera().position();
        double[] wc = windAt(cam.x, cam.z);
        double speed = Math.hypot(wc[0], wc[1]) * 20;   // m/s, gusts and storm outflow included
        BlockPos cp = BlockPos.containing(cam);
        int skyLight = mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, cp);
        double outdoors = Math.max(0, (skyLight - 6) / 9.0);
        // stopped time (Stasis): no wind there (AdventurAgent saw bits blowing about in stopped land)
        if (!org.erisia.watershed.StasisCompat.running(mc.level, cp)) outdoors = 0;
        // the sound
        double vol = Math.max(0, Math.min(1, (speed - 3.5) / 10)) * outdoors;
        if (vol > 0.02 && (sound == null || sound.isStopped())) {
            sound = new WindSound();
            mc.getSoundManager().play(sound);
        }
        if (sound != null) {
            sound.target = (float) vol * 0.7f;
            sound.pitchTarget = (float) (0.8 + 0.35 * Math.min(1, speed / 14));
        }
        // dry land: sand hissing in the wind, and a sandstorm when it blows hard
        boolean dryHere = dry(mc.level.getBiome(cp).value());
        double sandVol = dryHere ? Math.max(0, Math.min(1, (speed - 2) / 10)) * outdoors * 0.45 : 0;
        if (sandVol > 0.02 && (sand == null || sand.isStopped())) {
            sand = new WindSound(Registry.SAND.get());
            mc.getSoundManager().play(sand);
        }
        // (a slow random wander, +-25 %, so the 75 s loop's gusts never line up twice: Baughn 2026-11-07)
        sandWander += (mc.level.getRandom().nextGaussian() * 0.02 - (sandWander - 1) * 0.004);
        sandWander = Math.max(0.75, Math.min(1.25, sandWander));
        if (sand != null) {
            sand.target = (float) (sandVol * sandWander);
            sand.pitchTarget = (float) (0.9 + 0.2 * Math.min(1, speed / 14));
        }
        oStorm = storm;
        // (a sandstorm hugs the ground: it thins out 30-60 blocks up)
        double above = cam.y - mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, cp.getX(), cp.getZ());
        double low = Math.max(0, Math.min(1, (60 - above) / 30));
        // (from the wind averaged over ~10 s: AdventurAgent saw it pulse clear and sandy with each gust)
        steady += (speed - steady) * (steady == 0 ? 1 : 0.005);   // (starts at the wind of the moment)
        float stormTarget = dryHere ? (float) (Math.max(0, Math.min(1, (steady - 8.5) / 4)) * outdoors * low) : 0;
        storm += Math.max(-0.005f, Math.min(0.005f, stormTarget - storm));
        // the bits: a few a tick, more in strong wind; spawned upwind so they cross the view
        if (outdoors <= 0 || speed < 3) return;
        RandomSource r = mc.level.getRandom();
        int n = (int) Math.min(12, (speed - 2.5) * 0.8 * outdoors + r.nextDouble()) + (int) (storm * 22);
        double ux = f.windU() / Math.max(1e-6, Math.hypot(f.windU(), f.windV())), uz = f.windV() / Math.max(1e-6, Math.hypot(f.windU(), f.windV()));
        for (int i = 0; i < n; i++) {
            double ang = r.nextDouble() * 2 * Math.PI, rad = (storm > 0.2 ? 1 : 4) + r.nextDouble() * (storm > 0.2 ? 10 : 18);
            double x = cam.x + rad * Math.cos(ang) - ux * 8, z = cam.z + rad * Math.sin(ang) - uz * 8;
            int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
            if (!mc.level.hasChunk(bx >> 4, bz >> 4)) continue;
            if (!org.erisia.watershed.StasisCompat.running(mc.level, new BlockPos(bx, (int) cam.y, bz))) continue;
            int top = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx, bz), canopy = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, bx, bz);
            BlockPos at = new BlockPos(bx, top, bz);
            var biome = mc.level.getBiome(at).value();
            boolean leaves = canopy - top >= 2;
            double y;
            net.minecraft.core.particles.SimpleParticleType type;
            int color = -1;
            if (biome.getPrecipitationAt(at, mc.level.getSeaLevel()) == Biome.Precipitation.SNOW) {
                type = Registry.GUST_SNOW.get();
                y = top + 0.5 + r.nextDouble() * 6;
            } else if (leaves) {
                type = Registry.GUST_LEAF.get();
                y = top + 1 + r.nextDouble() * Math.max(1, canopy - top - 1);   // (from the canopy down)
                color = BiomeColors.getAverageFoliageColor(mc.level, at);
            } else if (!biome.hasPrecipitation() || biome.getBaseTemperature() >= 1.5f) {
                type = Registry.GUST_DUST.get();
                y = top + 0.3 + r.nextDouble() * 2.5;
                color = 0xD8C49A;
            } else {
                if (r.nextDouble() > 0.35) continue;   // (open grassland: a few seeds and motes)
                type = Registry.GUST_DUST.get();
                y = top + 0.5 + r.nextDouble() * 3;
                color = 0xE8E8D8;
            }
            if (Math.abs(y - cam.y) > 24) continue;
            var p = mc.particleEngine.createParticle(type, x, y, z, 0, 0, 0);
            if (p instanceof GustParticle g && color != -1)
                g.setColor(((color >> 16) & 255) / 255f, ((color >> 8) & 255) / 255f, (color & 255) / 255f);
        }
    }

    /** The looped wind sound, its volume and pitch eased towards the targets the tick sets. */
    static final class WindSound extends AbstractTickableSoundInstance {
        float target, pitchTarget = 1;

        WindSound() {
            this(Registry.WIND.get());
        }

        WindSound(net.minecraft.sounds.SoundEvent e) {
            super(e, SoundSource.AMBIENT, RandomSource.create());
            this.looping = true;
            this.delay = 0;
            this.volume = 0.001f;
            this.relative = true;
        }

        @Override
        public void tick() {
            volume += (target - volume) * 0.05f;
            pitch += (pitchTarget - pitch) * 0.05f;
            if (target <= 0.001f && volume < 0.005f) stop();
        }

        @Override
        public boolean canStartSilent() {
            return true;
        }
    }
}
