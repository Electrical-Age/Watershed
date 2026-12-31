package org.erisia.watershed.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The lakes as a water balance (notes/hydro/STEP4-PLAN.md): what the compute knows about each lake that the painter
 * alone didn't keep. Per lake:
 * <ul>
 *   <li>its bed and spill level and a stage table (area per {@link #STEP} blocks of stage from the bed up to the spill,
 *       from the cells' ground heights): volume and area at any stage;</li>
 *   <li>where it drains: the next lake down its outflow, or the sea;</li>
 *   <li>its local catchment (the cells whose water reaches it before any other lake), as a mean inflow and a few
 *       quadrature points (centroid and ±1 sigma along its principal axes, runoff-weighted) for the rain cells;</li>
 *   <li>evaporation off its surface (Baughn: "don't forget a degree of evaporation") and its equilibrium stage under the
 *       long-run mean climate, which is what it's painted at (Baughn: initial level = equilibrium).</li>
 * </ul>
 * Units: blocks = metres, game seconds (a game day is 1200 s), flows in m³ per game second with the routing's rain
 * magnifier (a game day carries a real day's rain), so the water balance runs at the pace of the painted streams.
 * Saved as world/watershed/hydro.bin ("WSY1").
 */
public final class Hydro {
    public static final float STEP = 0.25f;
    public static final double CELL_AREA = Cells.CELL * Cells.CELL;
    /** Game seconds in a game year of game days (the routing's q is per this). */
    public static final double GAME_YEAR_S = 365.25 * 1200;
    /** The routing's rain magnifier at rainfall 1 (Offline.run). */
    public static final double MAGNIFY = 9.55;
    /** The rainfall knob (config, Baughn 2026-10-24): multiplies the rain, so the flows, beds and lakes, not the number
     *  of streams (NetCells.threshold divides it out). Set from the server config before a compute. */
    public static volatile double rainfall = 1.0;

    /** The rain magnifier with the rainfall knob. */
    public static double magnify() {
        return MAGNIFY * rainfall;
    }
    /** Weir: Q = WEIR_C x width x head^1.5, width from the lake's size. */
    public static final double WEIR_C = 1.7;

    /** One lake. down: index of the lake it drains into, -1 = sea or nowhere. area: m² at bed + k STEP. */
    public record Lake(int cx, int cz, float bed, float spill, int down, float[] area, double qLocal, double evap,
                       float[] pts, double tau) {
        /** Stage (block height) of storage v (m³): through the table; above the spill, straight walls. */
        public double stage(double v) {
            double acc = 0;
            for (int k = 0; k + 1 < area.length; k++) {
                double dv = 0.5 * (area[k] + area[k + 1]) * STEP;
                if (acc + dv >= v) {
                    // within this step: area grows linearly, solve the quadratic for the height
                    double a0 = area[k], a1 = area[k + 1], g = (a1 - a0) / STEP, rem = v - acc;
                    double h = Math.abs(g) < 1e-9 ? rem / Math.max(a0, 1e-9) : (-a0 + Math.sqrt(a0 * a0 + 2 * g * rem)) / g;
                    return bed + k * STEP + h;
                }
                acc += dv;
            }
            double top = bed + (area.length - 1) * STEP;
            return top + (v - acc) / Math.max(area[area.length - 1], 1e-9);
        }

        /** Storage (m³) at stage s. */
        public double volume(double s) {
            double h = s - bed;
            if (h <= 0) return 0;
            double acc = 0;
            for (int k = 0; k + 1 < area.length; k++) {
                if (h <= (k + 1) * STEP) {
                    double f = (h - k * STEP) / STEP, a = area[k] + (area[k + 1] - area[k]) * f;
                    return acc + 0.5 * (area[k] + a) * (h - k * STEP);
                }
                acc += 0.5 * (area[k] + area[k + 1]) * STEP;
            }
            return acc + (h - (area.length - 1) * STEP) * area[area.length - 1];
        }

        /** Surface area (m²) at stage s. */
        public double areaAt(double s) {
            double h = (s - bed) / STEP;
            if (h <= 0) return 0;
            int k = (int) h;
            if (k + 1 >= area.length) return area[area.length - 1];
            return area[k] + (area[k + 1] - area[k]) * (h - k);
        }

        public double spillVolume() {
            return volume(spill);
        }

        /** Outflow (m³/s) at stage s: a weir over the spill. */
        public double outflow(double s) {
            double head = s - spill;
            if (head <= 0) return 0;
            double width = Math.max(2, 0.1 * Math.sqrt(area[area.length - 1]));
            return WEIR_C * width * Math.pow(head, 1.5);
        }

        /** Evaporation (m³/s) at stage s. */
        public double evaporation(double s) {
            return evap * areaAt(s);
        }
    }

    public final int half;
    public final Lake[] lakes;
    /** Lake cells (sorted keys, NetCells.key) and their lake index: the painter's lake cells, by lake. */
    public final long[] cellKeys;
    public final int[] cellLake;
    /** Upstream before downstream. */
    public final int[] order;
    /** Long-run mean inflow (m³/s: local + upstream mean outflows) and the equilibrium stage, per lake. */
    public final double[] meanIn;
    public final float[] eqStage;
    /**
     * Seepage at the spill (m³/s): water leaving through the ground and the outlet's bed below the overflow, falling
     * linearly with depth to nothing at the bed. Without it a full lake only lost water to evaporation and stood still
     * for weeks of game time (Baughn wants a dry spell to show over several game days): sized so a lake would drain
     * most of its spill volume in SEEP_DAYS game days of no inflow, but at most half its surplus over evaporation, so
     * lakes that are full under the mean climate stay full.
     * 12 days (4 hours of play), Baughn 1588307789946556488: with 3, half of Incognito's lakes stood under half full half of
     * the time, as it rains on a lake's land only a tenth of the time.
     */
    public final double[] seep;
    public static final double SEEP_DAYS = 12;

    Hydro(int half, Lake[] lakes, long[] cellKeys, int[] cellLake) {
        this.half = half;
        this.lakes = lakes;
        this.cellKeys = cellKeys;
        this.cellLake = cellLake;
        this.order = topo(lakes);
        this.meanIn = new double[lakes.length];
        this.eqStage = new float[lakes.length];
        this.seep = new double[lakes.length];
        equilibrium();
    }

    /** The lake over cell (cx, cz), or -1. */
    public int lakeAtCell(int cx, int cz) {
        int i = Arrays.binarySearch(cellKeys, NetCells.key(cx, cz));
        return i < 0 ? -1 : cellLake[i];
    }

    static int[] topo(Lake[] lakes) {
        int n = lakes.length;
        int[] depth = new int[n];
        Arrays.fill(depth, -1);
        for (int i = 0; i < n; i++) {
            // depth = steps to the sea; upstream lakes are deeper
            int d = 0, j = i;
            while (j >= 0 && d <= n) {
                j = lakes[j].down;
                d++;
            }
            depth[i] = d;
        }
        Integer[] o = new Integer[n];
        for (int i = 0; i < n; i++) o[i] = i;
        Arrays.sort(o, (a, b) -> Integer.compare(depth[b], depth[a]));
        int[] out = new int[n];
        for (int i = 0; i < n; i++) out[i] = o[i];
        return out;
    }

    /** Equilibrium under the mean climate, upstream first: full and spilling if the inflow beats evaporation over the
     *  full lake, else the stage where evaporation takes it all (a terminal lake, smaller, or a dry bed). */
    void equilibrium() {
        double[] out = new double[lakes.length];
        for (int i : order) {
            Lake l = lakes[i];
            double in = l.qLocal;
            meanIn[i] += in;
            double qin = meanIn[i];
            double eFull = l.evaporation(l.spill);
            seep[i] = Math.min(0.5 * Math.max(0, qin - eFull), l.spillVolume() / (SEEP_DAYS * 1200 * LakeSim.SPEED));
            float s;
            if (qin > eFull + seep[i]) {
                // head where the weir passes the surplus
                double surplus = qin - eFull - seep[i], lo = 0, hi = 1;
                while (l.outflow(l.spill + hi) < surplus && hi < 64) hi *= 2;
                for (int it = 0; it < 40; it++) {
                    double mid = 0.5 * (lo + hi);
                    if (l.outflow(l.spill + mid) + l.evaporation(l.spill + mid) - eFull < surplus) lo = mid;
                    else hi = mid;
                }
                s = (float) (l.spill + hi);
                out[i] = l.outflow(s) + seep[i];
            } else {
                double lo = l.bed, hi = l.spill;
                for (int it = 0; it < 40; it++) {
                    double mid = 0.5 * (lo + hi);
                    if (l.evaporation(mid) + seepage(i, mid) < qin) lo = mid;
                    else hi = mid;
                }
                s = (float) lo;
                out[i] = seepage(i, s);
            }
            eqStage[i] = s;
            if (l.down >= 0) meanIn[l.down] += out[i];
        }
    }

    /** Seepage (m³/s) of lake i at stage s. */
    public double seepage(int i, double s) {
        Lake l = lakes[i];
        double f = (s - l.bed) / Math.max(0.25, l.spill - l.bed);
        return seep[i] * Math.max(0, Math.min(1, f));
    }

    // ---- building from the compute

    /**
     * From the routing and basins: lakes (the basins Basins.lake() calls lakes), their beds, spills, outlets, local
     * catchments and evaporation. climateRain, climateEvap: the coarse fields (mm/year), nc x nc of Climate.F cells.
     */
    /** Block-column ground heights (the y of the top ground block, as the routing's heights), by block index from the
     *  domain's corner; Short.MIN_VALUE where unknown. Stages are in the same units: water stands in blocks y <= stage. */
    public interface Columns {
        int get(int bx, int bz);
    }

    public static Hydro build(int n, int half, float[] h, Routing r, Basins b, float[] runoff, double[] climateRain,
                              double[] climateEvap, int nc) {
        return build(n, half, h, r, b, runoff, climateRain, climateEvap, nc, null);
    }

    /**
     * ... with the block columns (cols), the stage tables count real columns, 1 m² each, wet from a block above their
     * ground up (AdventurAgent: from the cells' smoothed lowest heights the area came out ~3x the water's blocks,
     * and the bed 1.5 blocks too low).
     */
    public static Hydro build(int n, int half, float[] h, Routing r, Basins b, float[] runoff, double[] climateRain,
                              double[] climateEvap, int nc, Columns cols) {
        int nn = n * n;
        int[] idx = new int[b.count + 1];
        Arrays.fill(idx, -1);
        int nl = 0;
        for (int id = 1; id <= b.count; id++) if (b.lake(id)) idx[id] = nl++;
        // the lake each cell's water reaches first (its own, for a lake basin's cells), -1: the sea or nowhere
        int[] sink = new int[nn];
        Arrays.fill(sink, -2);
        int[] path = new int[1024];
        for (int i = 0; i < nn; i++) {
            if (sink[i] != -2) continue;
            int len = 0, c = i, s;
            while (true) {
                if (sink[c] != -2) {
                    s = sink[c];
                    break;
                }
                int lab = b.label[c];
                if (lab > 0 && idx[lab] >= 0) {
                    s = idx[lab];
                    sink[c] = s;
                    break;
                }
                if (len == path.length) path = Arrays.copyOf(path, len * 2);
                path[len++] = c;
                int d = r.recv[c];
                if (d < 0 || d == c || Float.isNaN(h[c])) {
                    s = -1;
                    break;
                }
                c = d;
            }
            for (int k = 0; k < len; k++) sink[path[k]] = s;
        }
        // per lake: cells, bed, spill, exit (the basin cell whose receiver leaves the basin, by the largest q)
        float[] bed = new float[nl], spill = new float[nl];
        Arrays.fill(bed, Float.MAX_VALUE);
        Arrays.fill(spill, -Float.MAX_VALUE);
        int[] exit = new int[nl];
        Arrays.fill(exit, -1);
        int[] rep = new int[nl];
        Arrays.fill(rep, -1);
        int[] cnt = new int[nl];
        for (int i = 0; i < nn; i++) {
            int lab = b.label[i];
            if (lab <= 0 || idx[lab] < 0) continue;
            int L = idx[lab];
            cnt[L]++;
            if (h[i] < bed[L]) {
                bed[L] = h[i];
                rep[L] = i;
            }
            spill[L] = Math.max(spill[L], r.filled[i]);
            int d = r.recv[i];
            boolean leaves = d < 0 || b.label[d] != lab;
            if (leaves && (exit[L] < 0 || r.q[i] > r.q[exit[L]])) exit[L] = i;
        }
        int[] down = new int[nl];
        for (int L = 0; L < nl; L++) {
            int e = exit[L];
            int d = e < 0 ? -1 : r.recv[e];
            down[L] = d < 0 ? -1 : sink[d];
            if (down[L] == L) down[L] = -1;
        }
        // stage tables: from the block columns if given (1 m² each), else the cells (16 m² each)
        if (cols != null) {
            Arrays.fill(bed, Float.MAX_VALUE);
            for (int i = 0; i < nn; i++) {
                int lab = b.label[i];
                if (lab <= 0 || idx[lab] < 0) continue;
                int L = idx[lab], cx = i % n, cz = i / n;
                for (int dz = 0; dz < Cells.CELL; dz++)
                    for (int dx = 0; dx < Cells.CELL; dx++) {
                        int v = cols.get(cx * Cells.CELL + dx, cz * Cells.CELL + dz);
                        if (v != Short.MIN_VALUE && v + 1 < bed[L]) bed[L] = v + 1;
                    }
                if (bed[L] == Float.MAX_VALUE) bed[L] = h[i];
            }
            for (int L = 0; L < nl; L++) bed[L] = Math.min(bed[L], spill[L] - STEP);
        }
        List<float[]> areas = new ArrayList<>();
        int[][] hist = new int[nl][];
        for (int L = 0; L < nl; L++) hist[L] = new int[Math.max(2, (int) Math.ceil((spill[L] - bed[L]) / STEP) + 1)];
        for (int i = 0; i < nn; i++) {
            int lab = b.label[i];
            if (lab <= 0 || idx[lab] < 0) continue;
            int L = idx[lab];
            if (cols == null) {
                int k = (int) Math.ceil((h[i] - bed[L]) / STEP);   // (the cell is wet from stage bed + k STEP up)
                hist[L][Math.max(0, Math.min(hist[L].length - 1, k))] += (int) CELL_AREA;
                continue;
            }
            int cx = i % n, cz = i / n;
            for (int dz = 0; dz < Cells.CELL; dz++)
                for (int dx = 0; dx < Cells.CELL; dx++) {
                    int v = cols.get(cx * Cells.CELL + dx, cz * Cells.CELL + dz);
                    double g = (v == Short.MIN_VALUE ? h[i] : v) + 1;   // (heights are the ground block's y: wet from a block above it)
                    if (g >= spill[L] + STEP) continue;   // (above the spill: never wet)
                    int k = (int) Math.ceil((g - bed[L]) / STEP);
                    hist[L][Math.max(0, Math.min(hist[L].length - 1, k))]++;
                }
        }
        for (int L = 0; L < nl; L++) {
            float[] a = new float[hist[L].length];
            int acc = 0;
            for (int k = 0; k < a.length; k++) {
                acc += hist[L][k];
                a[k] = (float) Math.max(1, acc);
            }
            areas.add(a);
        }
        // local catchments: mean inflow and runoff-weighted moments (block coordinates)
        double toFlow = magnify() * CELL_AREA / GAME_YEAR_S;   // (m/year over a cell -> m³ per game second)
        double[] q = new double[nl], sw = new double[nl], sx = new double[nl], sz = new double[nl], sxx = new double[nl],
            szz = new double[nl], sxz = new double[nl];
        int F = Climate.F;
        for (int i = 0; i < nn; i++) {
            int L = sink[i];
            if (L < 0 || Float.isNaN(h[i])) continue;
            int cx = i % n, cz = i / n;
            int lab = b.label[i];
            double w;
            if (lab > 0 && idx[lab] == L) w = climateRain[Math.min(nc - 1, cz / F) * nc + Math.min(nc - 1, cx / F)] / 1000.0;   // (on the lake: all the rain; evaporation apart)
            else w = runoff[i];
            if (w <= 0) continue;
            double x = cx * Cells.CELL - half + 2, z = cz * Cells.CELL - half + 2;
            q[L] += w * toFlow;
            sw[L] += w;
            sx[L] += w * x;
            sz[L] += w * z;
            sxx[L] += w * x * x;
            szz[L] += w * z * z;
            sxz[L] += w * x * z;
        }
        Lake[] lakes = new Lake[nl];
        for (int L = 0; L < nl; L++) {
            int ri = rep[L];
            int cx = ri % n, cz = ri / n;
            float[] pts;
            double catchArea = sw[L] > 0 ? 0 : 0;
            if (sw[L] > 0) {
                double mx = sx[L] / sw[L], mz = sz[L] / sw[L];
                double vxx = Math.max(0, sxx[L] / sw[L] - mx * mx), vzz = Math.max(0, szz[L] / sw[L] - mz * mz), vxz = sxz[L] / sw[L] - mx * mz;
                // principal axes of the 2x2 covariance
                double tr = vxx + vzz, det = vxx * vzz - vxz * vxz, disc = Math.sqrt(Math.max(0, tr * tr / 4 - det));
                double l1 = tr / 2 + disc, l2 = Math.max(0, tr / 2 - disc);
                double ax = Math.abs(vxz) > 1e-9 ? l1 - vzz : 1, az = Math.abs(vxz) > 1e-9 ? vxz : 0;
                if (Math.abs(vxz) <= 1e-9 && vzz > vxx) {
                    ax = 0;
                    az = 1;
                }
                double am = Math.hypot(ax, az);
                ax /= am;
                az /= am;
                double s1 = Math.sqrt(l1), s2 = Math.sqrt(l2);
                pts = new float[]{
                    (float) mx, (float) mz, 0.4f,
                    (float) (mx + ax * s1), (float) (mz + az * s1), 0.15f,
                    (float) (mx - ax * s1), (float) (mz - az * s1), 0.15f,
                    (float) (mx - az * s2), (float) (mz + ax * s2), 0.15f,
                    (float) (mx + az * s2), (float) (mz - ax * s2), 0.15f};
                catchArea = 4 * Math.PI * Math.max(1, s1 * s2);
            } else {
                double x = cx * Cells.CELL - half + 2, z = cz * Cells.CELL - half + 2;
                pts = new float[]{(float) x, (float) z, 1f};
            }
            int ci = Math.min(nc - 1, cz / F) * nc + Math.min(nc - 1, cx / F);
            double evap = climateEvap[ci] / 1000.0 * magnify() / GAME_YEAR_S;   // m per game second
            // the catchment's lag (a linear reservoir), compressed like the rain: ~1 game minute per 100 m of catchment
            double tau = Math.max(60, Math.min(1800, Math.sqrt(catchArea) * 0.6));
            lakes[L] = new Lake(cx, cz, bed[L], spill[L], down[L], areas.get(L), q[L], evap, pts, tau);
        }
        // lake cells for the runtime: the painter's (deeper than 0.6) and the shallow fringe alike
        int nk = 0;
        for (int i = 0; i < nn; i++) if (b.label[i] > 0 && idx[b.label[i]] >= 0) nk++;
        long[] keys = new long[nk];
        int[] lk = new int[nk];
        int k = 0;
        for (int i = 0; i < nn; i++)
            if (b.label[i] > 0 && idx[b.label[i]] >= 0) {
                keys[k] = NetCells.key(i % n, i / n);
                lk[k++] = idx[b.label[i]];
            }
        Integer[] o = new Integer[nk];
        for (int i = 0; i < nk; i++) o[i] = i;
        Arrays.sort(o, (x, y) -> Long.compare(keys[x], keys[y]));
        long[] sk = new long[nk];
        int[] sl = new int[nk];
        for (int i = 0; i < nk; i++) {
            sk[i] = keys[o[i]];
            sl[i] = lk[o[i]];
        }
        return new Hydro(half, lakes, sk, sl);
    }

    // ---- file

    public void save(Path p) throws IOException {
        try (DataOutputStream o = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(p), 1 << 16))) {
            o.writeInt(0x57535931);   // "WSY1"
            o.writeInt(half);
            o.writeInt(lakes.length);
            for (Lake l : lakes) {
                o.writeInt(l.cx);
                o.writeInt(l.cz);
                o.writeFloat(l.bed);
                o.writeFloat(l.spill);
                o.writeInt(l.down);
                o.writeDouble(l.qLocal);
                o.writeDouble(l.evap);
                o.writeDouble(l.tau);
                o.writeInt(l.area.length);
                for (float a : l.area) o.writeFloat(a);
                o.writeInt(l.pts.length);
                for (float v : l.pts) o.writeFloat(v);
            }
            o.writeInt(cellKeys.length);
            for (int i = 0; i < cellKeys.length; i++) {
                o.writeLong(cellKeys[i]);
                o.writeInt(cellLake[i]);
            }
        }
    }

    public static Hydro load(Path p) throws IOException {
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(p), 1 << 16))) {
            if (in.readInt() != 0x57535931) throw new IOException("not WSY1: " + p);
            int half = in.readInt(), nl = in.readInt();
            Lake[] lakes = new Lake[nl];
            for (int i = 0; i < nl; i++) {
                int cx = in.readInt(), cz = in.readInt();
                float bed = in.readFloat(), spill = in.readFloat();
                int down = in.readInt();
                double q = in.readDouble(), evap = in.readDouble(), tau = in.readDouble();
                float[] a = new float[in.readInt()];
                for (int k = 0; k < a.length; k++) a[k] = in.readFloat();
                float[] pts = new float[in.readInt()];
                for (int k = 0; k < pts.length; k++) pts[k] = in.readFloat();
                lakes[i] = new Lake(cx, cz, bed, spill, down, a, q, evap, pts, tau);
            }
            int nk = in.readInt();
            long[] keys = new long[nk];
            int[] lk = new int[nk];
            for (int i = 0; i < nk; i++) {
                keys[i] = in.readLong();
                lk[i] = in.readInt();
            }
            return new Hydro(half, lakes, keys, lk);
        }
    }
}
