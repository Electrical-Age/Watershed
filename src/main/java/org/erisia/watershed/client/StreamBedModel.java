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
    static final float WATER = 15.2f / 16;   // (high in the groove: low ones read as cracks)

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
            Material.Baked flow = baker.materials().get(new Material(Identifier.withDefaultNamespace("block/water_flow")), () -> "watershed:stream_bed");
            Material.Baked dirt = baker.materials().get(new Material(Identifier.withDefaultNamespace("block/dirt")), () -> "watershed:stream_bed");
            return new StreamBedModel(water, flow, dirt);
        }
    }

    private final Material.Baked water, flow, particle;

    StreamBedModel(Material.Baked water, Material.Baked flow, Material.Baked particle) {
        this.water = water;
        this.flow = flow;
        this.particle = particle;
    }

    /**
     * The groove: pixels within width/2 of a piece, on an 18x18 grid: the block's 16x16 and a pixel of each neighbour
     * round it, so a wall is drawn at the block's edge only where the neighbour's groove doesn't go on (AdventurAgent:
     * reddish slivers at the seams, holes into the block where the two grooves didn't line up). Index (px+1)*18 + pz+1.
     */
    static boolean[] mask(float[] p) {
        boolean[] m = new boolean[18 * 18];
        for (int i = 0; i + 4 < p.length; i += 5) {
            double x1 = p[i], z1 = p[i + 1], x2 = p[i + 2], z2 = p[i + 3], r = Math.max(1.5 / 16, p[i + 4] / 2);   // (at least 3 px: thinner read as a black crack, AdventurAgent)
            for (int px = -1; px <= 16; px++)
                for (int pz = -1; pz <= 16; pz++) {
                    double x = (px + 0.5) / 16, z = (pz + 0.5) / 16;
                    double dx = x2 - x1, dz = z2 - z1, l2 = dx * dx + dz * dz;
                    double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((x - x1) * dx + (z - z1) * dz) / l2));
                    double ex = x1 + t * dx - x, ez = z1 + t * dz - z;
                    if (ex * ex + ez * ez <= r * r) m[(px + 1) * 18 + pz + 1] = true;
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
        boolean[] m = pieces == null ? new boolean[18 * 18] : mask(pieces);
        // the water: as wide as the flow (Baughn: beds sized for the p99 flow, usually running below their banks)
        Float wet = data.get(StreamBedEntity.WET);
        boolean[] wm = m;
        if (pieces != null && wet != null) {
            float[] wp = pieces.clone();
            boolean any = false;
            for (int i = 0; i + 4 < wp.length; i += 5) {
                double f = org.erisia.watershed.core.FlowStats.waterWidth(pieces[i + 4], wet);
                wp[i + 4] = (float) (pieces[i + 4] * f);
                any |= f > 0.02;
            }
            wm = any ? mask(wp) : new boolean[18 * 18];
        }
        QuadCollection.Builder qb = new QuadCollection.Builder();
        MutableQuad q = new MutableQuad();
        // the ground's bottom whole; its sides whole below the groove, and above it only where the groove doesn't reach
        // the edge (a stream bed doesn't occlude its neighbours, so a full side would stand across the next bed's groove)
        float floor = 1 - DEPTH / 16f;
        for (Direction d : Direction.values()) {
            if (d == Direction.UP || face[d.get3DDataValue()] == null) continue;
            BakedQuad src = face[d.get3DDataValue()];
            if (d == Direction.DOWN) {
                box(q, qb, src, d, 0, 0, 0, 1, 0, 1, true);
                continue;
            }
            box(q, qb, src, d, 0, 0, 0, 1, floor, 1, true);
            boolean bedNext = level.getBlockState(pos.relative(d)).getBlock() instanceof org.erisia.watershed.StreamBedBlock;
            for (int i = 0; i < 16; i++) {
                int px = d == Direction.WEST ? 0 : d == Direction.EAST ? 15 : i, pz = d == Direction.NORTH ? 0 : d == Direction.SOUTH ? 15 : i;
                float a0 = i / 16f, a1 = (i + 1) / 16f, top1 = 1;
                if (at(m, px, pz)) {
                    if (bedNext) continue;   // (the groove goes on into the next bed)
                    top1 = at(wm, px, pz) ? WATER : 1;   // (closed; where water runs, up to its surface, which spills over)
                }
                if (d.getAxis() == Direction.Axis.X) box(q, qb, src, d, 0, floor, a0, 1, top1, a1, !at(m, px, pz));
                else box(q, qb, src, d, a0, floor, 0, a1, top1, 1, !at(m, px, pz));
            }
        }
        // over a ledge (AdventurAgent: the groove stopped at a 1-block step): where the groove leaves the block on a side
        // whose neighbour isn't solid, the water falls down that side to the bed below: a sheet FALL thick (Baughn: a flat
        // quad had no depth and left its edges open), its outer face, its two ends and its top, down to the lower bed's
        // water. Where a groove reaches a side whose neighbour isn't a stream bed (no groove goes on), the side is closed
        // above the floor (to the water's height where it falls), else you saw under the water (Baughn)
        boolean[][] falls = new boolean[4][16];
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos np = pos.relative(d);
            BlockState ns = level.getBlockState(np);
            if (ns.isSolidRender() || !ns.getFluidState().isEmpty()) continue;   // (into a stream or lake: no fall)
            boolean[] f = falls[d.get2DDataValue()];
            // how far it falls: down past the open blocks to whatever stops it (Baughn: over a taller step the sheet
            // hung in mid-air, a waterfall out of the wall)
            float drop = 1 - WATER + 1;
            // (only within the section below: the mesher's region holds just the neighbouring sections; reading further
            // crashed Baughn's client)
            int jmax = Math.min(24, np.getY() - (((pos.getY() >> 4) - 1) << 4));
            for (int j = 1; j <= jmax; j++) {
                BlockState b = level.getBlockState(np.below(j));
                if (!b.isSolidRender() && b.getFluidState().isEmpty() && !(b.getBlock() instanceof org.erisia.watershed.StreamBedBlock)) continue;
                float surface = b.getBlock() instanceof org.erisia.watershed.StreamBedBlock ? WATER - j : !b.getFluidState().isEmpty() ? 1 - j - 0.1f : 1 - j;
                drop = WATER - surface;
                break;
            }
            for (int i = 0; i < 16; i++) {
                int px = d == Direction.WEST ? 0 : d == Direction.EAST ? 15 : i, pz = d == Direction.NORTH ? 0 : d == Direction.SOUTH ? 15 : i;
                int ox = px + d.getStepX(), oz = pz + d.getStepZ();
                f[i] = at(wm, px, pz) && at(m, ox, oz) && downstream(pieces, d);   // (AdventurAgent: a fall where the bed rose read as water climbing)
            }
            for (int i = 0; i < 16; ) {
                if (!f[i]) {
                    i++;
                    continue;
                }
                int i0 = i;
                while (i < 16 && f[i]) i++;
                fall(q, qb, d, i0 / 16f, i / 16f, drop);
            }
        }        BakedQuad top = face[Direction.UP.get3DDataValue()], side = face[Direction.NORTH.get3DDataValue()];
        for (int px = 0; px < 16; px++) {
            int pz = 0;
            while (pz < 16) {
                boolean g = at(m, px, pz);
                int z0 = pz;
                while (pz < 16 && at(m, px, pz) == g) pz++;
                float x0 = px / 16f, x1 = (px + 1) / 16f, za = z0 / 16f, zb = pz / 16f;
                if (!g) {
                    if (top != null) box(q, qb, top, Direction.UP, x0, 1, za, x1, 1, zb, true);
                } else {
                    if (top != null) box(q, qb, top, Direction.UP, x0, floor, za, x1, floor, zb, false);   // (the groove's floor)
                }
            }
        }
        // the water, where the flow reaches
        for (int px = 0; px < 16; px++) {
            int pz = 0;
            while (pz < 16) {
                boolean g = at(wm, px, pz);
                int z0 = pz;
                while (pz < 16 && at(wm, px, pz) == g) pz++;
                float x0 = px / 16f, x1 = (px + 1) / 16f, za = z0 / 16f, zb = pz / 16f;
                if (g) {
                    q.reset().setSprite(water, com.mojang.blaze3d.platform.Transparency.NONE).setTintIndex(1).setColor(0xFFD4D4D4);   // (a touch darker: brighter than vanilla water otherwise)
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
                    if (!at(m, px, pz)) continue;
                    float x0 = px / 16f, x1 = (px + 1) / 16f, z0 = pz / 16f, z1 = (pz + 1) / 16f;
                    if (!at(m, px - 1, pz)) wall(q, qb, side, Direction.EAST, x0, z0, x0, z1, floor);
                    if (!at(m, px + 1, pz)) wall(q, qb, side, Direction.WEST, x1, z0, x1, z1, floor);
                    if (!at(m, px, pz - 1)) wall(q, qb, side, Direction.SOUTH, x0, z0, x1, z0, floor);
                    if (!at(m, px, pz + 1)) wall(q, qb, side, Direction.NORTH, x0, z1, x1, z1, floor);
                }
        parts.add(new SimpleModelWrapper(qb.build(), true, particle));
    }

    /** A fall's thickness out from the block's side (blocks). */
    static final float FALL = 2 / 16f;

    /** The falling sheet off side d over a0..a1 along it: outer face, both ends and its top, drop blocks down. */
    void fall(MutableQuad q, QuadCollection.Builder qb, Direction d, float a0, float a1, float drop) {
        float y0 = WATER - drop, y1 = WATER;
        float n0 = d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1 : -FALL, n1 = n0 + FALL;
        boolean x = d.getAxis() == Direction.Axis.X;
        float x0 = x ? n0 : a0, x1 = x ? n1 : a1, z0 = x ? a0 : n0, z1 = x ? a1 : n1;
        Direction e0 = x ? Direction.NORTH : Direction.WEST, e1 = x ? Direction.SOUTH : Direction.EAST;
        for (Direction f : new Direction[]{d, e0, e1, Direction.UP}) {
            q.reset().setSprite(f == Direction.UP ? water : flow, com.mojang.blaze3d.platform.Transparency.NONE).setTintIndex(1).setColor(0xFFD4D4D4);
            q.setCubeFace(f, new org.joml.Vector3f(x0, y0, z0), new org.joml.Vector3f(x1, y1, z1));
            q.bakeUvsFromPosition();
            q.setAmbientOcclusion(false);
            qb.addUnculledFace(q.toBakedQuad());
        }
    }

    /** Does a piece run out of the block towards side d (its direction, x1 to x2, is downstream)? */
    static boolean downstream(float[] p, Direction d) {
        if (p == null) return false;
        for (int i = 0; i + 4 < p.length; i += 5) {
            double dx = p[i + 2] - p[i], dz = p[i + 3] - p[i + 1], l = Math.hypot(dx, dz);
            if (l > 1e-6 && (dx * d.getStepX() + dz * d.getStepZ()) / l > 0.2) return true;
        }
        return false;
    }

    static boolean at(boolean[] m, int px, int pz) {
        return m[(px + 1) * 18 + pz + 1];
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
        q.setAmbientOcclusion(false);   // (AdventurAgent: AO made the 2-pixel walls near black)
        q.setShadeOverride(Direction.UP);   // (and the faces turned from the light stayed a dark sawtooth: shade them as tops)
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
