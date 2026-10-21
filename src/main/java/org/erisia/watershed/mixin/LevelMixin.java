package org.erisia.watershed.mixin;

import net.minecraft.world.level.Level;
import org.erisia.watershed.WeatherHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * On the client, while rain cells are fed, the rain and thunder levels are the local ones (Watershed step 3): rain
 * where a shower is over you, dry outside it; vanilla's weather renderer, rain sound and sky darkening follow.
 */
@Mixin(Level.class)
public abstract class LevelMixin {
    @Inject(method = "getRainLevel", at = @At("HEAD"), cancellable = true)
    private void watershed$rain(float partial, CallbackInfoReturnable<Float> cir) {
        var c = WeatherHooks.client;
        if (c != null && ((Level) (Object) this).isClientSide() && c.active()) cir.setReturnValue(c.rain(partial));
    }

    @Inject(method = "getThunderLevel", at = @At("HEAD"), cancellable = true)
    private void watershed$thunder(float partial, CallbackInfoReturnable<Float> cir) {
        var c = WeatherHooks.client;
        if (c != null && ((Level) (Object) this).isClientSide() && c.active()) cir.setReturnValue(c.thunder(partial));
    }
}
