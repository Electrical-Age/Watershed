package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BilinearTest {
    private static final double[] A = {1, 2, 4, 3, 5, 9, -1, 0, 7};

    private static double at(double fx, double fz) {
        return Bilinear.at(i -> A[i], 3, fx, fz);
    }

    @Test
    void thePointsThemselvesAndBetweenThem() {
        for (int z = 0; z < 3; z++) for (int x = 0; x < 3; x++) assertEquals(A[z * 3 + x], at(x, z), "point " + x + " " + z);
        assertEquals(1.5, at(0.5, 0), 1e-12);
        assertEquals((1 + 2 + 3 + 5) / 4.0, at(0.5, 0.5), 1e-12);
    }

    @Test
    void edgesAreHeld() {
        assertEquals(1, at(-4, -0.5));
        assertEquals(7, at(2.5, 90));
        assertEquals(at(2, 0.25), at(3, 0.25), 1e-12);
    }
}
