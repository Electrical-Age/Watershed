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
    /** Falling water where a stream drops 2+ blocks (StreamFallBlock). */
    public static final DeferredBlock<StreamFallBlock> STREAM_FALL = BLOCKS.registerBlock("stream_fall", StreamFallBlock::new,
        p -> p.strength(0f).noLootTable().noOcclusion().replaceable().noCollision().sound(net.minecraft.world.level.block.SoundType.EMPTY));
    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<StreamBedEntity>> STREAM_BED_ENTITY =
        BLOCK_ENTITIES.register("stream_bed", () -> new BlockEntityType<>(StreamBedEntity::new, STREAM_BED.get(), STREAM_FALL.get()));

    static final DeferredRegister<net.minecraft.world.level.material.Fluid> FLUIDS = DeferredRegister.create(Registries.FLUID, Watershed.MODID);
    /** A lake's surface layer, 1-8 eighths (LakeWaterFluid; notes/hydro/RESERVOIR-PLAN.md). */
    public static final DeferredHolder<net.minecraft.world.level.material.Fluid, LakeWaterFluid> LAKE_WATER_FLUID = FLUIDS.register("lake_water", LakeWaterFluid::new);
    public static final DeferredBlock<LakeWaterBlock> LAKE_WATER = BLOCKS.registerBlock("lake_water", LakeWaterBlock::new,
        p -> p.mapColor(net.minecraft.world.level.material.MapColor.WATER).replaceable().noCollision().strength(100f)
            .pushReaction(net.minecraft.world.level.material.PushReaction.POPPED).noLootTable().liquid()
            .sound(net.minecraft.world.level.block.SoundType.EMPTY));

    static final DeferredRegister<net.minecraft.core.particles.ParticleType<?>> PARTICLES = DeferredRegister.create(Registries.PARTICLE_TYPE, Watershed.MODID);
    static final DeferredRegister<net.minecraft.sounds.SoundEvent> SOUNDS = DeferredRegister.create(Registries.SOUND_EVENT, Watershed.MODID);

    /** Wind-blown bits (client effects): leaves, dust, snow. */
    public static final DeferredHolder<net.minecraft.core.particles.ParticleType<?>, net.minecraft.core.particles.SimpleParticleType> GUST_LEAF =
        PARTICLES.register("gust_leaf", () -> new net.minecraft.core.particles.SimpleParticleType(false));
    public static final DeferredHolder<net.minecraft.core.particles.ParticleType<?>, net.minecraft.core.particles.SimpleParticleType> GUST_DUST =
        PARTICLES.register("gust_dust", () -> new net.minecraft.core.particles.SimpleParticleType(false));
    public static final DeferredHolder<net.minecraft.core.particles.ParticleType<?>, net.minecraft.core.particles.SimpleParticleType> GUST_SNOW =
        PARTICLES.register("gust_snow", () -> new net.minecraft.core.particles.SimpleParticleType(false));
    /** The wind's sound, looped; its volume follows the wind (client). */
    public static final DeferredHolder<net.minecraft.sounds.SoundEvent, net.minecraft.sounds.SoundEvent> WIND = SOUNDS.register("wind",
        () -> net.minecraft.sounds.SoundEvent.createVariableRangeEvent(net.minecraft.resources.Identifier.fromNamespaceAndPath(Watershed.MODID, "wind")));

    /** Sand hissing over sand in dry land's wind (client loop, WindFx). */
    public static final DeferredHolder<net.minecraft.sounds.SoundEvent, net.minecraft.sounds.SoundEvent> SAND = SOUNDS.register("sand",
        () -> net.minecraft.sounds.SoundEvent.createVariableRangeEvent(net.minecraft.resources.Identifier.fromNamespaceAndPath(Watershed.MODID, "sand")));
    /** Rain on a roof, by its material (client loops, RoofRain). */
    public static final java.util.Map<String, DeferredHolder<net.minecraft.sounds.SoundEvent, net.minecraft.sounds.SoundEvent>> RAIN_ON = new java.util.LinkedHashMap<>();

    static {
        for (String m : new String[]{"wood", "stone", "metal", "glass", "leaves", "cloth"})
            RAIN_ON.put(m, SOUNDS.register("rain_" + m, () -> net.minecraft.sounds.SoundEvent.createVariableRangeEvent(
                net.minecraft.resources.Identifier.fromNamespaceAndPath(Watershed.MODID, "rain_" + m))));
    }

    static void register(IEventBus modBus) {
        FLUIDS.register(modBus);
        BLOCKS.register(modBus);
        BLOCK_ENTITIES.register(modBus);
        PARTICLES.register(modBus);
        SOUNDS.register(modBus);
    }
}
