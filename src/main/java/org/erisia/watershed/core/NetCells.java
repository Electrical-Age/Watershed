package org.erisia.watershed.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What painting needs at cell level (tools/hydro/export.py): lake cells and their level, marsh cells, and the channel
 * chains (cell runs between sources, confluences and mouths, with widths 2.5 sqrt(Q)) that the tracer turns into
 * block-resolution lines.
 */
public final class NetCells {
    /**
     * The channel threshold: cells with at least this flow (m³ per game second) carry a stream. 0.01 is a 4-pixel
     * trickle (w = 2.5 sqrt(0.01) = 0.25 blocks); Baughn chose 0.03 for buildable land (about half the stream length of
     * 0.01; tools/hydro/density.py). Set from the server config before a compute.
     */
    public static final float BASE_Q = 0.03f;
    /**
     * The stream-count knob (config, Baughn 2026-10-24: the number of streams apart from their size): the threshold is
     * BASE_Q / streams at rainfall 1 (1.5 = 0.02, Baughn's pick). The beds widen by the same factor (widthGain), so the
     * smallest stream stays as wide whatever the count, and the rivers grow.
     */
    public static volatile float streams = 1.5f;

    /** The channel threshold for the current knobs (the rainfall scales the flows, so it scales this too). */
    public static float threshold() {
        return (float) (BASE_Q / streams * Hydro.rainfall);
    }

    /** How much wider beds are than their flow alone gives: the smallest stream keeps its width as the count grows. */
    public static double widthGain() {
        return streams;
    }
    /**
     * Spring chains (first-order streams with no channel or lake upstream) shorter than this (blocks) are dropped,
     * repeatedly, so short stubs don't chop up fields (Argon's review: prune first-order links under 80-120 blocks).
     */
    public static volatile int minSpring = 96;
    public final int n, half;
    public long[] lakeKeys;
    public float[] lakeLevels;
    public long[] marshKeys;
    public final List<int[]> chains = new ArrayList<>();
    public final List<float[]> widths = new ArrayList<>();
    /** Per chain: does it start at a spring (no channel or lake upstream), so its first blocks taper in? */
    public final List<Boolean> springs = new ArrayList<>();

