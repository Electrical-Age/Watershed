package org.erisia.watershed.api;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.erisia.watershed.Weather;

/**
 * Watershed's weather for other mods (Baughn: EA's solar panels should see Watershed's showers). The weather is local:
 * rain cells drift over the overworld and vanilla's global weather stays clear, so ask here at the place you mean.
 * Server side; any thread. NaN or null means Watershed doesn't model the weather there (another dimension, the client,
 * no climate yet): fall back to vanilla's. EA gets the same by IMC ("weather" and "wind") without depending on this mod.
 * Vanilla's {@code level.isRainingAt(pos)} follows the showers too (whether it rains on that block, sky and biome
 * considered).
 */
public final class WatershedApi {
    private WatershedApi() {
    }

    /** How hard it rains (or snows) over pos now: 0 dry, 1 a downpour, as the client shows it. NaN: not modelled. */
    public static double rain(Level level, BlockPos pos) {
        ServerLevel sl = overworld(level);
        return sl == null ? Double.NaN : Weather.rainAt(sl, pos.getX() + 0.5, pos.getZ() + 0.5);
    }

    /** How much of a thunderstorm is over pos now, 0..1. NaN: not modelled. */
    public static double thunder(Level level, BlockPos pos) {
        ServerLevel sl = overworld(level);
        return sl == null ? Double.NaN : Weather.thunderAt(sl, pos.getX() + 0.5, pos.getZ() + 0.5);
    }

    /** The wind at pos now (m/s towards east and south: {u, v}), gusts and storms' outflow included; null: not modelled. */
    public static double[] wind(Level level, BlockPos pos) {
        ServerLevel sl = overworld(level);
        return sl == null ? null : Weather.windAt(sl, pos.getX() + 0.5, pos.getZ() + 0.5);
    }

    static ServerLevel overworld(Level level) {
        return level instanceof ServerLevel sl && sl.dimension() == Level.OVERWORLD ? sl : null;
    }
}
