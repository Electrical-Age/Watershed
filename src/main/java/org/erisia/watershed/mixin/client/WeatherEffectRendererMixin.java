package org.erisia.watershed.mixin.client;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import org.erisia.watershed.client.ClientWeather;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Rain that isn't vanilla's (Baughn: vertical and opaque, "which everybody hates"): fainter, and slanted with the wind.
 * The slant is a shear of the whole rain volume round the camera's height: a point y blocks above the camera moves
 * y x slant blocks upwind, so each streak runs from upwind-high to downwind-low and its drops slide along it.
 */
@Mixin(WeatherEffectRenderer.class)
public abstract class WeatherEffectRendererMixin {
    private static final String PREPARE = "prepareInstances(Lcom/mojang/blaze3d/vertex/VertexConsumer;Ljava/util/List;Lnet/minecraft/world/phys/Vec3;FIF)V";

    @WrapOperation(method = PREPARE, at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/VertexConsumer;addVertex(FFF)Lcom/mojang/blaze3d/vertex/VertexConsumer;"))
    private VertexConsumer watershed$slant(VertexConsumer builder, float x, float y, float z, Operation<VertexConsumer> original) {
        if (ClientWeather.active()) {
            float[] s = ClientWeather.slant();
            x -= s[0] * y;
            z -= s[1] * y;
        }
        return original.call(builder, x, y, z);
    }

    @WrapOperation(method = PREPARE, at = @At(value = "INVOKE", target = "Lnet/minecraft/util/ARGB;white(F)I"))
    private int watershed$faint(float alpha, Operation<Integer> original) {
        return original.call(ClientWeather.active() ? alpha * ClientWeather.RAIN_ALPHA : alpha);
    }
}
