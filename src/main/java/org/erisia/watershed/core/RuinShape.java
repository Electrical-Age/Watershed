package org.erisia.watershed.core;

/** How high a ruined house's walls still stand: it fell in from one corner, so the opposite one stands highest. */
public final class RuinShape {
    /** Never higher than this over the floor, and this much under the house's top (so no roof stays on), but for huts under 4 tall. */
    static final int HIGHEST = 6, ROOF = 2;

    private RuinShape() {
    }

    /**
     * The highest block still standing on column (x, z) of a house, over its floor's lowest block (0); -1: nothing. From the
     * house's box and the place alone, so chunks agree. Corners stand longer than the middle of a wall.
     */
    public static int height(int minX, int minZ, int maxX, int maxZ, int tall, int x, int z) {
        int max = Math.max(2, Math.min(tall - ROOF, HIGHEST)), corner = Hash.hashInt(minX, 0, minZ, 70) >>> 30;
        double u = (x - minX) / (double) Math.max(1, maxX - minX), v = (z - minZ) / (double) Math.max(1, maxZ - minZ);
        double fallen = ((corner & 1) == 0 ? u : 1 - u) * 0.5 + ((corner & 2) == 0 ? v : 1 - v) * 0.5;
        boolean pier = Math.min(x - minX, maxX - x) <= 1 && Math.min(z - minZ, maxZ - z) <= 1;
        double h = max * (1.25 - 1.6 * fallen) + (pier ? 1.5 : 0) + (Hash.noise(x, z, 3, 70) - 0.5) * 3;
        return (int) Math.max(-1, Math.min(max, Math.round(h)));
    }
}
