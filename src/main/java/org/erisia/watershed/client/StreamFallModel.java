package org.erisia.watershed.client;

import com.mojang.serialization.MapCodec;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.ModelBaker;
import net.minecraft.client.resources.model.ResolvableModel;
import net.minecraft.client.resources.model.SimpleModelWrapper;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.DynamicBlockStateModel;
import net.neoforged.neoforge.client.model.block.CustomUnbakedBlockStateModel;
import net.neoforged.neoforge.client.model.quad.MutableQuad;
import org.erisia.watershed.StreamBedEntity;
import org.erisia.watershed.StreamFallBlock;
import org.joml.Vector3f;

import java.util.List;

/**
 * Falling water (StreamFallBlock): a sheet SHEET thick against the side the water comes from, as wide as the stream's
 * water where it meets that side (StreamBedModel.waterMask of the pieces through the column), the whole block high, or up to
 * the upper bed's water in the top block (with a surface there). The flowing water sprite, the biome's water tint, no AO
 * and shaded as a top (the old falls' vertical faces came out dark). Blockstate: {"type": "watershed:stream_fall"}.
 */
public final class StreamFallModel implements DynamicBlockStateModel {
    public static final Identifier ID = Identifier.fromNamespaceAndPath("watershed", "stream_fall");
    static final float SHEET = 3 / 16f;

    public record Unbaked() implements CustomUnbakedBlockStateModel {
        public static final MapCodec<Unbaked> CODEC = MapCodec.unit(new Unbaked());

        @Override
        public MapCodec<? extends CustomUnbakedBlockStateModel> codec() {
            return CODEC;
        }

        @Override
        public void resolveDependencies(ResolvableModel.Resolver resolver) {
        }

        @Override
        public BlockStateModel bake(ModelBaker baker) {
            Material.Baked water = baker.materials().get(new Material(Identifier.withDefaultNamespace("block/water_still")), () -> "watershed:stream_fall");
            Material.Baked flow = baker.materials().get(new Material(Identifier.withDefaultNamespace("block/water_flow")), () -> "watershed:stream_fall");
            return new StreamFallModel(water, flow);
        }
    }

    private final Material.Baked water, flow;

    StreamFallModel(Material.Baked water, Material.Baked flow) {
        this.water = water;
        this.flow = flow;
    }

    @Override
    public void collectParts(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, List<BlockStateModelPart> parts) {
        var data = level.getModelData(pos);
        float[] pieces = data.get(StreamBedEntity.PIECES);
        Direction d = state.getValue(StreamFallBlock.FACING);
        boolean top = state.getValue(StreamFallBlock.TOP);
        boolean[] m = pieces == null || pieces.length == 0 ? null : StreamBedModel.waterMask(pieces, data.get(StreamBedEntity.WET), StreamBedModel.mask(pieces));
        QuadCollection.Builder qb = new QuadCollection.Builder();
        MutableQuad q = new MutableQuad();
        // where ballast slopes into the cell, the water runs down over that; from a slope over another one it falls past the lower
        float[] slope = m == null ? null : Slopes.in(level, pos, random);
        BlockPos front = pos.relative(d.getOpposite());
        boolean past = slope != null && level.getBlockState(pos.above()).is(state.getBlock()) && Slopes.in(level, pos.above(), random) != null && !level.getBlockState(front).canOcclude();
        // the pixels along side d that the water reaches (AdventurAgent: sheets as wide as the groove made curtains of a
        // 3-pixel stream); none: nothing drawn
        boolean[] edge = new boolean[16];
        boolean any = false;
        for (int i = 0; i < 16; i++) {
            int px = d == Direction.WEST ? 0 : d == Direction.EAST ? 15 : i, pz = d == Direction.NORTH ? 0 : d == Direction.SOUTH ? 15 : i;
            edge[i] = m != null && StreamBedModel.at(m, px, pz);
            if (edge[i] && slope != null && Slopes.at(slope, d == Direction.EAST ? 16 : px, d == Direction.SOUTH ? 16 : pz) >= 0.9f) {
                edge[i] = false;
                if (past) front(q, qb, d.getOpposite(), i / 16f);
                else {
                    if (StreamBedModel.stream(level.getBlockState(front.below()))) foot(q, qb, d.getOpposite(), i / 16f);
                    for (int k = 0; k < 16; k++) Slopes.water(q, qb, water, slope, d.getAxis() == Direction.Axis.X ? k : i, d.getAxis() == Direction.Axis.X ? i : k);
                }
            }
            any |= edge[i];
        }
        if (!any) {
            parts.add(new SimpleModelWrapper(qb.build(), false, water));
            return;
        }
        float y1 = top ? StreamBedModel.WATER : 1;
        for (int i = 0; i < 16; ) {
            if (!edge[i]) {
                i++;
                continue;
            }
            int i0 = i;
            while (i < 16 && edge[i]) i++;
            sheet(q, qb, d, i0 / 16f, i / 16f, y1, top);
        }
        parts.add(new SimpleModelWrapper(qb.build(), false, water));
    }

