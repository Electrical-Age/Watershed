package org.erisia.watershed.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** core.Hash: in 0..1, and free of the XOR form's mirror symmetry (consolidation 2026-11-28, W3). */
public class HashTest {
    @Test
    void inRange() {
        for (int x = -300; x <= 300; x += 7)
            for (int z = -300; z <= 300; z += 11)
                for (int salt : new int[]{0, 3, 7, 61, 441}) {
                    float h = Hash.hash(x, z, salt);
                    assertTrue(h >= 0 && h < 1, x + "," + z + "," + salt + ": " + h);
                }
    }

    /** (x, z) and (-x, -z) with both odd collided under x*A ^ z*B ^ salt*C, so ponds came in pairs through the origin. */
    @Test
    void notMirroredThroughOrigin() {
        int same = 0, n = 0;
        for (int x = 1; x < 400; x += 2)
            for (int z = 1; z < 400; z += 2) {
                n++;
                if (Hash.hash(x, z, 7) == Hash.hash(-x, -z, 7)) same++;
            }
        assertTrue(same < n / 1000 + 2, same + " of " + n + " mirrored pairs collide");
    }

    /** The same bits as Stasis's Noise.hashInt (copied, not shared): values worked out from that function at efa90f0. */
    @Test
    void matchesStasis() {
        assertEquals(-1036557878, Hash.hashInt(5, 0, -9, 13));
        assertEquals(1792962815, Hash.hashInt(-123456, 7, 98765, 0x9e37));
    }
}
