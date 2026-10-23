package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Profile on a straight stream along z = 0.5, x from 0 to the ground's length. */
public class ProfileTest {
    static Profile.Result run(int[] ground, int startMax, int endMin) {
        float[] seg = {0.5f, 0.5f, ground.length - 0.5f, 0.5f, 0.5f, 0.05f};
        return Profile.run(List.of(seg), (x, z) -> x >= 0 && x < ground.length && z == 0 ? ground[x] : Integer.MIN_VALUE, startMax, endMin);
    }

    @Test
    void neverRisesShavesBumpsAndDropsRarely() {
        int[] g = {70, 70, 71, 70, 70, 69, 70, 69, 68, 68, 69, 68, 66, 66, 66};
        Profile.Result r = run(g, Integer.MAX_VALUE, Integer.MIN_VALUE);
        assertEquals(g.length, r.level.length);
        for (int i = 1; i < r.level.length; i++) assertTrue(r.level[i] <= r.level[i - 1], "rises at " + i);
        assertEquals(70, r.level[2], "a 1-block bump is shaved");
        int drops = 0;
        for (int i = 1; i < r.level.length; i++) if (r.level[i] < r.level[i - 1]) drops++;
        assertTrue(drops <= 3, "few drops: " + java.util.Arrays.toString(r.level));
        assertEquals(66, r.level[g.length - 1]);
    }

    @Test
    void endsNoLowerThanItsTrunk() {
        int[] g = {72, 71, 70, 69, 68, 67};
        Profile.Result r = run(g, Integer.MAX_VALUE, 69);
        assertEquals(69, r.level[g.length - 1]);
        r = run(g, 70, Integer.MIN_VALUE);
        assertTrue(r.level[0] <= 70);
    }

    @Test
    void segmentsCarryLevelAndGround() {
        int[] g = {70, 70, 70, 68, 68, 68};
        Profile.Result r = run(g, Integer.MAX_VALUE, Integer.MIN_VALUE);
        float[] p = r.pieces.get(0);
        assertEquals(0, p.length % Profile.STRIDE);
        assertTrue(p.length >= 2 * Profile.STRIDE, "cut at the drop");
        assertEquals(70f, p[6]);
        assertEquals(68f, p[p.length - 2]);
        assertEquals(g.length - 0.5f, p[p.length - 6], 1e-5);
    }
}
