package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Flow accumulates downstream: every cell's receiver carries at least its flow (Baughn: a stream thinned and stopped on a flat). */
public class RoutingTest {
    @Test
    public void flowNeverFallsDownstreamOnAFlat() {
        int nx = 200, ny = 200, n = nx * ny;
        float[] z = new float[n], runoff = new float[n];
        byte[] outlet = new byte[n];
        java.util.Arrays.fill(z, 110f);   // a dead-level plain at a high altitude (float resolution of 110 + 10000 is ~1e-3)
        java.util.Arrays.fill(runoff, 0.5f);
        for (int x = 0; x < nx; x++) outlet[n - 1 - x] = 1;   // the sea along the last row (a sort that falls back to index order sums backwards)
        Routing r = new Routing(z, outlet, runoff, nx, ny, 4, 1);
        int bad = 0;
        for (int c = 0; c < n; c++) if (r.recv[c] >= 0 && r.q[r.recv[c]] + 1e-9f < r.q[c]) bad++;
        assertTrue(bad == 0, bad + " cells pass less flow than they get");
    }
}
