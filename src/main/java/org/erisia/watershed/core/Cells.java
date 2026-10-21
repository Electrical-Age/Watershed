package org.erisia.watershed.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The surface per cell of 4x4 blocks over the domain square (cell (0, 0) at block (-half, -half); row = z), as
 * tools/hydro/extract.py made it: ground = the lowest MOTION_BLOCKING_NO_LEAVES top block of the cell's 16 columns
 * (drops trees and thin features), surf = the deepest water (MOTION_BLOCKING_NO_LEAVES - OCEAN_FLOOR; 0 dry), floor =
 * the lowest OCEAN_FLOOR top block, biome = the biome at the ground. Missing cells: ground = MISSING.
 */
public final class Cells {
    public static final short MISSING = Short.MIN_VALUE;
    public static final int CELL = 4;
    public final int n, half;
    public final short[] ground, surf, floor, biome;
    public final List<String> biomeNames = new ArrayList<>();
    private final Map<String, Short> biomeIds = new HashMap<>();

    public Cells(int half) {
        this.half = half;
        this.n = 2 * half / CELL;
        int nn = n * n;
        ground = new short[nn];
        surf = new short[nn];
        floor = new short[nn];
        biome = new short[nn];
        Arrays.fill(ground, MISSING);
        Arrays.fill(floor, MISSING);
        Arrays.fill(biome, (short) -1);
    }

    public synchronized short biomeId(String name) {
        return biomeIds.computeIfAbsent(name, k -> {
            biomeNames.add(k);
            return (short) (biomeNames.size() - 1);
        });
    }

    /** The biome at block height y in a 4x4 column (cell-local qx, qz in 0..3 of the chunk), for {@link #addChunk}. */
    public interface BiomeAt {
        String at(int qx, int qy, int qz);
    }

    /**
     * One chunk's columns: top block y per column (index z * 16 + x) of MOTION_BLOCKING_NO_LEAVES and OCEAN_FLOOR, and its
     * biomes. Thread-safe for distinct chunks.
     */
    public void addChunk(int cx, int cz, int[] mbnl, int[] oceanFloor, BiomeAt biomes) {
        for (int qz = 0; qz < 4; qz++)
            for (int qx = 0; qx < 4; qx++) {
                int X = (cx * 16 + half) / CELL + qx, Z = (cz * 16 + half) / CELL + qz;
                if (X < 0 || Z < 0 || X >= n || Z >= n) continue;   // (half is a multiple of 4: the division is exact)
                int g = Integer.MAX_VALUE, fl = Integer.MAX_VALUE, s = Integer.MIN_VALUE;
                for (int dz = 0; dz < 4; dz++)
                    for (int dx = 0; dx < 4; dx++) {
                        int k = (qz * 4 + dz) * 16 + qx * 4 + dx;
                        g = Math.min(g, mbnl[k]);
                        fl = Math.min(fl, oceanFloor[k]);
                        s = Math.max(s, mbnl[k] - oceanFloor[k]);
                    }
                int i = Z * n + X;
                ground[i] = (short) g;
                surf[i] = (short) s;
                floor[i] = (short) fl;
                String b = biomes.at(qx, g >> 2, qz);
                if (b != null) biome[i] = biomeId(b);
            }
    }

    public boolean valid(int i) {
        return ground[i] != MISSING;
    }
}
