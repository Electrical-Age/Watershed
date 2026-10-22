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
    /** Cells per tile-slot (mean, fronts' included): how much of the time a place is under a cell. */
    public static final double PER_SLOT = 6.5;
    public static final int REACH = (int) Math.ceil(VMAX * LIFE_MAX + R_MAX * THUNDER_R);
    /**
     * Fronts (Baughn: at least 70 % of cells come in fronts): bands across the wind, FRONT_L long, whose cells are born
     * along the band over FRONT_D as it drifts, so the band passes over as a line of showers. Kept in their own
     * space-time tiles (FTILE x FSLOT); the total number of cells (so the rain) is unchanged, only grouped.
     */
    public static final double FRONT_SHARE = 0.72;
    public static final int FTILE = 4096, FSLOT = 4 * SLOT;
    public static final int FRONT_D_MIN = 36000, FRONT_D_MAX = 60000, FRONT_N_MIN = 14, FRONT_N_MAX = 26;
    public static final double FRONT_L_MIN = 1200, FRONT_L_MAX = 3000;
    static final double FRONTS_PER = FRONT_SHARE * PER_SLOT * ((double) FTILE * FTILE / ((double) TILE * TILE)) * ((double) FSLOT / SLOT)
        / ((FRONT_N_MIN + FRONT_N_MAX) / 2.0);
    public static final int FREACH = (int) Math.ceil(VMAX * (FRONT_D_MAX + LIFE_MAX) + FRONT_L_MAX / 2 + 3 * 60 + R_MAX * THUNDER_R);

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
    final ConcurrentHashMap<Long, List<Cell>> cache = new ConcurrentHashMap<>(), frontCache = new ConcurrentHashMap<>();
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

    /** Poisson(lambda) by inversion. */
    static int poisson(java.util.SplittableRandom r, double lambda) {
        int n = 0;
        double p = Math.exp(-lambda), cum = p, u = r.nextDouble();
        while (u > cum && n < 200) {
            n++;
            p *= lambda / n;
            cum += p;
        }
        return n;
    }

    /** The isolated cells (the share not in fronts) born in tile (tx, tz) during slot s. */
    List<Cell> make(int tx, int tz, long s) {
        java.util.SplittableRandom r = new java.util.SplittableRandom(mix(seed ^ mix(tx * 0x9E3779B97F4A7C15L + tz) ^ mix(s * 0xC2B2AE3D27D4EB4FL)));
        int n = poisson(r, PER_SLOT * (1 - FRONT_SHARE));
        List<Cell> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            long birth = s * SLOT + (long) (r.nextDouble() * SLOT);
            double x = (tx + r.nextDouble()) * TILE, z = (tz + r.nextDouble()) * TILE;
            out.add(cell(r, mix(seed ^ (tx * 31L + tz) * 1000003L ^ s * 7919L ^ i), birth, x, z));
        }
        return out;
    }

    /** The fronts' cells for front tile (fx, fz) and front slot fs. */
    public List<Cell> fronts(int fx, int fz, long fs) {
        long key = (((long) fx & 0xFFFFF) << 44) | (((long) fz & 0xFFFFF) << 24) | (fs & 0xFFFFFF);
        return frontCache.computeIfAbsent(key, k -> makeFronts(fx, fz, fs));
    }

    List<Cell> makeFronts(int fx, int fz, long fs) {
        java.util.SplittableRandom r = new java.util.SplittableRandom(mix(seed ^ 0x5DEECE66DL ^ mix(fx * 0x9E3779B97F4A7C15L + fz) ^ mix(fs * 0xD6E8FEB86659FD93L)));
        int nf = poisson(r, FRONTS_PER);
        List<Cell> out = new ArrayList<>();
        for (int f = 0; f < nf; f++) {
            long t0 = fs * FSLOT + (long) (r.nextDouble() * FSLOT);
            double cx = (fx + r.nextDouble()) * FTILE, cz = (fz + r.nextDouble()) * FTILE;
            int dur = FRONT_D_MIN + (int) (r.nextDouble() * (FRONT_D_MAX - FRONT_D_MIN));
            double len = FRONT_L_MIN + r.nextDouble() * (FRONT_L_MAX - FRONT_L_MIN);
            int n = FRONT_N_MIN + (int) (r.nextDouble() * (FRONT_N_MAX - FRONT_N_MIN + 1));
            // the band's centre drifts on the same wind as its cells (AdventurAgent: with a straight-line centre the
            // band smeared along the wind); each cell is born on the band where it is then, across the drift there
            int steps = dur / STEP + 2;
            double[] pc = new double[2 * steps];
            double px = cx, pz = cz;
            for (int k = 0; k < steps; k++) {
                pc[2 * k] = px;
                pc[2 * k + 1] = pz;
                double[] v1 = drift(px, pz);
                double[] v2 = drift(px + v1[0] * STEP / 2, pz + v1[1] * STEP / 2);
                px += v2[0] * STEP;
                pz += v2[1] * STEP;
            }
            for (int i = 0; i < n; i++) {
                long birth = t0 + (long) (r.nextDouble() * dur);
                double fk = (birth - t0) / (double) STEP;
                int k = Math.min(steps - 2, (int) fk);
                double fr = fk - k, bx = pc[2 * k] + (pc[2 * k + 2] - pc[2 * k]) * fr, bz = pc[2 * k + 1] + (pc[2 * k + 3] - pc[2 * k + 1]) * fr;
                double[] v = drift(bx, bz);
                double vm = Math.hypot(v[0], v[1]);
                double ax = vm > 1e-9 ? -v[1] / vm : 1, az = vm > 1e-9 ? v[0] / vm : 0;
                double along = (r.nextDouble() - 0.5) * len, across = Climate.gauss(r) * 60;
                double x = bx + ax * along - az * across, z = bz + az * along + ax * across;
                out.add(cell(r, mix(seed ^ 0xF00DL ^ (fx * 31L + fz) * 1000003L ^ fs * 7919L ^ f * 131L ^ i), birth, x, z));
            }
        }
        return out;
    }

    /** One cell: its life, size, strength and drifting path from (x, z) at birth. */
    Cell cell(java.util.SplittableRandom r, long id, long birth, double x, double z) {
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
        return new Cell(id, birth, life, (float) radius, (float) peak, thunder, path);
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
        long f1 = Math.floorDiv(t, FSLOT), f0 = Math.floorDiv(t - FRONT_D_MAX - LIFE_MAX, FSLOT);
        if (s1 != cachedSlot) {   // (forget the slots no life can reach any more)
            cachedSlot = s1;
            cache.keySet().removeIf(k -> (k & 0xFFFFFF) < s0 - 1);   // (slots fit 24 bits for 2e11 ticks)
            frontCache.keySet().removeIf(k -> (k & 0xFFFFFF) < f0 - 1);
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
        int fx0 = (int) Math.floor((x - range - FREACH) / FTILE), fx1 = (int) Math.floor((x + range + FREACH) / FTILE);
        int fz0 = (int) Math.floor((z - range - FREACH) / FTILE), fz1 = (int) Math.floor((z + range + FREACH) / FTILE);
        for (long fs = f0; fs <= f1; fs++)
            for (int fx = fx0; fx <= fx1; fx++)
                for (int fz = fz0; fz <= fz1; fz++)
                    for (Cell c : fronts(fx, fz, fs)) {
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
