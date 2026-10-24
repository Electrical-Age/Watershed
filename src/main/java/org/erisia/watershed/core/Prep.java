package org.erisia.watershed.core;

import java.util.SplittableRandom;

/**
 * The routing inputs from the cells (tools/hydro/prep.py): height = the ground, 3x3 median (no 1-block noise, cliffs
 * kept), NaN where missing; rift debris held down; a little smooth noise; outlets (sea and vanilla rivers at sea
 * level: the base level) and existing water.
 */
public final class Prep {
    public final float[] height;
    public final byte[] outlet, water;

    /**
     * @param watery per biome id: an ocean, river or beach biome
     * @param rift   chunk keys ((long) cx << 32 | cz & 0xFFFFFFFFL) where Stasis's rift worldgen reached (its regen plan),
     *               or null
     */
    public Prep(Cells c, boolean[] watery, java.util.Set<Long> rift) {
        int n = c.n, nn = n * n;
        float[] g = new float[nn];
        for (int i = 0; i < nn; i++) g[i] = c.valid(i) ? c.ground[i] : 0;
        float[] h = Filters.median3(g, n, n);
        // rift debris (AdventurAgent: a stream ran over floating riftstone at y 207 and fell 140 blocks): in rift chunks
        // the ground is held to at most 8 above the neighbourhood's (a 13x13-cell median)
        if (rift != null && !rift.isEmpty()) {
            float[] scratch = new float[169], held = h.clone();
            for (long k : rift) {
                int cx = (int) (k >> 32), cz = (int) k;
                int x0 = (cx * 16 + c.half) / Cells.CELL, z0 = (cz * 16 + c.half) / Cells.CELL;
                for (int z = z0; z < z0 + 4; z++)
                    for (int x = x0; x < x0 + 4; x++) {
                        if (x < 0 || z < 0 || x >= n || z >= n) continue;
                        float med = Filters.median(h, n, n, x, z, 6, scratch);
                        if (h[z * n + x] > med + 8) held[z * n + x] = med + 8;
                    }
            }
            h = held;
        }
        // a little smooth noise (~12-block features): Minecraft's flats are dead level, and a flood drains a level plain
        // in straight lines (Baughn saw horizontal and vertical streams); this gives the water something to meander by
        double[] jit = new double[nn];
        SplittableRandom rng = new SplittableRandom(1021);
        for (int i = 0; i < nn; i++) jit[i] = Climate.gauss(rng);
        Filters.gaussian(jit, n, n, 3, false);
        double mx = 1e-6;
        for (double v : jit) mx = Math.max(mx, Math.abs(v));
        double f = 0.4 / (mx / 2.5);
        height = new float[nn];
        outlet = new byte[nn];
        water = new byte[nn];
        for (int i = 0; i < nn; i++) {
            if (!c.valid(i)) {
                height[i] = Float.NaN;
                continue;
            }
            height[i] = (float) (h[i] + jit[i] * f);
            boolean wb = c.biome[i] >= 0 && c.biome[i] < watery.length && watery[c.biome[i]];
            if (c.surf[i] > 0) water[i] = 1;
            // (ocean and river biomes at sea level count as sea even where kelp or seagrass hides the water; so does any
            // water at sea level, whatever its biome: Terralith's rivers and bays in land biomes became "lakes", one
            // drained to its floor by a ruin under it, Baughn at (2130, -1784))
            if ((wb || c.surf[i] > 0) && c.ground[i] <= 63) outlet[i] = 1;
        }
    }
}
