package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** LakeSim on hand-made lakes: a cone-ish upper lake spilling into a lower one that drains to the sea. */
public class LakeSimTest {
    static Hydro.Lake lake(float bed, float spill, int down, double qLocal, double evapMmYear) {
        int k = (int) Math.ceil((spill - bed) / Hydro.STEP) + 1;
        float[] a = new float[k];
        for (int i = 0; i < k; i++) a[i] = (float) (400 + 1600.0 * i / (k - 1));   // (400 m² at the bed to 2000 at the spill)
        double evap = evapMmYear / 1000 * Hydro.MAGNIFY / Hydro.GAME_YEAR_S;
        return new Hydro.Lake(0, 0, bed, spill, down, a, qLocal, evap, new float[]{0, 0, 1}, 120);
    }

    static Hydro two(double evapMm) {
        Hydro.Lake upper = lake(80, 84, 1, 0.02, evapMm), lower = lake(60, 63, -1, 0.03, evapMm);
        return new Hydro(64, new Hydro.Lake[]{upper, lower}, new long[0], new int[0]);
    }

    static final LakeSim.Rain STEADY = (i, l, e) -> 1.0;

    @Test
    void steadyRainHoldsTheEquilibrium() {
        Hydro hy = two(300);
        LakeSim sim = new LakeSim(hy);
        sim.advance(1, 2000, STEADY, null);
        for (int i = 0; i < 2; i++) assertEquals(hy.eqStage[i], sim.stage(i), 0.05, "lake " + i);
    }

    @Test
    void waterIsConserved() {
        Hydro hy = two(600);
        LakeSim sim = new LakeSim(hy);
        LakeSim.Rain storms = (i, l, e) -> (e / 40) % 3 == 0 ? 4.0 : 0.0;
        sim.advance(1, 100, storms, null);   // (starts both from equilibrium at epoch 0)
        double v0 = sim.storage[0] + sim.storage[1];
        double in0 = sim.totalIn, out0 = sim.totalOut, ev0 = sim.totalEvap;
        // what lower gets from upper is counted in both "in" and upper's "out": the network's own outflow is lower's
        double lowerOut0 = 0;
        sim.advance(1, 500, storms, null);
        double v1 = sim.storage[0] + sim.storage[1];
        double in = sim.totalIn - in0, out = sim.totalOut - out0, ev = sim.totalEvap - ev0;
        // in includes upper's outflow into lower, out includes it too: they cancel in the balance
        assertEquals(in - out - ev, v1 - v0, 1e-6 * Math.max(1, in));
        assertTrue(ev > 0 && out > 0);
    }

    @Test
    void orderDoesNotMatter() {
        LakeSim.Rain varying = (i, l, e) -> 0.5 + Math.sin(e / 7.0) * Math.sin(e / 3.0 + i);
        LakeSim a = new LakeSim(two(500)), b = new LakeSim(two(500));
        // (both start the same way: where a lake first starts depends on when it's first looked at)
        a.advance(1, 100, varying, null);
        b.advance(1, 100, varying, null);
        a.advance(1, 300, varying, null);
        b.advance(0, 150, varying, null);
        b.advance(1, 220, varying, null);
        b.advance(0, 300, varying, null);
        b.advance(1, 300, varying, null);
        for (int i = 0; i < 2; i++) assertEquals(a.storage[i], b.storage[i], 1e-6 * Math.max(1, a.storage[i]), "lake " + i);
    }

    @Test
    void aDrySpellLowersThenStormsRefill() {
        Hydro hy = two(1200);
        LakeSim sim = new LakeSim(hy);
        sim.advance(1, 10, STEADY, null);
        double s0 = sim.stage(1);
        sim.advance(1, 10 + 20 * 4, (i, l, e) -> 0.0, null);   // four dry game days
        double dry = sim.stage(1);
        assertTrue(dry < s0 - 0.3, "dropped: " + s0 + " -> " + dry);
        sim.advance(1, 10 + 20 * 4 + 20 * 3, (i, l, e) -> 3.0, null);
        assertTrue(sim.stage(1) > dry + 0.3, "refilled: " + dry + " -> " + sim.stage(1));
    }

    @Test
    void stoppedLakesStandStill() {
        Hydro hy = two(800);
        LakeSim sim = new LakeSim(hy);
        sim.advance(1, 10, STEADY, null);
        double s = sim.stage(1);
        sim.advance(1, 500, (i, l, e) -> 0.0, (i, l) -> true);
        assertEquals(s, sim.stage(1), 1e-9);
    }
}
