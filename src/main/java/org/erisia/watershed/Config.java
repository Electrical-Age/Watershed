package org.erisia.watershed;

import net.neoforged.neoforge.common.ModConfigSpec;
import org.erisia.watershed.core.NetCells;

/** The config (config/watershed-common.toml): what the network compute uses. */
final class Config {
    static final ModConfigSpec SPEC;
    static final ModConfigSpec.DoubleValue CHANNEL_Q;
    static final ModConfigSpec.IntValue MIN_SPRING;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();
        b.comment("Stream network (applies at the next compute: /watershed compute)").push("network");
        CHANNEL_Q = b.comment("Flow a cell needs to carry a stream (m³ per game second). Higher: fewer, bigger streams.",
                "0.01 is a 4-pixel trickle; 0.03 leaves about two thirds of flat 64x64 plots stream-free.")
            .defineInRange("channelQ", 0.03, 0.001, 10.0);
        MIN_SPRING = b.comment("Streams shorter than this from their spring (blocks) are dropped. 0 keeps all.")
            .defineInRange("minSpring", 32, 0, 1024);
        b.pop();
        SPEC = b.build();
    }

    /** Hands the settings to the compute (core has no Minecraft dependencies). */
    static void apply() {
        NetCells.channelQ = CHANNEL_Q.get().floatValue();
        NetCells.minSpring = MIN_SPRING.get();
    }

    private Config() {
    }
}
