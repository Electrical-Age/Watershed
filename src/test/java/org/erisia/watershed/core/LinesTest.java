package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LinesTest {
    @Test
    void theNearestPointStaysOnTheLine() {
        assertEquals(0.25, Lines.along(1, 7, 4, 0), 1e-12);
        assertEquals(0.5, Lines.along(0, 2, 2, 2), 1e-12);
        assertEquals(0, Lines.along(-3, 1, 4, 0));
        assertEquals(1, Lines.along(9, 1, 4, 0));
    }

    @Test
    void aLineOfNoLengthIsItsStart() {
        assertEquals(0, Lines.along(3, 4, 0, 0));
    }
}
