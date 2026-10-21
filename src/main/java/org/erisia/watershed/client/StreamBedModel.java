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
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.DynamicBlockStateModel;
import net.neoforged.neoforge.client.model.block.CustomUnbakedBlockStateModel;
import net.neoforged.neoforge.client.model.quad.MutableQuad;
import org.erisia.watershed.StreamBedEntity;

import java.util.ArrayList;
import java.util.List;

/**
 * The stream bed's model: the ground block it replaced (its own face quads and tint), with a groove two pixels deep
 * along the stream's pieces (StreamBedEntity: a 16x16 pixel mask of everything within width/2 of a piece), its
 * floor and walls in the ground's textures, and water half a pixel under the top (the still water sprite, tint 1:
 * the biome's water colour, StreamBedColors). Blockstate: {"type": "watershed:stream_bed"}.
 */
public final class StreamBedModel implements DynamicBlockStateModel {
    public static final Identifier ID = Identifier.fromNamespaceAndPath("watershed", "stream_bed");
    static final int DEPTH = 2;   // pixels
    static final float WATER = 14.6f / 16;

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
            Material.Baked water = baker.materials().get(new Material(Identifier.withDefaultNamespace("block/water_still")), () -> "watershed:stream_bed");
            Material.Baked dirt = baker.materials().get(new Material(Identifier.withDefaultNamespace("block/dirt")), () -> "watershed:stream_bed");
            return new StreamBedModel(water, dirt);
        }
    }

    private final Material.Baked water, particle;

    StreamBedModel(Material.Baked water, Material.Baked particle) {
        this.water = water;
        this.particle = particle;
    }

    /** The groove: pixels (x, z) within width/2 of a piece. */
    static boolean[] mask(float[] p) {
        boolean[] m = new boolean[256];
        for (int i = 0; i + 4 < p.length; i += 5) {
            double x1 = p[i], z1 = p[i + 1], x2 = p[i + 2], z2 = p[i + 3], r = Math.max(1.0 / 16, p[i + 4] / 2);
            for (int px = 0; px < 16; px++)
                for (int pz = 0; pz < 16; pz++) {
                    double x = (px + 0.5) / 16, z = (pz + 0.5) / 16;
                    double dx = x2 - x1, dz = z2 - z1, l2 = dx * dx + dz * dz;
                    double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((x - x1) * dx + (z - z1) * dz) / l2));
                    double ex = x1 + t * dx - x, ez = z1 + t * dz - z;
                    if (ex * ex + ez * ez <= r * r) m[px * 16 + pz] = true;
                }
        }
        return m;
    }

    @Override
    public void collectParts(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, List<BlockStateModelPart> parts) {
        var data = level.getModelData(pos);
        BlockState host = data.get(StreamBedEntity.HOST);
        float[] pieces = data.get(StreamBedEntity.PIECES);
        if (host == null) host = Blocks.DIRT.defaultBlockState();
        List<BlockStateModelPart> hp = new ArrayList<>();
        net.minecraft.client.Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(host).collectParts(level, pos, host, random, hp);
        BakedQuad[] face = new BakedQuad[6];
        for (Direction d : Direction.values())
            for (BlockStateModelPart p : hp) {
                var qs = p.getQuads(d);
                if (qs.isEmpty()) qs = p.getQuads(null);
                if (!qs.isEmpty()) {
                    face[d.get3DDataValue()] = qs.get(0);
                    break;
                }
            }
        boolean[] m = pieces == null ? new boolean[256] : mask(pieces);
        QuadCollection.Builder qb = new QuadCollection.Builder();
        MutableQuad q = new MutableQuad();
        // the ground's sides and bottom whole; its top where there's no groove (rows of pixels merged)
        for (Direction d : Direction.values()) {
            if (d == Direction.UP || face[d.get3DDataValue()] == null) continue;
            q.reset().setFrom(face[d.get3DDataValue()]);
            q.setCubeFace(d, 0, 0, 0, 1, 1, 1);
            q.bakeUvsFromPosition();
            qb.addCulledFace(d, q.toBakedQuad());
        }
        BakedQuad top = face[Direction.UP.get3DDataValue()], side = face[Direction.NORTH.get3DDataValue()];
        float floor = 1 - DEPTH / 16f;
        for (int px = 0; px < 16; px++) {
            int pz = 0;
            while (pz < 16) {
                boolean g = m[px * 16 + pz];
                int z0 = pz;
                while (pz < 16 && m[px * 16 + pz] == g) pz++;
                float x0 = px / 16f, x1 = (px + 1) / 16f, za = z0 / 16f, zb = pz / 16f;
                if (!g) {
                    if (top != null) box(q, qb, top, Direction.UP, x0, 1, za, x1, 1, zb, true);
                } else {
                    if (top != null) box(q, qb, top, Direction.UP, x0, floor, za, x1, floor, zb, false);   // (the groove's floor)
                    // the water
                    q.reset().setSprite(water, com.mojang.blaze3d.platform.Transparency.NONE).setTintIndex(1).setColor(0xFFFFFFFF);
                    q.setCubeFace(Direction.UP, x0, WATER, za, x1, WATER, zb);
                    q.bakeUvsFromPosition();
                    qb.addUnculledFace(q.toBakedQuad());
                }
            }
        }
        // the groove's walls: where a groove pixel meets ground (inside the block), a wall in the ground's side texture
        if (side != null)
            for (int px = 0; px < 16; px++)
                for (int pz = 0; pz < 16; pz++) {
                    if (!m[px * 16 + pz]) continue;
                    float x0 = px / 16f, x1 = (px + 1) / 16f, z0 = pz / 16f, z1 = (pz + 1) / 16f;
                    if (px > 0 && !m[(px - 1) * 16 + pz]) wall(q, qb, side, Direction.EAST, x0, z0, x0, z1, floor);
                    if (px < 15 && !m[(px + 1) * 16 + pz]) wall(q, qb, side, Direction.WEST, x1, z0, x1, z1, floor);
                    if (pz > 0 && !m[px * 16 + pz - 1]) wall(q, qb, side, Direction.SOUTH, x0, z0, x1, z0, floor);
                    if (pz < 15 && !m[px * 16 + pz + 1]) wall(q, qb, side, Direction.NORTH, x0, z1, x1, z1, floor);
                }
        parts.add(new SimpleModelWrapper(qb.build(), true, particle));
    }

    static void box(MutableQuad q, QuadCollection.Builder qb, BakedQuad src, Direction d, float x0, float y0, float z0, float x1, float y1, float z1,
                    boolean culled) {
        q.reset().setFrom(src);
        q.setCubeFace(d, x0, y0, z0, x1, y1, z1);
        q.bakeUvsFromPosition();
        if (culled) qb.addCulledFace(d, q.toBakedQuad());
        else qb.addUnculledFace(q.toBakedQuad());
    }

    /** A wall facing d, a pixel wide, from the groove floor to the top, at the given edge. */
    static void wall(MutableQuad q, QuadCollection.Builder qb, BakedQuad src, Direction d, float xa, float za, float xb, float zb, float floor) {
        q.reset().setFrom(src);
        q.setCubeFace(d, Math.min(xa, xb), floor, Math.min(za, zb), Math.max(xa, xb), 1, Math.max(za, zb));
        q.bakeUvsFromPosition();
        q.setTintIndex(-1);   // (a grass block's side has no tint; its top's tint would turn the dirt green)
        qb.addUnculledFace(q.toBakedQuad());
    }

    @Override
    public Material.Baked particleMaterial() {
        return particle;
    }

    @Override
    public int materialFlags() {
        return 0;
    }
}
