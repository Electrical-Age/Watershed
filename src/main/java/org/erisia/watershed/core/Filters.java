package org.erisia.watershed.core;

import java.util.Arrays;

/**
 * Grid filters for the pipeline (row-major, w x h; row = z, column = x), the Java stand-ins for scipy.ndimage:
 * a gaussian as three box passes, a normalised (masked) gaussian, a 3x3 median, np.gradient.
 */
public final class Filters {
    private Filters() {
    }

    /** Box widths whose three passes approximate a gaussian of sigma (Kovesi's "boxes for gauss"). */
    static int[] boxes(double sigma) {
        double wIdeal = Math.sqrt(12 * sigma * sigma / 3 + 1);
        int wl = (int) Math.floor(wIdeal);
        if (wl % 2 == 0) wl--;
        int wu = wl + 2;
        double mIdeal = (12 * sigma * sigma - 3 * wl * wl - 4 * 3 * wl - 3 * 3) / (-4.0 * wl - 4);
        long m = Math.round(mIdeal);
        int[] out = new int[3];
        for (int i = 0; i < 3; i++) out[i] = i < m ? wl : wu;
        return out;
    }

    /** In place: a gaussian of sigma (cells); wrap = periodic edges, else nearest (edge values repeated). */
    public static void gaussian(double[] a, int w, int h, double sigma, boolean wrap) {
        if (sigma <= 0) return;
        double[] tmp = new double[Math.max(w, h)];
        double[] line = new double[Math.max(w, h)];
        for (int r : boxes(sigma)) {
            int rad = (r - 1) / 2;
            if (rad == 0) continue;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) line[x] = a[y * w + x];
                box(line, tmp, w, rad, wrap);
                for (int x = 0; x < w; x++) a[y * w + x] = tmp[x];
            }
            for (int x = 0; x < w; x++) {
                for (int y = 0; y < h; y++) line[y] = a[y * w + x];
                box(line, tmp, h, rad, wrap);
                for (int y = 0; y < h; y++) a[y * w + x] = tmp[y];
            }
        }
    }

    /** One running-mean pass of radius rad over in[0..n), into out. */
    static void box(double[] in, double[] out, int n, int rad, boolean wrap) {
        double sum = 0;
        for (int k = -rad; k <= rad; k++) sum += in[idx(k, n, wrap)];
        double inv = 1.0 / (2 * rad + 1);
        for (int i = 0; i < n; i++) {
            out[i] = sum * inv;
            sum += in[idx(i + rad + 1, n, wrap)] - in[idx(i - rad, n, wrap)];
        }
    }

    static int idx(int i, int n, boolean wrap) {
        if (wrap) return Math.floorMod(i, n);
        return i < 0 ? 0 : i >= n ? n - 1 : i;
    }

    /** A gaussian of the valid values only (normalised convolution): blur(x * m) / blur(m). Invalid cells get their
     *  neighbourhood's value. */
    public static double[] masked(double[] x, boolean[] valid, int w, int h, double sigma) {
        double[] num = new double[x.length], den = new double[x.length];
        for (int i = 0; i < x.length; i++) if (valid[i]) {
            num[i] = x[i];
            den[i] = 1;
        }
        gaussian(num, w, h, sigma, false);
        gaussian(den, w, h, sigma, false);
        for (int i = 0; i < x.length; i++) num[i] /= Math.max(den[i], 1e-6);
        return num;
    }

    /** 3x3 median, nearest edges. */
    public static float[] median3(float[] a, int w, int h) {
        float[] out = new float[a.length];
        float[] v = new float[9];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int k = 0;
                for (int dy = -1; dy <= 1; dy++)
                    for (int dx = -1; dx <= 1; dx++) v[k++] = a[idx(y + dy, h, false) * w + idx(x + dx, w, false)];
                Arrays.sort(v);
                out[y * w + x] = v[4];
            }
        return out;
    }

    /** Median of the (2r+1)^2 window at (x, y), nearest edges. */
    public static float median(float[] a, int w, int h, int x, int y, int r, float[] scratch) {
        int k = 0;
        for (int dy = -r; dy <= r; dy++)
            for (int dx = -r; dx <= r; dx++) scratch[k++] = a[idx(y + dy, h, false) * w + idx(x + dx, w, false)];
        Arrays.sort(scratch, 0, k);
        return scratch[k / 2];
    }

    /** np.gradient: d/dy (rows) and d/dx (columns), central inside, one-sided at the edges. */
    public static double[][] gradient(double[] a, int w, int h) {
        double[] gy = new double[a.length], gx = new double[a.length];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                gx[i] = w < 2 ? 0 : x == 0 ? a[i + 1] - a[i] : x == w - 1 ? a[i] - a[i - 1] : (a[i + 1] - a[i - 1]) / 2;
                gy[i] = h < 2 ? 0 : y == 0 ? a[i + w] - a[i] : y == h - 1 ? a[i] - a[i - w] : (a[i + w] - a[i - w]) / 2;
            }
        return new double[][]{gy, gx};
    }
}
