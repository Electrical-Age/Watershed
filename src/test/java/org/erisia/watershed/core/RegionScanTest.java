package org.erisia.watershed.core;

import org.erisia.watershed.core.RegionScan.Mode;
import org.erisia.watershed.core.RegionScan.Region;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** RegionScan: region headers, the regions' order, resuming, the work list within a region, and the load decision. */
public class RegionScanTest {
    /** A synthetic region file: a location table with entries at the given indices (offset i + 2, 1 sector), then a
     *  timestamp table and some payload. */
    static byte[] region(int... present) {
        byte[] b = new byte[8192 + 4096];
        for (int i : present) {
            int off = i + 2;
            b[4 * i] = (byte) (off >> 16);
            b[4 * i + 1] = (byte) (off >> 8);
            b[4 * i + 2] = (byte) off;
            b[4 * i + 3] = 1;
        }
        for (int i = 4096; i < b.length; i++) b[i] = (byte) 0x5A;   // (timestamps and data: not locations)
        return b;
    }

    @Test
    void headerEntries() {
        byte[] h = region(0, 1, 31, 32, 1023);
        BitSet p = RegionScan.present(h, h.length);
        assertEquals(Set.of(0, 1, 31, 32, 1023), bits(p));
        // an entry with only its sector count set, or only one byte of its offset, still counts
        byte[] g = new byte[4096];
        g[4 * 5 + 3] = 1;
        g[4 * 7] = 1;
        assertEquals(Set.of(5, 7), bits(RegionScan.present(g, g.length)));
    }

    @Test
    void shortAndEmptyFiles(@TempDir Path dir) throws IOException {
        assertTrue(RegionScan.present(new byte[0], 0).isEmpty());
        byte[] h = region(3, 600);
        // cut inside the table: entries past the cut are absent
        assertEquals(Set.of(3), bits(RegionScan.present(h, 1000)));
        Path empty = dir.resolve("r.0.0.mca");
        Files.write(empty, new byte[0]);
        assertTrue(RegionScan.present(empty).isEmpty());
        Path cut = dir.resolve("r.1.0.mca");
        byte[] c = new byte[2401];
        System.arraycopy(h, 0, c, 0, c.length);
        Files.write(cut, c);
        assertEquals(Set.of(3), bits(RegionScan.present(cut)));
        Path whole = dir.resolve("r.2.0.mca");
        Files.write(whole, h);
        assertEquals(Set.of(3, 600), bits(RegionScan.present(whole)));
        assertTrue(RegionScan.present(dir.resolve("missing.mca")).isEmpty());
    }

    @Test
    void indexMapping() {
        // index = localX + 32 localZ, negative chunk coordinates too
        assertEquals(0, RegionScan.index(0, 0));
        assertEquals(31, RegionScan.index(31, 0));
        assertEquals(32, RegionScan.index(0, 1));
        assertEquals(31 + 32 * 31, RegionScan.index(-1, -1));
        assertEquals(1 + 32 * 30, RegionScan.index(-63, -34));
        Region r = new Region(-2, 3);
        for (int i : new int[]{0, 5, 37, 1023}) {
            int x = r.chunkX(i), z = r.chunkZ(i);
            assertEquals(i, RegionScan.index(x, z));
            assertEquals(-2, Math.floorDiv(x, 32));
            assertEquals(3, Math.floorDiv(z, 32));
        }
        assertEquals(-64, r.chunkX(0));
        assertEquals(96 + 1, r.chunkZ(32));
    }

    @Test
    void pack() {
        for (int[] c : new int[][]{{0, 0}, {-1, 5}, {123456, -98765}, {Integer.MIN_VALUE, Integer.MAX_VALUE}}) {
            long k = RegionScan.pack(c[0], c[1]);
            assertEquals(c[0], RegionScan.unpackX(k));
            assertEquals(c[1], RegionScan.unpackZ(k));
        }
        // (ChunkPos.pack's layout: x low, z high)
        assertEquals(0x00000005FFFFFFFFL, RegionScan.pack(-1, 5));
    }

    @Test
    void names() {
        assertEquals(new Region(-3, 12), RegionScan.parseName("r.-3.12.mca"));
        assertEquals(new Region(0, -1), RegionScan.parseName("r.0.-1.mca"));
        assertNull(RegionScan.parseName("r.0.mca"));
        assertNull(RegionScan.parseName("r.a.1.mca"));
        assertNull(RegionScan.parseName("r.1.2.mca.tmp"));
        assertNull(RegionScan.parseName("c.1.2.mcc"));
        assertNull(RegionScan.parseName("r.1.2.3.mca"));
    }

