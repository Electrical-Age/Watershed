package org.erisia.watershed.core;

import java.util.ArrayList;
import java.util.List;

/**
 * A chain's bed levels (Baughn 2026-10-23: the stream followed every 1-block step of the terrain; terrain may be
 * changed): the columns its traced line crosses, in order, get an integer bed level (the stream bed block's y) that
 * never rises downstream. Levels minimise cut (ground above the bed, dug out) + fill (ground below it, filled) + a
 * cost per drop, so the stream runs level for a while and drops at a few places, shaving bumps and filling small dips.
 * A dynamic programme over (column, level). Then the chain's segments are cut where the level or the ground changes,
 * and each carries both (WSH2: x1 z1 x2 z2 w q y g).
 */
public final class Profile {
    /** A drop's cost, in blocks of cut: a level run is worth shaving 1-2 blocks over a short bump. */
    static final double DROP = 1.5;
    public static final int STRIDE = 8;
    /** Heights' answer for a column of water: no cost at any level (the painter leaves water alone). */
    public static final int WATER = Integer.MIN_VALUE + 1;

    /** Cost of the bed at v where the ground's top is h: digging is cheap for a block or two, filling dearer. */
    static double cost(int h, int v) {
        if (h == Integer.MIN_VALUE || h == WATER) return 0;
        if (v < h) {
            int d = h - v;
            return d <= 2 ? d : 2 + 2.0 * (d - 2);
        }
        int d = v - h;
        return d <= 1 ? 2.0 * d : 2 + 4.0 * (d - 1);
    }

    /** The chain's columns in order (block x, z), their ground and bed levels, and its cut segments. */
    public static final class Result {
        public int[] bx, bz, ground, level;
        public final List<float[]> pieces = new ArrayList<>();
        /** Columns dug (by depth 1, 2, 3, 4+), filled (1, 2, 3+), drops (1, 2, 3+). */
        public final int[] cut = new int[5], fill = new int[4], drops = new int[4];
    }

    private Profile() {
    }

    /** Sample count along a segment of length l (4 a block, so no column is skipped). */
    static int steps(double l) {
        return Math.max(1, (int) Math.ceil(l * 4));
    }

