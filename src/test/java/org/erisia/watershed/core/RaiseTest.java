package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/** Structures as higher ground on a slope down to the sea at x = 0. */
public class RaiseTest {
    static final int N = 64;

    /** A plane rising east (0.5 a cell), a valley 3 deep along z = 32 in it, or a bowl 6 deep round (40, 32). */
    static Cells cells(boolean bowl) {
        Cells c = new Cells(N * Cells.CELL / 2);
        for (int z = 0; z < N; z++)
            for (int x = 0; x < N; x++) {
                double d = bowl ? Math.hypot(x - 40, z - 32) / 10 : Math.abs(z - 32) / 12.0;
                c.ground[z * N + x] = (short) Math.round(70 + 0.5 * x - (d < 1 ? (bowl ? 9 : 3) * (1 - d) : 0));
            }
        return c;
    }

    static Raise.Flood route(Cells c) {
        float[] h = new float[N * N], runoff = new float[N * N];
        for (int i = 0; i < h.length; i++) h[i] = c.ground[i];
        Arrays.fill(runoff, 0.5f);
        byte[] outlet = new byte[N * N];
        for (int z = 0; z < N; z++) outlet[z * N] = 1;
        Routing r = new Routing(h, outlet, runoff, N, N, Cells.CELL, Hydro.MAGNIFY);
        return new Raise.Flood(h, r.filled, new Basins(h, r.filled, outlet, N));
    }

    static boolean[] box(int x0, int z0, int x1, int z1) {
        boolean[] b = new boolean[N * N];
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) b[z * N + x] = true;
        return b;
    }

    static int lakes(Raise.Flood f) {
        int k = 0;
        for (int id = 1; id <= f.basins().count; id++) if (f.basins().lake(id)) k++;
        return k;
    }

    static float level(Raise.Flood f) {
        float v = -1;
        for (int i = 0; i < N * N; i++) if (f.basins().lake(f.basins().label[i])) v = Math.max(v, f.filled()[i]);
        return v;
    }

    @Test
    void aVillageOnASlopeStaysRaised() {
        Cells c = cells(false);
        boolean[] hit = box(30, 4, 36, 10);
        short before = c.ground[5 * N + 32];
        Raise.Result u = Raise.apply(c, hit, 4, () -> route(c));
        assertEquals(new Raise.Result(49, 0, 0), u);
        assertEquals(before + 4, c.ground[5 * N + 32]);
    }

    @Test
    void aVillageDoesNotLiftTheLakeItStandsBy() {
        Cells c = cells(true);
        short[] ground = c.ground.clone();
        float level = level(route(c));
        assertTrue(level > 0, "a lake in the bowl");
        // over the whole bowl and its rim, and a second village out on the slope
        boolean[] hit = box(26, 18, 54, 46);
        for (int z = 2; z < 8; z++) for (int x = 20; x < 26; x++) hit[z * N + x] = true;
        for (int i = 0; i < hit.length; i++) if (hit[i]) c.ground[i] += 4;
        assertTrue(level(route(c)) > level + 2, "raised as they were, the lake went up too");
        c = cells(true);
        Cells d = c;
        Raise.Result u = Raise.apply(d, hit, 4, () -> route(d));
        assertEquals(new Raise.Result(36, 29 * 29, 0), u);
        assertEquals(level, level(route(d)), 0.01);
        for (int i = 0; i < ground.length; i++) assertEquals(ground[i] + (hit[i] ? 4 : 0), d.ground[i]);
    }

    @Test
    void aVillageAcrossAValleyDamsNoLake() {
        Cells c = cells(false);
        assertEquals(0, lakes(route(c)));
        boolean[] hit = box(20, 18, 24, 46);
        for (int i = 0; i < hit.length; i++) if (hit[i]) c.ground[i] += 4;
        assertTrue(lakes(route(c)) > 0, "raised as it was, it dammed one");
        Cells d = cells(false);
        Raise.Result u = Raise.apply(d, hit, 4, () -> route(d));
        assertEquals(0, u.raised());
        assertEquals(0, lakes(route(d)));
    }
}
