package org.erisia.watershed.core;

/**
 * The column hash Watershed's worldgen and stream-bed model share (Wetland's ponds and plants, Shaper's banks, Tracer's
 * noise and meanders, StreamBedModel's plants and pads): one copy, so the server's terrain and the client's bed model
 * can't drift apart. MC-free, for core and client alike. Changing it moves features in newly generated terrain.
 * (It is the XOR form, symmetric under (x, z) -> (-x, -z) for odd pairs; Stasis's Noise.hashInt explains. Fixing that is
 * a design call: consolidation 2026-11-28, W3.) CellRenderer's salt-less tint hash is a different function on purpose.
 */
public final class Hash {
    private Hash() {
    }

    /** A hash of a column and a salt, 0..1 (deterministic: chunks agree whatever order they are painted in). */
    public static float hash(int x, int z, int salt) {
        int h = x * 0x27d4eb2d ^ z * 0x165667b1 ^ salt * 0x61c88647;
        h ^= h >>> 15;
        h *= 0x2c1b3c6d;
        h ^= h >>> 12;
        return (h & 0xFFFFFF) / (float) 0x1000000;
    }
}
