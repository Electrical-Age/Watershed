package org.erisia.watershed.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Where a dammed stream's water goes: from where it stands to the nearest lower column it can reach at its level, again and
 * again, until it is back in its own bed below the dam or in other water. Where nothing lower is in reach it rises a block: a
 * pond. Works on the cells of a square window of columns numbered z * size + x; knows nothing of Minecraft.
 * <p>A column's level is its floor's: water runs in the top of the block there, or stands in the cells over it up to the
 * pond's level.
 */
public final class Detour {
    /** Limits: columns looked at per rise and in all, blocks a pond rises, columns under ponds, columns of new bed, and a fall's height. */
    public static final int MAX_LOOKED = 1500, MAX_LOOKED_ALL = 6000, MAX_RISE = 12, MAX_POND = 256, MAX_WAY = 96, MAX_FALL = 64;

    /** The land in the window, without the water this search is about. */
    public interface Land {
        /** Is the column's ground there to be read, and does time run on it? */
        boolean known(int i);

        /** Can water stand in the cell? */
        boolean open(int i, int y);

        /** Does the block hold water up to its top, so that more runs over it? */
        boolean full(int i, int y);

        /** Something water would wash away (rails, a torch, a field): a pond stops below it. */
        boolean frail(int i, int y);

        /** Is the cell a pipe, closed to who goes along x (or else along z)? It is open to water otherwise, but for its roof. */
        default boolean wall(int i, int y, boolean x) {
            return false;
        }

        /** Are the blocks y0 to y1, both included, solid (what a fall runs down)? */
        boolean solid(int i, int y0, int y1);

        /** Where column i is, for the log. */
        default String name(int i) {
            return Integer.toString(i);
        }

        /** Land the water has to keep out of (a village). */
        boolean shut(int i);

        /** One of this stream's beds: preferred. */
        boolean bed(int i);

        /** This stream's bed below the dam, with its floor at y: the end. */
        boolean goal(int i, int y);

        /** Other water at y (a cell of a lake, or another stream's bed): an end too. */
        boolean water(int i, int y);
    }

    /** HOME: back in its own bed. OTHER: in other water. NONE: no way out. UNKNOWN: land that can't be read now would decide it. */
    public enum End { HOME, OTHER, NONE, UNKNOWN }

    /**
     * path: the columns from the start to the end, both included, side by side; empty without a way out. pond: the columns
     * under still water and its level (without a way out: the highest it stands shut in). floor: of every column in either.
     * seen: the columns the water reached while looking, where a change may change its way. why: what stopped it, without a way out.
     */
    public record Way(End end, int[] path, Map<Integer, Integer> pond, Map<Integer, Integer> floor, Set<Integer> seen, String why) {
        /** The water's level in column i of the path or the pond. */
        public int level(int i) {
            return pond.getOrDefault(i, floor.get(i));
        }
    }

    private static final int SHUT = Integer.MAX_VALUE;
    /** How many columns further the water goes to not fall past a hollow. */
    private static final double HOLLOW = 6;

    private final Land land;
    private final int size;
    private final Map<Integer, Integer> pond = new HashMap<>(), floor = new HashMap<>();
    /** The pond at the dam as it last stood with no way out. */
    private Map<Integer, Integer> closed = Map.of();
    private final Set<Integer> seen = new HashSet<>();

    /** Is an end at the water's level, this much further than the nearest lower column, taken before that? */
    private final double prefer;
    private static final double AROUND = 24;

    private Detour(Land land, int size, double prefer) {
        this.land = land;
        this.size = size;
        this.prefer = prefer;
    }

    /** The way from column start, whose floor is at y. (The nearest lower ground can lead away down a hillside: then its own bed close by is tried first.) */
    public static Way find(Land land, int size, int start, int y) {
        Way way = new Detour(land, size, 0).run(start, y);
        if (way.end != End.NONE) return way;
        Way home = new Detour(land, size, AROUND).run(start, y);
        if (home.end == End.NONE) home = way;
        Set<Integer> both = new HashSet<>(way.seen);
        both.addAll(home.seen);
        return new Way(home.end, home.path, home.pond, home.floor, both, home.why);
    }

