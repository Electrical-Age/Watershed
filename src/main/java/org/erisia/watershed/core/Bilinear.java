package org.erisia.watershed.core;

/** Values on a square grid between its points, for the coarse climate and weather fields and their client feed. */
public final class Bilinear {
    private Bilinear() {
    }

    /** An n x n grid's value at (fx, fz), in its points' units, edges held; cell gives point z * n + x. */
    public static double at(java.util.function.IntToDoubleFunction cell, int n, double fx, double fz) {
        fx = Math.max(0, Math.min(n - 1, fx));
        fz = Math.max(0, Math.min(n - 1, fz));
        int x0 = (int) fx, z0 = (int) fz, x1 = Math.min(n - 1, x0 + 1), z1 = Math.min(n - 1, z0 + 1);
        double u = fx - x0, v = fz - z0;
        return (cell.applyAsDouble(z0 * n + x0) * (1 - u) + cell.applyAsDouble(z0 * n + x1) * u) * (1 - v)
            + (cell.applyAsDouble(z1 * n + x0) * (1 - u) + cell.applyAsDouble(z1 * n + x1) * u) * v;
    }
}
