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
 * The slant is a shear of each column round where its rain lands: a point h blocks above that moves h x slant blocks
 * upwind, so each streak runs from upwind-high down to its own column's ground and its drops slide along it.
 */
@Mixin(WeatherEffectRenderer.class)
public abstract class WeatherEffectRendererMixin {
    private static final String PREPARE = "prepareInstances(Lcom/mojang/blaze3d/vertex/VertexConsumer;Ljava/util/List;Lnet/minecraft/world/phys/Vec3;FIF)V";

    /** The column being drawn: where its rain lands, relative to the camera's height (the shear's pivot). */
    private static float watershed$foot;

    /** Per column (its centre relative to the camera, as vanilla computes it): the ground under it. */
    @WrapOperation(method = PREPARE, at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Mth;lengthSquared(FF)F"))
    private float watershed$column(float rx, float rz, Operation<Float> original) {
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (ClientWeather.active() && mc.level != null && mc.gameRenderer != null) {
            var cam = mc.gameRenderer.mainCamera().position();
            int bx = net.minecraft.util.Mth.floor(cam.x + rx), bz = net.minecraft.util.Mth.floor(cam.z + rz);
            watershed$foot = (float) (mc.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, bx, bz) - cam.y);
        } else watershed$foot = 0;
        return original.call(rx, rz);
    }

    /**
     * The slant pivots on where the column's rain lands, not on the camera's height: with the camera as pivot, the
     * lower ends of streaks from open columns beside a house leaned in under its roof (Baughn: rain falling through
     * trapdoors, seen only from the floor).
     */
    @WrapOperation(method = PREPARE, at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/VertexConsumer;addVertex(FFF)Lcom/mojang/blaze3d/vertex/VertexConsumer;"))
    private VertexConsumer watershed$slant(VertexConsumer builder, float x, float y, float z, Operation<VertexConsumer> original) {
        if (ClientWeather.active()) {
            float[] s = ClientWeather.slant();
            float h = Math.max(0, y - watershed$foot);
            x -= s[0] * h;
            z -= s[1] * h;
        }
        return original.call(builder, x, y, z);
    }

    @WrapOperation(method = PREPARE, at = @At(value = "INVOKE", target = "Lnet/minecraft/util/ARGB;white(F)I"))
    private int watershed$faint(float alpha, Operation<Integer> original) {
        return original.call(ClientWeather.active() ? alpha * ClientWeather.RAIN_ALPHA : alpha);
    }
}
