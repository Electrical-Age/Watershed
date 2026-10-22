package org.erisia.watershed.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.erisia.watershed.Weather;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Is it raining here, on the server: a shower over the spot instead of the world's global weather (Argon: vanilla's
 * precipitationAt asks the global isRaining() first). Farmland, entities in the rain (riptide, endermen, fire on
 * mobs), fire going out and the rest of isRainingAt's callers follow.
 */
@Mixin(Level.class)
public abstract class LevelRainMixin {
    /** During a chunk tick's snow-and-ice step (ServerRainMixin), the global isRaining() is that spot's. */
    @org.spongepowered.asm.mixin.injection.Inject(method = "isRaining", at = @At("HEAD"), cancellable = true)
    private void watershed$spot(org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> cir) {
        BlockPos spot = Weather.precipitationSpot;
        if (spot != null && (Object) this instanceof ServerLevel sl) {
            Boolean r = Weather.rainingAt(sl, spot);
            if (r != null) cir.setReturnValue(r);
        }
    }

    @WrapOperation(method = "precipitationAt", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;isRaining()Z"))
    private boolean watershed$local(Level level, Operation<Boolean> original, BlockPos pos) {
        if (level instanceof ServerLevel sl) {
            Boolean r = Weather.rainingAt(sl, pos);
            if (r != null) return r;
        }
        return original.call(level);
    }
}
