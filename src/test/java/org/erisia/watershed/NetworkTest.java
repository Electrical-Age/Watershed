package org.erisia.watershed;

import org.erisia.watershed.core.NetCells;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class NetworkTest {
    /** Worlds made before 2026-12-30 have circles in network.bin, between the lakes and the marsh. */
    @Test
    void circlesInAnOldFileAreSkipped(@TempDir Path dir) throws Exception {
        for (int circles : new int[]{0, 2}) {
            ByteBuffer b = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
            b.put("WSH2".getBytes()).putInt(64).putInt(4);
            b.putInt(1);
            for (float v : new float[]{1, 2, 5, 2, 1, 0.1f, 70, 71}) b.putFloat(v);
            b.putInt(1).putInt(3).putInt(4).putFloat(62.5f);
            b.putInt(circles);
            for (int i = 0; i < circles; i++) b.putFloat(10).putFloat(20).putFloat(96);
            b.putInt(1).putInt(7).putInt(8);
            Path p = dir.resolve("network" + circles + ".bin");
            Files.write(p, java.util.Arrays.copyOf(b.array(), b.position()));
            Network n = Network.load(p);
            assertEquals(1, n.segmentsIn(0, 0).size());
            assertEquals(62.5f, n.lakeLevel(3 * 4 - 64, 4 * 4 - 64));
            assertArrayEquals(new long[]{NetCells.key(7, 8)}, n.marshKeys);
        }
    }
}
