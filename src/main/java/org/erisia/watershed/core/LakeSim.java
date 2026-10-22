package org.erisia.watershed.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The lakes' water over time (notes/hydro/STEP4-PLAN.md), lazily: a lake is only advanced when something looks at it,
 * from where it was left, on a fixed grid of epochs (EPOCH ticks), so who looks first doesn't change the answer.
 * <ul>
 *   <li>Per epoch: the local catchment's rain (the rain cells over its quadrature points, as a multiple of the long-run
 *       mean) runs through a linear reservoir (lag tau) into the lake; upstream lakes' outflows in that epoch join it;
 *       evaporation leaves its surface; a weir spills over the spill level.</li>
 *   <li>Upstream lakes are advanced first, to the same epoch; their per-epoch outflows are kept for HIST epochs.</li>
 *   <li>A lake left alone longer than HIST epochs (or never seen) restarts from its equilibrium REPLAY epochs back and
 *       replays those, so the cost is bounded and recent weather still shows.</li>
 *   <li>Stopped (Stasis): its epochs pass with nothing changing.</li>
 *   <li>Order independence holds for lakes with a state; where a lake (re)starts depends on when it's first looked at
 *       (Argon's caveat): a restart takes the equilibrium REPLAY epochs before that.</li>
 * </ul>
 */
public final class LakeSim {
    /** One epoch: 1200 ticks = 60 s (a game day is 20 epochs). */
    public static final int EPOCH = 1200;
    public static final double DT = EPOCH / 20.0;
    public static final int HIST = 600, REPLAY = 100, SUB = 6;
    /**
     * How much faster than the painted streams' pace lakes run (all their rates, so the equilibrium is the same): at the
     * streams' pace (a game day carries a real day's rain) evaporation lowers a lake ~3 cm a game day, a block a month;
     * Baughn wants a dry spell to show over several game days.
     */
    public static final double SPEED = 8;

    /** The rain over a lake's local catchment in an epoch, as a multiple of its long-run mean (mean 1). */
    public interface Rain {
        double ratio(int lake, Hydro.Lake l, long epoch);
    }

    /** Is the lake stopped (its outlet in stopped land) now? */
    public interface Stopped {
        boolean stopped(int lake, Hydro.Lake l);
    }

    final Hydro hy;
    final int[][] up;
    /** Per lake: storage (m³), local reservoir (m³), the epoch it's at (Long.MIN_VALUE: never run), outflow history. */
    public final double[] storage, reservoir;
    public final long[] epoch;
    final float[][] hist;
    public long steps;
    /** Totals over all runs (m³): into lakes (from land and upstream), out over weirs, evaporated: for the balance. */
    public double totalIn, totalOut, totalEvap;

    public LakeSim(Hydro hy) {
        this.hy = hy;
        int n = hy.lakes.length;
        List<List<Integer>> u = new ArrayList<>();
        for (int i = 0; i < n; i++) u.add(new ArrayList<>());
        for (int i = 0; i < n; i++) if (hy.lakes[i].down() >= 0) u.get(hy.lakes[i].down()).add(i);
        up = new int[n][];
        for (int i = 0; i < n; i++) up[i] = u.get(i).stream().mapToInt(Integer::intValue).toArray();
        storage = new double[n];
        reservoir = new double[n];
        epoch = new long[n];
        Arrays.fill(epoch, Long.MIN_VALUE);
        hist = new float[n][];
    }

    public double stage(int lake) {
        Hydro.Lake l = hy.lakes[lake];
        return epoch[lake] == Long.MIN_VALUE ? hy.eqStage[lake] : l.stage(storage[lake]);
    }

    /** The lake's outflow (m³/s) in epoch e, as recorded; its mean outflow if that's out of the record. */
    double outflowAt(int lake, long e) {
        float[] h = hist[lake];
        long at = epoch[lake];
        if (h == null || e > at || e <= at - HIST) return meanOut(lake);
        return h[(int) Math.floorMod(e, (long) HIST)];
    }

    double meanOut(int lake) {
        Hydro.Lake l = hy.lakes[lake];
        return l.outflow(hy.eqStage[lake]) + hy.seepage(lake, hy.eqStage[lake]);
    }

    /** Bring a lake (and first everything upstream of it) to epoch e. */
    public void advance(int lake, long e, Rain rain, Stopped stopped) {
        // upstream first, iteratively (deep chains of lakes must not overflow the stack)
        List<Integer> todo = new ArrayList<>();
        List<Integer> stack = new ArrayList<>();
        stack.add(lake);
        while (!stack.isEmpty()) {
            int k = stack.remove(stack.size() - 1);
            if (epoch[k] >= e) continue;
            todo.add(k);
            for (int u : up[k]) stack.add(u);
        }
        // run deepest first: reverse discovery order puts upstream lakes before their downstream ones
        for (int i = todo.size() - 1; i >= 0; i--) run(todo.get(i), e, rain, stopped);
    }

    void run(int k, long e, Rain rain, Stopped stopped) {
        if (epoch[k] >= e) return;
        Hydro.Lake l = hy.lakes[k];
        if (hist[k] == null) hist[k] = new float[HIST];
        long from = epoch[k];
        if (from == Long.MIN_VALUE || e - from > HIST) {
            // restart from the equilibrium, REPLAY epochs back
            from = e - REPLAY;
            storage[k] = l.volume(hy.eqStage[k]);
            reservoir[k] = l.qLocal() * l.tau();
            Arrays.fill(hist[k], (float) meanOut(k));
        }
        boolean frozen = stopped != null && stopped.stopped(k, l);
        double dt = DT * SPEED, decay = Math.exp(-dt / l.tau());
        for (long t = from + 1; t <= e; t++) {
            if (frozen) {
                hist[k][(int) Math.floorMod(t, (long) HIST)] = 0;
                continue;
            }
            steps++;
            // the catchment's reservoir: exact for a constant input over the epoch
            double in = l.qLocal() * rain.ratio(k, l, t);
            double r0 = reservoir[k], r1 = r0 * decay + in * l.tau() * (1 - decay);
            reservoir[k] = r1;
            double fromLand = in * dt - (r1 - r0);   // (what left the reservoir: into the lake)
            for (int u : up[k]) fromLand += outflowAt(u, t) * dt;
            // the lake: SUB explicit sub-steps (the weir is stiff only for tiny lakes, and those clamp)
            double v = storage[k], out = 0, dts = dt / SUB;
            for (int s = 0; s < SUB; s++) {
                double st = l.stage(v);
                double q = Math.min(l.outflow(st), Math.max(0, v - l.spillVolume()) / dts + fromLand / dt);
                double ev = Math.min(l.evaporation(st), Math.max(0, v) / dts);
                double sp = Math.min(hy.seepage(k, st), Math.max(0, v) / dts);
                q += sp;
                v += fromLand / SUB - (q + ev) * dts;
                if (v < 0) v = 0;
                out += q * dts;
                totalEvap += ev * dts;
            }
            storage[k] = v;
            totalIn += fromLand;
            totalOut += out;
            hist[k][(int) Math.floorMod(t, (long) HIST)] = (float) (out / dt);
        }
        epoch[k] = e;
    }

    // ---- saved state: per lake that has run, its storage, reservoir and epoch (histories start again at the mean)

    public void save(Path p) throws IOException {
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        try (DataOutputStream o = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(tmp), 1 << 16))) {
            o.writeInt(0x57534c31);   // "WSL1"
            int n = 0;
            for (long v : epoch) if (v != Long.MIN_VALUE) n++;
            o.writeInt(hy.lakes.length);
            o.writeInt(n);
            for (int i = 0; i < epoch.length; i++)
                if (epoch[i] != Long.MIN_VALUE) {
                    o.writeInt(i);
                    o.writeLong(epoch[i]);
                    o.writeDouble(storage[i]);
                    o.writeDouble(reservoir[i]);
                }
        }
        Files.move(tmp, p, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    public void load(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(p), 1 << 16))) {
            if (in.readInt() != 0x57534c31) throw new IOException("not WSL1: " + p);
            if (in.readInt() != hy.lakes.length) return;   // (another network: start afresh)
            int n = in.readInt();
            for (int k = 0; k < n; k++) {
                int i = in.readInt();
                epoch[i] = in.readLong();
                storage[i] = in.readDouble();
                reservoir[i] = in.readDouble();
            }
        }
    }
}
