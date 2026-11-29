package org.erisia.watershed.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntBinaryOperator;
import java.util.function.LongPredicate;

/**
 * The bookkeeping behind /watershed paintall, without Minecraft: which chunks a world has generated (from the region
 * files' headers), the order the regions are worked in, where a run resumes, and whether a chunk can be loaded to full
 * without running any world generation.
 *
 * A region file (r.X.Z.mca) starts with 1024 four-byte location entries, one per chunk of its 32 x 32, at index
 * localX + 32 localZ; a non-zero entry means the chunk is on disk (at some status, not necessarily full).
 */
public final class RegionScan {
    private RegionScan() {
    }

    public static final int CHUNKS = 1024;
    /** The location table's size in bytes. */
    public static final int HEADER = CHUNKS * 4;

    public record Region(int x, int z) {
        /** The chunk at index i (localX + 32 localZ). */
        public int chunkX(int i) {
            return x * 32 + (i & 31);
        }

        public int chunkZ(int i) {
            return z * 32 + (i >> 5);
        }

        /** Squared distance (in chunks) from the region's centre to the world's origin. */
        public long dist2() {
            long cx = x * 32L + 16, cz = z * 32L + 16;
            return cx * cx + cz * cz;
        }
    }

    /** Nearest the origin first (the domain is centred on 0, as is spawn), ties by x then z. */
    public static final Comparator<Region> ORDER = Comparator.comparingLong(Region::dist2).thenComparingInt(Region::x).thenComparingInt(Region::z);

    public static int index(int chunkX, int chunkZ) {
        return (chunkX & 31) + 32 * (chunkZ & 31);
    }

    /** The chunks present in a location table (a short table: the missing entries count as absent). */
    public static BitSet present(byte[] header, int length) {
        BitSet b = new BitSet(CHUNKS);
        int n = Math.min(length, HEADER) / 4;
        for (int i = 0; i < n; i++)
            if ((header[4 * i] | header[4 * i + 1] | header[4 * i + 2] | header[4 * i + 3]) != 0) b.set(i);
        return b;
    }

    /** The chunks present in a region file (empty if it can't be read). */
    public static BitSet present(Path file) {
        byte[] h = new byte[HEADER];
        int n = 0;
        try (InputStream in = Files.newInputStream(file)) {
            while (n < HEADER) {
                int r = in.read(h, n, HEADER - n);
                if (r < 0) break;
                n += r;
            }
        } catch (IOException e) {
            return new BitSet(CHUNKS);
        }
        return present(h, n);
    }

    /** The region a file name (r.X.Z.mca) names, or null. */
    public static Region parseName(String name) {
        if (!name.startsWith("r.") || !name.endsWith(".mca")) return null;
        String[] f = name.substring(2, name.length() - 4).split("\\.");
        if (f.length != 2) return null;
        try {
            return new Region(Integer.parseInt(f[0]), Integer.parseInt(f[1]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The region files in a folder, in ORDER (nothing if it doesn't exist). */
    public static List<Region> list(Path folder) throws IOException {
        List<Region> out = new ArrayList<>();
        if (!Files.isDirectory(folder)) return out;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(folder, "r.*.mca")) {
            for (Path p : ds) {
                Region r = parseName(p.getFileName().toString());
                if (r != null) out.add(r);
            }
        }
        out.sort(ORDER);
        return out;
    }

    /** Where a run saved at region r resumes in a (sorted) list: r's place, or the first region after it in ORDER. */
    public static int resumeIndex(List<Region> sorted, Region r) {
        if (r == null) return 0;
        int lo = 0, hi = sorted.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (ORDER.compare(sorted.get(mid), r) < 0) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    /** The next chunk to paint in a region at or after index from: on disk and not painted (CHUNKS if none). */
    public static int next(Region r, BitSet present, int from, LongPredicate painted) {
        for (int i = present.nextSetBit(Math.max(0, from)); i >= 0 && i < CHUNKS; i = present.nextSetBit(i + 1))
            if (!painted.test(pack(r.chunkX(i), r.chunkZ(i)))) return i;
        return CHUNKS;
    }

    /** ChunkPos.pack's layout (x in the low 32 bits, z in the high). */
    public static long pack(int x, int z) {
        return x & 0xFFFFFFFFL | (z & 0xFFFFFFFFL) << 32;
    }

    public static int unpackX(long k) {
        return (int) k;
    }

    public static int unpackZ(long k) {
        return (int) (k >>> 32);
    }

    public enum Mode {
        /** The chunk itself isn't fully generated: loading it would generate it. */
        SKIP_PARTIAL,
        /** A neighbour isn't on disk far enough for the chunk to load without generating (a neighbour's light). */
        SKIP_EDGE,
        /** It could be loaded alone (its neighbours unloaded), but not with its neighbours (PaintAll skips these too). */
        ALONE,
        /** Load it with its 8 neighbours at full (they and their own neighbours are all on disk far enough). */
        WITH_NEIGHBOURS
    }

    /**
     * How (whether) a chunk can be loaded to full without any world generation, from the statuses saved on disk round
     * it: status(dx, dz) for |dx|, |dz| <= 2 is the status's index (-1 absent). Loading a full chunk from disk without
     * generating needs its 8 neighbours at initialize_light or later (vanilla's loading pyramid: the light step); its
     * neighbours loaded to full too need theirs, so the 5 x 5 round it.
     */
    public static Mode decide(IntBinaryOperator status, int full, int initLight) {
        if (status.applyAsInt(0, 0) < full) return Mode.SKIP_PARTIAL;
        boolean nearFull = true;
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++) {
                int s = status.applyAsInt(dx, dz);
                if (s < initLight) return Mode.SKIP_EDGE;
                if (s < full) nearFull = false;
            }
        if (!nearFull) return Mode.ALONE;
        for (int dx = -2; dx <= 2; dx++)
            for (int dz = -2; dz <= 2; dz++)
                if ((Math.abs(dx) == 2 || Math.abs(dz) == 2) && status.applyAsInt(dx, dz) < initLight) return Mode.ALONE;
        return Mode.WITH_NEIGHBOURS;
    }
}
