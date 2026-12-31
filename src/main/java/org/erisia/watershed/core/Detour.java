package org.erisia.watershed.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * The way a dammed stream's water takes: from where it stands to the nearest lower column it can reach at its level, again
 * and again, until it is back in its own bed below the dam. Where nothing lower is in reach it rises a block: a pool.
 * Works on a square window of columns numbered z * size + x; knows nothing of Minecraft.
 */
public final class Detour {
    /** A column the water can't enter. */
    public static final int WALL = 9999;
    /** Limits: columns looked at, blocks above the level at the dam, columns in one pool, columns of new bed. */
    public static final int MAX_LOOKED = 1500, MAX_RISE = 1, MAX_POOL = 24, MAX_WAY = 48;

    /** The land in the window. */
    public interface Land {
        /** The top of the ground (a bed's own level), or WALL. */
        int ground(int i);

        /** One of this stream's beds: preferred. */
        boolean bed(int i);

        /** This stream's bed below the dam: the end. */
        boolean goal(int i);

        /** Is column i solid from y0 to y1, both included (what a fall runs down)? */
        boolean solid(int i, int y0, int y1);
    }

    public enum End { HOME, POOL_TOO_BIG, NO_WAY }

    /** path: the columns from the start to the stream's own bed, both included, side by side. pool: the columns under still
     *  water and its level. */
    public record Way(End end, int[] path, Map<Integer, Integer> pool) {
        /** The water's level in column i, whose ground is at g. */
        public int level(int i, int g) {
            return pool.getOrDefault(i, g);
        }
    }

    private Detour() {
    }

    public static Way find(Land land, int size, int start, int damLevel) {
        int[] g = new int[size * size];   // (ground, or the pool's level; read on demand)
        Arrays.fill(g, Integer.MIN_VALUE);
        Map<Integer, Integer> pool = new HashMap<>();
        List<Integer> path = new ArrayList<>(List.of(start));
        int at = start, looked = 0, fresh = 0;
        int level = level(land, g, start), first = Math.max(level, damLevel);
        if (level == WALL) return fail(End.NO_WAY);
        while (true) {
            Map<Integer, Double> dist = new HashMap<>();
            Map<Integer, Integer> prev = new HashMap<>();
            PriorityQueue<double[]> q = new PriorityQueue<>((a, b) -> a[0] != b[0] ? Double.compare(a[0], b[0]) : Double.compare(a[1], b[1]));
            dist.put(at, 0.0);
            q.add(new double[]{0, at});
            int hit = -1;
            while (!q.isEmpty()) {
                double[] top = q.poll();
                int i = (int) top[1];
                if (top[0] > dist.get(i)) continue;
                if (++looked > MAX_LOOKED) return fail(End.NO_WAY);
                if (i != at && (land.goal(i) || level(land, g, i) < level)) {
                    hit = i;
                    break;
                }
                int x = i % size, z = i / size;
                if (x == 0 || z == 0 || x == size - 1 || z == size - 1) return fail(End.NO_WAY);
                for (int n : new int[]{i + 1, i - 1, i + size, i - size}) {
                    int gn = level(land, g, n);
                    if (gn > level) continue;
                    // (a fall needs ground behind it, or the water would hang in the air; a pool stands behind it as water)
                    if (gn < level) {
                        int solidTo = pool.containsKey(i) ? land.ground(i) : level;
                        if (gn + 1 <= solidTo && !land.solid(i, gn + 1, solidTo)) continue;
                    }
                    double d = top[0] + (land.bed(n) ? 0.5 : 1);
                    if (d < dist.getOrDefault(n, Double.MAX_VALUE)) {
                        dist.put(n, d);
                        prev.put(n, i);
                        q.add(new double[]{d, n});
                    }
                }
            }
            if (hit < 0) {
                level++;
                if (level - first > MAX_RISE || dist.size() > MAX_POOL) return fail(End.POOL_TOO_BIG);
                for (int i : dist.keySet()) {
                    g[i] = level;
                    pool.put(i, level);
                }
                continue;
            }
            List<Integer> leg = new ArrayList<>();
            for (int i = hit; i != at; i = prev.get(i)) leg.add(i);
            for (int k = leg.size() - 1; k >= 0; k--) {
                int i = leg.get(k), before = path.indexOf(i);
                if (before >= 0) path.subList(before + 1, path.size()).clear();   // (a pit filled up to where the water had come from)
                else path.add(i);
            }
            fresh = 0;
            for (int i : path) if (!land.bed(i)) fresh++;
            if (fresh > MAX_WAY) return fail(End.NO_WAY);
            if (land.goal(hit)) return new Way(End.HOME, path.stream().mapToInt(Integer::intValue).toArray(), pool);
            at = hit;
            level = level(land, g, hit);
        }
    }

    private static int level(Land land, int[] g, int i) {
        return g[i] != Integer.MIN_VALUE ? g[i] : (g[i] = land.ground(i));
    }

    private static Way fail(End e) {
        return new Way(e, new int[0], Map.of());
    }
}
