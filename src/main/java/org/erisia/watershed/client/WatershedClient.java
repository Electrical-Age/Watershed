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
        modBus.addListener(net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent.class, e -> e.registerPipeline(CellRenderer.CLOUD_PIPELINE));
        modBus.addListener(net.neoforged.neoforge.client.event.RegisterParticleProvidersEvent.class, e -> {
            e.registerSpriteSet(Registry.GUST_LEAF.get(), s -> new GustParticle.Provider(s, 0.12f, 0.012f, 70));
            e.registerSpriteSet(Registry.GUST_DUST.get(), s -> new GustParticle.Provider(s, 0.05f, 0.004f, 50));
            e.registerSpriteSet(Registry.GUST_SNOW.get(), s -> new GustParticle.Provider(s, 0.06f, 0.008f, 70));
        });
        modBus.addListener(RegisterBlockStateModels.class, e -> {
            e.registerModel(StreamBedModel.ID, StreamBedModel.Unbaked.CODEC);
            e.registerModel(StreamFallModel.ID, StreamFallModel.Unbaked.CODEC);
        });
        // tint 0: the ground's own (a grass top's green: the only tinted ground block it replaces); tint 1: the biome's water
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
            }), Registry.STREAM_BED.get(), Registry.STREAM_FALL.get()));
    }
}
