package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Stasis Delvers, if present (no dependency): is time running at a place? Stopped land has no wind (no gusting
 * bits, no wind sound), its rain hangs still (Stasis's own mixins), its streams stand and its rain doesn't run off.
 * <p>
 * Stasis has one rule with variants (its docs/time-stop.md): {@link #running} is {@code Stasis.isRunning}, with eddies,
 * for things of the moment (a gust, a strike, the wind sound); {@link #landRunning} is {@code Stasis.isRunningLand},
 * without eddies or drifting deeps, for what is kept or integrated over time (lake storage, the stream grid), which
 * mustn't flicker as weather drifts by.
 */
public final class StasisCompat {
    private static final MethodHandle IS_RUNNING, IS_RUNNING_LAND;

    static {
        MethodHandle h = null, land = null;
        try {
            Class<?> c = Class.forName("org.erisia.stasis.Stasis");
            MethodType t = MethodType.methodType(boolean.class, Level.class, BlockPos.class);
            h = MethodHandles.publicLookup().findStatic(c, "isRunning", t);
            try {
                land = MethodHandles.publicLookup().findStatic(c, "isRunningLand", t);
            } catch (ReflectiveOperationException | LinkageError ignored) {
                land = h;   // (an older Stasis without it: the eddy-aware rule is still better than none)
            }
        } catch (ReflectiveOperationException | LinkageError ignored) {
        }
        IS_RUNNING = h;
        IS_RUNNING_LAND = land;
    }

    private StasisCompat() {
    }

    /** Stasis.isRunning: does time run at pos now (eddies included)? For per-frame and per-event checks. */
    public static boolean running(Level level, BlockPos pos) {
        return call(IS_RUNNING, level, pos);
    }

    /** Stasis.isRunningLand: does the land itself run at pos (no eddies, no drifting deeps)? For state kept over time. */
    public static boolean landRunning(Level level, BlockPos pos) {
        return call(IS_RUNNING_LAND, level, pos);
    }

    /**
     * Does the land run at column (x, z), asked at its surface? The one height for land-scale questions (does rain run
     * off here, do the streams flow): Watershed's coarse ground model (Weather.ground, from climate.bin; a flat 64 with an
     * old WSC1 file), not a heightmap, since these columns needn't be loaded; fallbackY when there is no climate.bin.
     */
    public static boolean landRunsAtSurface(Level level, double x, double z, double fallbackY) {
        double y = Weather.ground != null ? Weather.sample(Weather.ground, x, z) : fallbackY;
        return landRunning(level, BlockPos.containing(x, y, z));
    }

    private static boolean call(MethodHandle h, Level level, BlockPos pos) {
        if (h == null) return true;
        try {
            return (boolean) h.invokeExact(level, pos);
        } catch (Throwable t) {
            return true;
        }
    }
}
