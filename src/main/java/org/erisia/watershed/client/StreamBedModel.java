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
import org.erisia.watershed.core.Hash;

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
    static final String[] FLOORS = {"gravel", "coarse_dirt", "sand", "mud", "clay", "cobblestone", "dirt", "mossy_cobblestone"};
    static final int GRAVEL = 0, COARSE = 1, SAND = 2, MUD = 3, CLAY = 4, COBBLE = 5, DIRT = 6, MOSSY = 7;
    /** The plants drawn in the bed (cutout sprites), in the order of the indices below. */
    static final String[] PLANTS = {"short_grass", "fern", "lily_pad"};
    static final int GRASS = 0, FERN = 1, LILY = 2;
    /** Tint indices (WatershedClient): the ground's grass, the biome's water, the floor's shade, a lily pad. */
    static final int TINT_GRASS = 0, TINT_WATER = 1, TINT_FLOOR = 2, TINT_LILY = 3;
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
            Material.Baked[] plants = new Material.Baked[PLANTS.length];
            for (int i = 0; i < plants.length; i++)
                plants[i] = baker.materials().get(new Material(Identifier.withDefaultNamespace("block/" + PLANTS[i])), () -> "watershed:stream_bed");
            return new StreamBedModel(water, dirt, floors, plants);
        }
    }

    private final Material.Baked water, particle;
    private final Material.Baked[] floors, plants;

    StreamBedModel(Material.Baked water, Material.Baked particle, Material.Baked[] floors, Material.Baked[] plants) {
        this.water = water;
        this.particle = particle;
        this.floors = floors;
        this.plants = plants;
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
                    double r = wobble ? Math.max(1.5 / 16, r0 + (Hash.noise(bx * 16 + px, bz * 16 + pz, 5, 11) - 0.5) * 3 / 16) : r0;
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
            float m = Hash.noise(wx, wz, 6, 31), k = Hash.noise(wx, wz, 4, 37);
            if ((host.is(Blocks.GRASS_BLOCK) || host.is(Blocks.PODZOL) || host.is(Blocks.MYCELIUM)) && m > 0.42f) return GROUND;
            return k < 0.45f ? DIRT : k < 0.8f ? COARSE : MUD;
        }
        float n = Hash.noise(wx, wz, 5, 23), h = Hash.hash(wx, wz, 29);
        if (host.is(Blocks.SAND) || host.is(Blocks.RED_SAND)) return n < 0.7f ? SAND : GRAVEL;
        // (moss on the rapids' stones: Baughn 2026-10-24, plants biologically right)
        if (host.is(Blocks.GRAVEL) || speed >= 2) return n < 0.55f ? GRAVEL : n < 0.8f ? (Hash.noise(wx, wz, 3, 53) < 0.45f ? MOSSY : COBBLE)
            : h < 0.5f ? COARSE : GRAVEL;
        // (sand sparingly: its bright flecks along the banks were noisy, AdventurAgent)
        if (speed == 1) return n < 0.45f ? GRAVEL : n < 0.88f ? COARSE : h < 0.5f ? SAND : CLAY;
        if (host.is(Blocks.MUD)) return n < 0.6f ? MUD : CLAY;
        // (clay sparingly too: under the water its pale patches read as snow, AdventurAgent)
        return n < 0.42f ? MUD : n < 0.52f ? CLAY : n < 0.94f ? COARSE : SAND;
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
        for (Direction d : Direction.Plane.HORIZONTAL) if (leaves(pieces, d) && ends(level, pos, d)) bank(in, wet, d, bx, bz);
        int dmax = maxDepth(pieces);
        // each pixel's height in pixels: 16 outside the bed, else 16 - its depth (1 at the bank .. dmax in the middle)
        int[] ht = new int[18 * 18];
        for (int k = 0; k < ht.length; k++) ht[k] = in[k] < 0 ? 16 : 16 - Math.max(1, Math.min(dmax, 1 + (int) Math.floor(in[k] * dmax)));
        QuadCollection.Builder qb = new QuadCollection.Builder();
        MutableQuad q = new MutableQuad();
        BakedQuad top = face[Direction.UP.get3DDataValue()], side = face[Direction.NORTH.get3DDataValue()];
        boolean[] hole = holes(level, pos, ht, pieces);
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
                        // the stream dips underground here: a dark mouth in the bank where the groove meets it
                        // (over the water only, arched: higher in the middle; AdventurAgent: a flat black slit across the
                        // whole groove read as a seam from afar)
                        float wf = at(wet, px, pz);
                        if (bedPx && hole[d.get3DDataValue()] && wf >= 0)
                            mouth(q, qb, d, fx0, y, fz0, fx1, fz1, Math.min(1, WATER + (1 + 4 * (float) Math.sqrt(wf)) / 16));
                    } else if (!bedPx || fl == GROUND) {
                        if (side != null) wall(q, qb, side, d, fx0, lo, fz0, fx1, y, fz1);   // (the bank)
                    } else flat(q, qb, floors[fl], d, fx0, lo, fz0, fx1, y, fz1);   // (a step in the bed)
                }
            }
        // the water, where the flow reaches: translucent, so the bed shows through (and over the slope of ballast beside it)
        float[] slope = level.getBlockState(pos.above()).canOcclude() || stream(level.getBlockState(pos.above())) ? null : Slopes.in(level, pos.above(), random);
        for (int px = 0; px < 16; px++)
            for (int pz = 0; pz < 16; pz++) {
                if (at(wet, px, pz) < 0 || ht[(px + 1) * 18 + pz + 1] >= 16) continue;
                if (slope != null && Slopes.covers(slope, px, pz)) {
                    Slopes.water(q, qb, water, slope, px, pz, 1);
                    continue;
                }
                q.reset().setSprite(water, Transparency.TRANSLUCENT).setTintIndex(TINT_WATER).setColor(0xFFD4D4D4);   // (a touch darker: brighter than vanilla water otherwise)
                q.setCubeFace(Direction.UP, px / 16f, WATER, pz / 16f, (px + 1) / 16f, WATER, (pz + 1) / 16f);
                q.bakeUvsFromPosition();
                q.setAmbientOcclusion(false);   // (Baughn: dark spots in the water)
                qb.addUnculledFace(q.toBakedQuad());
            }
        plants(q, qb, pieces, in, wet, ht, bx, bz, speed);
        parts.add(new SimpleModelWrapper(qb.build(), true, particle));
    }

    /**
     * Per side: does the groove run into solid ground there (the next column wasn't made a bed: a tree, a build, a
     * structure)? Then the stream visibly dips underground (Baughn 2026-10-24: turn the glitch into a feature). Not
     * where the next column is a stream block, or has one just above (the bed steps up there).
     */
    static boolean[] holes(BlockAndTintGetter level, BlockPos pos, int[] ht, float[] pieces) {
        boolean[] out = new boolean[6];
        for (Direction d : Direction.Plane.HORIZONTAL) {
            boolean reaches = false;
            for (int i = 0; i < 16 && !reaches; i++) {
                int px = d == Direction.EAST ? 15 : d == Direction.WEST ? 0 : i, pz = d == Direction.SOUTH ? 15 : d == Direction.NORTH ? 0 : i;
                reaches = ht[(px + 1) * 18 + pz + 1] < 16;
            }
            if (!reaches) continue;
            boolean leaves = leaves(pieces, d);
            BlockPos n = pos.relative(d);
            BlockState ns = level.getBlockState(n), up = level.getBlockState(n.above());
            if (stream(ns) || stream(up) || leaves && ends(level, pos, d)) continue;
            out[d.get3DDataValue()] = ns.canOcclude();
        }
        return out;
    }

    static boolean stream(BlockState s) {
        return s.is(org.erisia.watershed.Registry.STREAM_BED.get()) || s.is(org.erisia.watershed.Registry.STREAM_FALL.get())
            || s.is(org.erisia.watershed.Registry.STREAM_POOL.get());
    }

    /** Does a piece's middle line (cut with a margin round the block) cross side d, and not just by a corner? */
    static boolean leaves(float[] p, Direction d) {
        if (p == null) return false;
        boolean x = d.getAxis() == Direction.Axis.X;
        int at = d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1 : 0;
        for (int i = 0; i + 4 < p.length; i += 5) {
            float o1 = p[i + (x ? 0 : 1)] - at, o2 = p[i + (x ? 2 : 3)] - at, a1 = p[i + (x ? 1 : 0)], a2 = p[i + (x ? 3 : 2)];
            if (o1 * o2 >= 0 || Math.min(Math.abs(o1), Math.abs(o2)) < 0.02f) continue;   // (a new bed's line may end on the side, where it meets the old one)
            float along = a1 + (a2 - a1) * o1 / (o1 - o2);
            if (along > 0.06f && along < 0.94f) return true;
        }
        return false;
    }

    /** Is there open ground at side d, no more stream (a bed beyond it that a dam keeps dry)? Under something that stands there it dips underground. */
    static boolean ends(BlockAndTintGetter level, BlockPos pos, Direction d) {
        BlockPos n = pos.relative(d);
        BlockState ns = level.getBlockState(n), up = level.getBlockState(n.above());
        return !stream(ns) && !stream(up) && ns.canOcclude() && !up.isSolidRender() && up.getFluidState().isEmpty();
    }

    /** A ragged bank a few pixels wide along side d. */
    static void bank(float[] in, float[] wet, Direction d, int bx, int bz) {
        for (int px = -1; px <= 16; px++)
            for (int pz = -1; pz <= 16; pz++) {
                int off = d == Direction.EAST ? 15 - px : d == Direction.WEST ? px : d == Direction.SOUTH ? 15 - pz : pz, k = (px + 1) * 18 + pz + 1;
                float f = (off - 1 - Hash.noise(bx * 16 + px, bz * 16 + pz, 4, 61) * 3) / 6;
                in[k] = f < 0 ? -1 : Math.min(in[k], f);
                wet[k] = f < 0.3f ? -1 : Math.min(wet[k], f);
            }
    }

    /** A mouth: the block's side plane over a water pixel, from its floor up to top, dark, facing back into the bed. */
    void mouth(MutableQuad q, QuadCollection.Builder qb, Direction d, float x0, float y, float z0, float x1, float z1, float top) {
        q.reset().setSprite(particle, Transparency.NONE).setColor(0xFF161310);
        float e = 0.004f;   // (just inside the plane: the next block's own face may be drawn on it)
        float ox = -d.getStepX() * e, oz = -d.getStepZ() * e;
        q.setCubeFace(d.getOpposite(), x0 + ox, y, z0 + oz, x1 + ox, top, z1 + oz);
        q.bakeUvsFromPosition();
        q.setAmbientOcclusion(false);
        q.setShadeOverride(Direction.UP);
        qb.addUnculledFace(q.toBakedQuad());
    }

    /** The widest piece's width (blocks). */
    static float width(float[] p) {
        float w = 0;
        if (p != null) for (int i = 4; i < p.length; i += 5) w = Math.max(w, p[i]);
        return w;
    }

    /**
     * Plants where they would grow (Baughn 2026-10-24: scattered plants round and in the water, biologically right):
     * rushes and sedges (grass and fern tufts) on the margins and in the shallow edge water of slow and middling streams,
     * none in rapids; lily pads only on slow, wide water (pools, not brooks). Up to a few per block, fixed by position.
     */
    void plants(MutableQuad q, QuadCollection.Builder qb, float[] pieces, float[] in, float[] wet, int[] ht, int bx, int bz, int speed) {
        if (pieces == null || speed >= 2) return;
        int tufts = 0;
        for (int t = 0; t < 8 && tufts < 3; t++) {
            int px = (int) (Hash.hash(bx, bz, 101 + t) * 16), pz = (int) (Hash.hash(bx, bz, 201 + t) * 16);
            float f = at(in, px, pz);
            if (f < 0 || f > 0.6f) continue;   // (the margin and the shallow edge, not the stream's middle)
            if (Hash.hash(bx * 16 + px, bz * 16 + pz, 301) > (speed == 0 ? 0.55f : 0.3f)) continue;
            int sprite = Hash.hash(bx * 16 + px, bz * 16 + pz, 307) < 0.3f ? FERN : GRASS;
            float size = (7 + Hash.hash(bx * 16 + px, bz * 16 + pz, 311) * 5) / 16;   // 7-12 pixels
            float y = ht[(px + 1) * 18 + pz + 1] / 16f;
            if (at(wet, px, pz) >= 0) y = Math.max(y, WATER - 1.5f / 16);   // (standing in the water: only the part above it shows much)
            cross(q, qb, plants[sprite], TINT_GRASS, (px + 0.5f) / 16, y, (pz + 0.5f) / 16, size,
                Hash.hash(bx * 16 + px, bz * 16 + pz, 313) * (float) Math.PI);
            tufts++;
        }
        if (speed == 0 && width(pieces) >= 1.75f && Hash.hash(bx, bz, 401) < 0.35f) {
            // a lily pad on open water: a spot well inside the flow, the pad within the block
            for (int t = 0; t < 4; t++) {
                int px = 3 + (int) (Hash.hash(bx, bz, 411 + t) * 10), pz = 3 + (int) (Hash.hash(bx, bz, 421 + t) * 10);
                if (at(wet, px, pz) < 0.35f) continue;
                float r = Math.min((4 + Hash.hash(bx, bz, 431) * 2) / 16, Math.min(Math.min(px + 0.5f, 15.5f - px), Math.min(pz + 0.5f, 15.5f - pz)) / 16);
                pad(q, qb, plants[LILY], (px + 0.5f) / 16, WATER + 0.25f / 16, (pz + 0.5f) / 16, r, (int) (Hash.hash(bx, bz, 441) * 4));
                break;
            }
        }
    }

    /** A plant as vanilla draws a cross: two upright planes through (x, y, z), both sides, size wide and tall, turned by a. */
    static void cross(MutableQuad q, QuadCollection.Builder qb, Material.Baked m, int tint, float x, float y, float z, float size, float a) {
        for (int k = 0; k < 2; k++) {
            double ang = a + k * Math.PI / 2;
            float dx = (float) Math.cos(ang) * size / 2, dz = (float) Math.sin(ang) * size / 2;
            for (int side = 0; side < 2; side++) {
                float sx = side == 0 ? dx : -dx, sz = side == 0 ? dz : -dz;
                q.reset().setSprite(m, Transparency.TRANSPARENT).setTintIndex(tint);
                q.setPosition(0, x - sx, y + size, z - sz).setUvFromSprite(0, 0, 0);
                q.setPosition(1, x - sx, y, z - sz).setUvFromSprite(1, 0, 1);
                q.setPosition(2, x + sx, y, z + sz).setUvFromSprite(2, 1, 1);
                q.setPosition(3, x + sx, y + size, z + sz).setUvFromSprite(3, 1, 0);
                for (int i = 0; i < 4; i++) q.setNormal(i, 0, 1, 0);
                q.setDirection(Direction.UP);
                q.setShadeOverride(Direction.UP);
                q.setAmbientOcclusion(false);
                qb.addUnculledFace(q.toBakedQuad());
            }
        }
    }

    /** A lily pad: a flat square of half-size r on the water at (x, y, z), its texture turned by rot quarters. */
    static void pad(MutableQuad q, QuadCollection.Builder qb, Material.Baked m, float x, float y, float z, float r, int rot) {
        float[][] uv = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};
        q.reset().setSprite(m, Transparency.TRANSPARENT).setTintIndex(TINT_LILY);
        q.setCubeFace(Direction.UP, x - r, y, z - r, x + r, y, z + r);
        for (int i = 0; i < 4; i++) q.setUvFromSprite(i, uv[(i + rot) % 4][0], uv[(i + rot) % 4][1]);
        q.setAmbientOcclusion(false);
        qb.addUnculledFace(q.toBakedQuad());
    }

    /** A face d of a box in a vanilla texture, shaded by the biome (TINT_FLOOR: darker where the grass is), no AO, shaded
     *  as a top (the bed's floor and its steps). */
    static void flat(MutableQuad q, QuadCollection.Builder qb, Material.Baked m, Direction d, float x0, float y0, float z0, float x1, float y1, float z1) {
        q.reset().setSprite(m, Transparency.NONE).setTintIndex(TINT_FLOOR);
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
        q.setTintIndex(TINT_FLOOR);   // (not the grass top's tint, which turned the dirt green; the floor's shade, or the
                                      // bright risers made orange dashes along the bed in a dark forest, AdventurAgent)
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
