package org.erisia.watershed.core;

/**
 * The column hash all of Watershed shares: worldgen and painting (Wetland's ponds and plants, Shaper's banks, Tracer's
 * noise, meanders and width wobble) and the client (StreamBedModel's floor, wobble and plants, CellRenderer's clouds).
 * One copy, so the server's terrain and the client's bed model can't drift apart. MC-free, for core and client alike.
 * <p>
 * The mixing is Stasis's Noise.hashInt, copied (Watershed doesn't depend on Stasis): the coordinates go in one after
 * another. The XOR form it replaced, x*A ^ z*B ^ salt*C, gave (x, z) and (-x, -z) the same hash whenever both are odd,
 * so features came in pairs mirrored through the origin (consolidation 2026-11-28, W3; Baughn chose the fix: "All
 * reachable terrain is pregenerated; we may as well fix it"). Changing it moves features only where the painter hasn't
 * been yet (and the network's meanders at the next compute); the client's bed details re-shuffle once.
 */
public final class Hash {
    private Hash() {
    }

    /** A hash of a column and a salt, 0..1 (exclusive; deterministic: chunks agree whatever order they are painted in). */
    public static float hash(int x, int z, int salt) {
        return hash(x, 0, z, salt);
    }

    /** The same of a block. */
    public static float hash(int x, int y, int z, int salt) {
        return (hashInt(x, y, z, salt) >>> 8) / 16777216f;
    }

    /** 32 hashed bits of (x, y, z, seed): Stasis's Noise.hashInt, bit for bit. */
    public static int hashInt(int x, int y, int z, int seed) {
        int h = x * 0x8da6b343;
        h ^= h >>> 15;
        h += y * 0xd8163841;
        h ^= h >>> 13;
        h += z * 0xcb1ab31f;
        h ^= h >>> 16;
        h += seed * 0x9e3779b9;
        h ^= h >>> 16;
        h *= 0x7feb352d;
        h ^= h >>> 15;
        h *= 0x846ca68b;
        h ^= h >>> 16;
        return h;
    }

    /** Smooth value noise on (x, z), features about `scale` across, 0..1. */
    public static float noise(int wx, int wz, int scale, int salt) {
        float fx = wx / (float) scale, fz = wz / (float) scale;
        int ix = (int) Math.floor(fx), iz = (int) Math.floor(fz);
        float u = fx - ix, v = fz - iz;
        u = u * u * (3 - 2 * u);
        v = v * v * (3 - 2 * v);
        float a = hash(ix, iz, salt), b = hash(ix + 1, iz, salt), c = hash(ix, iz + 1, salt), d = hash(ix + 1, iz + 1, salt);
        return (a + (b - a) * u) + ((c + (d - c) * u) - (a + (b - a) * u)) * v;
    }
}
