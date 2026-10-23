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
    public static final float MIN_Q = 0.01f;   // (a 4-pixel trickle: w = 2.5 sqrt(0.01) = 0.25 blocks)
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

    public static NetCells classify(Cells c, Prep p, Routing r, Basins b) {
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
        // channels: cells with Q >= MIN_Q, outside lakes and outlets; chains between heads (not exactly one channel donor)
        boolean[] ch = new boolean[nn];
        for (int i = 0; i < nn; i++) ch[i] = r.q[i] >= MIN_Q && !Float.isNaN(p.height[i]) && p.outlet[i] == 0 && !lakeCell[i];
        int[] up = new int[nn];
        for (int i = 0; i < nn; i++) {
            int d = r.recv[i];
            if (ch[i] && d >= 0 && ch[d]) up[d]++;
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
        return out;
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
