package org.erisia.watershed.core;

/**
 * Checks RainCells: determinism (the same cells asked from different places and in different order), and the
 * long-run mean level against meanLevel() x C on a synthetic field. Usage: java ... core.RainTest
 */
public final class RainTest {
    public static void main(String[] a) {
        RainCells.Field f = new RainCells.Field() {
            public double[] wind(double x, double z) {
                return new double[]{6 + 3 * Math.sin(z / 3000), 2 + 4 * Math.cos(x / 2500)};
            }

            public double rain(double x, double z) {
                return x < 0 ? 1000 : 250;
            }
        };
        RainCells rc = new RainCells(20261021L, f);
        // determinism: a cell list for one place, asked two ways
        long t = 5_000_000L;
        var A = rc.active(t, 100, 100, 2500);
        RainCells rc2 = new RainCells(20261021L, f);
        rc2.active(t, 9000, -4000, 3000);
        var B = rc2.active(t, 100, 100, 2500);
        System.out.println("determinism: " + A.size() + " vs " + B.size() + " cells, same ids " + A.stream().map(RainCells.Cell::id).toList()
            .equals(B.stream().map(RainCells.Cell::id).toList()));
        double mean = RainCells.meanLevel();
        int samples = 20000;
        double[][] pts = {{-3000, 0}, {-6000, 4000}, {-2000, -5000}, {3000, 0}, {6000, 3000}, {2000, -6000}};
        for (double[] p : pts) {
            double sum = 0, wet = 0;
            for (int i = 0; i < samples; i++) {
                long tt = 1_000_000L + i * 1200L;
                var cs = rc.active(tt, p[0], p[1], 0);
                double l = rc.levelAt(cs, p[0], p[1], tt);
                sum += l;
                if (l > 0.15) wet++;
            }
            double c = rc.climate(p[0], p[1]);
            System.out.printf("(%6.0f, %6.0f) C %.2f: mean level %.5f, expected %.5f (ratio %.2f); raining (>0.15) %.1f %% of the time%n", p[0], p[1], c,
                sum / samples, mean * c, sum / samples / (mean * c), 100 * wet / samples);
        }
    }
}
