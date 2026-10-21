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
        return 0.75 + 0.35 * Math.sin(t / 37.0 + x / 90.0) * Math.sin(t / 23.0 - z / 70.0) + 0.15 * Math.sin(t / 6.1 + (x + z) / 25.0);
    }

    /** Wind (blocks per tick) at (x, z) now, gusts included: the feed's wind at the player (smooth over hundreds of blocks). */
    static double[] windAt(double x, double z) {
        Weather.Feed f = ClientWeather.feed;
        var mc = Minecraft.getInstance();
        if (f == null || mc.level == null || !ClientWeather.active()) return new double[]{0, 0};
        double g = gust(x, z, mc.level.getGameTime());
        return new double[]{f.windU() / 20.0 * g, f.windV() / 20.0 * g};
    }

    static WindSound sound;

    static void tick() {
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || !ClientWeather.active() || mc.isPaused()) return;
        Weather.Feed f = ClientWeather.feed;
        var cam = mc.gameRenderer.mainCamera().position();
        double speed = Math.hypot(f.windU(), f.windV()) * gust(cam.x, cam.z, mc.level.getGameTime());   // m/s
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
        // the bits: a few a tick, more in strong wind; spawned upwind so they cross the view
        if (outdoors <= 0 || speed < 3) return;
        RandomSource r = mc.level.getRandom();
        int n = (int) Math.min(6, (speed - 3) * 0.5 * outdoors + r.nextDouble());
        double ux = f.windU() / Math.max(1e-6, Math.hypot(f.windU(), f.windV())), uz = f.windV() / Math.max(1e-6, Math.hypot(f.windU(), f.windV()));
        for (int i = 0; i < n; i++) {
            double ang = r.nextDouble() * 2 * Math.PI, rad = 4 + r.nextDouble() * 18;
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
            super(Registry.WIND.get(), SoundSource.AMBIENT, RandomSource.create());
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
