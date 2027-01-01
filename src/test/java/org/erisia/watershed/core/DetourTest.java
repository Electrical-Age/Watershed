package org.erisia.watershed.core;

import org.erisia.watershed.core.Detour.End;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DetourTest {
    static final int N = 60, D = 30, S = at(D - 1, D);

    /** Flat ground at 64 with a stream along z = 30 from west to east: its bed at 64, and from x = 31 on at 63; a dam to 65 at x = 30. */
    static class Plain implements Detour.Land {
        final int[] g = new int[N * N];
        final Map<Long, Boolean> cells = new HashMap<>();
        final Set<Integer> unknown = new HashSet<>(), village = new HashSet<>(), lake = new HashSet<>();
        /** Pipes: along x or not. */
        final Map<Long, Boolean> pipes = new HashMap<>();
        final Map<Integer, Integer> rails = new HashMap<>();

        Plain() {
            java.util.Arrays.fill(g, 64);
            for (int x = D + 1; x < N; x++) set(x, D, 63);
            set(D, D, 65);
        }

        /** The same stream in a valley with walls to 80. */
        static Plain valley(int dam) {
            Plain p = new Plain();
            for (int i = 0; i < N * N; i++) if (i / N != D) p.g[i] = 80;
            p.set(D, D, dam);
            for (int x = 0; x < D - 6; x++) p.set(x, D, 80);
            return p;
        }

        void set(int x, int z, int y) { g[at(x, z)] = y; }

        /** A cell that differs from its column's ground: open (a culvert), or not (a roof). */
        void cell(int x, int y, int z, boolean open) { cells.put((long) y << 32 | at(x, z), open); }

        public boolean known(int i) { return !unknown.contains(i); }

        public boolean open(int i, int y) { return cells.getOrDefault((long) y << 32 | i, y > g[i]) && !frail(i, y); }

        public boolean full(int i, int y) { return !open(i, y) && !frail(i, y); }

        public boolean frail(int i, int y) { return rails.getOrDefault(i, -1) == y; }

        public boolean solid(int i, int y0, int y1) {
            for (int y = y0; y <= y1; y++) if (open(i, y)) return false;
            return true;
        }

        public boolean wall(int i, int y, boolean x) { return pipes.containsKey((long) y << 32 | i) && pipes.get((long) y << 32 | i) != x; }

        public boolean shut(int i) { return village.contains(i); }

        public boolean bed(int i) { return i / N == D && i % N != D; }

        public boolean goal(int i, int y) { return i / N == D && i % N > D && y == g[i]; }

        public boolean water(int i, int y) { return lake.contains(i) && y == g[i]; }
    }

    static int at(int x, int z) { return z * N + x; }

    static Detour.Way find(Plain p) {
        var w = Detour.find(p, N, S, p.g[S]);
        for (int k = 1; k < w.path().length; k++) {
            int d = Math.abs(w.path()[k] - w.path()[k - 1]);
            assertTrue(d == 1 || d == N, "side by side");
            assertTrue(w.level(w.path()[k]) <= w.level(w.path()[k - 1]), "never up");
        }
        // no pond stands over a lower side that isn't its way out
        w.pond().forEach((i, l) -> {
            for (int n : new int[]{i + 1, i - 1, i + N, i - N})
                for (int y = w.floor().get(i) + 1; y <= l; y++)
                    assertTrue(!p.open(i, y) || !p.open(n, y) || p.wall(n, y, Math.abs(n - i) == 1) || w.pond().getOrDefault(n, -1) >= y || w.floor().containsKey(n), "a pond's open side at " + n + " " + y);
        });
        return w;
    }

    @Test
    void roundTheDamOnTheFlat() {
        var w = find(new Plain());
        assertEquals(End.HOME, w.end());
        assertTrue(w.pond().isEmpty());
        assertEquals(5, w.path().length);
    }

    @Test
    void overTheTopOfADamInAValley() {
        var w = find(Plain.valley(67));
        assertEquals(End.HOME, w.end());
        assertEquals(6, w.pond().size());
        assertTrue(w.pond().values().stream().allMatch(l -> l == 67), "to the brim: " + w.pond());
        assertEquals(at(D, D), w.path()[1]);
        assertEquals(67, w.level(at(D, D)));
    }

    @Test
    void throughACulvertBesideTheStream() {
        Plain p = Plain.valley(70);
        for (int z = D; z <= D + 3; z++) p.set(D - 1, z, 64);      // (a ditch along the embankment, and back below it)
        for (int z = D + 1; z <= D + 3; z++) p.set(D + 1, z, 63);
        p.cell(D, 66, D + 3, true);                                // (the pipe: a block above the ditch's floor)
        var w = find(p);
        assertEquals(End.HOME, w.end());
        assertTrue(w.pond().values().stream().allMatch(l -> l == 65 || l == 66), w.pond().toString());
        assertEquals(65, w.floor().get(at(D, D + 3)));
    }

    /** A pipe three blocks longer than the dam is thick: the water leaves it at its end. */
    @Test
    void outAtThePipesEnd() {
        Plain p = Plain.valley(80);
        for (int x = 0; x < N; x++) for (int z = D + 1; z < D + 8; z++) p.set(x, z, x == D && z != D + 2 ? 80 : 64);
        for (int x = D + 1; x < N; x++) p.set(x, D, 64);
        for (int x = D; x <= D + 3; x++) p.pipes.put(65L << 32 | at(x, D + 2), true);
        var w = find(p);
        assertEquals(End.HOME, w.end(), w.why());
        assertTrue(java.util.Arrays.stream(w.path()).anyMatch(i -> i == at(D + 4, D + 2)), "past the pipe's end");
        for (int x = D; x <= D + 3; x++) p.pipes.put(65L << 32 | at(x, D + 2), false);
        assertEquals(End.NONE, find(p).end(), "not in through its side");
    }

    /** A pond at a pipe's side, on its rim: shut in under cover; in the open the water goes over the pipe, not into it. */
    @Test
    void aPipesSideAndRoof() {
        for (boolean covered : new boolean[]{true, false}) {
            Plain p = Plain.valley(80);
            for (int z = D + 1; z < D + 6; z++) for (int x = 0; x < N; x++) p.set(x, z, x >= D - 1 && x <= D + 4 ? 66 : 80);
            for (int x = D; x <= D + 4; x++) p.set(x, D, 80);
            for (int x = D; x <= D + 4; x++) p.set(x, D + 1, 80);
            p.set(D - 1, D + 1, 67);
            p.pipes.put(67L << 32 | at(D - 1, D + 1), true);
            p.cells.put(67L << 32 | at(D - 1, D + 1), true);
            if (covered) for (long y = 68; y < 90; y++) p.cells.put(y << 32 | at(D - 1, D + 1), false);
            p.set(D - 1, D + 2, 60);
            p.lake.add(at(D - 1, D + 2));
            var w = find(p);
            if (covered) assertEquals(End.NONE, w.end(), "in through its side");
            else {
                assertEquals(End.OTHER, w.end(), w.why());
                assertEquals(67, w.floor().get(at(D - 1, D + 1)), "over its roof");
            }
        }
    }

    /** The nearest lower ground is a hillside that leads away for good; its own bed is a few steps further. */
    @Test
    void ratherHomeThanAwayDownAHillside() {
        Plain p = Plain.valley(80);
        for (int x = 0; x < N; x++) {
            if (x > D) p.set(x, D, 64);
            for (int z = D + 1; z < N; z++) p.set(x, z, x == D && z != D + 2 ? 80 : Math.min(64, 64 + D + 3 - z));
        }
        var w = find(p);
        assertEquals(End.HOME, w.end(), w.why());
        assertTrue(w.path().length < 10, "straight home: " + w.path().length);
        assertTrue(w.seen().stream().anyMatch(i -> i / N > D + 20), "the hillside counts too");
        p.unknown.add(at(D + 1, D + 1));
        assertEquals(End.UNKNOWN, find(p).end(), "not decided without the land on the way home");
    }

    @Test
    void underABridge() {
        Plain p = Plain.valley(64);
        for (int y = 66; y < 70; y++) p.cell(D, y, D, false);
        var w = find(p);
        assertEquals(End.HOME, w.end());
        assertTrue(w.pond().isEmpty());
        assertEquals(64, w.level(at(D, D)));
    }

    @Test
    void noWayOutStaysShutIn() {
        Plain p = Plain.valley(90);
        var w = find(p);   // (the rise's limit comes before the walls' top)
        assertEquals(End.NONE, w.end());
        assertEquals(0, w.path().length);
        assertEquals(6, w.pond().size());
        assertTrue(w.pond().values().stream().allMatch(l -> l == 64 + Detour.MAX_RISE), w.pond().toString());
    }

    @Test
    void aPondTooLargeStopsBelowIt() {
        Plain p = Plain.valley(75);
        for (int x = 5; x < D; x++) for (int z = 5; z < 50; z++) if (z != D) p.set(x, z, 67);
        for (int x = 5; x < D; x++) for (int z : new int[]{4, 50}) p.set(x, z, 80);
        var w = find(p);
        assertEquals(End.NONE, w.end());
        assertEquals(6, w.pond().size());
        assertTrue(w.pond().values().stream().allMatch(l -> l == 67), "to the brim, not over the plain: " + w.pond());
    }

    @Test
    void intoALakeBelow() {
        Plain p = Plain.valley(70);
        for (int z = D + 1; z < D + 8; z++) p.set(D - 2, z, 66);
        p.set(D - 2, D + 8, 60);
        p.lake.add(at(D - 2, D + 8));
        var w = find(p);
        assertEquals(End.OTHER, w.end());
        assertEquals(66, w.level(S));
        assertEquals(at(D - 2, D + 8), w.path()[w.path().length - 1]);
    }

    @Test
    void keepsOutOfAVillage() {
        Plain p = Plain.valley(70);
        for (int z = D + 1; z < D + 8; z++) {
            p.set(D - 2, z, 66);
            p.village.add(at(D - 2, z));
        }
        var w = find(p);
        assertEquals(End.NONE, w.end());
        assertTrue(w.pond().values().stream().allMatch(l -> l == 66), w.pond().toString());
    }

    @Test
    void railsStayDry() {
        Plain p = Plain.valley(70);
        for (int z = D + 1; z < N; z++) {
            p.set(D - 2, z, 66);
            p.rails.put(at(D - 2, z), 67);
        }
        var w = find(p);
        assertEquals(End.NONE, w.end());
        assertTrue(w.pond().values().stream().allMatch(l -> l == 66), w.pond().toString());
    }

    @Test
    void landThatCantBeReadDecidesNothing() {
        Plain p = Plain.valley(67);
        p.unknown.add(at(D - 3, D));
        assertEquals(End.UNKNOWN, find(p).end());
        Plain far = new Plain();
        far.unknown.add(at(D - 20, D));
        assertEquals(End.HOME, find(far).end());
    }

    @Test
    void ratherPastGroundThanPastAHollow() {
        Plain p = new Plain();
        p.cell(D, 62, D + 1, true);
        for (int z = 0; z < N; z++) p.set(D, z, 64);
        p.set(D, D, 65);
        for (int x = D + 1; x < N; x++) for (int z = 0; z < N; z++) p.set(x, z, 60);
        var w = find(p);
        assertEquals(End.HOME, w.end());
        assertFalse(java.util.Arrays.stream(w.path()).anyMatch(i -> i == at(D, D + 1)), "fell past the hollow");
    }
}