    private Way run(int start, int y) {
        List<Integer> path = new ArrayList<>(List.of(start));
        floor.put(start, y);
        int at = start, level = y, lookedAll = 0;
        while (true) {
            Map<Integer, Double> dist = new HashMap<>();
            Map<Integer, Integer> prev = new HashMap<>(), floors = new HashMap<>();
            PriorityQueue<double[]> q = new PriorityQueue<>((a, b) -> a[0] != b[0] ? Double.compare(a[0], b[0]) : Double.compare(a[1], b[1]));
            dist.put(at, 0.0);
            floors.put(at, floor.get(at));
            q.add(new double[]{0, at});
            int hit = -1, lower = -1, looked = 0;
            int shut = -1, frail = -1;
            while (!q.isEmpty()) {
                double[] top = q.poll();
                int i = (int) top[1], f = floors.get(i);
                if (top[0] > dist.get(i)) continue;
                if (lower >= 0 && top[0] > dist.get(lower) + prefer) break;
                if (i != at && end(i, f) != null) {
                    hit = i;
                    break;
                }
                if (i != at && pond.getOrDefault(i, f) < level) {
                    if (lower < 0) lower = i;
                    if (prefer == 0) break;
                    continue;
                }
                if (++looked > MAX_LOOKED || ++lookedAll > MAX_LOOKED_ALL) {
                    if (lower >= 0) break;
                    return none("flat land all round");
                }
                seen.add(i);
                int x = i % size, z = i / size, cap = cap(i, f, level);
                if (x == 0 || z == 0 || x == size - 1 || z == size - 1) {
                    if (lower >= 0) break;
                    return none("too far");
                }
                for (int n : new int[]{i + 1, i - 1, i + size, i - size}) {
                    if (!land.known(n)) return new Way(End.UNKNOWN, new int[0], Map.of(), Map.of(), seen, "land that isn't there");
                    if (f < level && land.frail(n, level)) frail = n;
                    int fn = enter(i, f, cap, n, level);
                    if (fn == SHUT) continue;
                    if (land.shut(n)) {   // (over its ground the water could only stand, and then run in)
                        if (fn < level) shut = n;
                        continue;
                    }
                    // (a fall with ground behind it looks better than one past a hollow)
                    int to = Math.min(level, f), ln = pond.getOrDefault(n, fn);
                    double d = top[0] + (land.bed(n) ? 0.5 : 1) + (ln < to && !land.solid(i, ln + 1, to) ? HOLLOW : 0);
                    if (d < dist.getOrDefault(n, Double.MAX_VALUE)) {
                        dist.put(n, d);
                        prev.put(n, i);
                        floors.put(n, fn);
                        q.add(new double[]{d, n});
                    }
                }
            }
            if (hit < 0) hit = lower;
            if (hit < 0) {
                if (shut >= 0) return none("a structure at ", shut);
                if (frail >= 0) return none("something water would wash away at ", frail);
                if (at == start) closed = new HashMap<>(pond);
                level++;
                for (var e : floors.entrySet()) {
                    pond.put(e.getKey(), level);
                    floor.putIfAbsent(e.getKey(), e.getValue());
                }
                if (level - floor.get(at) > MAX_RISE || pond.size() > MAX_POND) return none("too large a pond");
                continue;
            }
            List<Integer> leg = new ArrayList<>();
            for (int i = hit; i != at; i = prev.get(i)) leg.add(i);
            for (int k = leg.size() - 1; k >= 0; k--) {
                int i = leg.get(k), before = path.indexOf(i);
                floor.putIfAbsent(i, floors.get(i));
                if (before >= 0) path.subList(before + 1, path.size()).clear();   // (a pit filled up to where the water had come from)
                else path.add(i);
            }
            if (path.stream().filter(i -> !land.bed(i) && !pond.containsKey(i)).count() > MAX_WAY) return none("too long a bed");
            End end = end(hit, floors.get(hit));
            if (end != null) {
                floor.keySet().removeIf(i -> !pond.containsKey(i) && !path.contains(i));
                return new Way(end, path.stream().mapToInt(Integer::intValue).toArray(), pond, floor, seen, "");
            }
            at = hit;
            level = pond.getOrDefault(hit, floor.get(hit));
        }
    }

    private End end(int i, int f) {
        return land.goal(i, f) ? End.HOME : land.water(i, f) ? End.OTHER : null;
    }

    /** The highest cell of column i that water on its floor f gets to, up to level: below a ceiling or a pipe's roof. */
    private int cap(int i, int f, int level) {
        int y = f;
        while (y < level && land.open(i, y + 1) && !(y > f && pipe(i, y))) y++;
        return y;
    }

    private boolean pipe(int i, int y) {
        return land.wall(i, y, true) || land.wall(i, y, false);
    }

    /** Does no pipe's side stand between columns i and n at cell y, where i's floor is f? (Two pipes side by side are one.) */
    private boolean free(int i, int f, int n, int y, boolean x) {
        boolean in = land.wall(n, y, x);
        return y > f ? land.wall(i, y, x) == in : !in && !land.wall(i, f + 1, x);
    }

    /**
     * The floor of column n where water in column i, from its floor f (the top of the block there) up to level, comes in:
     * through the highest open cell, or over the top of the block or the pipe at its level. cap: the highest cell of i it
     * gets to. SHUT if it can't.
     */
    private int enter(int i, int f, int cap, int n, int level) {
        boolean x = Math.abs(n - i) == 1, brim = cap >= level, pond = this.pond.containsKey(n);
        if (pond && this.pond.get(n) > level) return SHUT;
        if (!pond && brim && land.full(n, level) && land.open(n, level + 1)) return land.wall(i, level + 1, x) == land.wall(n, level + 1, x) ? level : SHUT;
        for (int y = Math.min(level, cap), low = Math.min(level, f + 1); y >= low; y--) {
            if (!free(i, f, n, y, x)) continue;
            if (pond) return floor.get(n);
            if (land.water(n, y)) {
                if (land.wall(n, y + 1, x)) continue;
                return y;
            }
            if (!land.open(n, y)) continue;
            int to = y - 1;
            while (!land.water(n, to) && land.open(n, to) && !pipe(n, to)) if (y - --to > MAX_FALL) return SHUT;
            return to;
        }
        return !pond && brim && pipe(n, level) && land.open(n, level + 1) && !pipe(n, level + 1) && !land.wall(i, level + 1, x) ? level : SHUT;
    }

    private Way none(String why, int i) {
        return none(why + land.name(i));
    }

    private Way none(String why) {
        floor.keySet().retainAll(closed.keySet());
        return new Way(End.NONE, new int[0], closed, floor, seen, why);
    }
}
