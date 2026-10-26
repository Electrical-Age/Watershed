package org.erisia.watershed.core;

import java.util.Arrays;

/**
 * Routing on the cells (tools/hydro/Routing.java):
 * <ol>
 *   <li>priority-flood with epsilon (Barnes, Lehman & Mulla 2014): from the outlets inwards, every cell drains;
 *       depressions are filled to their spill level (+ a tiny epsilon per step so flats drain): those are lakes;</li>
 *   <li>D8 receivers on the filled surface (steepest descent, ties to the flood's parent);</li>
 *   <li>flow accumulation, highest first: Q = rain magnifier x runoff x area upstream (m3/s of game time: a game day
 *       brings a real day's rain).</li>
 * </ol>
 */
public final class Routing {
    public final float[] filled, q;
    public final int[] recv;

    /** @param rainScale the rain magnifier (Baughn: so the biggest river is eight blocks wide, by w = 2.5 sqrt(Q)) */
    public Routing(float[] z, byte[] outlet, float[] runoff, int nx, int ny, double cell, double rainScale) {
        int n = nx * ny;
        filled = new float[n];
        recv = new int[n];
        boolean[] done = new boolean[n];
        LongHeap pq = new LongHeap(1 << 20);
        int[] pit = new int[n];
        int pitHead = 0, pitTail = 0;
        Arrays.fill(recv, -1);
        for (int i = 0; i < n; i++) {
            boolean edge = (i % nx == 0) || (i % nx == nx - 1) || i < nx || i >= n - nx;
            if (Float.isNaN(z[i]) || outlet[i] != 0 || (edge && z[i] <= 63)) {
                done[i] = true;
                filled[i] = Float.isNaN(z[i]) ? -100 : z[i];
                if (!Float.isNaN(z[i])) pq.push(key(filled[i], i));
            }
        }
        if (pq.size() == 0) {   // (a fully enclosed map with no outlets at all: the lowest edge cell drains)
            int lo = -1;
            for (int i = 0; i < n; i++)
                if ((i % nx == 0 || i % nx == nx - 1 || i < nx || i >= n - nx) && !Float.isNaN(z[i]) && (lo < 0 || z[i] < z[lo])) lo = i;
            if (lo >= 0) {
                done[lo] = true;
                filled[lo] = z[lo];
                pq.push(key(z[lo], lo));
            }
        }
        final float EPS = 1e-4f;
        int[] dx = {1, -1, 0, 0, 1, 1, -1, -1}, dy = {0, 0, 1, -1, 1, -1, 1, -1};
        while (pq.size() > 0 || pitHead != pitTail) {
            int c = pitHead != pitTail ? pit[pitHead++] : (int) (pq.pop() & 0xFFFFFFFFL);
            int cx = c % nx, cy = c / nx;
            for (int k = 0; k < 8; k++) {
                int x = cx + dx[k], y = cy + dy[k];
                if (x < 0 || y < 0 || x >= nx || y >= ny) continue;
                int j = y * nx + x;
                if (done[j]) continue;
                done[j] = true;
                recv[j] = c;   // (the flood's parent: a path to the outlet, kept where steepest descent ties)
                float next = Math.nextUp(filled[c]) + EPS;
                if (z[j] <= next) {   // in a depression (or flat): filled up to just above the parent
                    filled[j] = next;
                    pit[pitTail++] = j;
                } else {
                    filled[j] = z[j];
                    pq.push(key(filled[j], j));
                }
            }
        }
        pit = null;
        done = null;
        // steepest descent on the filled surface (diagonals by their length); keep the flood parent if none lower
        for (int c = 0; c < n; c++) {
            if (recv[c] < 0 || Float.isNaN(z[c])) continue;
            int cx = c % nx, cy = c / nx;
            double best = 0;
            int bj = recv[c];
            for (int k = 0; k < 8; k++) {
                int x = cx + dx[k], y = cy + dy[k];
                if (x < 0 || y < 0 || x >= nx || y >= ny) continue;
                int j = y * nx + x;
                double s = (filled[c] - filled[j]) / (k < 4 ? 1 : Math.sqrt(2));
                if (s > best) {
                    best = s;
                    bj = j;
                }
            }
            recv[c] = bj;
        }
        double area = cell * cell, yearS = 365.25 * 1200;
        q = new float[n];
        for (int c = 0; c < n; c++) q[c] = Float.isNaN(z[c]) ? 0 : (float) (rainScale * Math.max(0, runoff[c]) * area / yearS);
        // accumulate downstream in receiver order: a cell passes its flow on only once all its donors have (Kahn). A sort
        // by filled height (key: filled + 10000 as a float, ~1e-3 resolution) put a flat's cells, filled 1e-4 apart, in
        // index order, so cells summed before their donors: a stream across a filled flat thinned and stopped mid-plain
        // (Baughn at 6542 6310)
        int[] donors = new int[n];
        for (int c = 0; c < n; c++) if (recv[c] >= 0) donors[recv[c]]++;
        int[] queue = new int[n];
        int qh = 0, qt = 0;
        for (int c = 0; c < n; c++) if (donors[c] == 0) queue[qt++] = c;
        while (qh < qt) {
            int c = queue[qh++];
            int d = recv[c];
            if (d < 0) continue;
            q[d] += q[c];
            if (--donors[d] == 0) queue[qt++] = d;
        }
    }

    static long key(float h, int i) {
        return ((long) Float.floatToIntBits(h + 10000f) << 32) | (i & 0xFFFFFFFFL);
    }


    static final class LongHeap {
        long[] a;
        int n;

        LongHeap(int cap) {
            a = new long[cap];
        }

        int size() {
            return n;
        }

        void push(long v) {
            if (n == a.length) a = Arrays.copyOf(a, n * 2);
            int i = n++;
            while (i > 0) {
                int p = (i - 1) >> 1;
                if (a[p] <= v) break;
                a[i] = a[p];
                i = p;
            }
            a[i] = v;
        }

        long pop() {
            long top = a[0], v = a[--n];
            int i = 0;
            while (true) {
                int l = 2 * i + 1;
                if (l >= n) break;
                int c = l + 1 < n && a[l + 1] < a[l] ? l + 1 : l;
                if (a[c] >= v) break;
                a[i] = a[c];
                i = c;
            }
            a[i] = v;
            return top;
        }
    }
}
