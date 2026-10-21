package org.erisia.watershed.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The filled depressions after routing (tools/hydro/pits.py and export.py): connected cells (4-neighbours) at least
 * 0.6 deep, not outlets, each a basin with its size and greatest depth:
 * <ul>
 *   <li>pits: deeper than 12 and under 400 cells (ravines and cave mouths the heightmap sees as hollows; Argon): their
 *       deepest cell becomes a swallow hole (an outlet) for the next routing run;</li>
 *   <li>lakes: 16+ cells and 1.5+ deep, not pits; filled to their spill level (the highest filled value in them);</li>
 *   <li>marsh (Baughn: flat, undrained ground with a small catchment): the other basins, not on existing water.</li>
 * </ul>
 */
public final class Basins {
    public final int[] label;   // 0 = none
    public final int count;
    public final int[] size;
    public final float[] maxDepth;

    public Basins(float[] h, float[] filled, byte[] outlet, int n) {
        int nn = n * n;
        label = new int[nn];
        List<int[]> stats = new ArrayList<>();
        int[] stack = new int[1024];
        int next = 0;
        IntList sizes = new IntList();
        FloatList depths = new FloatList();
        for (int i = 0; i < nn; i++) {
            if (label[i] != 0 || !deep(h, filled, outlet, i)) continue;
            int id = ++next;
            int sp = 0, sz = 0;
            float md = 0;
            stack[sp++] = i;
            label[i] = id;
            while (sp > 0) {
                int c = stack[--sp];
                sz++;
                md = Math.max(md, filled[c] - h[c]);
                int cx = c % n, cz = c / n;
                for (int d = 0; d < 4; d++) {
                    int x = cx + (d == 0 ? 1 : d == 1 ? -1 : 0), z = cz + (d == 2 ? 1 : d == 3 ? -1 : 0);
                    if (x < 0 || z < 0 || x >= n || z >= n) continue;
                    int j = z * n + x;
                    if (label[j] != 0 || !deep(h, filled, outlet, j)) continue;
                    label[j] = id;
                    if (sp == stack.length) stack = Arrays.copyOf(stack, sp * 2);
                    stack[sp++] = j;
                }
            }
            sizes.add(sz);
            depths.add(md);
        }
        count = next;
        size = new int[next + 1];
        maxDepth = new float[next + 1];
        for (int k = 0; k < next; k++) {
            size[k + 1] = sizes.get(k);
            maxDepth[k + 1] = depths.get(k);
        }
    }

    static boolean deep(float[] h, float[] filled, byte[] outlet, int i) {
        return !Float.isNaN(h[i]) && filled[i] - h[i] > 0.6f && outlet[i] == 0;
    }

    public boolean pit(int id) {
        return id > 0 && maxDepth[id] > 12 && size[id] < 400;
    }

    public boolean lake(int id) {
        return id > 0 && size[id] >= 16 && maxDepth[id] >= 1.5 && !pit(id);
    }

    /** Swallow holes: each pit's deepest cell (the lowest ground) becomes an outlet. Returns how many. */
    public int swallowHoles(float[] h, byte[] outlet) {
        int[] best = new int[count + 1];
        Arrays.fill(best, -1);
        for (int i = 0; i < label.length; i++) {
            int id = label[i];
            if (!pit(id)) continue;
            if (best[id] < 0 || h[i] < h[best[id]]) best[id] = i;
        }
        int k = 0;
        for (int b : best)
            if (b >= 0) {
                outlet[b] = 1;
                k++;
            }
        return k;
    }

    static final class IntList {
        int[] a = new int[256];
        int n;

        void add(int v) {
            if (n == a.length) a = Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }

        int get(int i) {
            return a[i];
        }
    }

    static final class FloatList {
        float[] a = new float[256];
        int n;

        void add(float v) {
            if (n == a.length) a = Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }

        float get(int i) {
            return a[i];
        }
    }
}
