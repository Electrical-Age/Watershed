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

    @Test
    void aVillageRoundTwoLakesInOneKeepsBoth() {
        // one lake over two hollows, the deep one a pit once the ring is raised: what stays of it stands lower
        IntBinaryOperator two = (x, z) -> (int) Math.round(Math.max(Math.max(0, 16.5 * (1 - Math.hypot(x - 40, z - 32) / 10)), 11 * (1 - Math.hypot(x - 40, z - 46) / 9)));
        Offline.Pass was = route(cells(two));
        assertTrue(lakeCells(was) > 0);
        boolean[] hit = box(26, 18, 54, 60);
        for (int z = 0; z < N; z++) for (int x = 0; x < N; x++) if (two.applyAsInt(x, z) > 0) hit[z * N + x] = false;
        Raise.Result u = apply(two, hit);
        assertEquals(level(was), level(u.pass()), 0.51);
        assertTrue(lakeCells(u.pass()) * 2 >= lakeCells(was));
    }

    @Test
    void aVillageFarOffOnALevelPlainStaysRaised() {
        // dead level but for the valley's own hollow, which the first village lifts
        IntBinaryOperator plain = (x, z) -> x / 2 + bowl(11).applyAsInt(x, z);
        boolean[] hit = box(26, 18, 54, 46);
        for (int z = 2; z < 8; z++) for (int x = 6; x < 12; x++) hit[z * N + x] = true;
        Raise.Result u = apply(plain, hit);
        assertTrue(hit[5 * N + 8], "the far one stays");
        assertEquals(36, u.raised());
    }
}
