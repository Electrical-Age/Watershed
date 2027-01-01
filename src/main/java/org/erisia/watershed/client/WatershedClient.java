package org.erisia.watershed.client;

import net.minecraft.client.renderer.BiomeColors;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.RegisterBlockStateModels;
import net.neoforged.neoforge.client.event.RegisterColorHandlersEvent;
import org.erisia.watershed.Registry;
import org.erisia.watershed.Watershed;

@Mod(value = Watershed.MODID, dist = Dist.CLIENT)
public final class WatershedClient {
    public WatershedClient(IEventBus modBus) {
        ClientWeather.init();
        modBus.addListener(net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent.class, e -> {
            e.registerPipeline(CellRenderer.CLOUD_PIPELINE);
            // (and its Fabulous stages: an OIT pipeline set is three pipelines)
            var oit = CellRenderer.OIT_CLOUD_PIPELINES;
            e.registerPipeline(oit.depthBoundsPipeline());
            e.registerPipeline(oit.transmittancePipeline());
            e.registerPipeline(oit.accumulatePipeline());
        });
        modBus.addListener(net.neoforged.neoforge.client.event.RegisterParticleProvidersEvent.class, e -> {
            e.registerSpriteSet(Registry.GUST_LEAF.get(), s -> new GustParticle.Provider(s, 0.12f, 0.012f, 70));
            e.registerSpriteSet(Registry.GUST_DUST.get(), s -> new GustParticle.Provider(s, 0.05f, 0.004f, 50));
            e.registerSpriteSet(Registry.GUST_SNOW.get(), s -> new GustParticle.Provider(s, 0.06f, 0.008f, 70));
        });
        modBus.addListener(RegisterBlockStateModels.class, e -> {
            e.registerModel(StreamBedModel.ID, StreamBedModel.Unbaked.CODEC);
            e.registerModel(StreamFallModel.ID, StreamFallModel.Unbaked.CODEC);
        });
        // (by its id: tags aren't read yet when models are)
        modBus.addListener(net.neoforged.neoforge.client.event.ModelEvent.ModifyBakingResult.class, e ->
            net.minecraft.core.registries.BuiltInRegistries.BLOCK.getOptional(net.minecraft.resources.Identifier.fromNamespaceAndPath("trainmod", "culvert")).ifPresent(culvert -> {
                var water = e.getMaterialBaker().get(new net.minecraft.client.resources.model.sprite.Material(net.minecraft.resources.Identifier.withDefaultNamespace("block/water_still")), () -> "watershed:pipe_water");
                for (var s : culvert.getStateDefinition().getPossibleStates())
                    if (s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_AXIS))
                        e.getBakingResult().blockStateModels().computeIfPresent(s, (k, m) -> new PipeWater(m, s.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_AXIS), water));
            }));
        // tint 0: the ground's own (a grass top's green: the only tinted ground block it replaces); tint 1: the biome's water;
        // tint 2: the floor's shade by the biome (floorShade); tint 3: a lily pad's green
        modBus.addListener(RegisterColorHandlersEvent.BlockTintSources.class, e -> e.register(java.util.List.of(
            net.minecraft.client.color.block.BlockTintSources.grass(),
            new net.minecraft.client.color.block.BlockTintSource() {
                @Override
                public int color(net.minecraft.world.level.block.state.BlockState state) {
                    return 0xFF3F76E4;
                }

                @Override
                public int colorInWorld(net.minecraft.world.level.block.state.BlockState state, net.minecraft.client.renderer.block.BlockAndTintGetter level,
                                        net.minecraft.core.BlockPos pos) {
                    return BiomeColors.getAverageWaterColor(level, pos);
                }
            },
            new net.minecraft.client.color.block.BlockTintSource() {
                @Override
                public int color(net.minecraft.world.level.block.state.BlockState state) {
                    return -1;
                }

                @Override
                public int colorInWorld(net.minecraft.world.level.block.state.BlockState state, net.minecraft.client.renderer.block.BlockAndTintGetter level,
                                        net.minecraft.core.BlockPos pos) {
                    return floorShade(BiomeColors.getAverageGrassColor(level, pos));
                }
            },
            net.minecraft.client.color.block.BlockTintSources.constant(net.minecraft.client.color.block.BlockColors.LILY_PAD_DEFAULT,
                net.minecraft.client.color.block.BlockColors.LILY_PAD_IN_WORLD)), Registry.STREAM_BED.get(), Registry.STREAM_FALL.get(), Registry.STREAM_POOL.get()));
    }

    /** Plains grass (the colour the bed's floor textures look right beside). */
    static final int PLAINS_GRASS = 0x91BD59;

    /**
     * tint 2, the bed floor's shade (Baughn 2026-10-24: in a dark forest the stream stood out, untinted beside the dark
     * grass): grey by how much darker the biome's grass is than plains grass, down to 0.68, taking on a little of its hue as it darkens.
     */
    static int floorShade(int grass) {
        float l = lum(grass) / lum(PLAINS_GRASS);
        float f = Math.max(0.68f, Math.min(1f, l));
        int r = (grass >> 16) & 255, g = (grass >> 8) & 255, b = grass & 255;
        float mx = Math.max(1, Math.max(r, Math.max(g, b))), hue = 0.25f * (1 - f) / 0.32f;   // (none in plains, which looked right)
        int cr = Math.round(255 * f * (1 - hue + hue * r / mx)), cg = Math.round(255 * f * (1 - hue + hue * g / mx)),
            cb = Math.round(255 * f * (1 - hue + hue * b / mx));
        return 0xFF000000 | cr << 16 | cg << 8 | cb;
    }

    static float lum(int c) {
        return 0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255);
    }
}
