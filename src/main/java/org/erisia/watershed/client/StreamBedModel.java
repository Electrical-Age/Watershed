package org.erisia.watershed.client;

import com.mojang.blaze3d.platform.Transparency;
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
 * The stream bed's model: the ground block it replaced (its own faces and tint) with the stream's bed cut into its top,
 * drawn a pixel at a time on the block's 16 x 16 grid (Baughn 2026-10-24: the single-voxel edges looked too clean; a
 * variable, U-ish bed, texture variation, still Minecraft):
 * <ul>
 *   <li>the bed: pixels within the stream's half-width of its pieces (StreamBedEntity), the half-width wobbling a pixel or
 *       two by a smooth noise on world pixel coordinates, so neighbouring beds agree;</li>
 *   <li>U-shaped: a pixel's depth falls off from the stream's middle to a pixel at its edge (DEPTH for a brook, more for
 *       a wider stream), so the dry margins step down;</li>
 *   <li>its floor a mix of vanilla textures in patches (gravel, coarse dirt, sand, mud, clay, cobblestone) chosen by a
 *       noise and by how fast the stream runs there (StreamBedEntity.SPEED);</li>
 *   <li>water half a pixel under the top over the pixels the flow covers (FlowStats.waterWidth), translucent, the biome's
 *       water colour (tint 1);</li>
 *   <li>every pixel a column: its top (ground or bed floor), the risers to its lower neighbours inside the block, and on
 *       the block's edge its outward face up to its own height (a lower neighbour, bed or air, sees it; no two faces
 *       share a plane facing the same way, which z-fought).</li>
 * </ul>
 * Blockstate: {"type": "watershed:stream_bed"}.
 */
public final class StreamBedModel implements DynamicBlockStateModel {
    public static final Identifier ID = Identifier.fromNamespaceAndPath("watershed", "stream_bed");
    static final int DEPTH = 2;   // pixels, a brook's middle
    static final float WATER = 15.2f / 16;   // (high in the groove: low ones read as cracks)

