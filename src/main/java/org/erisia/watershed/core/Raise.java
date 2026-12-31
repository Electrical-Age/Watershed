package org.erisia.watershed.core;

import java.util.Arrays;
import java.util.function.Supplier;

/**
 * Structures as higher ground for the routing, so streams bend round them where they can, but never so that they hold
 * water up: raised in a hollow, a village lifted its lake with it, four blocks over the real shore (jrddunbr); raised
 * across a gentle valley, it dammed one that isn't there. Where a raise gives a lake that stands higher than on the real
 * ground, or a new one, the raised patch at it goes back to its real height.
 */
public final class Raise {
    /** A lake may stand this much higher than on the real ground (the noise and median of Prep move levels a little). */
    static final float TOLERANCE = 0.5f;
    static final int ROUNDS = 8;

    /** The cells left raised, the cells put back, the lakes still standing higher when the rounds ran out. */
    public record Result(int raised, int back, int left) {
    }

    /** What a routing of the cells' present heights gives. */
    public record Flood(float[] height, float[] filled, Basins basins) {
    }

    private Raise() {
    }

    /** Raises the hit cells of c.ground by so many blocks, then takes back the patches that hold a lake up. Changes hit
     *  to the cells left raised. */
    public static Result apply(Cells c, boolean[] hit, int by, Supplier<Flood> route) {
        int n = c.n, nn = n * n, raised = 0, back = 0;
        for (boolean b : hit) if (b) raised++;
        if (raised == 0) return new Result(0, 0, 0);
        float[] real = route.get().filled;
        for (int i = 0; i < nn; i++) if (hit[i]) c.ground[i] += (short) by;
        for (int round = 0; ; round++) {
            Flood f = route.get();
            boolean[] high = new boolean[f.basins.count + 1];
            int lakes = 0;
            for (int i = 0; i < nn; i++) {
                int id = f.basins.label[i];
                if (id > 0 && !high[id] && f.basins.lake(id) && f.filled[i] > real[i] + TOLERANCE) {
                    high[id] = true;
                    lakes++;
                }
            }
            if (lakes == 0 || round == ROUNDS) return new Result(raised - back, back, lakes);
            int took = takeBack(c, hit, by, f, high);
            if (took == 0) return new Result(raised - back, back, lakes);
            back += took;
        }
    }

    /** The raised patches in or at the lakes marked high (their shallows and a cell's rim counted) back to their real height. */
    private static int takeBack(Cells c, boolean[] hit, int by, Flood f, boolean[] high) {
        int n = c.n, nn = n * n, took = 0;
        boolean[] seen = new boolean[nn];
        int[] q = new int[1024];
        int head = 0, tail = 0;
        for (int i = 0; i < nn; i++)
            if (high[f.basins.label[i]]) {
                if (tail == q.length) q = Arrays.copyOf(q, tail * 2);
                seen[i] = true;
                q[tail++] = i;
            }
        while (head < tail) {
            int i = q[head++];
            boolean patch = hit[i];
            if (patch) {
                hit[i] = false;
                c.ground[i] -= (short) by;
                took++;
            } else if (!(f.filled[i] > f.height[i])) continue;   // (the rim: reached, not crossed)
            for (int dz = -1; dz <= 1; dz++)
                for (int dx = -1; dx <= 1; dx++) {
                    int x = i % n + dx, z = i / n + dz;
                    if (x < 0 || z < 0 || x >= n || z >= n) continue;
                    int j = z * n + x;
                    // (from a patch only on over the patch: dry ground past it isn't the lake's)
                    if (seen[j] || patch && !hit[j]) continue;
                    if (tail == q.length) q = Arrays.copyOf(q, tail * 2);
                    seen[j] = true;
                    q[tail++] = j;
                }
        }
        return took;
    }
}
