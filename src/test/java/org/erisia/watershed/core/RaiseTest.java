package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.function.IntBinaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/** Structures as higher ground on a slope down to the sea at x = 0, through the compute's own passes. */
public class RaiseTest {
    static final int N = 64;

    static Cells cells(IntBinaryOperator hollow) {
        Cells c = new Cells(N * Cells.CELL / 2);
        for (int z = 0; z < N; z++)
            for (int x = 0; x < N; x++) c.ground[z * N + x] = x == 0 ? 60 : (short) (70 + x / 2 - hollow.applyAsInt(x, z));
        return c;
    }

    static final IntBinaryOperator VALLEY = (x, z) -> Math.max(0, 5 - Math.abs(z - 32) / 3);

    /** A bowl so deep in the middle, 10 cells across its radius, round (40, 32). */
    static IntBinaryOperator bowl(double deep) {
        return (x, z) -> (int) Math.round(Math.max(0, deep * (1 - Math.hypot(x - 40, z - 32) / 10)));
    }

    static Offline.Pass route(Cells c) {
        float[] runoff = new float[N * N];
        Arrays.fill(runoff, 0.5f);
        return Offline.pass(c, new boolean[0], null, runoff);
    }

    static boolean[] box(int x0, int z0, int x1, int z1) {
        boolean[] b = new boolean[N * N];
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) b[z * N + x] = true;
        return b;
    }

    static Cells raised(Cells c, boolean[] hit) {
        for (int i = 0; i < hit.length; i++) if (hit[i]) c.ground[i] += 4;
        return c;
    }

    static int lakeCells(Offline.Pass f) {
        int k = 0;
        for (int id : f.basins().label) if (f.basins().lake(id)) k++;
        return k;
    }

    static float level(Offline.Pass f) {
        float v = -1;
        for (int i = 0; i < N * N; i++) if (f.basins().lake(f.basins().label[i])) v = Math.max(v, f.routing().filled[i]);
        return v;
    }

    /** What apply says it did, and that the cells left raised are just those in hit. */
    static Raise.Result apply(IntBinaryOperator hollow, boolean[] hit) {
        Cells c = cells(hollow);
        short[] ground = c.ground.clone();
        Raise.Result u = Raise.apply(c, hit, 4, () -> route(c));
        for (int i = 0; i < ground.length; i++) assertEquals(ground[i] + (hit[i] ? 4 : 0), c.ground[i]);
        assertEquals(0, u.left());
        return u;
    }

    @Test
    void aVillageOnASlopeStaysRaised() {
        Raise.Result u = apply((x, z) -> 0, box(30, 4, 36, 10));
        assertEquals(49, u.raised());
        assertEquals(0, u.back());
    }

    @Test
    void aVillageDoesNotLiftTheLakeItStandsIn() {
        float level = level(route(cells(bowl(11))));
        assertTrue(level > 0, "a lake in the bowl");
        // over the whole bowl and its rim, and a second one out on the slope, which stays
        boolean[] hit = box(26, 18, 54, 46);
        for (int z = 2; z < 8; z++) for (int x = 20; x < 26; x++) hit[z * N + x] = true;
        assertTrue(level(route(raised(cells(bowl(11)), hit))) > level + 2, "all raised, the lake goes up too");
        Raise.Result u = apply(bowl(11), hit);
        assertEquals(36, u.raised());
        assertEquals(level, level(u.pass()), 0.01);
    }

    @Test
    void aVillageAcrossAValleyDamsNoLake() {
        assertEquals(0, lakeCells(route(cells(VALLEY))));
        boolean[] hit = box(20, 14, 24, 50);
        assertTrue(lakeCells(route(raised(cells(VALLEY), hit))) > 0, "all raised, it dams one");
        Raise.Result u = apply(VALLEY, hit);
        assertEquals(0, u.raised());
        assertEquals(0, lakeCells(u.pass()));
    }

    @Test
    void aVillageRoundADeepLakeDoesNotDrainIt() {
        IntBinaryOperator deep = bowl(16.5);
        int was = lakeCells(route(cells(deep)));
        assertTrue(was > 0, "a lake in the bowl, just no pit");
        boolean[] hit = box(26, 18, 54, 46);
        for (int z = 0; z < N; z++) for (int x = 0; x < N; x++) if (Math.hypot(x - 40, z - 32) < 10) hit[z * N + x] = false;
        assertEquals(0, lakeCells(route(raised(cells(deep), hit))), "with the ring raised it's a pit, and drains");
        assertEquals(was, lakeCells(apply(deep, hit).pass()));
    }

    /** A flat-floored bowl 8 deep in level ground, with two hollows 3 deeper in it, a ring 6 wide raised round it: most of the lake is then a pit, and drains. */
    @Test
    void aLakeThatMostlyDrainsCountsAsLost() {
        IntBinaryOperator bowl = (x, z) -> Math.hypot(x - 40, z - 32) >= 10 ? x / 2 : x / 2 + 8
            + (Math.hypot(x - 36, z - 32) < 3 || Math.hypot(x - 45, z - 32) < 3 ? 3 : 0);
        Offline.Pass was = route(cells(bowl));
        assertTrue(lakeCells(was) > 200, "one lake: " + lakeCells(was));
        boolean[] hit = new boolean[N * N];
        for (int z = 0; z < N; z++)
            for (int x = 0; x < N; x++) hit[z * N + x] = Math.hypot(x - 40, z - 32) >= 10 && Math.hypot(x - 40, z - 32) < 16;
        Offline.Pass all = route(raised(cells(bowl), hit));
        assertTrue(lakeCells(all) > 0 && lakeCells(all) * 2 < lakeCells(was), "all raised, a part of it stays: " + lakeCells(all));
        Raise.Result u = apply(bowl, hit);
        assertEquals(lakeCells(was), lakeCells(u.pass()));
        assertEquals(level(was), level(u.pass()), 0.01);
    }

    @Test
    void aDamOnALevelPlainLeavesFarVillagesRaised() {
        // dead level but for a valley 5 deep in it
        int n = 160;
        Cells c = new Cells(n * Cells.CELL / 2);
        for (int z = 0; z < n; z++)
            for (int x = 0; x < n; x++) c.ground[z * n + x] = x == 0 ? 60 : (short) (80 - Math.max(0, 5 - Math.abs(z - 80) / 3));
        boolean[] hit = new boolean[n * n];
        for (int z = 60; z < 100; z++) for (int x = 40; x < 46; x++) hit[z * n + x] = true;
        int far = 0;
        for (int vz : new int[]{4, 28, 52, 102, 126, 150})
            for (int vx = 12; vx < 150; vx += 24)
                for (int z = 0; z < 7; z++) for (int x = 0; x < 7; x++, far++) hit[(vz + z) * n + vx + x] = true;
        float[] runoff = new float[n * n];
        Arrays.fill(runoff, 0.5f);
        Raise.Result u = Raise.apply(c, hit, 4, () -> Offline.pass(c, new boolean[0], null, runoff));
        assertEquals(0, u.left());
        assertTrue(u.back() >= 240, "the dam goes back: " + u.back());
        assertTrue(u.raised() >= far - 4 * 49, "at most a few beside it do too: " + u.raised() + " of " + far + " stay");
    }
}
