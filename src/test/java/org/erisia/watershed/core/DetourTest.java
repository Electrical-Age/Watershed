package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DetourTest {
    static final int N = 40;

    /** A stream along z = 20 from west to east on flat ground at 64 (bed x <= 19 above the dam at x = 20, 63 below it). */
    static class Plain implements Detour.Land {
        final int[] g = new int[N * N];
        final java.util.Set<Integer> hollow = new java.util.HashSet<>();

        Plain() {
            java.util.Arrays.fill(g, 64);
            for (int x = 21; x < N; x++) set(x, 20, 63);
            set(20, 20, Detour.WALL);
        }

        void set(int x, int z, int y) { g[z * N + x] = y; }

        public int ground(int i) { return g[i]; }

        public boolean bed(int i) { return i / N == 20 && i % N != 20; }

        public boolean goal(int i) { return i / N == 20 && i % N > 20; }

        public boolean solid(int i, int y0, int y1) { return !hollow.contains(i); }
    }

    static int at(int x, int z) { return z * N + x; }

    @Test
    void roundTheDam() {
        var w = Detour.find(new Plain(), N, at(19, 20), 64);
        assertEquals(Detour.End.HOME, w.end());
        assertTrue(w.pool().isEmpty());
        assertEquals(5, w.path().length);   // 19,20 -> 19,21 -> 20,21 -> 21,21 -> 21,20
        for (int k = 1; k < w.path().length; k++) {
            int d = Math.abs(w.path()[k] - w.path()[k - 1]);
            assertTrue(d == 1 || d == N, "side by side");
        }
    }

    @Test
    void overANaturalDamInAValley() {
        Plain p = new Plain();
        for (int x = 0; x < N; x++) for (int z = 0; z < N; z++) if (z != 20) p.set(x, z, 70);
        for (int x = 0; x < 15; x++) p.set(x, 20, 66);
        p.set(20, 20, 65);
        var w = Detour.find(p, N, at(19, 20), 64);
        assertEquals(Detour.End.HOME, w.end());
        assertEquals(5, w.pool().size());   // (x 15..19, one block up)
        assertTrue(w.pool().values().stream().allMatch(l -> l == 65));
        assertEquals(at(20, 20), w.path()[1]);
        p.set(20, 20, 66);
        assertEquals(Detour.End.POOL_TOO_BIG, Detour.find(p, N, at(19, 20), 64).end());
    }

    @Test
    void poolTooWide() {
        Plain p = new Plain();
        for (int z = 0; z < N; z++) p.set(20, z, 65);
        assertNotEquals(Detour.End.HOME, Detour.find(p, N, at(19, 20), 64).end());
    }

    @Test
    void noFallOverAHollow() {
        Plain p = new Plain();
        for (int z = 0; z < N; z++) if (z != 21) p.set(20, z, Detour.WALL);
        p.set(21, 21, 60);
        p.set(22, 21, Detour.WALL);
        p.set(21, 22, Detour.WALL);
        p.hollow.add(at(20, 21));
        assertNotEquals(Detour.End.HOME, Detour.find(p, N, at(19, 20), 64).end());
    }
}
