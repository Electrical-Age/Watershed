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
        modBus.addListener(RegisterBlockStateModels.class, e -> e.registerModel(StreamBedModel.ID, StreamBedModel.Unbaked.CODEC));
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
            }), Registry.STREAM_BED.get()));
    }
}
