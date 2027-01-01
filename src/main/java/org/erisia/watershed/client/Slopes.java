package org.erisia.watershed.client;

import com.mojang.blaze3d.platform.Transparency;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.quad.MutableQuad;
import org.erisia.watershed.Watershed;

import java.util.ArrayList;
import java.util.List;

/**
 * The slope a railway's ballast draws into the cells beside it, read from its model: water there runs over the slope instead of
 * hiding under it (jrddunbr 2027-01-01: down the side of the ballast at 45 degrees).
 */
final class Slopes {
    static final TagKey<Block> SLOPING = TagKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath(Watershed.MODID, "slopes_into_the_next_block"));
    /** How far such a block draws, and the water's height over the slope. */
    private static final int REACH = 2;
    private static final float OVER = 1 / 16f;
    /** Corners of the cell's pixels along each side. */
    private static final int N = 17;

    private Slopes() {
    }

    /** The slope's height over the floor of the cell at pos at each corner of its pixels (x * 17 + z), or null if there is none. */
    static float[] in(BlockAndTintGetter level, BlockPos pos, RandomSource random) {
        float[] h = null;
        List<BlockStateModelPart> parts = new ArrayList<>();
        MutableQuad q = new MutableQuad();
        for (int dx = -REACH; dx <= REACH; dx++)
            for (int dz = -REACH; dz <= REACH; dz++) {
                BlockPos b = pos.offset(dx, 0, dz);
                BlockState s = level.getBlockState(b);
                if (dx == 0 && dz == 0 || !s.is(SLOPING)) continue;
                parts.clear();
                Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(s).collectParts(level, b, s, random, parts);
                for (var p : parts) {
                    h = add(h, q, p.getQuads(null), dx, dz);
                    h = add(h, q, p.getQuads(Direction.UP), dx, dz);
                }
            }
        return h;
    }

    private static float[] add(float[] h, MutableQuad q, List<BakedQuad> quads, int dx, int dz) {
        for (BakedQuad b : quads) {
            q.setFrom(b);
            float[] x = new float[4], y = new float[4], z = new float[4];
            float x0 = 9, x1 = -9, z0 = 9, z1 = -9;
            for (int i = 0; i < 4; i++) {
                x0 = Math.min(x0, x[i] = q.x(i) + dx);
                x1 = Math.max(x1, x[i]);
                z0 = Math.min(z0, z[i] = q.z(i) + dz);
                z1 = Math.max(z1, z[i]);
                y[i] = q.y(i);
            }
            if (x1 <= 0 || z1 <= 0 || x0 >= 1 || z0 >= 1) continue;
            if (h == null) h = new float[N * N];
            triangle(h, x, y, z, 0, 1, 2);
            triangle(h, x, y, z, 0, 2, 3);
        }
        return h;
    }

    /** Raises h to the triangle where it lies over it. */
    static void triangle(float[] h, float[] x, float[] y, float[] z, int a, int b, int c) {
        float det = (x[b] - x[a]) * (z[c] - z[a]) - (x[c] - x[a]) * (z[b] - z[a]);
        if (Math.abs(det) < 1e-6f) return;
        for (int i = 0; i < N; i++)
            for (int k = 0; k < N; k++) {
                float px = i / 16f - x[a], pz = k / 16f - z[a];
                float u = (px * (z[c] - z[a]) - (x[c] - x[a]) * pz) / det, v = ((x[b] - x[a]) * pz - px * (z[b] - z[a])) / det;
                if (u < -1e-3f || v < -1e-3f || u + v > 1 + 1e-3f) continue;
                h[i * N + k] = Math.max(h[i * N + k], y[a] + u * (y[b] - y[a]) + v * (y[c] - y[a]));
            }
    }

    static float at(float[] h, int x, int z) {
        return h[x * N + z];
    }

    /** Is pixel (px, pz) under the slope? */
    static boolean covers(float[] h, int px, int pz) {
        return Math.max(Math.max(at(h, px, pz), at(h, px + 1, pz)), Math.max(at(h, px, pz + 1), at(h, px + 1, pz + 1))) > 0.02f;
    }

    /** The water over the slope at pixel (px, pz); base: the cell's floor in the block the quads are drawn for. */
    static void water(MutableQuad q, QuadCollection.Builder qb, Material.Baked water, float[] h, int px, int pz, float base) {
        q.reset().setSprite(water, Transparency.TRANSLUCENT).setTintIndex(StreamBedModel.TINT_WATER).setColor(0xFFD4D4D4);
        q.setCubeFace(Direction.UP, px / 16f, 0, pz / 16f, (px + 1) / 16f, 0, (pz + 1) / 16f);
        q.bakeUvsFromPosition();
        for (int i = 0; i < 4; i++) q.setY(i, base + OVER + at(h, Math.round(q.x(i) * 16), Math.round(q.z(i) * 16)));
        q.setAmbientOcclusion(false);
        q.setShadeOverride(Direction.UP);
        qb.addUnculledFace(q.toBakedQuad());
    }
}
