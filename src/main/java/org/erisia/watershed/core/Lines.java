package org.erisia.watershed.core;

/** Distances to a stream's line. */
public final class Lines {
    private Lines() {
    }

    /**
     * How far along a line its point nearest to (px, pz) lies, 0..1. The point is given from the line's start, (dx, dz) leads to its end: each
     * caller takes those differences in its own precision, which decides what a column at the very edge of a stream gets.
     */
    public static double along(double px, double pz, double dx, double dz) {
        double l2 = dx * dx + dz * dz;
        return l2 == 0 ? 0 : Math.max(0, Math.min(1, (px * dx + pz * dz) / l2));
    }
}
