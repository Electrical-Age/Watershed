package org.erisia.watershed.client;

import com.mojang.blaze3d.platform.Transparency;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.Direction;
import net.neoforged.neoforge.client.model.quad.MutableQuad;

/**
 * The water drawn in code, in one colour: beds, falls, slopes and pipes (ponds are plain block models). A bed's surface (StreamBedModel) uses start() alone: it has never set the shade
 * override. A pipe's water (PipeWater) uses emit() alone: its tint is in the colour, as the pipe's own model has no tint for water.
 */
final class WaterQuads {
    /** A touch darker: brighter than vanilla water otherwise. */
    static final int COLOUR = 0xFFD4D4D4;

    private WaterQuads() {
    }

    /** A new face of water in the biome's tint; its place and UVs are the caller's. */
    static void start(MutableQuad q, Material.Baked sprite) {
        q.reset().setSprite(sprite, Transparency.TRANSLUCENT).setTintIndex(StreamBedModel.TINT_WATER).setColor(COLOUR);
    }

    /** Adds the face: no AO (Baughn: dark spots in the water), shaded as a top (upright faces came out dark). */
    static void emit(MutableQuad q, QuadCollection.Builder qb) {
        q.setAmbientOcclusion(false);
        q.setShadeOverride(Direction.UP);
        qb.addUnculledFace(q.toBakedQuad());
    }
}
