package org.erisia.watershed.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Brooks at block resolution (tools/hydro/Trace.java; Baughn: a groove hugging a ledge's lip looked wrong, and the
 * cell lines can't see 1-block terraces), one <b>piece</b> of a chain at a time, so pieces can be traced lazily and
 * independently: a chain is cut at pins (every {@link #PIN} cells), and each piece is traced from heights near it only.
 * <p>
 * Per piece, an A* over the blocks within CORRIDOR of its cell line: a step costs its length x (1 + MEANDER x a smooth
 * noise) so the path wanders; going up costs UPHILL per block; a block beside a drop costs LIP unless the path steps
 * down there (the fall); straying from the cell line costs STRAY x distance squared. The path is smoothed (Chaikin x 2;
 * AdventurAgent saw raw grid A*) and swung side to side (each point's swing cut back until it lands level and off any
 * lip, then eased), and merged into segments where it bends little.
 * <p>
 * Seams: at an inner pin both neighbours pass through the pin cell's centre P along the cell line's tangent t there
 * (each piece's points end, or start, with the shared run P - 2t, P, P + 2t); the swing's phase runs on the chain's
 * cell-line arc length, and at P the swing's easing is a value both compute from the same few blocks round P. So the
 * line has no corner or jump at pins.
 */
public final class Tracer {
    public static final int PIN = 16, CORRIDOR = 7;
    static final double MEANDER = 0.9, UPHILL = 40, LIP = 6, STRAY = 0.04;

    /** Top block y of the ground at block (x, z), or Integer.MIN_VALUE if unknown. */
    public interface Heights {
        int h(int x, int z);
    }

    private Tracer() {
    }

    /** Pin positions along a chain of m cells: 0, PIN, 2 PIN, ..., m - 1 (the last gap at least PIN / 3). */
    public static int[] pins(int m) {
        IntArr p = new IntArr();
        p.add(0);
        for (int k = PIN; k < m - 1 - PIN / 3; k += PIN) p.add(k);
        if (m - 1 > 0) p.add(m - 1);
        return p.toArray();
    }

    /** The cells of a chain as block points (cell centres, block centre coordinates). */
    static double[] centre(int cellIndex, int n, int half) {
        return new double[]{(cellIndex % n) * Cells.CELL + Cells.CELL / 2 - half + 0.5, (cellIndex / n) * Cells.CELL + Cells.CELL / 2 - half + 0.5};
    }

    /** The box of blocks piece k of a chain may touch (x0, z0, x1, z1), for indexing. */
    public static int[] box(int[] chain, int[] pins, int k, int n, int half) {
        int a = Math.max(0, pins[k] - 1), b = Math.min(chain.length - 1, pins[k + 1] + 1);
        int x0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
        for (int i = a; i <= b; i++) {
            double[] c = centre(chain[i], n, half);
            x0 = Math.min(x0, (int) c[0]);
            x1 = Math.max(x1, (int) c[0]);
            z0 = Math.min(z0, (int) c[1]);
            z1 = Math.max(z1, (int) c[1]);
        }
        int m = CORRIDOR + 4;
        return new int[]{x0 - m, z0 - m, x1 + m, z1 + m};
    }

    static float hash(int x, int z, int salt) {
        int h = x * 0x27d4eb2d ^ z * 0x165667b1 ^ salt * 0x61c88647;
        h ^= h >>> 15;
        h *= 0x2c1b3c6d;
        h ^= h >>> 12;
        return (h & 0xFFFFFF) / (float) 0x1000000;
    }

    /** Smooth noise 0..1, features ~6 blocks. */
    static double noise(int x, int z) {
        double fx = x / 6.0, fz = z / 6.0;
        int ix = (int) Math.floor(fx), iz = (int) Math.floor(fz);
        double u = fx - ix, v = fz - iz;
        u = u * u * (3 - 2 * u);
        v = v * v * (3 - 2 * v);
        double p = hash(ix, iz, 3), q = hash(ix + 1, iz, 3), r = hash(ix, iz + 1, 3), s = hash(ix + 1, iz + 1, 3);
        return (p + (q - p) * u) + ((r + (s - r) * u) - (p + (q - p) * u)) * v;
    }

    static boolean lip(Heights H, int x, int z) {
        int hb = H.h(x, z);
        return lower(H.h(x + 1, z), hb) || lower(H.h(x - 1, z), hb) || lower(H.h(x, z + 1), hb) || lower(H.h(x, z - 1), hb);
    }

    static boolean lower(int a, int b) {
        return a != Integer.MIN_VALUE && a < b;
    }

    static final int[] DX = {1, -1, 0, 0, 1, 1, -1, -1}, DZ = {0, 0, 1, -1, 1, -1, 1, -1};

    /** The chain's cell line: cumulative arc length at each cell. */
    public static double[] cellArc(int[] chain, int n, int half) {
        double[] a = new double[chain.length];
        for (int i = 1; i < chain.length; i++) {
            double[] p = centre(chain[i - 1], n, half), q = centre(chain[i], n, half);
            a[i] = a[i - 1] + Math.hypot(q[0] - p[0], q[1] - p[1]);
        }
        return a;
    }

    /** The unit tangent of the cell line at cell i (central difference). */
    static double[] tangent(int[] chain, int i, int n, int half) {
        double[] p = centre(chain[Math.max(0, i - 1)], n, half), q = centre(chain[Math.min(chain.length - 1, i + 1)], n, half);
        double dx = q[0] - p[0], dz = q[1] - p[1], l = Math.max(1e-9, Math.hypot(dx, dz));
        return new double[]{dx / l, dz / l};
    }

    /** The swing's raw offset at cell-line arc s (blocks), for a chain seeded by its first cell. */
    static double swing(int seed, double s, double L) {
        double lam1 = 12 + 10 * hash(seed, 1, 5), lam2 = 5 + 4 * hash(seed, 2, 5), f1 = 6.283 * hash(seed, 3, 5), f2 = 6.283 * hash(seed, 4, 5);
        double fade = Math.sqrt(Math.sin(Math.PI * Math.max(0, Math.min(1, s / Math.max(1e-9, L)))));
        return 1.8 * fade * (0.75 * Math.sin(6.283 * s / lam1 + f1) + 0.35 * Math.sin(6.283 * s / lam2 + f2));
    }

    /** The share (1, 2/3, 1/3, 0) of a swing from point (px, pz) by off along (nx, nz) that lands on a block at height
     *  ph and off any lip. */
    static double share(Heights H, double px, double pz, double nx, double nz, double off, int ph) {
        for (double s2 : new double[]{1, 0.66, 0.33}) {
            int bx = (int) Math.floor(px + nx * off * s2), bz = (int) Math.floor(pz + nz * off * s2);
            if (H.h(bx, bz) == ph && !lip(H, bx, bz)) return s2;
        }
        return 0;
    }

    /** The easing both neighbours use at an inner pin: the least share over the shared run P - 2t .. P + 2t. */
    static double pinEase(Heights H, double[] P, double[] t, double off) {
        int ph = H.h((int) Math.floor(P[0]), (int) Math.floor(P[1]));
        double e = 1;
        for (int j = -2; j <= 2; j++) e = Math.min(e, share(H, P[0] + j * t[0], P[1] + j * t[1], -t[1], t[0], off, ph));
        return e;
    }

    /**
     * Trace piece k (between pins[k] and pins[k + 1]) of a chain. Returns segments (x1, z1, x2, z2, width, q), block
     * coordinates.
     */
    public static float[] trace(int[] chain, float[] w, int[] pins, int k, int n, int half, Heights H) {
        return trace(chain, w, pins, k, n, half, H, false);
    }

    /** Over this many blocks from a spring the brook widens from a third of its width (AdventurAgent: a brook starting
     *  at full width in the grass read as one that ended there). */
    static final double SPRING = 8;

    public static float[] trace(int[] chain, float[] w, int[] pins, int k, int n, int half, Heights H, boolean spring) {
        int a = pins[k], b = pins[k + 1], m = chain.length;
        double[] arcC = cellArc(chain, n, half);
        double L = arcC[m - 1];
        boolean innerA = a > 0, innerB = b < m - 1;
        double[] PA = centre(chain[a], n, half), PB = centre(chain[b], n, half);
        double[] tA = tangent(chain, a, n, half), tB = tangent(chain, b, n, half);
        // the A*'s ends: the chain's ends, or 2 blocks past an inner pin on this piece's side
        double[] sA = innerA ? new double[]{PA[0] + 2 * tA[0], PA[1] + 2 * tA[1]} : PA;
        double[] gB = innerB ? new double[]{PB[0] - 2 * tB[0], PB[1] - 2 * tB[1]} : PB;
        int sx = (int) Math.floor(sA[0]), sz = (int) Math.floor(sA[1]), gx = (int) Math.floor(gB[0]), gz = (int) Math.floor(gB[1]);
        int[] path = astar(chain, a, b, n, half, sx, sz, gx, gz, H);
        List<double[]> pts = new ArrayList<>();
        if (innerA) {
            pts.add(new double[]{PA[0] - 2 * tA[0], PA[1] - 2 * tA[1]});
            pts.add(PA);
        }
        if (path != null) for (int j = 0; j < path.length; j += 2) pts.add(new double[]{path[j] + 0.5, path[j + 1] + 0.5});
        else for (int i = a; i <= b; i++) pts.add(centre(chain[i], n, half));   // (no path: the cell line itself)
        if (innerB) {
            pts.add(PB);
            pts.add(new double[]{PB[0] + 2 * tB[0], PB[1] + 2 * tB[1]});
        }
        double[][] P = pts.toArray(new double[0][]);
        for (int it = 0; it < 2 && P.length >= 3; it++) P = chaikin(P);
        // cut back to the pins (the shared runs are only there to set the tangent)
        int i0 = 0, i1 = P.length - 1;
        if (innerA) i0 = nearest(P, PA, 0, P.length / 2);
        if (innerB) i1 = nearest(P, PB, P.length / 2, P.length);
        double[][] Q = Arrays.copyOfRange(P, i0, i1 + 1);
        if (innerA) Q[0] = PA;
        if (innerB) Q[Q.length - 1] = PB;
        int np = Q.length;
        if (np < 2) return new float[0];
        // arc on the chain's cell line: this piece's own arc scaled onto [arcC[a], arcC[b]], so the swing's phase carries on
        double[] arc = new double[np];
        for (int j = 1; j < np; j++) arc[j] = arc[j - 1] + Math.hypot(Q[j][0] - Q[j - 1][0], Q[j][1] - Q[j - 1][1]);
        double own = Math.max(1e-9, arc[np - 1]);
        double[] s = new double[np];
        for (int j = 0; j < np; j++) s[j] = arcC[a] + (arcC[b] - arcC[a]) * arc[j] / own;
        int seed = chain[0];
        double[] nxs = new double[np], nzs = new double[np], offs = new double[np], sc = new double[np];
        for (int j = 0; j < np; j++) {
            double dx = Q[Math.min(np - 1, j + 1)][0] - Q[Math.max(0, j - 1)][0], dz = Q[Math.min(np - 1, j + 1)][1] - Q[Math.max(0, j - 1)][1];
            double l = Math.max(1e-9, Math.hypot(dx, dz));
            nxs[j] = -dz / l;
            nzs[j] = dx / l;
            offs[j] = swing(seed, s[j], L);
            int ph = H.h((int) Math.floor(Q[j][0]), (int) Math.floor(Q[j][1]));
            sc[j] = share(H, Q[j][0], Q[j][1], nxs[j], nzs[j], offs[j], ph);
        }
        if (innerA) {
            nxs[0] = -tA[1];
            nzs[0] = tA[0];
        }
        if (innerB) {
            nxs[np - 1] = -tB[1];
            nzs[np - 1] = tB[0];
        }
        double eA = innerA ? pinEase(H, PA, tA, offs[0]) : 0, eB = innerB ? pinEase(H, PB, tB, offs[np - 1]) : 0;
        double[] mn = new double[np];
        for (int j = 0; j < np; j++) {
            double v = 1;
            for (int q = Math.max(0, j - 3); q <= Math.min(np - 1, j + 3); q++) v = Math.min(v, sc[q]);
            mn[j] = v;
        }
        double[][] fin = new double[np][];
        final double BLEND = 6;   // (blocks: the easing goes over to the pin's value within this of an inner pin)
        for (int j = 0; j < np; j++) {
            double sum = 0;
            int cnt = 0;
            for (int q = Math.max(0, j - 5); q <= Math.min(np - 1, j + 5); q++) {
                sum += mn[q];
                cnt++;
            }
            double e = sum / cnt;
            if (innerA && arc[j] < BLEND) e += (eA - e) * (1 - arc[j] / BLEND);
            if (innerB && own - arc[j] < BLEND) e += (eB - e) * (1 - (own - arc[j]) / BLEND);
            fin[j] = new double[]{Q[j][0] + nxs[j] * offs[j] * e, Q[j][1] + nzs[j] * offs[j] * e};
        }
        // merged where the line bends little (under ~14 degrees, up to 8 blocks a piece)
        IntArr keep = new IntArr();
        keep.add(0);
        for (int j = 1; j + 1 < np; j++) {
            double[] a0 = fin[keep.last()];
            double ax = fin[j][0] - a0[0], az = fin[j][1] - a0[1], bx = fin[j + 1][0] - fin[j][0], bz = fin[j + 1][1] - fin[j][1];
            double la = Math.hypot(ax, az), lb = Math.hypot(bx, bz);
            if (la < 1e-9) continue;
            double cos = (ax * bx + az * bz) / Math.max(1e-9, la * lb);
            if (cos < 0.97 || la > 8) keep.add(j);
        }
        keep.add(np - 1);
        int[] kk = keep.toArray();
        // a spring: a marker record (x, z, x, z, -1, 0) where the brook rises; the painter puts a small pool there
        int o0 = spring && k == 0 ? 6 : 0;
        float[] out = new float[(kk.length - 1) * 6 + o0];
        if (o0 > 0) {
            out[0] = out[2] = (float) fin[0][0];
            out[1] = out[3] = (float) fin[0][1];
            out[4] = -1;
        }
        for (int q = 0; q + 1 < kk.length; q++) {
            int j = kk[q], j2 = kk[q + 1];
            double sm = (s[j] + s[j2]) / 2, wv = widthAt(w, arcC, sm);
            if (spring && sm < SPRING) wv *= 0.33 + 0.67 * sm / SPRING;
            // a little wider and narrower along the way (Baughn: "randomise it a bit"): ±25 %, smooth over ~20 blocks
            wv *= 1 + 0.25 * wobble(0.5 * (fin[j][0] + fin[j2][0]), 0.5 * (fin[j][1] + fin[j2][1]));
            out[o0 + 6 * q] = (float) fin[j][0];
            out[o0 + 6 * q + 1] = (float) fin[j][1];
            out[o0 + 6 * q + 2] = (float) fin[j2][0];
            out[o0 + 6 * q + 3] = (float) fin[j2][1];
            out[o0 + 6 * q + 4] = (float) wv;
            out[o0 + 6 * q + 5] = (float) FlowStats.meanFlow(wv);
        }
        return out;
    }

    /** The chain's width at cell-line arc s (interpolated between cells). */
    static double widthAt(float[] w, double[] arcC, double s) {
        int i = Arrays.binarySearch(arcC, s);
        if (i >= 0) return w[i];
        i = -i - 2;
        if (i < 0) return w[0];
        if (i >= w.length - 1) return w[w.length - 1];
        double f = (s - arcC[i]) / Math.max(1e-9, arcC[i + 1] - arcC[i]);
        return w[i] + (w[i + 1] - w[i]) * f;
    }

    static int nearest(double[][] P, double[] p, int from, int to) {
        int best = from;
        double bd = Double.MAX_VALUE;
        for (int j = from; j < to; j++) {
            double d = Math.hypot(P[j][0] - p[0], P[j][1] - p[1]);
            if (d < bd) {
                bd = d;
                best = j;
            }
        }
        return best;
    }

    static double[][] chaikin(double[][] pts) {
        double[][] np2 = new double[2 * pts.length - 2][];
        np2[0] = pts[0];
        int o = 1;
        for (int j = 0; j + 1 < pts.length; j++) {
            if (j > 0) np2[o++] = new double[]{0.75 * pts[j][0] + 0.25 * pts[j + 1][0], 0.75 * pts[j][1] + 0.25 * pts[j + 1][1]};
            if (j + 1 < pts.length - 1) np2[o++] = new double[]{0.25 * pts[j][0] + 0.75 * pts[j + 1][0], 0.25 * pts[j][1] + 0.75 * pts[j + 1][1]};
        }
        np2[o++] = pts[pts.length - 1];
        return Arrays.copyOf(np2, o);
    }

    /** The A* path (x, z pairs, start to goal) within CORRIDOR of cells a..b's line, or null. */
    static int[] astar(int[] chain, int a, int b, int n, int half, int sx, int sz, int gx, int gz, Heights H) {
        int m = b - a + 1;
        int[] px = new int[m], pz = new int[m];
        for (int i = 0; i < m; i++) {
            double[] c = centre(chain[a + i], n, half);
            px[i] = (int) Math.floor(c[0]);
            pz[i] = (int) Math.floor(c[1]);
        }
        int x0 = Math.min(sx, gx), z0 = Math.min(sz, gz), x1 = Math.max(sx, gx), z1 = Math.max(sz, gz);
        for (int i = 0; i < m; i++) {
            x0 = Math.min(x0, px[i]);
            x1 = Math.max(x1, px[i]);
            z0 = Math.min(z0, pz[i]);
            z1 = Math.max(z1, pz[i]);
        }
        x0 -= CORRIDOR;
        z0 -= CORRIDOR;
        x1 += CORRIDOR;
        z1 += CORRIDOR;
        int W = x1 - x0 + 1, D = z1 - z0 + 1;
        float[] stray = new float[W * D];
        Arrays.fill(stray, Float.POSITIVE_INFINITY);
        for (int i = 0; i + 1 < m || i == 0 && m == 1; i++) {
            int ax = px[i], az = pz[i], bx = px[Math.min(i + 1, m - 1)], bz = pz[Math.min(i + 1, m - 1)];
            for (int x = Math.min(ax, bx) - CORRIDOR; x <= Math.max(ax, bx) + CORRIDOR; x++)
                for (int z = Math.min(az, bz) - CORRIDOR; z <= Math.max(az, bz) + CORRIDOR; z++) {
                    double dx = bx - ax, dz = bz - az, l2 = dx * dx + dz * dz;
                    double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((x - ax) * dx + (z - az) * dz) / l2));
                    double ex = ax + t * dx - x, ez = az + t * dz - z, d2 = ex * ex + ez * ez;
                    if (d2 > CORRIDOR * CORRIDOR) continue;
                    int k = (z - z0) * W + (x - x0);
                    if (d2 < stray[k]) stray[k] = (float) d2;
                }
        }
        int start = (sz - z0) * W + (sx - x0), goal = (gz - z0) * W + (gx - x0);
        if (stray[start] == Float.POSITIVE_INFINITY) stray[start] = CORRIDOR * CORRIDOR;
        if (stray[goal] == Float.POSITIVE_INFINITY) stray[goal] = CORRIDOR * CORRIDOR;
        int[] hgt = new int[W * D];
        for (int z = 0; z < D; z++) for (int x = 0; x < W; x++) hgt[z * W + x] = H.h(x + x0, z + z0);
        double[] g = new double[W * D];
        Arrays.fill(g, Double.POSITIVE_INFINITY);
        int[] from = new int[W * D];
        Arrays.fill(from, -1);
        PriorityQueue<double[]> open = new PriorityQueue<>((e1, e2) -> Double.compare(e1[0], e2[0]));
        g[start] = 0;
        open.add(new double[]{0, start});
        while (!open.isEmpty()) {
            double[] e = open.poll();
            int k = (int) e[1];
            if (k == goal) break;
            if (e[0] - heur(k, W, x0, z0, gx, gz) > g[k] + 1e-9) continue;
            int x = k % W + x0, z = k / W + z0, hk = hgt[k];
            for (int d = 0; d < 8; d++) {
                int nx = x + DX[d], nz = z + DZ[d];
                if (nx < x0 || nz < z0 || nx > x1 || nz > z1) continue;
                int nk = (nz - z0) * W + (nx - x0);
                if (stray[nk] == Float.POSITIVE_INFINITY) continue;
                int hn = hgt[nk];
                if (hn == Integer.MIN_VALUE) continue;
                double len = d < 4 ? 1 : Math.sqrt(2);
                double c = len * (1 + MEANDER * noise(nx, nz)) + STRAY * stray[nk];
                if (hk != Integer.MIN_VALUE && hn > hk) c += UPHILL * (hn - hk);
                else if (hn == hk && lip(H, nx, nz)) c += LIP;   // (running along a lip; stepping down over it is fine)
                double ng = g[k] + c;
                if (ng < g[nk]) {
                    g[nk] = ng;
                    from[nk] = k;
                    open.add(new double[]{ng + heur(nk, W, x0, z0, gx, gz), nk});
                }
            }
        }
        if (from[goal] < 0 && goal != start) return null;
        IntArr p = new IntArr();
        for (int k = goal; k != -1; k = from[k]) {
            p.add(k / W + z0);
            p.add(k % W + x0);
        }
        int[] r = p.toArray();
        // reversed (z, x) pairs -> (x, z) from the start
        int[] out = new int[r.length];
        for (int j = 0; j < r.length / 2; j++) {
            out[2 * j] = r[r.length - 1 - 2 * j];
            out[2 * j + 1] = r[r.length - 2 - 2 * j];
        }
        return out;
    }

    static double heur(int k, int W, int x0, int z0, int gx, int gz) {
        int x = k % W + x0, z = k / W + z0;
        int dx = Math.abs(x - gx), dz = Math.abs(z - gz);
        return Math.max(dx, dz) + (Math.sqrt(2) - 1) * Math.min(dx, dz);
    }

    static final class IntArr {
        int[] a = new int[64];
        int n;

        void add(int v) {
            if (n == a.length) a = Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }

        int last() {
            return a[n - 1];
        }

        int[] toArray() {
            return Arrays.copyOf(a, n);
        }
    }

    /** Smooth value noise in -1..1 over block coordinates, ~20 blocks across a bump (deterministic: the world's beds). */
    static double wobble(double x, double z) {
        double fx = x / 20, fz = z / 20;
        int x0 = (int) Math.floor(fx), z0 = (int) Math.floor(fz);
        double u = fx - x0, v = fz - z0;
        u = u * u * (3 - 2 * u);
        v = v * v * (3 - 2 * v);
        double a = hash(x0, z0), b = hash(x0 + 1, z0), c = hash(x0, z0 + 1), d = hash(x0 + 1, z0 + 1);
        return (a * (1 - u) + b * u) * (1 - v) + (c * (1 - u) + d * u) * v;
    }

    static double hash(int x, int z) {
        long h = x * 0x9E3779B97F4A7C15L ^ z * 0xC2B2AE3D27D4EB4FL;
        h ^= h >>> 31;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 29;
        return ((h >>> 11) * 0x1.0p-53) * 2 - 1;
    }
}
