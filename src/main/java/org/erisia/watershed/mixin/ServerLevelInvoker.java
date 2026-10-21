package org.erisia.watershed.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Vanilla's lightning targeting (rods, then a living entity, then the ground), for thunder cells' strikes. */
@Mixin(ServerLevel.class)
public interface ServerLevelInvoker {
    @Invoker("findLightningTargetAround")
    BlockPos watershed$lightningTarget(BlockPos pos);
}
