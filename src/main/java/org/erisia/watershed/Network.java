package org.erisia.watershed;

import org.erisia.watershed.core.Lines;
import org.erisia.watershed.core.NetCells;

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
 * The river network as Compute writes it (WSH2; WSH1 from tools/hydro/export.py still loads): channel segments, lake cells with their
 * level; indexed by chunk.
 */
public final class Network {
    /** A channel segment; y is its bed level and g the ground's top there at compute time (WSH2; NaN from a WSH1 file). */
    public record Segment(float x1, float z1, float x2, float z2, float width, float q, float y, float g) {   // (made on demand from the packed arrays)
        /** Distance from (x, z) to the segment. */
        double distance(double x, double z) {
            double dx = x2 - x1, dz = z2 - z1, t = Lines.along(x - x1, z - z1, dx, dz);
            double px = x1 + t * dx - x, pz = z1 + t * dz - z;
            return Math.sqrt(px * px + pz * pz);
        }

        /** Does it have a bed to paint (known levels, and not a spring's marker, whose width is negative)? */
        boolean hasBed() {
            return width >= 0 && !Float.isNaN(y);
        }

        /** How far from its line a column's middle still belongs to its bed. */
        double reach() {
            return Math.max(0.75, width / 2);
        }
    }

    public final int half, cell;
    /** Segments packed (STRIDE floats each: x1 z1 x2 z2 w q y g), and a chunk index into them: sorted chunk keys, offsets, segment numbers (a map of
     *  lists of records cost ~100 MB at 700k segments). */
    float[] seg = new float[0];
    long[] chunkKeys = new long[0];
    int[] chunkStart = new int[0], chunkSegs = new int[0];
    /** Lake cells: sorted cell keys (cx, cz packed) and their levels (arrays: a map of boxed values took ~100 MB). */
    long[] lakeKeys = new long[0];
    /** Wetland cells (small or shallow undrained basins), sorted keys. */
    long[] marshKeys = new long[0];
    float[] lakeLevels = new float[0];
    public int segmentCount;
    static final int STRIDE = 8;

    Network(int half, int cell) {
        this.half = half;
        this.cell = cell;
    }

    public static Network load(Path p) throws IOException {
        byte[] all = Files.readAllBytes(p);
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        byte[] magic = new byte[4];
        b.get(magic);
        String mg = new String(magic);
        if (!mg.equals("WSH1") && !mg.equals("WSH2")) throw new IOException("not a WSH1/WSH2 network: " + p);
        int in = mg.equals("WSH2") ? 8 : 6;
        Network n = new Network(b.getInt(), b.getInt());
        int ns = b.getInt();
        n.segmentCount = ns;
        n.seg = new float[ns * STRIDE];
        java.nio.FloatBuffer fb = b.asFloatBuffer();
        for (int i = 0; i < ns; i++) {
            fb.get(n.seg, i * STRIDE, in);
            if (in < STRIDE) n.seg[i * STRIDE + 6] = n.seg[i * STRIDE + 7] = Float.NaN;
        }
        b.position(b.position() + ns * in * 4);
        // (chunk, segment) pairs as longs (chunk key's bits can't fit with the index: two passes, count then fill)
        it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap count = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        for (int pass = 0; pass < 2; pass++) {
            if (pass == 1) {
                n.chunkKeys = count.keySet().toLongArray();
                java.util.Arrays.sort(n.chunkKeys);
                n.chunkStart = new int[n.chunkKeys.length + 1];
                for (int i = 0; i < n.chunkKeys.length; i++) n.chunkStart[i + 1] = n.chunkStart[i] + count.get(n.chunkKeys[i]);
                n.chunkSegs = new int[n.chunkStart[n.chunkKeys.length]];
                count.clear();
            }
            for (int i = 0; i < ns; i++) {
                int o = STRIDE * i;
                float x1 = n.seg[o], z1 = n.seg[o + 1], x2 = n.seg[o + 2], z2 = n.seg[o + 3], w = n.seg[o + 4];
                double r = w / 2 + 1;
                int c0 = (int) Math.floor(Math.min(x1, x2) - r) >> 4, c1 = (int) Math.floor(Math.max(x1, x2) + r) >> 4;
                int d0 = (int) Math.floor(Math.min(z1, z2) - r) >> 4, d1 = (int) Math.floor(Math.max(z1, z2) + r) >> 4;
                for (int cx = c0; cx <= c1; cx++)
                    for (int cz = d0; cz <= d1; cz++) {
                        long k = NetCells.key(cx, cz);
                        if (pass == 0) count.addTo(k, 1);
                        else {
                            int at = java.util.Arrays.binarySearch(n.chunkKeys, k);
                            n.chunkSegs[n.chunkStart[at] + count.addTo(k, 1)] = i;
                        }
                    }
            }
        }
        int nl = b.getInt();
        long[] keys = new long[nl];
        float[] lv = new float[nl];
        Integer[] order = new Integer[nl];
        for (int i = 0; i < nl; i++) {
            keys[i] = NetCells.key(b.getInt(), b.getInt());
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
        int nc = b.getInt();   // (circles round logout spots, x z r, in files from before 2026-12-30: skipped)
        b.position(b.position() + 12 * nc);
        if (b.remaining() >= 4) {
            int nm = b.getInt();
            n.marshKeys = new long[nm];
            for (int i = 0; i < nm; i++) n.marshKeys[i] = NetCells.key(b.getInt(), b.getInt());
            java.util.Arrays.sort(n.marshKeys);
        }
        return n;
    }

    /** The segments touching chunk (cx, cz). */
    public List<Segment> segmentsIn(int cx, int cz) {
        int at = java.util.Arrays.binarySearch(chunkKeys, NetCells.key(cx, cz));
        if (at < 0) return List.of();
        List<Segment> out = new ArrayList<>(chunkStart[at + 1] - chunkStart[at]);
        for (int j = chunkStart[at]; j < chunkStart[at + 1]; j++) {
            int i = chunkSegs[j] * STRIDE;
            out.add(new Segment(seg[i], seg[i + 1], seg[i + 2], seg[i + 3], seg[i + 4], seg[i + 5], seg[i + 6], seg[i + 7]));
        }
        return out;
    }

    /** The lake level over block column (x, z), or NaN. */
    public float lakeLevel(int x, int z) {
        int cx = Math.floorDiv(x + half, cell), cz = Math.floorDiv(z + half, cell);
        int i = java.util.Arrays.binarySearch(lakeKeys, NetCells.key(cx, cz));
        return i < 0 ? Float.NaN : lakeLevels[i];
    }

    public boolean marsh(int x, int z) {
        int cx = Math.floorDiv(x + half, cell), cz = Math.floorDiv(z + half, cell);
        return java.util.Arrays.binarySearch(marshKeys, NetCells.key(cx, cz)) >= 0;
    }
}
