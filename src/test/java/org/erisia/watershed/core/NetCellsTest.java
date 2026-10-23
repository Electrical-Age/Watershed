package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** NetCells.prune on hand-made chains (cells along rows of a 64-cell grid, 4 blocks each). */
public class NetCellsTest {
    static final int N = 64;

    static int c(int x, int z) {
        return z * N + x;
    }

    /** A straight chain along row z from x0 to x1 (inclusive). */
    static int[] row(int z, int x0, int x1) {
        int[] r = new int[Math.abs(x1 - x0) + 1];
        for (int k = 0; k < r.length; k++) r[k] = c(x0 + k * Integer.signum(x1 - x0), z);
        return r;
    }

    static NetCells net(int[][] chains, boolean[] springs) {
        NetCells n = new NetCells(N, N * 2);
        n.lakeKeys = new long[0];
        n.lakeLevels = new float[0];
        n.marshKeys = new long[0];
        for (int i = 0; i < chains.length; i++) {
            n.chains.add(chains[i]);
            n.widths.add(new float[chains[i].length]);
            n.springs.add(springs[i]);
        }
        return n;
    }

    @Test
    void shortStubGoesLongTributaryStays() {
        int min = NetCells.minSpring;
        try {
            NetCells.minSpring = 32;
            // stub: 4 cells (16 blocks) into the confluence at (20, 10); long: 30 cells; trunk from the confluence on
            int[] stub = {c(20, 6), c(20, 7), c(20, 8), c(20, 9), c(20, 10)};
            int[] lng = row(10, 50, 20);
            int[] trunk = row(10, 20, 0);
            NetCells n = net(new int[][]{stub, lng, trunk}, new boolean[]{true, true, false});
            n.prune(N);
            assertEquals(2, n.chains.size());
            assertSame(lng, n.chains.get(0));
            assertSame(trunk, n.chains.get(1));
            assertFalse(n.springs.get(1));
        } finally {
            NetCells.minSpring = min;
        }
    }

    @Test
    void droppedStubsLengthCountsDownstream() {
        int min = NetCells.minSpring;
        try {
            NetCells.minSpring = 32;
            // two 12-block stubs into (20, 10); a 12-block link to (17, 10): 24 from the spring, dropped too; then a
            // 5-cell link to (12, 10) (44 from the spring) stays and becomes a spring itself
            int[] a = {c(20, 7), c(20, 8), c(20, 9), c(20, 10)};
            int[] b = {c(20, 13), c(20, 12), c(20, 11), c(20, 10)};
            int[] link = row(10, 20, 17);
            int[] next = row(10, 17, 12);
            int[] side = row(3, 17, 30);   // (a long spring joining nowhere: kept)
            NetCells n = net(new int[][]{a, b, link, next, side}, new boolean[]{true, true, false, false, true});
            n.prune(N);
            assertEquals(2, n.chains.size());
            assertSame(next, n.chains.get(0));
            assertTrue(n.springs.get(0), "orphaned chain tapers in as a spring");
        } finally {
            NetCells.minSpring = min;
        }
    }
}
