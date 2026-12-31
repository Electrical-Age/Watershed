package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class RuinShapeTest {
    /** Many houses: none keeps its roof, each has a high part and a fallen one, and walls don't jump up and down. */
    @Test
    void aHouseFallsInFromOneSide() {
        int high = 0, low = 0, steep = 0, columns = 0, houses = 0;
        for (int bx = -2000; bx < 2000; bx += 97)
            for (int bz = -2000; bz < 2000; bz += 89) {
                int w = 6 + Math.floorMod(bx, 7), d = 6 + Math.floorMod(bz, 5), tall = 5 + Math.floorMod(bx + bz, 6);
                int max = -1, min = 9;
                for (int x = bx; x <= bx + w; x++)
                    for (int z = bz; z <= bz + d; z++) {
                        int h = RuinShape.height(bx, bz, bx + w, bz + d, tall, x, z);
                        assertTrue(h >= -1 && h <= tall - RuinShape.ROOF, "height " + h + " of " + tall);
                        max = Math.max(max, h);
                        min = Math.min(min, h);
                        columns++;
                        if (x < bx + w && Math.abs(h - RuinShape.height(bx, bz, bx + w, bz + d, tall, x + 1, z)) > 2) steep++;
                    }
                houses++;
                if (max >= Math.min(tall - RuinShape.ROOF, RuinShape.HIGHEST) - 1) high++;
                if (min <= 0) low++;
            }
        assertTrue(high > houses * 0.9, high + " of " + houses + " have a high corner");
        assertTrue(low > houses * 0.9, low + " of " + houses + " have a fallen side");
        assertTrue(steep < columns * 0.1, steep + " steep steps in " + columns);
    }
}
