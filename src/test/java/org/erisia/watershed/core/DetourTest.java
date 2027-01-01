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

    static boolean passes(Detour.Way w, int column) { return w.path().stream().anyMatch(s -> s.column() == column); }

    /** The level of the way's water in a column, or the pond's. */
    static int level(Detour.Way w, int column) {
        return w.path().stream().filter(s -> s.column() == column).mapToInt(Detour.Step::level).findFirst()
            .orElseGet(() -> w.pond().stream().filter(o -> o.column() == column).mapToInt(Detour.Pool::level).max().orElseThrow());
    }

    static int floor(Detour.Way w, int column) { return w.path().stream().filter(s -> s.column() == column).mapToInt(Detour.Step::floor).findFirst().orElseThrow(); }

    static Detour.Way find(Plain p) {
        var w = Detour.find(p, N, S, p.g[S]);
        for (int k = 1; k < w.path().size(); k++) {
            int d = Math.abs(w.path().get(k).column() - w.path().get(k - 1).column());
            assertTrue(d == 1 || d == N, "side by side");
            assertTrue(w.path().get(k).level() <= w.path().get(k - 1).level(), "never up");
        }
        // no pond stands over a lower side that isn't its way out
        for (var o : w.pond())
            for (int n : new int[]{o.column() + 1, o.column() - 1, o.column() + N, o.column() - N})
                for (int y = o.floor() + 1; y <= o.top(); y++) {
                    int c = y, i = o.column();
                    boolean x = Math.abs(n - i) == 1;
                    assertTrue(!p.open(i, y) || !p.open(n, y) || p.wall(n, y, x) || p.wall(i, y, x) || w.pond().stream().anyMatch(q -> q.column() == n && q.floor() < c && q.top() >= c)
                        || w.path().stream().anyMatch(q -> q.column() == n), "a pond's open side at " + n + " " + y);
                }
        return w;
    }

    @Test
    void roundTheDamOnTheFlat() {
        var w = find(new Plain());
        assertEquals(End.HOME, w.end());
        assertTrue(w.pond().isEmpty());
        assertEquals(5, w.path().size());
    }

    /** Along an embankment whose slope is drawn over the columns beside it: a column further out, where that is there. */
    @Test
    void clearOfASlopesFoot() {
        for (boolean room : new boolean[]{true, false}) {
            Plain p = new Plain() {
                public boolean hidden(int i, int y) { return Math.abs(i % N - D) == 1 && Math.abs(i / N - D) <= 9 && i / N != D; }
            };
            for (int z = D - 8; z <= D + 8; z++) p.set(D, z, 70);
            for (int x = 0; x < D - 6; x++) p.set(x, D, 80);
            if (!room) for (int z = D - 12; z <= D + 12; z++) if (z != D) for (int x : new int[]{D - 2, D + 2}) p.set(x, z, 70);
            var w = find(p);
            assertEquals(End.HOME, w.end(), w.why());
            long under = w.path().stream().filter(o -> p.hidden(o.column(), 64)).count();
            assertTrue(room ? under <= 1 : under >= 9, room + " " + under);   // (the end is where it is)
        }
    }

    @Test
    void overTheTopOfADamInAValley() {
        var w = find(Plain.valley(67));
        assertEquals(End.HOME, w.end());
        assertEquals(6, w.pond().size());
        assertTrue(w.pond().stream().allMatch(o -> o.level() == 67), "to the brim: " + w.pond());
        assertEquals(at(D, D), w.path().get(1).column());
        assertEquals(67, level(w, at(D, D)));
    }

    @Test
    void throughACulvertBesideTheStream() {
        Plain p = Plain.valley(70);
        for (int z = D; z <= D + 3; z++) p.set(D - 1, z, 64);      // (a ditch along the embankment, and back below it)
        for (int z = D + 1; z <= D + 3; z++) p.set(D + 1, z, 63);
        p.cell(D, 66, D + 3, true);                                // (the pipe: a block above the ditch's floor)
        var w = find(p);
        assertEquals(End.HOME, w.end());
        assertTrue(w.pond().stream().allMatch(o -> o.level() == 65 || o.level() == 66), w.pond().toString());
        assertEquals(65, floor(w, at(D, D + 3)));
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
        assertTrue(passes(w, at(D + 4, D + 2)), "past the pipe's end");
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
                assertEquals(67, floor(w, at(D - 1, D + 1)), "over its roof");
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
        assertTrue(w.path().size() < 10, "straight home: " + w.path().size());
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
        assertEquals(64, level(w, at(D, D)));
    }

    @Test
    void noWayOutStaysShutIn() {
        Plain p = Plain.valley(90);
        var w = find(p);   // (the rise's limit comes before the walls' top)
        assertEquals(End.NONE, w.end());
        assertEquals(0, w.path().size());
        assertEquals(6, w.pond().size());
        assertTrue(w.pond().stream().allMatch(o -> o.level() == 64 + Detour.MAX_RISE), w.pond().toString());
    }

    @Test
    void aPondTooLargeStopsBelowIt() {
        Plain p = Plain.valley(75);
        for (int x = 5; x < D; x++) for (int z = 5; z < 50; z++) if (z != D) p.set(x, z, 67);
        for (int x = 5; x < D; x++) for (int z : new int[]{4, 50}) p.set(x, z, 80);
        var w = find(p);
        assertEquals(End.NONE, w.end());
        assertEquals(6, w.pond().size());
        assertTrue(w.pond().stream().allMatch(o -> o.level() == 67), "to the brim, not over the plain: " + w.pond());
    }

    @Test
    void intoALakeBelow() {
        Plain p = Plain.valley(70);
        for (int z = D + 1; z < D + 8; z++) p.set(D - 2, z, 66);
        p.set(D - 2, D + 8, 60);
        p.lake.add(at(D - 2, D + 8));
        var w = find(p);
        assertEquals(End.OTHER, w.end());
        assertEquals(66, level(w, S));
        assertEquals(at(D - 2, D + 8), w.path().getLast().column());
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
        assertTrue(w.pond().stream().allMatch(o -> o.level() == 66), w.pond().toString());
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
        assertTrue(w.pond().stream().allMatch(o -> o.level() == 66), w.pond().toString());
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
        assertFalse(passes(w, at(D, D + 1)), "fell past the hollow");
    }

    /** A hall beside the dam under a cover: the pond rises round it and over it, and out over the dam. */
    @Test
    void roundAndOverACover() {
        for (boolean pipe : new boolean[]{false, true}) {
            Plain p = Plain.valley(68);
            for (int x = D - 3; x < D; x++) {   // (the only way to the dam leads under, and over, the cover)
                long c = 66L << 32 | at(x, D);
                if (pipe) p.pipes.put(c, false);
                else p.cells.put(c, false);
            }
            var w = find(p);
            assertEquals(End.HOME, w.end(), w.why());
            assertEquals(68, level(w, at(D, D)), "over the dam");
            assertEquals(2, w.pond().stream().filter(o -> o.column() == at(D - 2, D)).count(), "water under the cover and over it");
        }
    }

    /** Water on a pipe's roof, or beside its end under the ground, doesn't drop into the next piece. */
    @Test
    void alongAPipesRoof() {
        Plain p = Plain.valley(80);
        for (int x = D; x < N; x++) p.set(x, D, x < D + 6 ? 64 : 60);
        for (int x = D; x < D + 6; x++) {
            p.pipes.put(65L << 32 | at(x, D), true);
            p.cells.put(65L << 32 | at(x, D), true);
        }
        p.pipes.put(65L << 32 | at(D, D), false);   // (the first piece lies across)
        var w = Detour.find(new Hidden(p), N, S, 64);
        assertEquals(End.HOME, w.end(), w.why());
        for (int x = D + 1; x < D + 6; x++) assertEquals(65, floor(w, at(x, D)), "on the roof at " + x);
    }

    /** The stream's own bed only from where the pipe ends. */
    static class Hidden extends Plain {
        final Plain p;

        Hidden(Plain p) {
            this.p = p;
            System.arraycopy(p.g, 0, g, 0, g.length);
            cells.putAll(p.cells);
            pipes.putAll(p.pipes);
        }

        public boolean goal(int i, int y) { return i % N >= D + 6 && super.goal(i, y); }
    }

    /** A pipe over a gap holds its water: it doesn't fall out through the pipe's floor. */
    @Test
    void aPipeOverAGap() {
        Plain p = Plain.valley(80);
        p.set(D, D, 64);
        for (int x = D + 1; x < N; x++) p.set(x, D, x < D + 4 ? 55 : 63);
        for (int x = D; x < D + 4; x++) p.pipes.put(65L << 32 | at(x, D), true);
        var w = Detour.find(new Hidden(p), N, S, 64);
        assertEquals(End.HOME, w.end(), w.why());
        for (int x = D; x < D + 4; x++) assertEquals(64, floor(w, at(x, D)), "in the pipe at " + x);
    }

    /** A full pipe flush in the ground, plugged: shut in, it doesn't leak out through its sides. */
    @Test
    void aPluggedPipe() {
        Plain p = Plain.valley(80);
        for (int x = D; x < D + 4; x++) {
            p.cells.put(65L << 32 | at(x, D), true);
            p.pipes.put(65L << 32 | at(x, D), true);
            for (int z : new int[]{D - 1, D + 1}) p.set(x, z, 65);
        }
        p.set(D + 4, D, 80);
        p.lake.add(at(D + 2, D + 1));
        assertEquals(End.NONE, find(p).end());
    }

    /** A shaft beside the pond leads into a hollow under a cover: once that is full the pond rises on, over the dam. */
    @Test
    void aHollowFillsUp() {
        Plain p = Plain.valley(67);
        p.set(D - 2, D + 1, 60);
        p.set(D - 2, D + 2, 60);
        for (int y = 62; y < 90; y++) p.cell(D - 2, y, D + 2, false);
        p.cell(D - 2, 64, D + 1, false);
        for (int y = 66; y < 90; y++) p.cell(D - 2, y, D + 1, false);
        p.pipes.put(65L << 32 | at(D - 2, D + 1), false);
        var w = find(p);
        assertEquals(End.HOME, w.end(), w.why());
        assertEquals(67, level(w, at(D, D)));
    }

    /** A dip beside the stream fills and is part of the pond from then on. */
    @Test
    void aDipBesideTheStream() {
        Plain shut = Plain.valley(90);
        shut.set(D - 1, D + 1, 63);
        var none = find(shut);
        assertEquals(End.NONE, none.end());
        assertEquals(7, none.pond().size(), "the pond stands");
        Plain p = Plain.valley(68);
        p.set(D - 1, D + 1, 63);
        p.set(D - 3, D + 1, 65);
        for (int y = 63; y < 66; y++) p.cell(D - 3, y, D + 2, true);   // (and a hollow under a roof behind a sill)
        var w = find(p);
        assertEquals(End.HOME, w.end(), w.why());
        assertEquals(68, level(w, at(D, D)));
    }

    /** A pipe that sticks out over a drop is as good a way as the one round the dam that is a few steps longer. */
    @Test
    void outOfAPipeOverADrop() {
        Plain p = Plain.valley(80);
        for (int x = 0; x < N; x++) for (int z = D + 1; z < D + 9; z++) p.set(x, z, x == D && z != D + 7 ? 80 : x > D ? 60 : 64);
        for (int x = D + 1; x < N; x++) p.set(x, D, 60);
        for (int x = D; x < D + 3; x++) {
            p.cells.put(65L << 32 | at(x, D + 2), true);
            p.pipes.put(65L << 32 | at(x, D + 2), true);
        }
        p.cells.put(64L << 32 | at(D + 1, D), false);
        var w = find(p);
        assertEquals(End.HOME, w.end(), w.why());
        assertTrue(passes(w, at(D + 2, D + 2)), "through the pipe");
    }

    /** A block at a pipe's end closes it, also when the pond stands as high as the block. */
    @Test
    void aBlockAtThePipesEnd() {
        for (boolean plug : new boolean[]{false, true}) {
            Plain p = Plain.valley(80);
            p.set(D - 2, D, 64);
            for (int x = D; x < D + 2; x++) {
                p.cells.put(66L << 32 | at(x, D), true);
                p.pipes.put(66L << 32 | at(x, D), true);
                for (int y = 60; y < 90; y++) if (y != 66) p.cells.put((long) y << 32 | at(x, D), false);
            }
            if (plug) p.cells.put(66L << 32 | S, false);
            assertEquals(plug ? End.NONE : End.HOME, find(p).end());
        }
    }
}
