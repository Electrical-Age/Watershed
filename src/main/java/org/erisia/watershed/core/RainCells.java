package org.erisia.watershed.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rain cells (notes/hydro/STEP3-PLAN.md): showers as a pure function of (seed, place, game time), drifting on the wind
 * map.
 * <ul>
 *   <li>Space-time tiles of TILE blocks x SLOT ticks each hold a fixed number of cells (Poisson, from a hash of seed,
 *       tile and slot): birth time and place uniform in the tile-slot, a life, a radius, a peak level, an envelope
 *       (rises over the first 20 %, holds, fades over the last 30 %); about 1 in 15 is a thunder cell (bigger, heavier).</li>
 *   <li>Drift: DRIFT x the wind at the cell, clamped to VMAX, integrated in STEP-tick steps (RK2) from birth; positions
 *       between steps are linear. With the clamp, a cell never strays more than REACH from its birth tile, so the
 *       query window (tiles within REACH, the slots a life can span) is a strict bound: a cell can't pop in or out
 *       depending on where it's asked from.</li>
 *   <li>The rain a cell gives at a point is its level x a soft disc falloff x C(x, z), the local climate factor (rain
 *       there / REF_RAIN; Argon: scaling by the birth tile's climate would carry jungle rain far over deserts). Over
 *       deserts cells mostly fizzle (virga); over wet slopes they pour. The long-run mean then follows the climate
 *       point by point: mean level = {@link #meanLevel()} x C.</li>
 * </ul>
 * Rain levels are in vanilla's units (0..1, where 1 is a downpour); {@link #meanLevel()} converts to hydrology.
 */
public final class RainCells {
    public static final int TILE = 2048, SLOT = 12000, STEP = 600;
    public static final int LIFE_MIN = 9600, LIFE_MAX = 30000;
    public static final double R_MIN = 40, R_MAX = 160, THUNDER_R = 1.4;
    /** Drift: a sixth of the wind (Baughn: a third of the first half-speed), at most 4/3 blocks a second. */
    public static final double DRIFT = 0.5 / 3, VMAX = 4.0 / 3 / 20;
    public static final double REF_RAIN = 1000;   // mm/year: C = 1
    /** Cells per tile-slot (mean): ~8 % of the time under a cell's core at C = 1. */
    public static final double PER_SLOT = 6.5;
    public static final int REACH = (int) Math.ceil(VMAX * LIFE_MAX + R_MAX * THUNDER_R);

    public interface Field {
        /** Wind at block (x, z), blocks per second (u, v). */
        double[] wind(double x, double z);

        /** Rain climate at block (x, z), mm/year. */
        double rain(double x, double z);
    }

    public record Cell(long id, long birth, int life, float radius, float peak, boolean thunder, float[] path) {
        /** Position at game time t (ticks), or null outside its life. */
        public double[] pos(long t) {
            double a = (t - birth) / (double) STEP;
            if (a < 0 || t > birth + life) return null;
            int i = Math.min(path.length / 2 - 2, (int) a);
            double f = a - i;
            return new double[]{path[2 * i] + (path[2 * i + 2] - path[2 * i]) * f, path[2 * i + 1] + (path[2 * i + 3] - path[2 * i + 1]) * f};
        }

        /** The envelope 0..1 at game time t. */
        public double envelope(long t) {
            double a = (t - birth) / (double) life;
            if (a <= 0 || a >= 1) return 0;
            if (a < 0.2) return sq(Math.sin(Math.PI / 2 * a / 0.2));
            if (a > 0.7) return sq(Math.sin(Math.PI / 2 * (1 - a) / 0.3));
            return 1;
        }

        /** The cell's own level at distance d from its centre at time t (before the climate factor). */
        public double level(double d, long t) {
            return peak * envelope(t) * falloff(d / radius);
        }

        /** Velocity at time t (blocks per tick). */
        public double[] velocity(long t) {
            double a = (t - birth) / (double) STEP;
            int i = Math.max(0, Math.min(path.length / 2 - 2, (int) a));
            return new double[]{(path[2 * i + 2] - path[2 * i]) / STEP, (path[2 * i + 3] - path[2 * i + 1]) / STEP};
        }
    }

    static double sq(double v) {
        return v * v;
    }

    /** 1 inside half the radius, easing to 0 at the radius. */
    public static double falloff(double u) {
        if (u <= 0.5) return 1;
        if (u >= 1) return 0;
        double s = (1 - u) / 0.5;
        return s * s * (3 - 2 * s);
    }

    final long seed;
    final Field field;
    final ConcurrentHashMap<Long, List<Cell>> cache = new ConcurrentHashMap<>();
    volatile long cachedSlot = Long.MIN_VALUE;

    public RainCells(long seed, Field field) {
        this.seed = seed;
        this.field = field;
    }

    static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /** The cells born in tile (tx, tz) during slot s. */
    public List<Cell> born(int tx, int tz, long s) {
        long key = (((long) tx & 0xFFFFF) << 44) | (((long) tz & 0xFFFFF) << 24) | (s & 0xFFFFFF);
        return cache.computeIfAbsent(key, k -> make(tx, tz, s));
    }

    List<Cell> make(int tx, int tz, long s) {
        java.util.SplittableRandom r = new java.util.SplittableRandom(mix(seed ^ mix(tx * 0x9E3779B97F4A7C15L + tz) ^ mix(s * 0xC2B2AE3D27D4EB4FL)));
        // Poisson count by inversion
        int n = 0;
        double p = Math.exp(-PER_SLOT), cum = p, u = r.nextDouble();
        while (u > cum && n < 40) {
            n++;
            p *= PER_SLOT / n;
            cum += p;
        }
        List<Cell> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            long birth = s * SLOT + (long) (r.nextDouble() * SLOT);
            double x = (tx + r.nextDouble()) * TILE, z = (tz + r.nextDouble()) * TILE;
            int life = LIFE_MIN + (int) (r.nextDouble() * (LIFE_MAX - LIFE_MIN));
            boolean thunder = r.nextDouble() < 1 / 15.0;
            double radius = R_MIN + (R_MAX - R_MIN) * Math.pow(r.nextDouble(), 1.5);
            double peak = 0.35 + 0.65 * Math.sqrt(r.nextDouble());
            if (thunder) {
                radius *= THUNDER_R;
                peak = Math.min(1.6, peak * 1.6);
            }
            int steps = life / STEP + 2;
            float[] path = new float[2 * steps];
            for (int k = 0; k < steps; k++) {
                path[2 * k] = (float) x;
                path[2 * k + 1] = (float) z;
                double[] v1 = drift(x, z);
                double[] v2 = drift(x + v1[0] * STEP / 2, z + v1[1] * STEP / 2);
                x += v2[0] * STEP;
                z += v2[1] * STEP;
            }
            out.add(new Cell(mix(seed ^ (tx * 31L + tz) * 1000003L ^ s * 7919L ^ i), birth, life, (float) radius, (float) peak, thunder, path));
        }
        return out;
    }

    /** Drift velocity (blocks per tick) at (x, z): DRIFT x the wind, clamped to VMAX. */
    double[] drift(double x, double z) {
        double[] w = field.wind(x, z);
        double u = w[0] * DRIFT / 20, v = w[1] * DRIFT / 20, m = Math.hypot(u, v);
        if (m > VMAX) {
            u *= VMAX / m;
            v *= VMAX / m;
        }
        return new double[]{u, v};
    }

    /** The cells alive at time t whose disc may reach within range of (x, z). */
    public List<Cell> active(long t, double x, double z, double range) {
        long s1 = Math.floorDiv(t, SLOT), s0 = Math.floorDiv(t - LIFE_MAX, SLOT);
        if (s1 != cachedSlot) {   // (forget the slots no life can reach any more)
            cachedSlot = s1;
            cache.keySet().removeIf(k -> (k & 0xFFFFFF) < s0 - 1);   // (slots fit 24 bits for 2e11 ticks)
        }
        int tx0 = (int) Math.floor((x - range - REACH) / TILE), tx1 = (int) Math.floor((x + range + REACH) / TILE);
        int tz0 = (int) Math.floor((z - range - REACH) / TILE), tz1 = (int) Math.floor((z + range + REACH) / TILE);
        List<Cell> out = new ArrayList<>();
        for (long s = s0; s <= s1; s++)
            for (int tx = tx0; tx <= tx1; tx++)
                for (int tz = tz0; tz <= tz1; tz++)
                    for (Cell c : born(tx, tz, s)) {
                        double[] p = c.pos(t);
                        if (p != null && Math.hypot(p[0] - x, p[1] - z) <= range + c.radius) out.add(c);
                    }
        return out;
    }

    /** The climate factor at (x, z). */
    public double climate(double x, double z) {
        return field.rain(x, z) / REF_RAIN;
    }

    /** The rain level at (x, z) at time t: the cells' levels x the climate factor (0 .. ~2). */
    public double levelAt(List<Cell> cells, double x, double z, long t) {
        double sum = 0;
        for (Cell c : cells) {
            double[] p = c.pos(t);
            if (p == null) continue;
            double d = Math.hypot(p[0] - x, p[1] - z);
            if (d < c.radius) sum += c.level(d, t);
        }
        return sum * climate(x, z);
    }

    /** The long-run mean level at C = 1 (per tick), from the process's expectations: cells per block^2 per tick x
     *  E[peak x envelope integral x falloff area]. */
    public static double meanLevel() {
        double perArea = PER_SLOT / ((double) TILE * TILE * SLOT);
        double life = (LIFE_MIN + LIFE_MAX) / 2.0, env = 0.2 * 0.5 + 0.5 + 0.3 * 0.5;
        // E[peak] and E[radius^2] (thunder share folded in)
        double ePeak = 0, eR2 = 0;
        int N = 20000;
        java.util.SplittableRandom r = new java.util.SplittableRandom(1);
        double eProd = 0;
        for (int i = 0; i < N; i++) {
            boolean th = r.nextDouble() < 1 / 15.0;
            double rad = R_MIN + (R_MAX - R_MIN) * Math.pow(r.nextDouble(), 1.5), pk = 0.35 + 0.65 * Math.sqrt(r.nextDouble());
            if (th) {
                rad *= THUNDER_R;
                pk = Math.min(1.6, pk * 1.6);
            }
            eProd += pk * rad * rad;
        }
        eProd /= N;
        // falloff area in units of R^2: pi (0.5)^2 + integral over 0.5..1 of 2 pi u s(u) du
        double area = Math.PI * 0.25;
        for (int i = 0; i < 1000; i++) {
            double u = 0.5 + (i + 0.5) / 2000.0;
            area += 2 * Math.PI * u * falloff(u) / 2000.0;
        }
        return perArea * life * env * eProd * area;
    }
}
