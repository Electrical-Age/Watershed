package org.erisia.watershed.core;

import org.erisia.watershed.core.MemoryGuard.Verdict;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** MemoryGuard's hysteresis on made-up readings. */
public class MemoryGuardTest {
    @Test
    void holdAndResume() {
        MemoryGuard g = new MemoryGuard(0.75, 0.65, 0.85, 60_000);
        assertEquals(Verdict.GO, g.update(0.50, 0));
        assertEquals(Verdict.GO, g.update(0.75, 1000));   // (at the line: not over)
        assertEquals(Verdict.HOLD, g.update(0.76, 2000));
        assertEquals(Verdict.HOLD, g.update(0.70, 3000));   // between: stays held
        assertEquals(Verdict.HOLD, g.update(0.65, 4000));
        assertEquals(Verdict.GO, g.update(0.64, 5000));
        assertEquals(Verdict.GO, g.update(0.70, 6000));   // between: stays going
        assertEquals(Verdict.HOLD, g.update(0.80, 7000));
        // no reading yet: keep the last verdict
        assertEquals(Verdict.HOLD, g.update(Double.NaN, 8000));
    }

    @Test
    void stopAfterAMinuteOver() {
        MemoryGuard g = new MemoryGuard(0.75, 0.65, 0.85, 60_000);
        assertEquals(Verdict.HOLD, g.update(0.90, 0));
        assertEquals(Verdict.HOLD, g.update(0.88, 30_000));
        assertEquals(Verdict.HOLD, g.update(0.86, 59_999));
        assertEquals(Verdict.STOP, g.update(0.86, 60_000));
        // a dip under stop starts the minute again
        g.reset();
        assertEquals(Verdict.HOLD, g.update(0.90, 100_000));
        assertEquals(Verdict.HOLD, g.update(0.80, 130_000));
        assertEquals(Verdict.HOLD, g.update(0.90, 150_000));
        assertEquals(Verdict.HOLD, g.update(0.90, 200_000));
        assertEquals(Verdict.STOP, g.update(0.90, 210_000));
    }

    @Test
    void badThresholds() {
        assertThrows(IllegalArgumentException.class, () -> new MemoryGuard(0.7, 0.8, 0.9, 1));
        assertThrows(IllegalArgumentException.class, () -> new MemoryGuard(0.9, 0.6, 0.8, 1));
    }
}
