package org.erisia.watershed;

import net.neoforged.neoforge.common.ModConfigSpec;
import org.erisia.watershed.core.NetCells;

/** The config (config/watershed-local.toml): what the network compute uses. */
final class Config {
    static final ModConfigSpec SPEC;
    static final ModConfigSpec.DoubleValue STREAMS, RAINFALL;
    static final ModConfigSpec.IntValue MIN_SPRING;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();
        b.comment("Stream network (applies at the next compute: /watershed compute)").push("network");
        STREAMS = b.comment("How many streams: 1 leaves about two thirds of flat 64x64 plots stream-free; 2 gives about twice",
                "the stream length. The smallest streams stay as wide; the rivers grow.")
            .defineInRange("streams", 1.5, 0.1, 10.0);
        RAINFALL = b.comment("How much rain: the streams' and rivers' size, and the lakes. Doesn't change the number of streams.")
            .defineInRange("rainfall", 1.0, 0.1, 10.0);
        MIN_SPRING = b.comment("Streams shorter than this from their spring (blocks) are dropped. 0 keeps all.")
            .defineInRange("minSpring", 32, 0, 1024);
        b.pop();
        SPEC = b.build();
    }

    /** Hands the settings to the compute (core has no Minecraft dependencies). */
    static void apply() {
        NetCells.streams = STREAMS.get().floatValue();
        org.erisia.watershed.core.Hydro.rainfall = RAINFALL.get();
        NetCells.minSpring = MIN_SPRING.get();
    }

    private Config() {
    }
}
