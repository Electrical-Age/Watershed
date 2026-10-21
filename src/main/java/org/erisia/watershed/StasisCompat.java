package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Stasis Delvers, if present (no dependency): is time running at a place? Stopped land has no wind (no gusting
 * bits, no wind sound) and its rain hangs still (Stasis's own mixins).
 */
public final class StasisCompat {
    private static final MethodHandle IS_RUNNING;

    static {
        MethodHandle h = null;
        try {
            Class<?> c = Class.forName("org.erisia.stasis.Stasis");
            h = MethodHandles.publicLookup().findStatic(c, "isRunning", MethodType.methodType(boolean.class, Level.class, BlockPos.class));
        } catch (ReflectiveOperationException | LinkageError ignored) {
        }
        IS_RUNNING = h;
    }

    private StasisCompat() {
    }

    public static boolean running(Level level, BlockPos pos) {
        if (IS_RUNNING == null) return true;
        try {
            return (boolean) IS_RUNNING.invokeExact(level, pos);
        } catch (Throwable t) {
            return true;
        }
    }
}