    /**
     * Levels for one chain: its traced pieces in order (6 floats a segment; spring markers have width < 0), the ground,
     * the highest level allowed at its start (a lake's outflow: the lake's level) and the lowest at its end (the trunk
     * it joins, a lake it enters, the sea); Integer.MAX_VALUE / MIN_VALUE for none.
     */
    public static Result run(List<float[]> pieces, Tracer.Heights H, int startMax, int endMin) {
        // the columns crossed, in order
        IntList xs = new IntList(), zs = new IntList();
        for (float[] p : pieces)
            for (int i = 0; i + 5 < p.length; i += 6) {
                if (p[i + 4] < 0) continue;
                double ax = p[i], az = p[i + 1], dx = p[i + 2] - ax, dz = p[i + 3] - az;
                int n = steps(Math.hypot(dx, dz));
                for (int s = 0; s <= n; s++) {
                    int x = (int) Math.floor(ax + dx * s / n), z = (int) Math.floor(az + dz * s / n);
                    if (xs.size > 0 && xs.last() == x && zs.last() == z) continue;
                    xs.add(x);
                    zs.add(z);
                }
            }
        Result r = new Result();
        int m = xs.size;
        r.bx = xs.toArray();
        r.bz = zs.toArray();
        r.ground = new int[m];
        r.level = new int[m];
        if (m == 0) return r;
        int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
        for (int i = 0; i < m; i++) {
            int h = H.h(r.bx[i], r.bz[i]);
            r.ground[i] = h;
            if (h == Integer.MIN_VALUE || h == WATER) continue;
            lo = Math.min(lo, h);
            hi = Math.max(hi, h);
        }
        if (lo == Integer.MAX_VALUE) {   // (no ground known: nothing to shape)
            lo = hi = endMin != Integer.MIN_VALUE ? endMin : 64;
        }
        if (endMin != Integer.MIN_VALUE && startMax != Integer.MAX_VALUE && endMin > startMax) endMin = startMax;   // (can't both hold)
        lo -= 4;
        hi += 1;
        if (endMin != Integer.MIN_VALUE) {
            hi = Math.max(hi, endMin);
            lo = Math.max(lo, Math.min(endMin, hi));
        }
        if (startMax != Integer.MAX_VALUE) {
            lo = Math.min(lo, startMax);
            hi = Math.min(hi, Math.max(startMax, lo));
        }
        int R = hi - lo + 1;
        double[] prev = new double[R], cur = new double[R];
        // from[i][v]: the level at i - 1 that the best path to (i, v) came from
        int[][] from = new int[m][];
        for (int v = 0; v < R; v++) prev[v] = lo + v > startMax ? Double.POSITIVE_INFINITY : cost(r.ground[0], lo + v);
        for (int i = 1; i < m; i++) {
            int[] f = from[i] = new int[R];
            // best over u > v (a drop to v), as a running minimum from the top
            double best = Double.POSITIVE_INFINITY;
            int bestU = -1;
            for (int v = R - 1; v >= 0; v--) {
                double stay = prev[v], drop = best + DROP;
                if (stay <= drop) {
                    cur[v] = stay;
                    f[v] = v;
                } else {
                    cur[v] = drop;
                    f[v] = bestU;
                }
                cur[v] += cost(r.ground[i], lo + v);
                if (prev[v] < best) {
                    best = prev[v];
                    bestU = v;
                }
            }
            double[] t = prev;
            prev = cur;
            cur = t;
        }
        int v = -1;
        double bc = Double.POSITIVE_INFINITY;
        for (int u = 0; u < R; u++) {
            if (endMin != Integer.MIN_VALUE && lo + u < endMin) continue;
            if (prev[u] < bc) {
                bc = prev[u];
                v = u;
            }
        }
        if (v < 0) v = R - 1;
        for (int i = m - 1; i >= 0; i--) {
            r.level[i] = lo + v;
            if (i > 0) v = from[i][v];
        }
        for (int i = 0; i < m; i++) {
            int h = r.ground[i];
            if (h == Integer.MIN_VALUE || h == WATER) r.ground[i] = h = r.level[i];
            if (h > r.level[i]) r.cut[Math.min(4, h - r.level[i])]++;
            else if (h < r.level[i]) r.fill[Math.min(3, r.level[i] - h)]++;
            if (i > 0 && r.level[i] < r.level[i - 1]) r.drops[Math.min(3, r.level[i - 1] - r.level[i])]++;
        }
        // the segments, cut where the column's (level, ground) changes, between the samples on either side
        int col = 0;
        for (float[] p : pieces) {
            FloatList out = new FloatList();
            for (int i = 0; i + 5 < p.length; i += 6) {
                if (p[i + 4] < 0) {   // (a spring marker: at the chain's first column)
                    out.add(p[i], p[i + 1], p[i + 2], p[i + 3], p[i + 4], p[i + 5], r.level[Math.min(col, m - 1)], r.ground[Math.min(col, m - 1)]);
                    continue;
                }
                double ax = p[i], az = p[i + 1], dx = p[i + 2] - ax, dz = p[i + 3] - az;
                int n = steps(Math.hypot(dx, dz));
                double t0 = 0;
                int c0 = -1;
                for (int s = 0; s <= n; s++) {
                    int x = (int) Math.floor(ax + dx * s / n), z = (int) Math.floor(az + dz * s / n);
                    if (!(r.bx[col] == x && r.bz[col] == z) && col + 1 < m && r.bx[col + 1] == x && r.bz[col + 1] == z) col++;
                    if (c0 < 0) c0 = col;
                    if (r.level[col] != r.level[c0] || r.ground[col] != r.ground[c0]) {
                        double t = (s - 0.5) / n;
                        out.add((float) (ax + dx * t0), (float) (az + dz * t0), (float) (ax + dx * t), (float) (az + dz * t), p[i + 4], p[i + 5],
                            r.level[c0], r.ground[c0]);
                        t0 = t;
                        c0 = col;
                    }
                }
                out.add((float) (ax + dx * t0), (float) (az + dz * t0), p[i + 2], p[i + 3], p[i + 4], p[i + 5], r.level[c0], r.ground[c0]);
            }
            r.pieces.add(out.toArray());
        }
        return r;
    }

    static final class IntList {
        int[] a = new int[64];
        int size;

        void add(int v) {
            if (size == a.length) a = java.util.Arrays.copyOf(a, size * 2);
            a[size++] = v;
        }

        int last() {
            return a[size - 1];
        }

        int[] toArray() {
            return java.util.Arrays.copyOf(a, size);
        }
    }

    static final class FloatList {
        float[] a = new float[64];
        int size;

        void add(float... v) {
            while (size + v.length > a.length) a = java.util.Arrays.copyOf(a, a.length * 2);
            System.arraycopy(v, 0, a, size, v.length);
            size += v.length;
        }

        float[] toArray() {
            return java.util.Arrays.copyOf(a, size);
        }
    }
}
