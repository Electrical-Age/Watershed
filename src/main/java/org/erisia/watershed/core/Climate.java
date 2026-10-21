package org.erisia.watershed.core;

import java.util.SplittableRandom;

/**
 * Rainfall, evaporation, runoff and the wind map (tools/hydro/climate.py), on a coarse grid of FxF cells (16 blocks:
 * every field here is smooth over 100+ blocks), then runoff interpolated back to the cells.
 * <ul>
 *   <li>rain (mm/year) from each biome's downfall (Argon: biomes come from noise, so the biome already says where it's
 *       dry), smoothed over ~256 blocks, times a local orographic multiplier (0.6-1.6: wetter on local highs and
 *       windward slopes, drier in the lee);</li>
 *   <li>evaporation from the biome's temperature; runoff = max(0, rain - evaporation) in m/year; none on the sea;</li>
 *   <li>wind: a prevailing direction from the seed, eddies at three scales (stream functions: no divergence), steered
 *       round high ground and slowed over it (m/s, nominal).</li>
 * </ul>
 */
public final class Climate {
    public static final int F = 4;
    public final int nc;
    /** Coarse fields (nc x nc). */
    public final double[] rain, evap, windU, windV;
    /** Mean ground height per coarse cell (64 where unknown). */
    public final double[] ground;
    /** Per cell, m/year. */
    public final float[] runoff;

    /** Per biome id: temperature, downfall (already x 0.15 without precipitation), sea (ocean). */
    public record BiomeClimate(float temperature, float downfall, boolean sea) {
    }

