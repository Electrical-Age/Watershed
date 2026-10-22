package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/** Hydro on a synthetic world: a bowl on a slope down to the sea at x = 0. */
public class HydroTest {
    static final int N = 64;

    /** Ground: a plane rising east (0.3 a cell), with a bowl 6 deep and 10 cells across round (40, 32). */
    static float[] ground() {
        float[] h = new float[N * N];
        for (int z = 0; z < N; z++)
            for (int x = 0; x < N; x++) {
                double d = Math.hypot(x - 40, z - 32);
                h[z * N + x] = (float) (64 + 0.3 * x - (d < 10 ? 6 * (1 - d / 10) * (1 - d / 10) * 1.5 : 0));
            }
        return h;
    }

    static Hydro build(double rainMm, double evapMm) {
        float[] h = ground();
        byte[] outlet = new byte[N * N];
        for (int z = 0; z < N; z++) outlet[z * N] = 1;
        float[] runoff = new float[N * N];
        Arrays.fill(runoff, (float) Math.max(0, (rainMm - evapMm) / 1000));
        Routing r = new Routing(h, outlet, runoff, N, N, Cells.CELL, Hydro.MAGNIFY);
        Basins b = new Basins(h, r.filled, outlet, N);
        int nc = (N + Climate.F - 1) / Climate.F;
        double[] rain = new double[nc * nc], evap = new double[nc * nc];
        Arrays.fill(rain, rainMm);
        Arrays.fill(evap, evapMm);
        return Hydro.build(N, N * Cells.CELL / 2, h, r, b, runoff, rain, evap, nc);
    }

    @Test
    void oneLakeDrainingToTheSea() {
        Hydro hy = build(1000, 300);
        assertEquals(1, hy.lakes.length);
        Hydro.Lake l = hy.lakes[0];
        assertEquals(-1, l.down());
        assertTrue(l.spill() > l.bed() + 3, "deep enough: bed " + l.bed() + " spill " + l.spill());
        assertTrue(l.qLocal() > 0);
        assertTrue(hy.cellKeys.length > 50);
    }

    @Test
    void stageAndVolumeAreInverse() {
        Hydro.Lake l = build(1000, 300).lakes[0];
        for (double s = l.bed() + 0.1; s < l.spill() + 2; s += 0.37) {
            double v = l.volume(s);
            assertEquals(s, l.stage(v), 1e-3, "at stage " + s);
        }
        assertTrue(l.volume(l.spill()) > l.volume(l.spill() - 1));
    }

    @Test
    void wetClimateFillsAndSpills() {
        Hydro hy = build(1500, 200);
        Hydro.Lake l = hy.lakes[0];
        float s = hy.eqStage[0];
        assertTrue(s >= l.spill(), "full: " + s + " vs spill " + l.spill());
        assertTrue(s < l.spill() + 1, "a fraction of a block over the spill: " + (s - l.spill()));
        assertEquals(hy.meanIn[0], l.outflow(s) + l.evaporation(s) + hy.seepage(0, s), 1e-4 * hy.meanIn[0] + 1e-12);
    }

    @Test
    void dryClimateShrinksTheLake() {
        Hydro hy = build(400, 1400);   // (no runoff off the land; rain on the lake only)
        Hydro.Lake l = hy.lakes[0];
        float s = hy.eqStage[0];
        assertTrue(s < l.spill() - 0.5, "below the spill: " + s + " vs " + l.spill());
        assertEquals(hy.meanIn[0], l.evaporation(s), 1e-3 * Math.max(hy.meanIn[0], 1e-9) + 1e-12);
        assertEquals(0, l.outflow(s));
    }
}