    public static long key(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    public NetCells(int n, int half) {
        this.n = n;
        this.half = half;
    }

    /** Cells a stream stays dry over after leaving frozen ground (so a noisy biome border doesn't chop it up). */
    static final int THAW = 8;

    public static NetCells classify(Cells c, Prep p, Routing r, Basins b) {
        return classify(c, p, r, b, null);
    }

    /**
     * frozen: cells cold enough for snow (Offline.frozen); no stream runs over them or for THAW cells below them, unless
     * an unfrozen tributary joins (Baughn: no streams on snow and ice; per column they came and went on snowy mountains).
     * The flow is kept: only what is painted changes.
     */
    public static NetCells classify(Cells c, Prep p, Routing r, Basins b, boolean[] frozen) {
        int n = c.n, nn = n * n;
        NetCells out = new NetCells(n, c.half);
        float[] level = new float[b.count + 1];
        Arrays.fill(level, -1e9f);
        boolean[] lakeCell = new boolean[nn];
        int nl = 0, nm = 0;
        for (int i = 0; i < nn; i++) {
            int id = b.label[i];
            if (b.lake(id)) {
                lakeCell[i] = true;
                level[id] = Math.max(level[id], r.filled[i]);
                nl++;
            } else if (id > 0 && !b.pit(id) && p.water[i] == 0) nm++;
        }
        out.lakeKeys = new long[nl];
        out.lakeLevels = new float[nl];
        out.marshKeys = new long[nm];
        int li = 0, mi = 0;
        // (row-major order is z-major; keys sort by x first, so sort afterwards)
        long[] lk = new long[nl];
        float[] lv = new float[nl];
        for (int i = 0; i < nn; i++) {
            int id = b.label[i];
            if (lakeCell[i]) {
                lk[li] = key(i % n, i / n);
                lv[li++] = level[id];
            } else if (id > 0 && !b.pit(id) && p.water[i] == 0) out.marshKeys[mi++] = key(i % n, i / n);
        }
        Integer[] ord = new Integer[nl];
        for (int i = 0; i < nl; i++) ord[i] = i;
        Arrays.sort(ord, (x, y) -> Long.compare(lk[x], lk[y]));
        for (int i = 0; i < nl; i++) {
            out.lakeKeys[i] = lk[ord[i]];
            out.lakeLevels[i] = lv[ord[i]];
        }
        Arrays.sort(out.marshKeys);
        // channels: cells with Q >= threshold(), outside lakes and outlets; chains between heads (not exactly one channel donor)
        float minQ = threshold();
        boolean[] ch = new boolean[nn];
        for (int i = 0; i < nn; i++) ch[i] = r.q[i] >= minQ && !Float.isNaN(p.height[i]) && p.outlet[i] == 0 && !lakeCell[i];
        int[] up = new int[nn];
        for (int i = 0; i < nn; i++) {
            int d = r.recv[i];
            if (ch[i] && d >= 0 && ch[d]) up[d]++;
        }
        if (frozen != null) {
            // downstream order over the channel cells: run = unfrozen cells since the last frozen one (a head: THAW)
            int[] pending = up.clone(), run = new int[nn], best = new int[nn];
            Arrays.fill(best, -1);
            int[] queue = new int[nn];
            int qh = 0, qt = 0;
            for (int i = 0; i < nn; i++) if (ch[i] && up[i] == 0) queue[qt++] = i;
            while (qh < qt) {
                int i = queue[qh++];
                run[i] = frozen[i] ? 0 : best[i] < 0 ? THAW : Math.min(THAW, best[i] + 1);
                int d = r.recv[i];
                if (d >= 0 && ch[d]) {
                    best[d] = Math.max(best[d], run[i]);
                    if (--pending[d] == 0) queue[qt++] = d;
                }
            }
            for (int i = 0; i < nn; i++) if (ch[i] && run[i] < THAW) ch[i] = false;
            Arrays.fill(up, 0);
            for (int i = 0; i < nn; i++) {
                int d = r.recv[i];
                if (ch[i] && d >= 0 && ch[d]) up[d]++;
            }
        }
        // a brook leaving a lake starts in the lake (AdventurAgent: 2 rows of grass between a lake and its outflow's bed):
        // each head's largest lake donor goes first in its chain
        int[] lakeDonor = new int[nn];
        Arrays.fill(lakeDonor, -1);
        for (int i = 0; i < nn; i++) {
            int d = r.recv[i];
            if (!lakeCell[i] || d < 0) continue;
            if (lakeDonor[d] < 0 || r.q[i] > r.q[lakeDonor[d]]) lakeDonor[d] = i;
        }
        int[] buf = new int[64];
        for (int hd = 0; hd < nn; hd++) {
            if (!ch[hd] || up[hd] == 1) continue;
            int len = 0;
            if (lakeDonor[hd] >= 0) buf[len++] = lakeDonor[hd];
            buf[len++] = hd;
            int cur = hd;
            while (true) {
                int rr = r.recv[cur];
                if (rr < 0) break;
                if (len == buf.length) buf = Arrays.copyOf(buf, len * 2);
                buf[len++] = rr;
                if (!ch[rr] || up[rr] != 1) break;
                cur = rr;
            }
            if (len < 2) continue;
            int[] chain = Arrays.copyOf(buf, len);
            float[] w = new float[len];
            // beds sized for the p99 flow (Baughn): the mean width widened by (p99 / mean)^0.26 (FlowStats)
            for (int k = 0; k < len; k++) w[k] = (float) FlowStats.bedWidth(r.q[chain[k]]);
            out.chains.add(chain);
            out.widths.add(w);
            out.springs.add(up[hd] == 0 && lakeDonor[hd] < 0);
        }
        out.prune(n);
        return out;
    }

    /**
     * Drops streams shorter than minSpring from their spring: spring chains first; a chain whose upstream chains were all
     * dropped becomes a spring itself (and tapers in), and goes too if it and the longest stream dropped above it are
     * together shorter. Chains leaving lakes stay.
     */
    void prune(int n) {
        int nc = chains.size();
        double min = minSpring;
        if (min <= 0 || nc == 0) return;
        boolean[] lakeLed = new boolean[nc];
        for (int c = 0; c < nc; c++) lakeLed[c] = lakeLed(c);
        int[] down = down();
        int[] inflow = new int[nc];
        for (int c = 0; c < nc; c++) if (down[c] >= 0) inflow[down[c]]++;
        boolean[] spring = new boolean[nc], gone = new boolean[nc];
        double[] upLen = new double[nc];   // the longest dropped stream above a chain (its spring is that far upstream)
        java.util.ArrayDeque<Integer> work = new java.util.ArrayDeque<>();
        for (int c = 0; c < nc; c++) {
            spring[c] = springs.get(c) || (inflow[c] == 0 && !lakeLed[c]);
            if (spring[c]) work.add(c);
        }
        while (!work.isEmpty()) {
            int c = work.poll();
            double len = upLen[c] + length(chains.get(c), n);
            if (gone[c] || len >= min) continue;
            gone[c] = true;
            int d = down[c];
            if (d >= 0) upLen[d] = Math.max(upLen[d], len);
            if (d >= 0 && --inflow[d] == 0 && !lakeLed[d]) {
                spring[d] = true;
                work.add(d);
            }
        }
        List<int[]> kc = new ArrayList<>();
        List<float[]> kw = new ArrayList<>();
        List<Boolean> ks = new ArrayList<>();
        for (int c = 0; c < nc; c++) {
            if (gone[c]) continue;
            kc.add(chains.get(c));
            kw.add(widths.get(c));
            ks.add(spring[c]);
        }
        chains.clear();
        chains.addAll(kc);
        widths.clear();
        widths.addAll(kw);
        springs.clear();
        springs.addAll(ks);
    }

    /** Does chain c start inside a lake (a lake's outflow: its first cell is the lake's, its second the head)? */
    public boolean lakeLed(int c) {
        int[] chn = chains.get(c);
        return !springs.get(c) && chn.length > 2 && !Float.isNaN(lakeLevel(chn[0] % n, chn[0] / n));
    }

    /** Each chain's downstream chain (the one whose head is its last cell), or -1. */
    public int[] down() {
        int nc = chains.size();
        java.util.Map<Integer, Integer> byHead = new java.util.HashMap<>();
        for (int c = 0; c < nc; c++) {
            int[] chn = chains.get(c);
            byHead.put(lakeLed(c) ? chn[1] : chn[0], c);
        }
        int[] down = new int[nc];
        for (int c = 0; c < nc; c++) {
            int[] chn = chains.get(c);
            Integer d = byHead.get(chn[chn.length - 1]);
            down[c] = d != null && d != c ? d : -1;
        }
        return down;
    }

    /** A chain's length in blocks, cell centre to cell centre (its last cell is the next chain's head). */
    static double length(int[] chain, int n) {
        double l = 0;
        for (int k = 0; k + 1 < chain.length; k++) {
            int a = chain[k], b = chain[k + 1];
            l += Math.hypot(a % n - b % n, a / n - b / n) * Cells.CELL;
        }
        return l;
    }

    /** The lake level over cell (cx, cz), or NaN. */
    public float lakeLevel(int cx, int cz) {
        int i = Arrays.binarySearch(lakeKeys, key(cx, cz));
        return i < 0 ? Float.NaN : lakeLevels[i];
    }

    public boolean marsh(int cx, int cz) {
        return Arrays.binarySearch(marshKeys, key(cx, cz)) >= 0;
    }
}