    public Climate(Cells c, BiomeClimate[] table, long seed) {
        int n = c.n;
        nc = (n + F - 1) / F;
        int m = nc * nc;
        double[] g = new double[m], temp = new double[m], down = new double[m], cnt = new double[m];
        boolean[] valid = new boolean[m];
        for (int z = 0; z < n; z++)
            for (int x = 0; x < n; x++) {
                int i = z * n + x;
                if (!c.valid(i)) continue;
                int k = (z / F) * nc + x / F;
                BiomeClimate b = c.biome[i] >= 0 && c.biome[i] < table.length && table[c.biome[i]] != null ? table[c.biome[i]] : null;
                g[k] += c.ground[i];
                temp[k] += b == null ? 0.8 : b.temperature();
                down[k] += b == null ? 0.4 : b.downfall();
                cnt[k]++;
            }
        for (int k = 0; k < m; k++)
            if (cnt[k] > 0) {
                valid[k] = true;
                g[k] /= cnt[k];
                temp[k] /= cnt[k];
                down[k] /= cnt[k];
            }
        ground = new double[m];
        for (int k = 0; k < m; k++) ground[k] = valid[k] ? g[k] : 64;
        double s = 1.0 / F;   // (sigmas below are in cells, as in climate.py; the coarse grid is F cells a step)
        double[] gs = Filters.masked(g, valid, nc, nc, 64 * s);
        double[] rainB = Filters.masked(down, valid, nc, nc, 32 * s);
        double[] tsm = Filters.masked(temp, valid, nc, nc, 32 * s);
        for (int k = 0; k < m; k++) {
            rainB[k] = 120 + 2400 * rainB[k];
            if (!valid[k]) g[k] = 0;
        }
        // wind
        SplittableRandom rng = new SplittableRandom(seed);
        double ang = rng.nextDouble() * 2 * Math.PI;
        windU = new double[m];
        windV = new double[m];
        java.util.Arrays.fill(windU, Math.cos(ang) * 6);
        java.util.Arrays.fill(windV, Math.sin(ang) * 6);
        double[][] scales = {{500, 4.0}, {180, 2.5}, {60, 1.0}};   // (Baughn wants interesting wind: strong eddies at three scales)
        for (double[] sc : scales) {
            double[] psi = new double[m];
            for (int k = 0; k < m; k++) psi[k] = gauss(rng);
            Filters.gaussian(psi, nc, nc, sc[0] * s, true);
            double[][] gr = Filters.gradient(psi, nc, nc);
            double[] sp = new double[m];
            for (int k = 0; k < m; k++) sp[k] = Math.hypot(gr[0][k], gr[1][k]);
            double med = median(sp);
            // (scaled so the typical eddy speed is amp, whatever the grid step)
            double f = sc[1] / Math.max(1e-12, med);
            for (int k = 0; k < m; k++) {
                windU[k] += gr[0][k] * f;
                windV[k] -= gr[1][k] * f;
            }
        }
        double[] gb = g.clone();
        Filters.gaussian(gb, nc, nc, 24 * s, false);
        double[][] hg = Filters.gradient(gb, nc, nc);
        double[] hy = hg[0], hx = hg[1];
        for (int k = 0; k < m; k++) {
            hy[k] /= F;   // (per cell, as climate.py's slopes)
            hx[k] /= F;
            double grad = Math.hypot(hx[k], hy[k]) + 1e-6, nx = hx[k] / grad, ny = hy[k] / grad;
            double into = windU[k] * nx + windV[k] * ny, steer = Math.min(0.85, Math.max(0, grad / 2.0));
            windU[k] -= steer * into * nx;
            windV[k] -= steer * into * ny;
            double slow = 1 / (1 + Math.min(2, Math.max(0, (gs[k] - 90) / 60)));
            windU[k] *= slow;
            windV[k] *= slow;
        }
        double[] oro = new double[m];
        for (int k = 0; k < m; k++) {
            double anomaly = g[k] - gs[k];
            double up = (windU[k] * hx[k] + windV[k] * hy[k]) / (Math.hypot(windU[k], windV[k]) + 1e-6);
            oro[k] = Math.min(1.6, Math.max(0.6, 1 + 0.004 * anomaly + 0.25 * Math.tanh(up / 1.5)));
        }
        oro = Filters.masked(oro, valid, nc, nc, 4 * s);
        rain = new double[m];
        evap = new double[m];
        double[] ro = new double[m];
        for (int k = 0; k < m; k++) {
            rain[k] = rainB[k] * oro[k];
            evap[k] = Math.min(2, Math.max(0, tsm[k])) * 650;   // mm/year: desert (2.0) 1300, plains (0.8) 520, taiga (0.25) 160
            ro[k] = Math.max(0, rain[k] - evap[k]) / 1000;
        }
        runoff = new float[n * n];
        for (int z = 0; z < n; z++)
            for (int x = 0; x < n; x++) {
                int i = z * n + x;
                if (!c.valid(i)) continue;
                BiomeClimate b = c.biome[i] >= 0 && c.biome[i] < table.length ? table[c.biome[i]] : null;
                if (b != null && b.sea()) continue;   // (rain on the sea isn't routed: the sea is an outlet)
                runoff[i] = (float) bilinear(ro, nc, (x + 0.5) / F - 0.5, (z + 0.5) / F - 0.5);
            }
    }

    static double gauss(SplittableRandom r) {
        double u = 1 - r.nextDouble(), v = r.nextDouble();
        return Math.sqrt(-2 * Math.log(u)) * Math.cos(2 * Math.PI * v);
    }

    static double median(double[] a) {
        double[] b = a.clone();
        java.util.Arrays.sort(b);
        return b[b.length / 2];
    }

    static double bilinear(double[] a, int w, double fx, double fz) {
        fx = Math.max(0, Math.min(w - 1, fx));
        fz = Math.max(0, Math.min(w - 1, fz));
        int x0 = (int) Math.floor(fx), z0 = (int) Math.floor(fz), x1 = Math.min(w - 1, x0 + 1), z1 = Math.min(w - 1, z0 + 1);
        double u = fx - x0, v = fz - z0;
        return (a[z0 * w + x0] * (1 - u) + a[z0 * w + x1] * u) * (1 - v) + (a[z1 * w + x0] * (1 - u) + a[z1 * w + x1] * u) * v;
    }

    /** Wind at block (x, z), m/s (for the rain cells, step 3). */
    public double[] windAt(int half, double x, double z) {
        double fx = (x + half) / (Cells.CELL * F) - 0.5, fz = (z + half) / (Cells.CELL * F) - 0.5;
        return new double[]{bilinear(windU, nc, fx, fz), bilinear(windV, nc, fx, fz)};
    }
}