    /** The floor textures, in the order of the indices below. */
    static final String[] FLOORS = {"gravel", "coarse_dirt", "sand", "mud", "clay", "cobblestone", "dirt"};
    static final int GRAVEL = 0, COARSE = 1, SAND = 2, MUD = 3, CLAY = 4, COBBLE = 5, DIRT = 6;
    /** floorOf's answer for the ground's own top (grass running down to the water). */
    static final int GROUND = -2;
    /** The bed's outer part (in() below this): its margin, mostly above the water, in soft, dark soil. */
    static final float MARGIN = 0.4f;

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
            Material.Baked[] floors = new Material.Baked[FLOORS.length];
            for (int i = 0; i < floors.length; i++)
                floors[i] = baker.materials().get(new Material(Identifier.withDefaultNamespace("block/" + FLOORS[i])), () -> "watershed:stream_bed");
            return new StreamBedModel(water, dirt, floors);
        }
    }

    private final Material.Baked water, particle;
    private final Material.Baked[] floors;

    StreamBedModel(Material.Baked water, Material.Baked particle, Material.Baked[] floors) {
        this.water = water;
        this.particle = particle;
        this.floors = floors;
    }

    /** Smooth value noise on world pixel coordinates, features about `scale` pixels, 0..1. */
    static float noise(int wx, int wz, int scale, int salt) {
        float fx = wx / (float) scale, fz = wz / (float) scale;
        int ix = (int) Math.floor(fx), iz = (int) Math.floor(fz);
        float u = fx - ix, v = fz - iz;
        u = u * u * (3 - 2 * u);
        v = v * v * (3 - 2 * v);
        float a = hash(ix, iz, salt), b = hash(ix + 1, iz, salt), c = hash(ix, iz + 1, salt), d = hash(ix + 1, iz + 1, salt);
        return (a + (b - a) * u) + ((c + (d - c) * u) - (a + (b - a) * u)) * v;
    }

    static float hash(int x, int z, int salt) {
        int h = x * 0x27d4eb2d ^ z * 0x165667b1 ^ salt * 0x61c88647;
        h ^= h >>> 15;
        h *= 0x2c1b3c6d;
        h ^= h >>> 12;
        return (h & 0xFFFFFF) / (float) 0x1000000;
    }

    /**
     * Per pixel of the 18 x 18 grid (the block's 16 x 16 and a pixel of each neighbour round it; index (px+1)*18 + pz+1):
     * how far into the bed it is, 0 at the bank to 1 in the stream's middle, or -1 outside. The half-width wobbles by
     * +-1.5 pixels (noise on world pixels: bx, bz are the block's coordinates; 0, 0 for none), and is at least 1.5 pixels
     * (thinner read as a black crack, AdventurAgent). scale, per piece, narrows it (the water's width within the bed).
     */
    static float[] bed(float[] p, int bx, int bz, boolean wobble, float[] scale) {
        float[] in = new float[18 * 18];
        java.util.Arrays.fill(in, -1);
        if (p == null) return in;
        for (int i = 0; i + 4 < p.length; i += 5) {
            double x1 = p[i], z1 = p[i + 1], x2 = p[i + 2], z2 = p[i + 3];
            double r0 = Math.max(1.5 / 16, p[i + 4] / 2) * (scale == null ? 1 : scale[i / 5]);
            if (r0 <= 0.01) continue;
            double dx = x2 - x1, dz = z2 - z1, l2 = dx * dx + dz * dz;
            for (int px = -1; px <= 16; px++)
                for (int pz = -1; pz <= 16; pz++) {
                    double x = (px + 0.5) / 16, z = (pz + 0.5) / 16;
                    double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((x - x1) * dx + (z - z1) * dz) / l2));
                    double ex = x1 + t * dx - x, ez = z1 + t * dz - z;
                    double r = wobble ? Math.max(1.5 / 16, r0 + (noise(bx * 16 + px, bz * 16 + pz, 5, 11) - 0.5) * 3 / 16) : r0;
                    double f = 1 - Math.sqrt(ex * ex + ez * ez) / r;
                    int k = (px + 1) * 18 + pz + 1;
                    if (f >= 0 && f > in[k]) in[k] = (float) f;
                }
        }
        return in;
    }

    /** The groove (any pixel in the bed) of plain pieces, no wobble: for the falls. */
    static boolean[] mask(float[] p) {
        float[] b = bed(p, 0, 0, false, null);
        boolean[] m = new boolean[b.length];
        for (int i = 0; i < b.length; i++) m[i] = b[i] >= 0;
        return m;
    }

    /** The water's share of each piece's width at wetness wet (FlowStats), or null for the whole bed (no wetness yet). */
    static float[] waterScale(float[] pieces, Float wet) {
        if (pieces == null || wet == null) return null;
        float[] f = new float[pieces.length / 5];
        for (int i = 0; i < f.length; i++) f[i] = (float) org.erisia.watershed.core.FlowStats.waterWidth(pieces[i * 5 + 4], wet);
        return f;
    }

    /** Where the water runs in the groove m (the falls' sheets): as wide as the flow at wetness wet. */
    static boolean[] waterMask(float[] pieces, Float wet, boolean[] m) {
        float[] s = waterScale(pieces, wet);
        if (s == null) return m;
        float[] b = bed(pieces, 0, 0, false, s);
        boolean[] w = new boolean[b.length];
        for (int i = 0; i < b.length; i++) w[i] = b[i] >= 0;
        return w;
    }

    static boolean at(boolean[] m, int px, int pz) {
        return m[(px + 1) * 18 + pz + 1];
    }

    static float at(float[] m, int px, int pz) {
        return m[(px + 1) * 18 + pz + 1];
    }

    /** The bed's depth in its middle (pixels): wider streams cut deeper. */
    static int maxDepth(float[] p) {
        float w = 0;
        if (p != null) for (int i = 4; i < p.length; i += 5) w = Math.max(w, p[i]);
        return w < 1 ? DEPTH : w < 2.5 ? DEPTH + 1 : DEPTH + 2;
    }

    /**
     * A bed pixel's floor texture, in patches by noise. Its margin (in < MARGIN) is soil: dirt, coarse dirt, mud, or the
     * ground's own top where it is grass (AdventurAgent: a bright gravel speckle along every edge outlined the stream).
     * Further in, the mix goes by speed (0 slow .. 2 fast) and the ground it cuts. Fixed by position, not the day's water.
     */
    static int floorOf(int wx, int wz, float in, int speed, BlockState host) {
        if (in < MARGIN) {
            float m = noise(wx, wz, 6, 31), k = noise(wx, wz, 4, 37);
            if ((host.is(Blocks.GRASS_BLOCK) || host.is(Blocks.PODZOL) || host.is(Blocks.MYCELIUM)) && m > 0.55f) return GROUND;
            return k < 0.45f ? DIRT : k < 0.8f ? COARSE : MUD;
        }
        float n = noise(wx, wz, 5, 23), h = hash(wx, wz, 29);
        if (host.is(Blocks.SAND) || host.is(Blocks.RED_SAND)) return n < 0.7f ? SAND : GRAVEL;
        if (host.is(Blocks.GRAVEL) || speed >= 2) return n < 0.55f ? GRAVEL : n < 0.8f ? COBBLE : h < 0.5f ? COARSE : GRAVEL;
        // (sand sparingly: its bright flecks along the banks were noisy, AdventurAgent)
        if (speed == 1) return n < 0.45f ? GRAVEL : n < 0.88f ? COARSE : h < 0.5f ? SAND : CLAY;
        if (host.is(Blocks.MUD)) return n < 0.6f ? MUD : CLAY;
        return n < 0.35f ? MUD : n < 0.6f ? CLAY : n < 0.92f ? COARSE : SAND;
    }

    @Override
    public void collectParts(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, List<BlockStateModelPart> parts) {
        var data = level.getModelData(pos);
        BlockState host = data.get(StreamBedEntity.HOST);
        float[] pieces = data.get(StreamBedEntity.PIECES);
        Integer sp = data.get(StreamBedEntity.SPEED);
        int speed = sp == null ? 1 : sp;
        if (host == null) host = Blocks.DIRT.defaultBlockState();
        List<BlockStateModelPart> hp = new ArrayList<>();
        net.minecraft.client.Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(host).collectParts(level, pos, host, random, hp);
        // per side the host's first quad; on the sides an untinted one if there is (a grass block's sides are dirt plus a
        // tinted overlay: drawn alone, the overlay made bright lime strips along the grooves, AdventurAgent)
        BakedQuad[] face = new BakedQuad[6];
        for (Direction d : Direction.values())
            for (BlockStateModelPart p : hp) {
                var qs = p.getQuads(d);
                if (qs.isEmpty()) qs = p.getQuads(null);
                if (qs.isEmpty()) continue;
                BakedQuad pick = qs.get(0);
                if (d.getAxis().isHorizontal())
                    for (BakedQuad bq : qs)
                        if (!bq.materialInfo().isTinted()) {
                            pick = bq;
                            break;
                        }
                face[d.get3DDataValue()] = pick;
                break;
            }
        int bx = pos.getX(), bz = pos.getZ();
        float[] in = bed(pieces, bx, bz, true, null);
        float[] wet = bed(pieces, bx, bz, true, waterScale(pieces, data.get(StreamBedEntity.WET)));
        int dmax = maxDepth(pieces);
        // each pixel's height in pixels: 16 outside the bed, else 16 - its depth (1 at the bank .. dmax in the middle)
        int[] ht = new int[18 * 18];
        for (int k = 0; k < ht.length; k++) ht[k] = in[k] < 0 ? 16 : 16 - Math.max(1, Math.min(dmax, 1 + (int) Math.floor(in[k] * dmax)));
        QuadCollection.Builder qb = new QuadCollection.Builder();
        MutableQuad q = new MutableQuad();
        BakedQuad top = face[Direction.UP.get3DDataValue()], side = face[Direction.NORTH.get3DDataValue()];
        if (face[Direction.DOWN.get3DDataValue()] != null) box(q, qb, face[Direction.DOWN.get3DDataValue()], Direction.DOWN, 0, 0, 0, 1, 0, 1, true);
        for (int px = 0; px < 16; px++)
            for (int pz = 0; pz < 16; pz++) {
                int h = ht[(px + 1) * 18 + pz + 1];
                float x0 = px / 16f, x1 = (px + 1) / 16f, z0 = pz / 16f, z1 = (pz + 1) / 16f, y = h / 16f;
                boolean bedPx = h < 16;
                int fl = bedPx ? floorOf(bx * 16 + px, bz * 16 + pz, at(in, px, pz), speed, host) : -1;
                // its top: the ground's, or the bed's floor
                if (!bedPx) {
                    if (top != null) box(q, qb, top, Direction.UP, x0, 1, z0, x1, 1, z1, true);
                } else if (fl == GROUND) {
                    if (top != null) box(q, qb, top, Direction.UP, x0, y, z0, x1, y, z1, false);
                } else flat(q, qb, floors[fl], Direction.UP, x0, y, z0, x1, y, z1);
                // its sides down to each lower neighbour inside the block; on the block's edge, down to the bottom
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    int nx = px + d.getStepX(), nz = pz + d.getStepZ();
                    boolean edge = nx < 0 || nx > 15 || nz < 0 || nz > 15;
                    int nh = edge ? 0 : ht[(nx + 1) * 18 + nz + 1];
                    if (nh >= h) continue;
                    float lo = nh / 16f;
                    float fx0 = d == Direction.EAST ? x1 : x0, fx1 = d == Direction.WEST ? x0 : x1;
                    float fz0 = d == Direction.SOUTH ? z1 : z0, fz1 = d == Direction.NORTH ? z0 : z1;
                    if (edge) {
                        // the block's own side, as the host draws it (culled against a full block)
                        BakedQuad src = face[d.get3DDataValue()];
                        if (src != null) box(q, qb, src, d, fx0, 0, fz0, fx1, y, fz1, true);
                    } else if (!bedPx || fl == GROUND) {
                        if (side != null) wall(q, qb, side, d, fx0, lo, fz0, fx1, y, fz1);   // (the bank)
                    } else flat(q, qb, floors[fl], d, fx0, lo, fz0, fx1, y, fz1);   // (a step in the bed)
                }
            }
        // the water, where the flow reaches: translucent, so the bed shows through
        for (int px = 0; px < 16; px++)
            for (int pz = 0; pz < 16; pz++) {
                if (at(wet, px, pz) < 0 || ht[(px + 1) * 18 + pz + 1] >= 16) continue;
                q.reset().setSprite(water, Transparency.TRANSLUCENT).setTintIndex(1).setColor(0xFFD4D4D4);   // (a touch darker: brighter than vanilla water otherwise)
                q.setCubeFace(Direction.UP, px / 16f, WATER, pz / 16f, (px + 1) / 16f, WATER, (pz + 1) / 16f);
                q.bakeUvsFromPosition();
                q.setAmbientOcclusion(false);   // (Baughn: dark spots in the water)
                qb.addUnculledFace(q.toBakedQuad());
            }
        parts.add(new SimpleModelWrapper(qb.build(), true, particle));
    }

    /** A face d of a box in a vanilla texture: no tint, no AO, shaded as a top (the bed's floor and its steps). */
    static void flat(MutableQuad q, QuadCollection.Builder qb, Material.Baked m, Direction d, float x0, float y0, float z0, float x1, float y1, float z1) {
        q.reset().setSprite(m, Transparency.NONE);
        q.setCubeFace(d, x0, y0, z0, x1, y1, z1);
        q.bakeUvsFromPosition();
        q.setAmbientOcclusion(false);
        q.setShadeOverride(Direction.UP);
        qb.addUnculledFace(q.toBakedQuad());
    }

    static void box(MutableQuad q, QuadCollection.Builder qb, BakedQuad src, Direction d, float x0, float y0, float z0, float x1, float y1, float z1,
                    boolean culled) {
        q.reset().setFrom(src);
        q.setCubeFace(d, x0, y0, z0, x1, y1, z1);
        q.bakeUvsFromPosition();
        if (culled) qb.addCulledFace(d, q.toBakedQuad());
        else qb.addUnculledFace(q.toBakedQuad());
    }

    /** A bank's face d in the ground's side texture, from its middle rows (a grass side's top rows are its green fringe,
     *  which lined every groove in grass with bright lime, AdventurAgent). */
    static void wall(MutableQuad q, QuadCollection.Builder qb, BakedQuad src, Direction d, float x0, float y0, float z0, float x1, float y1, float z1) {
        q.reset().setFrom(src);
        q.setCubeFace(d, x0, y0, z0, x1, y1, z1);
        q.bakeUvsFromPosition();
        float dv = q.sprite().getV(0.5f) - q.sprite().getV(0f);
        for (int i = 0; i < 4; i++) q.setUv(i, q.u(i), q.v(i) + dv);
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
        return BakedQuad.FLAG_TRANSLUCENT | BakedQuad.FLAG_ANIMATED;
    }
}