    @Test
    void listing(@TempDir Path dir) throws IOException {
        for (String n : new String[]{"r.0.0.mca", "r.-1.0.mca", "r.5.5.mca", "r.0.-1.mca", "r.-1.-1.mca", "r.2.0.mca", "c.0.0.mcc", "r.x.0.mca",
            "notes.txt", "r.1.1.mca.bak"})
            Files.write(dir.resolve(n), new byte[0]);
        List<Region> l = RegionScan.list(dir);
        // the four round the origin first (all as near), then by distance
        assertEquals(List.of(new Region(-1, -1), new Region(-1, 0), new Region(0, -1), new Region(0, 0), new Region(2, 0), new Region(5, 5)), l);
        assertTrue(RegionScan.list(dir.resolve("nope")).isEmpty());
    }

    @Test
    void resume() {
        List<Region> l = new ArrayList<>(List.of(new Region(0, 0), new Region(1, 0), new Region(3, 3), new Region(-5, 0), new Region(9, 9)));
        l.sort(RegionScan.ORDER);
        assertEquals(0, RegionScan.resumeIndex(l, null));
        for (int i = 0; i < l.size(); i++) assertEquals(i, RegionScan.resumeIndex(l, l.get(i)));
        // a saved region gone from the list (or never there): the next one in order
        Region gone = new Region(2, 2);
        int at = RegionScan.resumeIndex(l, gone);
        assertTrue(RegionScan.ORDER.compare(l.get(at), gone) > 0);
        assertTrue(at == 0 || RegionScan.ORDER.compare(l.get(at - 1), gone) < 0);
        assertEquals(l.size(), RegionScan.resumeIndex(l, new Region(100, 100)));
    }

    @Test
    void workList() {
        Region r = new Region(-1, 2);
        BitSet present = RegionScan.present(region(0, 1, 2, 40, 1023), 4096);
        Set<Long> painted = new HashSet<>();
        painted.add(RegionScan.pack(r.chunkX(1), r.chunkZ(1)));
        painted.add(RegionScan.pack(r.chunkX(40), r.chunkZ(40)));
        List<Integer> got = new ArrayList<>();
        for (int i = RegionScan.next(r, present, 0, painted::contains); i < RegionScan.CHUNKS; i = RegionScan.next(r, present, i + 1, painted::contains))
            got.add(i);
        assertEquals(List.of(0, 2, 1023), got);
        // from a cursor part way
        assertEquals(1023, RegionScan.next(r, present, 3, painted::contains));
        assertEquals(RegionScan.CHUNKS, RegionScan.next(r, present, RegionScan.CHUNKS, painted::contains));
        assertEquals(RegionScan.CHUNKS, RegionScan.next(r, new BitSet(), 0, k -> false));
        // painting as it goes (the painted set grows under the cursor)
        int i = RegionScan.next(r, present, 0, painted::contains);
        painted.add(RegionScan.pack(r.chunkX(i), r.chunkZ(i)));
        assertEquals(2, RegionScan.next(r, present, 0, painted::contains));
    }

    static final int FULL = 11, LIGHT = 8;

    /** Statuses round a chunk: all FULL but the given (dx, dz, status) triples. */
    static java.util.function.IntBinaryOperator around(int... except) {
        return (dx, dz) -> {
            for (int i = 0; i < except.length; i += 3)
                if (except[i] == dx && except[i + 1] == dz) return except[i + 2];
            return FULL;
        };
    }

    @Test
    void decide() {
        assertEquals(Mode.WITH_NEIGHBOURS, RegionScan.decide(around(), FULL, LIGHT));
        assertEquals(Mode.SKIP_PARTIAL, RegionScan.decide(around(0, 0, 10), FULL, LIGHT));
        assertEquals(Mode.SKIP_PARTIAL, RegionScan.decide(around(0, 0, -1), FULL, LIGHT));
        // a neighbour absent or before initialize_light: loading would generate
        assertEquals(Mode.SKIP_EDGE, RegionScan.decide(around(1, -1, -1), FULL, LIGHT));
        assertEquals(Mode.SKIP_EDGE, RegionScan.decide(around(0, 1, 7), FULL, LIGHT));
        // a neighbour lit but not full: alone
        assertEquals(Mode.ALONE, RegionScan.decide(around(-1, 0, LIGHT), FULL, LIGHT));
        // the outer ring short: its neighbours can't be loaded to full without generating: alone
        assertEquals(Mode.ALONE, RegionScan.decide(around(2, 2, -1), FULL, LIGHT));
        assertEquals(Mode.ALONE, RegionScan.decide(around(-2, 0, 3), FULL, LIGHT));
        // the outer ring merely lit is enough
        assertEquals(Mode.WITH_NEIGHBOURS, RegionScan.decide(around(2, -1, LIGHT, -2, 2, 9), FULL, LIGHT));
    }

    static Set<Integer> bits(BitSet b) {
        Set<Integer> s = new HashSet<>();
        b.stream().forEach(s::add);
        return s;
    }
}
