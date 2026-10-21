package org.erisia.watershed.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.FireBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.erisia.watershed.Weather;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Fire asks whether it rains (globally) before whether it rains on it: a shower over the fire answers instead. */
@Mixin(FireBlock.class)
public abstract class FireBlockMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;isRaining()Z"))
    private boolean watershed$rainOnFire(ServerLevel level, Operation<Boolean> original, BlockState state, ServerLevel l2, BlockPos pos, RandomSource random) {
        Boolean r = Weather.rainingAt(level, pos);
        return r != null ? r : original.call(level);
    }
}
