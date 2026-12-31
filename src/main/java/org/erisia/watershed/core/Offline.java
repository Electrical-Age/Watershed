package org.erisia.watershed.core;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The pipeline offline, on tools/hydro/extract.py's arrays (for tests and comparison with the Python tools):
 * {@code java -cp watershed/build/classes/java/main org.erisia.watershed.core.Offline DIR CLIMATE.tsv OUT [REGEN_PLAN]}.
 * DIR has ground/surf/floor/biome.npy, biomes.json and (for tracing) blockh.npy; CLIMATE.tsv has per biome name
 * "name temperature downfall precipitation(0/1)". Writes OUT/{runoff,filled,q}.npy, OUT/lakes.txt stats and
 * OUT/traced.bin (segments as Trace.java wrote them, for export.py --segs-in).
 */
public final class Offline {
    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]), out = Path.of(a[2]);
        Files.createDirectories(out);
        String meta = Files.readString(dir.resolve("biomes.json"));
        int half = Integer.parseInt(meta.replaceAll("(?s).*\"half\":\\s*(\\d+).*", "$1"));
        List<String> names = new ArrayList<>();
        var m = java.util.regex.Pattern.compile("\"([a-z0-9_.\\-]+:[a-z0-9_./\\-]+)\"").matcher(meta.substring(meta.indexOf("\"biomes\"")));
        while (m.find()) names.add(m.group(1));
        long t0 = System.currentTimeMillis();
        Cells c = new Cells(half);
        ShortBuffer3 g = shorts(dir.resolve("ground.npy")), s = shorts(dir.resolve("surf.npy")), f = shorts(dir.resolve("floor.npy")), b = shorts(dir.resolve("biome.npy"));
        for (String nm : names) c.biomeId(nm);
        for (int i = 0; i < c.n * c.n; i++) {
            c.ground[i] = g.get(i);
            c.surf[i] = s.get(i);
            c.floor[i] = f.get(i);
            c.biome[i] = b.get(i);
        }
        java.util.Map<String, float[]> tsv = new java.util.HashMap<>();
        for (String l : Files.readAllLines(Path.of(a[1]))) {
            String[] p = l.trim().split("\\s+");
            if (p.length >= 4) tsv.put(p[0], new float[]{Float.parseFloat(p[1]), Float.parseFloat(p[2]), Float.parseFloat(p[3])});
        }
        Climate.BiomeClimate[] table = new Climate.BiomeClimate[names.size()];
        boolean[] watery = new boolean[names.size()];
        for (int i = 0; i < names.size(); i++) {
            float[] v = tsv.getOrDefault(names.get(i), new float[]{0.8f, 0.4f, 1});
            String nm = names.get(i);
            table[i] = new Climate.BiomeClimate(v[0], v[1] * (v[2] > 0 ? 1 : 0.15f), nm.contains("ocean"));
            watery[i] = nm.contains("ocean") || nm.contains("river") || nm.contains("beach");
        }
        Set<Long> rift = null;
        if (a.length > 3 && Files.exists(Path.of(a[3]))) {
            rift = new HashSet<>();
            for (String l : Files.readAllLines(Path.of(a[3]))) {
                if (l.startsWith("#") || l.isBlank()) continue;
                String[] p = l.trim().split("\\s+");
                rift.add(NetCells.key(Integer.parseInt(p[0]), Integer.parseInt(p[1])));
            }
        }
        NetCells.streams = Float.parseFloat(System.getProperty("watershed.streams", Float.toString(NetCells.streams)));
        Hydro.rainfall = Double.parseDouble(System.getProperty("watershed.rainfall", Double.toString(Hydro.rainfall)));
        NetCells.minSpring = Integer.getInteger("watershed.minSpring", NetCells.minSpring);
        Result r = run(c, table, watery, rift, 20261021L, msg -> System.err.println(msg));
        long t1 = System.currentTimeMillis();
        System.err.printf("pipeline %d ms%n", t1 - t0);
        Npy.write(out.resolve("runoff.npy"), c.n, r.climate.runoff);
        Npy.write(out.resolve("filled.npy"), c.n, r.routing.filled);
        Npy.write(out.resolve("q.npy"), c.n, r.routing.q);
        Npy.write(out.resolve("height.npy"), c.n, r.prep.height);
        writeChains(out.resolve("chains.bin"), r.net, r.routing.q, half);
        if (Files.exists(dir.resolve("blockh.npy"))) {
            java.nio.ShortBuffer H = shortsRaw(dir.resolve("blockh.npy"));
            int N = 2 * half;
            Tracer.Heights hs = (x, z) -> {
                int ax = x + half, az = z + half;
                if (ax < 0 || az < 0 || ax >= N || az >= N) return Integer.MIN_VALUE;
                short v = H.get(az * N + ax);
                return v == Short.MIN_VALUE ? Integer.MIN_VALUE : v;
            };
            List<float[]> segs = java.util.Collections.synchronizedList(new ArrayList<>());
            AtomicInteger pieces = new AtomicInteger();
            double[] seam = new double[4];
            ExecutorService ex = Executors.newFixedThreadPool(Math.max(1, Runtime.getRuntime().availableProcessors() - 4));
            for (int ci = 0; ci < r.net.chains.size(); ci++) {
                int[] ch = r.net.chains.get(ci);
                float[] w = r.net.widths.get(ci);
                boolean spring = r.net.springs.get(ci);
                ex.submit(() -> {
                    int[] pins = Tracer.pins(ch.length);
                    float[] prev = null;
                    for (int k = 0; k + 1 < pins.length; k++) {
                        float[] sg = Tracer.trace(ch, w, pins, k, c.n, half, hs, spring);
                        segs.add(sg);
                        pieces.incrementAndGet();
                        if (prev != null && prev.length >= 6 && sg.length >= 6) {   // (seam check at the pin)
                            int e = prev.length - 6;
                            double gap = Math.hypot(prev[e + 2] - sg[0], prev[e + 3] - sg[1]);
                            double ax = prev[e + 2] - prev[e], az = prev[e + 3] - prev[e + 1], bx = sg[2] - sg[0], bz = sg[3] - sg[1];
                            double cos = (ax * bx + az * bz) / Math.max(1e-9, Math.hypot(ax, az) * Math.hypot(bx, bz));
                            double deg = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, cos))));
                            synchronized (seam) {
                                seam[0]++;
                                if (gap > 0.01) seam[1]++;
                                if (deg > 20) seam[2]++;
                                seam[3] += deg;
                            }
                        }
                        prev = sg;
                    }
                });
            }
            ex.shutdown();
            ex.awaitTermination(1, TimeUnit.DAYS);
            int total = 0;
            for (float[] sg : segs) total += sg.length;
            ByteBuffer ob = ByteBuffer.allocate(total * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (float[] sg : segs) for (float v : sg) if (sg.length > 0) ob.putFloat(v);
            Files.write(out.resolve("traced.bin"), ob.array());
            System.err.printf("traced %d pieces of %d chains in %d ms: %d segments%n", pieces.get(), r.net.chains.size(),
                System.currentTimeMillis() - t1, total / 6);
            System.err.printf("seams: %d pins, %d with a gap, %d turning over 20 deg, mean turn %.1f deg%n", (int) seam[0], (int) seam[1],
                (int) seam[2], seam[3] / Math.max(1, seam[0]));
        }
    }

    /** The chains as straight segments between cell centres, in network.bin's layout (WSH1; for tools/hydro/density.py). */
    static void writeChains(Path p, NetCells net, float[] q, int half) throws IOException {
        int ns = 0;
        for (int[] ch : net.chains) ns += ch.length - 1;
        ByteBuffer ob = ByteBuffer.allocate(16 + ns * 24).order(ByteOrder.LITTLE_ENDIAN);
        ob.put(new byte[]{'W', 'S', 'H', '1'}).putInt(half).putInt(Cells.CELL).putInt(ns);
        for (int ci = 0; ci < net.chains.size(); ci++) {
            int[] ch = net.chains.get(ci);
            float[] w = net.widths.get(ci);
            for (int k = 0; k + 1 < ch.length; k++) {
                int a = ch[k], b = ch[k + 1];
                ob.putFloat((a % net.n) * Cells.CELL - half + 2f).putFloat((a / net.n) * Cells.CELL - half + 2f)
                    .putFloat((b % net.n) * Cells.CELL - half + 2f).putFloat((b / net.n) * Cells.CELL - half + 2f)
                    .putFloat(w[k]).putFloat(q[a]);
            }
        }
        Files.write(p, ob.array());
    }

    public record Result(Climate climate, Prep prep, Routing routing, Basins basins, NetCells net) {
    }

    /** The cell pipeline: climate, prep, routing, swallow holes, routing again, basins, classification. */
    public static Result run(Cells c, Climate.BiomeClimate[] table, boolean[] watery, Set<Long> rift, long seed,
                             java.util.function.Consumer<String> log) {
        return run(c, table, watery, rift, seed, null, 0, log);
    }

    /** ... with the cells of raise (a structure's; null: none) as so many blocks higher ground, where that changes no lake (Raise). */
    public static Result run(Cells c, Climate.BiomeClimate[] table, boolean[] watery, Set<Long> rift, long seed, boolean[] raise, int by,
                             java.util.function.Consumer<String> log) {
        long t = System.currentTimeMillis();
        Climate cl = new Climate(c, table, seed);
        log.accept("climate " + (System.currentTimeMillis() - t) + " ms");
        t = System.currentTimeMillis();
        Pass a;
        if (raise == null) a = pass(c, watery, rift, cl.runoff);
        else {
            Raise.Result u = Raise.apply(c, raise, by, () -> pass(c, watery, rift, cl.runoff));
            a = u.pass();
            log.accept("structures: " + u.raised() + " cells raised " + by + ", " + u.back() + " not (they'd change a lake), " + u.left() + " lakes still changed");
        }
        Prep p = a.prep();
        Routing r = a.routing();
        Basins b = a.basins();
        log.accept("routing " + (System.currentTimeMillis() - t) + " ms, " + a.holes() + " swallow holes, " + b.count + " basins");
        t = System.currentTimeMillis();
        NetCells net = NetCells.classify(c, p, r, b, frozen(c, table));
        log.accept("classify " + (System.currentTimeMillis() - t) + " ms: " + net.lakeKeys.length + " lake cells, " + net.marshKeys.length
            + " marsh cells, " + net.chains.size() + " chains");
        return new Result(cl, p, r, b, net);
    }

    /** The cells' present heights prepared and routed, the pits drained (holes: how many) and routed again. */
    public record Pass(Prep prep, Routing routing, Basins basins, int holes) {
    }

    static Pass pass(Cells c, boolean[] watery, Set<Long> rift, float[] runoff) {
        Prep p = new Prep(c, watery, rift);
        Routing r = new Routing(p.height, p.outlet, runoff, c.n, c.n, Cells.CELL, Hydro.magnify());
        Basins b = new Basins(p.height, r.filled, p.outlet, c.n);
        int holes = b.swallowHoles(p.height, p.outlet);
        if (holes > 0) {
            r = null;   // (on the whole map either is most of a gigabyte)
            b = null;
            r = new Routing(p.height, p.outlet, runoff, c.n, c.n, Cells.CELL, Hydro.magnify());
            b = new Basins(p.height, r.filled, p.outlet, c.n);
        }
        return new Pass(p, r, b, holes);
    }

    /**
     * Cells cold enough for snow: the biome's temperature lowered with height as vanilla does above sea level + 17
     * (0.05 per 40 blocks; without its noise), under 0.15. Terralith's rocky mountains and peaks have patchy snow from
     * their surface rules at every height (tools/hydro/snowline.py), which no temperature rule separates: there
     * streams run, and the bed clears the snow over it.
     */
    static boolean[] frozen(Cells c, Climate.BiomeClimate[] table) {
        boolean[] f = new boolean[c.n * c.n];
        for (int i = 0; i < f.length; i++) {
            if (!c.valid(i) || c.biome[i] < 0 || c.biome[i] >= table.length || table[c.biome[i]] == null) continue;
            double t = table[c.biome[i]].temperature() - Math.max(0, c.ground[i] - 80) * 0.05 / 40;
            f[i] = t < 0.15;
        }
        return f;
    }

    interface ShortBuffer3 {
        short get(int i);
    }

    static ShortBuffer3 shorts(Path p) throws IOException {
        java.nio.ShortBuffer sb = shortsRaw(p);
        return sb::get;
    }

    static java.nio.ShortBuffer shortsRaw(Path p) throws IOException {
        try (FileChannel ch = FileChannel.open(p)) {
            ByteBuffer hdr = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            ch.read(hdr, 0);
            int major = hdr.get(6);
            int hlen = major == 1 ? hdr.getShort(8) & 0xFFFF : hdr.getInt(8);
            int start = (major == 1 ? 10 : 12) + hlen;
            MappedByteBuffer mb = ch.map(FileChannel.MapMode.READ_ONLY, start, ch.size() - start);
            return mb.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        }
    }

    public static final class Npy {
        public static void writeShorts(Path p, int n, short[] f) throws IOException {
            String h = "{'descr': '<i2', 'fortran_order': False, 'shape': (" + n + ", " + n + "), }";
            int pad = 16 - (10 + h.length() + 1) % 16;
            h = h + " ".repeat(pad % 16) + "\n";
            try (DataOutputStream o = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(p), 1 << 20))) {
                o.write(new byte[]{(byte) 0x93, 'N', 'U', 'M', 'P', 'Y', 1, 0});
                o.write(h.length() & 0xFF);
                o.write(h.length() >> 8);
                o.writeBytes(h);
                ByteBuffer bb = ByteBuffer.allocate(2 * 4096).order(ByteOrder.LITTLE_ENDIAN);
                for (short v : f) {
                    bb.putShort(v);
                    if (!bb.hasRemaining()) {
                        o.write(bb.array(), 0, bb.position());
                        bb.clear();
                    }
                }
                o.write(bb.array(), 0, bb.position());
            }
        }

        public static void write(Path p, int n, float[] f) throws IOException {
            String h = "{'descr': '<f4', 'fortran_order': False, 'shape': (" + n + ", " + n + "), }";
            int pad = 16 - (10 + h.length() + 1) % 16;
            h = h + " ".repeat(pad % 16) + "\n";
            try (DataOutputStream o = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(p), 1 << 20))) {
                o.write(new byte[]{(byte) 0x93, 'N', 'U', 'M', 'P', 'Y', 1, 0});
                o.write(h.length() & 0xFF);
                o.write(h.length() >> 8);
                o.writeBytes(h);
                ByteBuffer bb = ByteBuffer.allocate(4 * 4096).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < f.length; i++) {
                    bb.putFloat(f[i]);
                    if (!bb.hasRemaining()) {
                        o.write(bb.array(), 0, bb.position());
                        bb.clear();
                    }
                }
                o.write(bb.array(), 0, bb.position());
            }
        }
    }
}
