package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Probe (runs only with -Dflowprobe=climate.bin): FlowStats on a real world's climate, printed. */
public class FlowStatsProbe {
    @Test
    void probe() throws Exception {
        String f = System.getProperty("flowprobe");
        if (f == null) return;
        int nc, half, step;
        float[] u, v, rain;
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(Path.of(f))))) {
            in.readInt();
            nc = in.readInt();
            half = in.readInt();
            step = in.readInt();
            u = new float[nc * nc];
            v = new float[nc * nc];
            rain = new float[nc * nc];
            for (float[] a : new float[][]{u, v, rain}) for (int i = 0; i < a.length; i++) a[i] = in.readFloat();
        }
        final int fnc = nc, fh = half, fs = step;
        java.util.function.BiFunction<float[], double[], Double> sample = (a, p) -> {
            int x = (int) Math.max(0, Math.min(fnc - 1, (p[0] + fh) / fs)), z = (int) Math.max(0, Math.min(fnc - 1, (p[1] + fh) / fs));
            return (double) a[z * fnc + x];
        };
        RainCells cells = new RainCells(12345, new RainCells.Field() {
            public double[] wind(double x, double z) {
                return new double[]{sample.apply(u, new double[]{x, z}), sample.apply(v, new double[]{x, z})};
            }

            public double rain(double x, double z) {
                return sample.apply(rain, new double[]{x, z});
            }
        });
        double[] places = {0, 0, 3000, -2000, -4000, 1500, 1500, 4500, -2500, -4500, 5000, 5000};
        long t = System.currentTimeMillis();
        FlowStats fs2 = FlowStats.measure(cells, places, 2_000_000L, Integer.getInteger("flowepochs", 3000));
        for (int i = 0; i < FlowStats.AREAS.length; i++)
            System.out.printf("FLOW area %.0f m2: p99/mean %.2f%n", FlowStats.AREAS[i], fs2.p99[i]);
        System.out.println("FLOW took " + (System.currentTimeMillis() - t) + " ms");
    }
}