    /** A pixel's width of water falling just inside side d, a pixel from a along it. */
    private void front(MutableQuad q, QuadCollection.Builder qb, Direction d, float a) {
        front(q, qb, d, a, 0, 1 + Slopes.OVER);
    }

    /** Where the water over a slope meets the stream at its foot, which stands a little lower. */
    private void foot(MutableQuad q, QuadCollection.Builder qb, Direction d, float a) {
        front(q, qb, d, a, -Slopes.OVER, Slopes.OVER);
    }

    private void front(MutableQuad q, QuadCollection.Builder qb, Direction d, float a, float y0, float y1) {
        boolean x = d.getAxis() == Direction.Axis.X;
        float n = d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1 - 0.05f / 16 : 0.05f / 16, b = a + 1 / 16f;
        q.reset().setSprite(flow, com.mojang.blaze3d.platform.Transparency.TRANSLUCENT).setTintIndex(1).setColor(0xFFD4D4D4);
        q.setCubeFace(d, x ? n : a, 0, x ? a : n, x ? n : b, 1, x ? b : n);
        q.bakeUvsFromPosition();
        for (int i = 0; i < 4; i++) q.setY(i, q.y(i) > 0.5f ? y1 : y0);
        q.setAmbientOcclusion(false);
        q.setShadeOverride(Direction.UP);
        qb.addUnculledFace(q.toBakedQuad());
    }

    /** The sheet against side d over a0..a1 along it: its open face, both ends, and (top) its surface. */
    void sheet(MutableQuad q, QuadCollection.Builder qb, Direction d, float a0, float a1, float y1, boolean top) {
        float n0 = d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1 - SHEET : 0, n1 = n0 + SHEET;
        boolean x = d.getAxis() == Direction.Axis.X;
        float x0 = x ? n0 : a0, x1 = x ? n1 : a1, z0 = x ? a0 : n0, z1 = x ? a1 : n1;
        Direction e0 = x ? Direction.NORTH : Direction.WEST, e1 = x ? Direction.SOUTH : Direction.EAST;
        for (Direction f : new Direction[]{d.getOpposite(), e0, e1, Direction.UP}) {
            if (f == Direction.UP && !top) continue;
            q.reset().setSprite(f == Direction.UP ? water : flow, com.mojang.blaze3d.platform.Transparency.TRANSLUCENT).setTintIndex(1).setColor(0xFFD4D4D4);
            q.setCubeFace(f, new Vector3f(x0, 0, z0), new Vector3f(x1, y1, z1));
            q.bakeUvsFromPosition();
            q.setAmbientOcclusion(false);
            q.setShadeOverride(Direction.UP);
            qb.addUnculledFace(q.toBakedQuad());
        }
    }

    @Override
    public Material.Baked particleMaterial() {
        return water;
    }

    @Override
    public int materialFlags() {
        return BakedQuad.FLAG_TRANSLUCENT | BakedQuad.FLAG_ANIMATED;
    }
}
