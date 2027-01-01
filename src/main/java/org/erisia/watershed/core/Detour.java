package org.erisia.watershed.core;

import java.util.ArrayDeque;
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
 * <p>Water in a column has a floor: it runs in the top of the block there, or stands in the cells over it up to the pond's
 * level. Under a cover and over it, or in a pipe and on its roof, are two floors of one column: the search goes by floors
 * (numbered by node).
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

        /** Would something drawn over it hide water on the floor y (the foot of a railway's ballast)? */
        default boolean hidden(int i, int y) {
            return false;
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

    /** Still water in a column, in the cells over its floor up to top; level: the pond's, higher than top under a cover. */
    public record Pool(int column, int floor, int top, int level) {
    }

    /** The water in a column of the way: it runs on its floor, or stands up to level. */
    public record Step(int column, int floor, int level) {
        public boolean still() {
            return level > floor;
        }
    }

    /**
     * path: from the start to the end, both included, side by side; empty without a way out. pond: the still water (without a
     * way out: the highest it stands shut in). seen: the columns the water reached while looking, where a change may change its
     * way. why: what stopped it, without a way out.
     */
    public record Way(End end, List<Step> path, List<Pool> pond, Set<Integer> seen, String why) {
        public static Way undecided(Set<Integer> seen, String why) {
            return new Way(End.UNKNOWN, List.of(), List.of(), seen, why);
        }
    }

    /** How many columns further the water goes to not fall past a hollow. */
    private static final double HOLLOW = 6;
    /** And to not run where it is hidden, for each column of that. */
    private static final double HIDDEN = 3;

    private final Land land;
    private final int size;
    /** The ponds' levels, by node. */
    private final Map<Integer, Integer> pond = new HashMap<>();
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
        return new Way(home.end, home.path, home.pond, both, home.why);
    }

    private static final int DEEPEST = -1024;

    /** The water on floor f of column i. */
    private int node(int i, int f) {
        return (f - DEEPEST) * size * size + i;
    }

    private int column(int node) {
        return node % (size * size);
    }

    private int floor(int node) {
        return node / (size * size) + DEEPEST;
    }

    private int level(int node) {
        return pond.getOrDefault(node, floor(node));
    }

    private Way run(int start, int y) {
        int first = node(start, y), at = first, level = y, lookedAll = 0, around = 0;   // (around: columns more to keep in sight, which the limit allows)
        List<Integer> path = new ArrayList<>(List.of(first));
        ArrayDeque<Integer> froms = new ArrayDeque<>();   // (where each leg of the path began, and the water left for it)
        while (true) {
            Map<Integer, Double> dist = new HashMap<>();
            Map<Integer, Integer> prev = new HashMap<>();
            PriorityQueue<double[]> q = new PriorityQueue<>((a, b) -> a[0] != b[0] ? Double.compare(a[0], b[0]) : Double.compare(a[1], b[1]));
            dist.put(at, 0.0);
            q.add(new double[]{0, at});
            int hit = -1, lower = -1, looked = 0;
            int shut = -1, frail = -1;
            while (!q.isEmpty()) {
                double[] top = q.poll();
                int from = (int) top[1], i = column(from), f = floor(from);
                if (top[0] > dist.get(from)) continue;
                if (lower >= 0 && top[0] > dist.get(lower) + prefer) break;
                if (from != at && end(i, f) != null) {
                    hit = from;
                    break;
                }
                if (from != at && level(from) < level) {
                    if (lower < 0) lower = from;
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
                    if (!land.known(n)) return Way.undecided(seen, "land that isn't there, or where time stands still, at " + land.name(n));
                    if (f < level && land.frail(n, level)) frail = n;
                    for (int fn : enter(i, f, cap, n, level)) {
                        if (land.shut(n)) {   // (over its ground the water could only stand, and then run in)
                            if (fn < level) shut = n;
                            continue;
                        }
                        int next = node(n, fn);
                        double d = top[0] + cost(i, f, next, level);
                        if (d < dist.getOrDefault(next, Double.MAX_VALUE)) {
                            dist.put(next, d);
                            prev.put(next, from);
                            q.add(new double[]{d, next});
                        }
                    }
                }
            }
            if (hit < 0) hit = lower;
            if (hit < 0) {
                if (shut >= 0) return none("a structure at ", shut);
                if (frail >= 0) return none("something water would wash away at ", frail);
                // (a hollow under a cover that filled up to where the water fell in: that runs on from there)
                // (one in the open is one pond with that water by then)
                boolean back = false;
                while (!back && !froms.isEmpty()) {
                    int from = froms.peek();
                    if (path.contains(from)) {
                        if (level < level(from)) break;
                        back = !dist.containsKey(from);
                        at = from;
                        path.subList(path.indexOf(at) + 1, path.size()).clear();
                    }
                    froms.pop();
                }
                if (back) {
                    level = level(at);
                    continue;
                }
                if (at == first) closed = new HashMap<>(pond);
                level++;
                for (int n : dist.keySet()) pond.merge(n, level, Math::max);
                if (level - floor(at) > MAX_RISE || pond.size() > MAX_POND) return none("too large a pond");
                continue;
            }
            List<Integer> leg = leg(prev, at, hit);
            if (leg.stream().anyMatch(this::hidden)) {
                int plain = leg.size();
                leg = clear(at, hit, level, dist.keySet(), leg);
                around += Math.max(0, leg.size() - plain);
            }
            for (int k = leg.size() - 1; k >= 0; k--) {
                int before = path.indexOf(leg.get(k));
                if (before >= 0) path.subList(before + 1, path.size()).clear();   // (a pit filled up to where the water had come from)
                else path.add(leg.get(k));
            }
            if (path.stream().filter(n -> !land.bed(column(n)) && !pond.containsKey(n)).count() > MAX_WAY + around) return none("too long a bed");
            End end = end(column(hit), floor(hit));
            if (end != null) return new Way(end, path.stream().map(n -> new Step(column(n), floor(n), level(n))).toList(), pools(pond), seen, "");
            froms.push(at);
            at = hit;
            level = level(hit);
        }
    }

    /** What a step from floor f of column i costs. (A fall with ground behind it looks better than one past a hollow; out of a pipe it is fine.) */
    private double cost(int i, int f, int next, int level) {
        int to = Math.min(level, f), ln = level(next);
        return (land.bed(column(next)) ? 0.5 : 1) + (ln < to && !pipe(i, f + 1) && !land.solid(i, ln + 1, to) ? HOLLOW : 0);
    }

    private static List<Integer> leg(Map<Integer, Integer> prev, int at, int hit) {
        List<Integer> leg = new ArrayList<>();
        for (int n = hit; n != at; n = prev.get(n)) leg.add(n);
        return leg;
    }

    private boolean hidden(int node) {
        return !pond.containsKey(node) && land.hidden(column(node), floor(node));
    }

    /** Another way through the nodes looked at, to the same end, that keeps in sight where there is room; or the one there is. */
    private List<Integer> clear(int at, int hit, int level, Set<Integer> looked, List<Integer> leg) {
        Map<Integer, Double> dist = new HashMap<>(Map.of(at, 0.0));
        Map<Integer, Integer> prev = new HashMap<>();
        PriorityQueue<double[]> q = new PriorityQueue<>((a, b) -> a[0] != b[0] ? Double.compare(a[0], b[0]) : Double.compare(a[1], b[1]));
        q.add(new double[]{0, at});
        while (!q.isEmpty()) {
            double[] top = q.poll();
            int from = (int) top[1], i = column(from), f = floor(from), x = i % size, z = i / size;
            if (from == hit) return leg(prev, at, hit);
            if (top[0] > dist.get(from) || from != at && (level(from) < level || end(i, f) != null) || x == 0 || z == 0 || x == size - 1 || z == size - 1) continue;
            for (int n : new int[]{i + 1, i - 1, i + size, i - size})
                for (int fn : enter(i, f, cap(i, f, level), n, level)) {
                    int next = node(n, fn);
                    if (!looked.contains(next)) continue;
                    double d = top[0] + cost(i, f, next, level) + (hidden(next) ? HIDDEN : 0);
                    if (d < dist.getOrDefault(next, Double.MAX_VALUE)) {
                        dist.put(next, d);
                        prev.put(next, from);
                        q.add(new double[]{d, next});
                    }
                }
        }
        return leg;
    }

    private List<Pool> pools(Map<Integer, Integer> pond) {
        List<Pool> all = new ArrayList<>();
        pond.forEach((n, l) -> all.add(new Pool(column(n), floor(n), cap(column(n), floor(n), l), l)));
        return all;
    }

    private End end(int i, int f) {
        return land.goal(i, f) ? End.HOME : land.water(i, f) ? End.OTHER : null;
    }

    /** The highest cell of column i that water on its floor f gets to, up to level: below a ceiling or a pipe, or in the pipe on f. */
    private int cap(int i, int f, int level) {
        int y = f;
        while (y < level && land.open(i, y + 1) && !(y > f && (pipe(i, y) || pipe(i, y + 1)))) y++;
        return y;
    }

    private boolean pipe(int i, int y) {
        return land.wall(i, y, true) || land.wall(i, y, false);
    }

    /** Does no pipe's side stand between columns i and n at cell y, where i's floor is f? (Two pipes side by side are one; from the top of the ground at a pipe's end nothing gets in.) */
    private boolean free(int i, int f, int n, int y, boolean x) {
        boolean in = land.wall(n, y, x);
        return y > f ? land.wall(i, y, x) == in : !pipe(n, f) && !land.wall(i, f + 1, x);
    }

    /**
     * The floors in column n of the water that comes in from column i, where it stands from its floor f (the top of the block
     * there) up to level: through the open cells, the highest first, or over the top of the block or the pipe at its level.
     * cap: the highest cell of i it gets to.
     */
    private List<Integer> enter(int i, int f, int cap, int n, int level) {
        List<Integer> floors = new ArrayList<>(2);
        boolean x = Math.abs(n - i) == 1, brim = level == f || cap >= level && !pipe(i, level) && land.open(i, level + 1);
        if (brim && land.open(n, level + 1)) {
            if (land.full(n, level) && land.wall(i, level + 1, x) == land.wall(n, level + 1, x)) floors.add(level);
            else if (!land.full(n, level) && !land.wall(i, level + 1, x)) {
                // (from the ground into a pipe that bridges a gap, and along it)
                if (level == f && pipe(n, f + 1) && !land.wall(n, f + 1, x)) return List.of(f);
                if (pipe(n, level) && !pipe(n, level + 1)) floors.add(level);
            }
        }
        int last = Integer.MAX_VALUE;   // (the floor of the cells already looked at)
        for (int y = Math.min(level, cap), low = Math.min(level, f + 1); y >= low; y--) {
            if (y > last || !free(i, f, n, y, x)) continue;
            if (land.water(n, y)) {
                if (land.wall(n, y + 1, x)) continue;
                floors.add(y);
                break;
            }
            if (!land.open(n, y)) continue;
            int to = y - 1;
            while (!pipe(n, to + 1) && !pipe(n, to) && !land.water(n, to) && land.open(n, to)) if (y - --to > MAX_FALL) return floors;
            if (pond.getOrDefault(node(n, to), level) <= level) floors.add(to);
            last = to;
        }
        return floors;
    }

    private Way none(String why, int i) {
        return none(why + land.name(i));
    }

    private Way none(String why) {
        return new Way(End.NONE, List.of(), pools(closed), seen, why);
    }
}
