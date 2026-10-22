package org.erisia.watershed.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.erisia.watershed.Weather;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The server's own weather ticks follow the rain cells (Baughn: local rain has to act server-side): snow and ice
 * building up, cauldrons filling and the like (tickPrecipitation) where a shower is over the spot; lightning
 * (tickThunder) where a thunder cell is.
 */
@Mixin(ServerLevel.class)
public abstract class ServerRainMixin {
    @WrapOperation(method = "tickPrecipitation", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;isRaining()Z"))
    private boolean watershed$precipitation(ServerLevel level, Operation<Boolean> original, BlockPos pos) {
        Boolean r = Weather.rainingAt(level, pos);
        Weather.precipitationTicks[r == null ? 0 : r ? 1 : 2]++;   // (debug: /watershed weather)
        return r != null ? r : original.call(level);
    }

    /** While the chunk tick does one spot's snow and ice, isRaining() answers for that spot (LevelRainMixin): Lithium
     *  skips the whole precipitation tick on the global isRaining() before vanilla's own check (AdventurAgent: ~5
     *  precipitation ticks a second server-wide, no snow). */
    @WrapOperation(method = "tickChunk", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;tickPrecipitation(Lnet/minecraft/core/BlockPos;)V"))
    private void watershed$precipitationSpot(ServerLevel level, BlockPos pos, Operation<Void> original) {
        Weather.precipitationSpot = pos;
        try {
            original.call(level, pos);
        } finally {
            Weather.precipitationSpot = null;
        }
    }

    @WrapOperation(method = "tickThunder", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;isRaining()Z"))
    private boolean watershed$thunderRain(ServerLevel level, Operation<Boolean> original, LevelChunk chunk) {
        Boolean r = Weather.thunderAt(level, chunk.getPos().x(), chunk.getPos().z());
        return r != null ? r : original.call(level);
    }

    @WrapOperation(method = "tickThunder", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;isThundering()Z"))
    private boolean watershed$thunder(ServerLevel level, Operation<Boolean> original, LevelChunk chunk) {
        Boolean r = Weather.thunderAt(level, chunk.getPos().x(), chunk.getPos().z());
        return r != null ? r : original.call(level);
    }
}
