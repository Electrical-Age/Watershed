package org.erisia.watershed.mixin.client;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.erisia.watershed.client.ClientWeather;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Rain falls only on the columns under a shower (Argon: else the rain round you vanished a block outside a cell, or
 * fell on the dry side too): the weather renderer's columns and the splashes and rain sound both ask here.
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
    /** Under a roof in a shower the roof's own rain plays (RoofRain); vanilla's outdoor rain sound is held back. */
    @com.llamalad7.mixinextras.injector.v2.WrapWithCondition(method = "tickWeatherEffects", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/multiplayer/ClientLevel;playLocalSound(Lnet/minecraft/core/BlockPos;Lnet/minecraft/sounds/SoundEvent;Lnet/minecraft/sounds/SoundSource;FFZ)V"))
    private boolean watershed$roofed(ClientLevel level, BlockPos pos, net.minecraft.sounds.SoundEvent sound, net.minecraft.sounds.SoundSource source,
                                     float volume, float pitch, boolean delay) {
        return !org.erisia.watershed.client.RoofRain.underRoof();
    }

    @Inject(method = "getPrecipitationAt", at = @At("HEAD"), cancellable = true)
    private void watershed$dry(BlockPos pos, CallbackInfoReturnable<Biome.Precipitation> cir) {
        if (ClientWeather.active() && ClientWeather.dry(pos.getX(), pos.getZ())) cir.setReturnValue(Biome.Precipitation.NONE);
    }
}
