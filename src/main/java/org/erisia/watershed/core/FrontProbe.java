package org.erisia.watershed.core;

import java.io.DataInputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Dev tool: the fronts near (x, z) at game time t from a climate.bin. Usage: FrontProbe CLIMATE.bin SEED T X Z */
public final class FrontProbe {
    public static void main(String[] a) throws Exception {
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(Path.of(a[0]))));
        int magic = in.readInt(), nc = in.readInt(), half = in.readInt(), step = in.readInt();
        float[][] f = new float[4][nc * nc];
        for (int k = 0; k < (magic == 0x57534332 ? 4 : 3); k++) for (int i = 0; i < nc * nc; i++) f[k][i] = in.readFloat();
        java.util.function.BiFunction<float[], double[], Double> s = (arr, p) -> {
            double fx = Math.max(0, Math.min(nc - 1, (p[0] + half) / step - 0.5)), fz = Math.max(0, Math.min(nc - 1, (p[1] + half) / step - 0.5));
            return (double) arr[(int) fz * nc + (int) fx];
        };
        RainCells rc = new RainCells(Long.parseLong(a[1]), new RainCells.Field() {
            public double[] wind(double x, double z) {
                return new double[]{s.apply(f[0], new double[]{x, z}), s.apply(f[1], new double[]{x, z})};
            }

            public double rain(double x, double z) {
                return s.apply(f[2], new double[]{x, z});
            }
        });
        long t = Long.parseLong(a[2]);
        double x = Double.parseDouble(a[3]), z = Double.parseDouble(a[4]);
        long f1 = Math.floorDiv(t, RainCells.FSLOT), f0 = Math.floorDiv(t - RainCells.FRONT_D_MAX - RainCells.LIFE_MAX, RainCells.FSLOT);
        int fx0 = (int) Math.floor((x - 1500 - RainCells.FREACH) / RainCells.FTILE), fx1 = (int) Math.floor((x + 1500 + RainCells.FREACH) / RainCells.FTILE);
        int fz0 = (int) Math.floor((z - 1500 - RainCells.FREACH) / RainCells.FTILE), fz1 = (int) Math.floor((z + 1500 + RainCells.FREACH) / RainCells.FTILE);
        for (long fs = f0; fs <= f1; fs++)
            for (int fx = fx0; fx <= fx1; fx++)
                for (int fz = fz0; fz <= fz1; fz++) {
                    var cs = rc.fronts(fx, fz, fs);
                    int alive = 0;
                    double sx = 0, sz = 0, sxx = 0, szz = 0, sxz = 0;
                    for (var c : cs) {
                        double[] p = c.pos(t);
                        if (p == null || Math.hypot(p[0] - x, p[1] - z) > 1500) continue;
                        alive++;
                        System.out.printf("  front tile %d %d slot %d: cell at %.0f %.0f vel %.3f %.3f%n", fx, fz, fs, p[0], p[1], c.velocity(t)[0], c.velocity(t)[1]);
                    }
                }
        double[] w = {s.apply(f[0], new double[]{x, z}), s.apply(f[1], new double[]{x, z})};
        System.out.printf("wind here %.2f %.2f%n", w[0], w[1]);
    }
}
