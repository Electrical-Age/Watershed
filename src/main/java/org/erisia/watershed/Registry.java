package org.erisia.watershed;

import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class Registry {
    private Registry() {
    }

    static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(Watershed.MODID);
    static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES = DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, Watershed.MODID);

    /** A stream under a block wide, cut into the ground block it replaces (StreamBedEntity holds that block). */
    public static final DeferredBlock<StreamBedBlock> STREAM_BED = BLOCKS.registerBlock("stream_bed", StreamBedBlock::new,
        p -> p.strength(0.6f).sound(net.minecraft.world.level.block.SoundType.GRAVEL).noLootTable()
            .noOcclusion());   // (neighbours keep their faces: a groove running into plain ground shows its wall, not a hole)
    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<StreamBedEntity>> STREAM_BED_ENTITY =
        BLOCK_ENTITIES.register("stream_bed", () -> new BlockEntityType<>(StreamBedEntity::new, STREAM_BED.get()));

    static void register(IEventBus modBus) {
        BLOCKS.register(modBus);
        BLOCK_ENTITIES.register(modBus);
    }
}
