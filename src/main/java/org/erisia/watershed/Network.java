package org.erisia.watershed;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The river network as tools/hydro/export.py writes it (WSH1, prototype): channel segments, lake cells with their
 * level, exclusion circles; indexed by chunk.
 */
public final class Network {
    public record Segment(float x1, float z1, float x2, float z2, float width, float q) {   // (~200k: tens of MB at most)
        /** Distance from (x, z) to the segment. */
        double distance(double x, double z) {
            double dx = x2 - x1, dz = z2 - z1, l2 = dx * dx + dz * dz;
            double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((x - x1) * dx + (z - z1) * dz) / l2));
            double px = x1 + t * dx - x, pz = z1 + t * dz - z;
            return Math.sqrt(px * px + pz * pz);
        }
    }

    public record Circle(float x, float z, float r) {
    }

    public final int half, cell;
    public final Map<Long, List<Segment>> segments = new HashMap<>();
    /** Lake cells: sorted cell keys (cx, cz packed) and their levels (arrays: a map of boxed values took ~100 MB). */
    long[] lakeKeys = new long[0];
    float[] lakeLevels = new float[0];
    public final List<Circle> exclusions = new ArrayList<>();
    public int segmentCount;

    static long key(int a, int b) {
        return ((long) a << 32) | (b & 0xFFFFFFFFL);
    }

    Network(int half, int cell) {
        this.half = half;
        this.cell = cell;
    }

    public static Network load(Path p) throws IOException {
        byte[] all = Files.readAllBytes(p);
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        byte[] magic = new byte[4];
        b.get(magic);
        if (!new String(magic).equals("WSH1")) throw new IOException("not a WSH1 network: " + p);
        Network n = new Network(b.getInt(), b.getInt());
        int ns = b.getInt();
        n.segmentCount = ns;
        for (int i = 0; i < ns; i++) {
            Segment s = new Segment(b.getFloat(), b.getFloat(), b.getFloat(), b.getFloat(), b.getFloat(), b.getFloat());
            double r = s.width() / 2 + 1;
            int c0 = (int) Math.floor(Math.min(s.x1(), s.x2()) - r) >> 4, c1 = (int) Math.floor(Math.max(s.x1(), s.x2()) + r) >> 4;
            int d0 = (int) Math.floor(Math.min(s.z1(), s.z2()) - r) >> 4, d1 = (int) Math.floor(Math.max(s.z1(), s.z2()) + r) >> 4;
            for (int cx = c0; cx <= c1; cx++)
                for (int cz = d0; cz <= d1; cz++) n.segments.computeIfAbsent(key(cx, cz), k -> new ArrayList<>(2)).add(s);
        }
        int nl = b.getInt();
        long[] keys = new long[nl];
        float[] lv = new float[nl];
        Integer[] order = new Integer[nl];
        for (int i = 0; i < nl; i++) {
            keys[i] = key(b.getInt(), b.getInt());
            lv[i] = b.getFloat();
            order[i] = i;
        }
        java.util.Arrays.sort(order, (p1, p2) -> Long.compare(keys[p1], keys[p2]));
        n.lakeKeys = new long[nl];
        n.lakeLevels = new float[nl];
        for (int i = 0; i < nl; i++) {
            n.lakeKeys[i] = keys[order[i]];
            n.lakeLevels[i] = lv[order[i]];
        }
        int ne = b.getInt();
        for (int i = 0; i < ne; i++) n.exclusions.add(new Circle(b.getFloat(), b.getFloat(), b.getFloat()));
        return n;
    }

    /** The lake level over block column (x, z), or NaN. */
    public float lakeLevel(int x, int z) {
        int cx = Math.floorDiv(x + half, cell), cz = Math.floorDiv(z + half, cell);
        int i = java.util.Arrays.binarySearch(lakeKeys, key(cx, cz));
        return i < 0 ? Float.NaN : lakeLevels[i];
    }

    public boolean excluded(double x, double z) {
        for (Circle c : exclusions) if ((x - c.x()) * (x - c.x()) + (z - c.z()) * (z - c.z()) <= c.r() * c.r()) return true;
        return false;
    }
}
