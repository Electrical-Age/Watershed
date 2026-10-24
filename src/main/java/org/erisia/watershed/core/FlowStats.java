package org.erisia.watershed.core;

import java.util.Arrays;

/**
 * How flashy streams are: the 99th-percentile flow as a multiple of the mean, by catchment size (Baughn: streams are
 * sized on the 99th-percentile flow, so they usually run below their banks). Measured, not assumed: the rain cells over
 * a catchment of that size (its rain as a multiple of the long-run mean, at a few quadrature points) through the
 * catchment's linear reservoir, for a stretch of game time at a few places. Small catchments are flashy (a shower is all
 * or nothing), large ones average many cells out.
 */
public final class FlowStats {
    /** Catchment sizes (m²) the factor is measured at; between them it's interpolated in log area. */
    public static final double[] AREAS = {16, 160, 1600, 16000, 160000, 1.6e6, 1.6e7, 1.6e8};
    public final double[] p99 = new double[AREAS.length];
    /** Measured on the lab world's climate (FlowStatsProbe, 2026-10-23): what the client uses for every world for now. */
    public static final FlowStats MEASURED = new FlowStats(new double[]{27.65, 27.61, 27.24, 22.79, 11.36, 4.86, 3.45, 3.45});
    /** Mean runoff per m² (m³/s, at the streams' pace: ~0.4 m/year x the rain magnifier): a stream's catchment from its
     *  mean flow. */
    public static double runoff() {
        return 0.4 * Hydro.magnify() / Hydro.GAME_YEAR_S;
    }

    public FlowStats() {
    }

    FlowStats(double[] p) {
        System.arraycopy(p, 0, p99, 0, p.length);
    }

    /** At one place, width grows as flow^WIDTH_EXP (Leopold & Maddock's at-a-station geometry; depth and speed take
     *  the rest): Baughn, "high flow also tends to move faster". */
    public static final double WIDTH_EXP = 0.26;

    /** A stream's bed width (blocks) for mean flow q (m³/s): the mean width 2.5 sqrt(q x NetCells.widthGain()), widened
     *  to its p99 flow. */
    public static double bedWidth(double q) {
        return 2.5 * Math.sqrt(q * NetCells.widthGain()) * Math.pow(MEASURED.factor(q / runoff()), WIDTH_EXP);
    }

    /** The mean flow of a bed bedWidth wide (bedWidth inverted, by bisection in log q). */
    public static double meanFlow(double bedWidth) {
        double lo = Math.log(1e-9), hi = Math.log(1e6);
        for (int i = 0; i < 60; i++) {
            double mid = 0.5 * (lo + hi);
            if (bedWidth(Math.exp(mid)) < bedWidth) lo = mid;
            else hi = mid;
        }
        return Math.exp(0.5 * (lo + hi));
    }

    /** The water's width within its bed goes as (flow / p99)^WATER_EXP: steeper than the beds' WIDTH_EXP, so most days
     *  show dry margins (Baughn: "steeper"); ~25 % of a brook's bed on an average day, all of it at p99. */
    public static final double WATER_EXP = 0.4;

    /** How wide a stream's water runs in its bed (0..1 of the bed) when its catchment's wetness is w (mean 1). */
    public static double waterWidth(double bedWidth, double w) {
        double f = MEASURED.factor(meanFlow(bedWidth) / runoff());
        return Math.max(0, Math.min(1, Math.pow(Math.max(0, w) / f, WATER_EXP)));
    }

    /** The reservoir lag (game seconds) of a catchment of area a (m²): as Hydro's, at the streams' pace. */
    public static double tau(double a) {
        return Math.max(60, Math.min(1800, Math.sqrt(a) * 0.6));
    }

    /**
     * places: block (x, z) pairs to measure at; epochs: how many 60-second epochs, from t0 (ticks). Each place and size
     * gives a series; the factor per size is the 99th percentile of all its samples (after a day's spin-up) over 1.
     */
    public static FlowStats measure(RainCells cells, double[] places, long t0, int epochs) {
        FlowStats out = new FlowStats();
        double mean = RainCells.meanLevel();
        int spin = 20;
        for (int a = 0; a < AREAS.length; a++) {
            double r = Math.sqrt(AREAS[a] / Math.PI), tau = tau(AREAS[a]), decay = Math.exp(-60 / tau);
            double[] all = new double[(places.length / 2) * (epochs - spin)];
            int k = 0;
            for (int p = 0; p + 1 < places.length; p += 2) {
                double cx = places[p], cz = places[p + 1];
                double[][] pts = {{cx, cz}, {cx + r * 0.6, cz}, {cx - r * 0.6, cz}, {cx, cz + r * 0.6}, {cx, cz - r * 0.6}};
                double s = 1;   // (the reservoir's output as a multiple of the mean: starts at the mean)
                for (int e = 0; e < epochs; e++) {
                    long t = t0 + e * 1200L + 600;
                    var act = cells.active(t, cx, cz, r);
                    double sum = 0;
                    for (double[] q : pts) {
                        double l = 0;
                        for (RainCells.Cell c : act) {
                            double[] pos = c.pos(t);
                            if (pos == null) continue;
                            double d = Math.hypot(pos[0] - q[0], pos[1] - q[1]);
                            if (d < c.radius()) l += c.level(d, t);
                        }
                        sum += l;
                    }
                    double in = sum / pts.length / mean;
                    s = s * decay + in * (1 - decay);
                    if (e >= spin) all[k++] = s;
                }
            }
            double[] v = Arrays.copyOf(all, k);
            Arrays.sort(v);
            double m = 0;
            for (double x : v) m += x;
            m /= Math.max(1, v.length);
            out.p99[a] = v.length == 0 || m <= 0 ? 1 : Math.max(1, v[(int) (0.99 * (v.length - 1))] / m);
        }
        return out;
    }

    /** The factor (p99 / mean) for a catchment of a m². */
    public double factor(double a) {
        if (a <= AREAS[0]) return p99[0];
        for (int i = 1; i < AREAS.length; i++)
            if (a <= AREAS[i]) {
                double f = Math.log(a / AREAS[i - 1]) / Math.log(AREAS[i] / AREAS[i - 1]);
                return Math.exp(Math.log(p99[i - 1]) * (1 - f) + Math.log(p99[i]) * f);
            }
        return p99[AREAS.length - 1];
    }
}
