package org.erisia.watershed.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.erisia.watershed.Registry;

import java.util.HashMap;
import java.util.Map;

/**
 * Rain heard from under a roof (Baughn: indoors it should be rain on the roof, by its material, and its distance
 * matters): while a shower is over the camera's column and the column's top block is above the camera, a loop of rain
 * on that block's material plays (wood, stone, metal, glass, leaves, cloth), quieter and lower the further up it is
 * and through each solid floor between; vanilla's rain sound is held back meanwhile (ClientLevelMixin). Materials
 * cross-fade when you walk under another roof.
 */
public final class RoofRain {
    private RoofRain() {
    }

    static final Map<String, Loop> LOOPS = new HashMap<>();
    static boolean underRoof;

    /** Under a roof in the rain (vanilla's outdoor rain sound is muted then)? */
    public static boolean underRoof() {
        return underRoof;
    }

    static String material(BlockState s) {
        SoundType t = s.getSoundType();
        if (t == SoundType.WOOD || t == SoundType.NETHER_WOOD || t == SoundType.BAMBOO_WOOD || t == SoundType.CHERRY_WOOD || t == SoundType.BAMBOO
            || t == SoundType.LADDER || t == SoundType.SCAFFOLDING || t == SoundType.CHISELED_BOOKSHELF || t == SoundType.SHELF) return "wood";
        if (t == SoundType.METAL || t == SoundType.COPPER || t == SoundType.COPPER_BULB || t == SoundType.COPPER_GRATE || t == SoundType.ANVIL
            || t == SoundType.CHAIN || t == SoundType.NETHERITE_BLOCK || t == SoundType.LANTERN || t == SoundType.IRON || t == SoundType.HEAVY_CORE) return "metal";
        if (t == SoundType.GLASS || t == SoundType.AMETHYST) return "glass";
        if (t == SoundType.GRASS || t == SoundType.AZALEA_LEAVES || t == SoundType.CHERRY_LEAVES || t == SoundType.POPLAR_LEAVES || t == SoundType.VINE
            || t == SoundType.AZALEA || t == SoundType.FLOWERING_AZALEA || t == SoundType.MOSS || t == SoundType.MOSS_CARPET || t == SoundType.WET_GRASS) return "leaves";
        if (t == SoundType.WOOL || t == SoundType.STRAW_BED) return "cloth";
        return "stone";
    }

    static void tick() {
        var mc = Minecraft.getInstance();
        String want = null;
        float vol = 0, pitch = 1;
        underRoof = false;
        if (ClientWeather.active() && mc.level != null && mc.gameRenderer != null && !mc.isPaused()) {
            var cam = mc.gameRenderer.mainCamera().position();
            int x = (int) Math.floor(cam.x), z = (int) Math.floor(cam.z), eye = (int) Math.floor(cam.y);
            double level = Math.min(1, ClientWeather.level(cam.x, cam.z));
            int top = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
            BlockPos tp = new BlockPos(x, top, z);
            if (level >= ClientWeather.WET && top > eye && mc.level.getBiome(tp).value().getPrecipitationAt(tp, mc.level.getSeaLevel()) == Biome.Precipitation.RAIN) {
                underRoof = true;
                want = material(mc.level.getBlockState(tp));
                int d = top - eye, floors = 0;
                for (int y = eye + 1; y < top && floors < 4; y++) { BlockPos fp = new BlockPos(x, y, z); if (mc.level.getBlockState(fp).isCollisionShapeFullBlock(mc.level, fp)) floors++; }
                vol = (float) (level * 0.9 / (1 + Math.max(0, d - 2) / 6.0) * Math.pow(0.45, floors));   // (a low roof at full volume: Baughn, it sounded far away in a cottage)
                pitch = (float) Math.max(0.6, 1.0 - 0.015 * d - 0.08 * floors);
            }
        }
        for (var e : Registry.RAIN_ON.entrySet()) {
            String m = e.getKey();
            Loop l = LOOPS.get(m);
            boolean on = m.equals(want) && vol > 0.01f;
            if (on && (l == null || l.isStopped())) {
                l = new Loop(e.getValue().get());
                LOOPS.put(m, l);
                mc.getSoundManager().play(l);
            }
            if (l != null) {
                l.target = on ? vol : 0;
                l.pitchTarget = on ? pitch : l.pitchTarget;
            }
        }
    }

    static final class Loop extends AbstractTickableSoundInstance {
        float target, pitchTarget = 1;

        Loop(net.minecraft.sounds.SoundEvent e) {
            super(e, SoundSource.WEATHER, RandomSource.create());
            this.looping = true;
            this.delay = 0;
            this.volume = 0.001f;
            this.relative = true;
        }

        @Override
        public void tick() {
            volume += (target - volume) * 0.08f;
            pitch += (pitchTarget - pitch) * 0.1f;
            if (target <= 0.001f && volume < 0.005f) stop();
        }

        @Override
        public boolean canStartSilent() {
            return true;
        }
    }
}
