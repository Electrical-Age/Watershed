package org.erisia.watershed.core;

import java.util.Arrays;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

/**
 * Structures as higher ground for the routing, so streams bend round them where they can, but never so that they change
 * the lakes: raised in a hollow, a village lifted its lake with it, four blocks over the real shore (jrddunbr); raised
 * across a gentle valley, it dammed one that isn't there; raised round a deep lake, it made a pit of it, which drains.
 * Where a raise gives a new lake, a higher one, or loses one, the raised patches at it go back to their real height.
 */
public final class Raise {
    /** A lake may stand this much higher than on the real ground (the median of Prep moves a rim a little). */
    static final float TOLERANCE = 0.5f;
    static final int ROUNDS = 8;
    /** Dry cells between a lake and a patch at it (its shallows and rim aren't in its basin); more where that finds none
     *  (a drained lake's shallows are dry too). */
    static final int RIM = 2, WIDE_RIM = 6;

    /** The cells left raised, the cells put back, the lakes still changed when the rounds ran out; pass: the routing with
     *  the cells as they are now. */
    public record Result(int raised, int back, int left, Offline.Pass pass) {
    }

    private Raise() {
    }

    /** Raises the hit cells of c.ground by so many blocks, then takes back the patches that change a lake. Changes hit to
     *  the cells left raised. route: a routing of the cells' present heights. */
    public static Result apply(Cells c, boolean[] hit, int by, Supplier<Offline.Pass> route) {
        int nn = c.n * c.n, raised = 0, back = 0;
        for (boolean b : hit) if (b) raised++;
        Offline.Pass first = route.get();
        if (raised == 0) return new Result(0, 0, 0, first);
        Basins real = first.basins();
        float[] level = new float[real.count + 1];
        for (int i = 0; i < nn; i++) level[real.label[i]] = Math.max(level[real.label[i]], first.routing().filled[i]);
        first = null;   // (its routing is 12 bytes a cell)
        for (int i = 0; i < nn; i++) if (hit[i]) c.ground[i] += (short) by;
        for (int round = 0; ; round++) {
            Offline.Pass f = route.get();
            Basins now = f.basins();
            boolean[] known = new boolean[now.count + 1], wrong = new boolean[now.count + 1], lost = new boolean[real.count + 1];
            int[] cells = new int[real.count + 1];
            float[] top = new float[real.count + 1];
            for (int i = 0; i < nn; i++) {
                int id = now.label[i], was = real.label[i];
                if (!now.lake(id) || !real.lake(was)) continue;
                known[id] = true;
                cells[was]++;
                top[was] = Math.max(top[was], f.routing().filled[i]);
                if (f.routing().filled[i] > level[was] + TOLERANCE) wrong[id] = true;
            }
            int lakes = 0;
            for (int id = 1; id <= now.count; id++) if (now.lake(id) && (wrong[id] |= !known[id])) lakes++;
            // (lost: gone, or what is left of it stands lower or is less than half of it)
            for (int id = 1; id <= real.count; id++)
                if (real.lake(id) && (lost[id] = top[id] < level[id] - TOLERANCE || cells[id] * 2 < real.size[id])) lakes++;
            int took = 0;
            if (lakes > 0 && round < ROUNDS) {
                IntPredicate changed = i -> wrong[now.label[i]] || lost[real.label[i]];
                took = takeBack(c, hit, by, f, changed, RIM);
                if (took == 0) took = takeBack(c, hit, by, f, changed, WIDE_RIM);
            }
            if (took == 0) return new Result(raised - back, back, lakes, f);
            back += took;
        }
    }

    /** The raised patches in or at the changed lakes back to their real height. */
    private static int takeBack(Cells c, boolean[] hit, int by, Offline.Pass f, IntPredicate changed, int rim) {
        int n = c.n, nn = n * n, took = 0;
        byte[] dry = new byte[nn];   // 0: not reached; 1 + the dry cells since the changed lake
        int[] q = new int[1024];
        int head = 0, tail = 0;
        for (int i = 0; i < nn; i++)
            if (changed.test(i)) {
                if (tail == q.length) q = Arrays.copyOf(q, tail * 2);
                dry[i] = 1;
                q[tail++] = i;
            }
        while (head < tail) {
            int i = q[head++];
            boolean patch = hit[i];
            if (patch) {
                hit[i] = false;
                c.ground[i] -= (short) by;
                took++;
            }
            for (int dz = -1; dz <= 1; dz++)
                for (int dx = -1; dx <= 1; dx++) {
                    int x = i % n + dx, z = i / n + dz;
                    if (x < 0 || z < 0 || x >= n || z >= n) continue;
                    int j = z * n + x;
                    // (from a patch only on over the patch: dry ground past it isn't the lake's)
                    if (dry[j] != 0 || patch && !hit[j]) continue;
                    // (its shallows at the same count; other puddles don't start it anew: on a dead-level plain it ran on for ever)
                    int d = hit[j] || f.routing().filled[j] > f.prep().height[j] ? dry[i] : dry[i] + 1;
                    if (d > 1 + rim) continue;
                    if (tail == q.length) q = Arrays.copyOf(q, tail * 2);
                    dry[j] = (byte) d;
                    q[tail++] = j;
                }
        }
        return took;
    }
}
