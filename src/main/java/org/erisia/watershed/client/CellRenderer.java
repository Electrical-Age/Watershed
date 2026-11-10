package org.erisia.watershed.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import org.erisia.watershed.Weather;

import java.util.ArrayList;
import java.util.List;

/**
 * Showers seen from afar (notes/hydro/STEP3-PLAN.md). Each cell in the feed draws:
 * <ul>
 *   <li>a cloud: a cluster of soft round puffs (camera-facing discs, opaque in the middle, fading to nothing at the
 *       rim), heaped over the cell, dark at the base and lighter on top, tinted by the sky's cloud colour (dusk, night);
 *       AdventurAgent: a flat disc read as a saucer, and edge-on it vanished;</li>
 *   <li>a rain shaft: a camera-facing vertical sheet, soft at the sides, in streaks of varying strength, from the cloud
 *       base down to the ground under the cell (its mean height from the server), leaning with the wind.</li>
 * </ul>
 * Untextured translucent quads, no terrain fog (so they show past the view distance), cells sorted back to front.
 * Near a shower its shaft fades out and vanilla's rain takes over.
 */
public final class CellRenderer {
    static final int RIM = 12;

    /** Textured cloud puffs: position-tex-color, translucent, depth-tested without depth writes, and no terrain fog
     *  (Baughn: the untextured puffs read as overlapping spheres). Watershed's own shader (cloud_puffs, vanilla's
     *  position_tex_color plus the OIT stages), so Fabulous graphics can draw them order-independently. */
    static final com.mojang.renderpearl.api.pipeline.RenderPipeline.Snippet CLOUD_SNIPPET =
        // (no colour target here: a snippet's targets win over the OIT stages' own, and mixed blends don't build;
        // AdventurAgent: on GUI_TEXTURED_SNIPPET's translucent target every client crashed at startup)
        com.mojang.renderpearl.api.pipeline.RenderPipeline.builder(net.minecraft.client.renderer.RenderPipelines.GLOBALS_SNIPPET)
            .withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.PROJECTION)
            .withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.DYNAMIC_TRANSFORMS)
            .withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.SAMPLER0)
            .withVertexBinding(0, com.mojang.blaze3d.vertex.DefaultVertexFormat.POSITION_TEX_COLOR)
            .withPrimitiveTopology(com.mojang.renderpearl.api.pipeline.PrimitiveTopology.QUADS)
            .withVertexShader(net.minecraft.resources.Identifier.fromNamespaceAndPath(org.erisia.watershed.Watershed.MODID, "core/cloud_puffs"))
            .withFragmentShader(net.minecraft.resources.Identifier.fromNamespaceAndPath(org.erisia.watershed.Watershed.MODID, "core/cloud_puffs"))
            .withDepthStencilState(new com.mojang.renderpearl.api.pipeline.DepthStencilState(com.mojang.renderpearl.api.pipeline.CompareOp.GREATER_THAN_OR_EQUAL, false))
            .withCull(false)
            .buildSnippet();
    public static final com.mojang.renderpearl.api.pipeline.RenderPipeline CLOUD_PIPELINE =
        com.mojang.renderpearl.api.pipeline.RenderPipeline.builder(CLOUD_SNIPPET)
            .withLocation(net.minecraft.resources.Identifier.fromNamespaceAndPath(org.erisia.watershed.Watershed.MODID, "pipeline/cloud_puffs"))
            .withColorTargetState(new com.mojang.renderpearl.api.pipeline.ColorTargetState(com.mojang.renderpearl.api.pipeline.BlendFunction.TRANSLUCENT))
            .build();
    /**
     * The same, for Fabulous graphics: 26.3 draws all translucent custom geometry order-independently there, and a
     * render type without these stages threw "does not have OIT pipelines set up" every frame, crashing the client
     * (nero 2026-11-10).
     */
    public static final net.minecraft.client.renderer.oit.OitPipelineSet OIT_CLOUD_PIPELINES =
        net.minecraft.client.renderer.oit.OitPipelineSet.builder(net.minecraft.resources.Identifier.fromNamespaceAndPath(org.erisia.watershed.Watershed.MODID, "cloud_puffs"),
            com.mojang.renderpearl.api.pipeline.RenderPipeline.builder(CLOUD_SNIPPET)).build();
    static final net.minecraft.resources.Identifier PUFFS = net.minecraft.resources.Identifier.fromNamespaceAndPath(org.erisia.watershed.Watershed.MODID,
        "textures/environment/cloud_puffs.png");
    static net.minecraft.client.renderer.rendertype.RenderType cloudType;
    /** All of this frame's alphas are scaled by this (a sandstorm hides the sky). */
    static float fade = 1;

    static net.minecraft.client.renderer.rendertype.RenderType cloudType() {
        if (cloudType == null) cloudType = net.minecraft.client.renderer.rendertype.RenderType.create("watershed_cloud_puffs",
            net.minecraft.client.renderer.rendertype.RenderSetup.builder(CLOUD_PIPELINE).withTexture("Sampler0", PUFFS)
                .setOitPipelines(OIT_CLOUD_PIPELINES).sortOnUpload().createRenderSetup());
        return cloudType;
    }

    private CellRenderer() {
    }

    record Shower(double x, double z, double r, double strength, boolean thunder, int id, double ground, double dist) {
    }

    static float hash(int a, int b) {
        int h = a * 0x27d4eb2d ^ b * 0x165667b1;
        h ^= h >>> 15;
        h *= 0x2c1b3c6d;
        h ^= h >>> 12;
        return (h & 0xFFFFFF) / (float) 0x1000000;
    }

    public static void submit(SubmitCustomGeometryEvent e) {
        if (!ClientWeather.active()) return;
        var mc = Minecraft.getInstance();
        Weather.Feed f = ClientWeather.feed;
        if (f == null || mc.level == null) return;
        Vec3 cam = e.getLevelRenderState().cameraRenderState.pos;
        float cloudH = e.getLevelRenderState().cloudHeight;
        int sky = e.getLevelRenderState().cloudColor;
        double skyR = ARGB.red(sky) / 255.0, skyG = ARGB.green(sky) / 255.0, skyB = ARGB.blue(sky) / 255.0;
        double base = (Float.isNaN(cloudH) || cloudH < 100 ? 192 : cloudH) - 30;
        long dt = mc.level.getGameTime() - ClientWeather.receivedAt;
        float[] a = f.cells();
        List<Shower> list = new ArrayList<>();
        for (int i = 0; i + Weather.Feed.PER <= a.length; i += Weather.Feed.PER) {
            double cx = a[i] + a[i + 2] * dt, cz = a[i + 1] + a[i + 3] * dt;
            double s = a[i + 5] * ClientWeather.envelope(a[i + 8] + dt, a[i + 7]);
            if (s <= 0.02) continue;
            double ground = a[i + 10];
            int bx = (int) Math.floor(cx), bz = (int) Math.floor(cz);
            if (mc.level.hasChunk(bx >> 4, bz >> 4)) ground = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, bx, bz);
            list.add(new Shower(cx, cz, a[i + 4], s, a[i + 6] != 0, (int) a[i + 9], ground, Math.hypot(cx - cam.x, cz - cam.z)));
        }
        if (list.isEmpty()) return;
        // (our clouds have no fog: in a sandstorm they fade with the view instead; AdventurAgent saw them through it)
        float clear = 1 - Math.min(1, WindFx.storm * 1.3f);
        if (clear <= 0.02f) return;
        fade = clear;
        list.sort((p, q) -> Double.compare(q.dist(), p.dist()));   // (back to front)
        double wu = f.windU(), wv = f.windV(), wm = Math.max(1e-6, Math.hypot(wu, wv));
        double climate = f.climate();
        double time = (mc.level.getGameTime() % 24000) / 20.0;
        e.getSubmitNodeCollector().submitCustomGeometry(e.getPoseStack(), RenderTypes.debugQuads(), (pose, buf) -> {
            for (Shower s : list) {
                double strength = Math.min(1, s.strength());
                double b = base - 34 * hash(s.id(), 911);
                shaft(buf, pose, cam, s, strength * Math.min(1, climate * 1.2), b, wu / wm, wv / wm, Math.min(0.27, wm * 0.03), time, skyR, skyG, skyB);
            }
        });
        e.getSubmitNodeCollector().submitCustomGeometry(e.getPoseStack(), cloudType(), (pose, buf) -> {
            for (Shower s : list) {
                // each its own base height (AdventurAgent: all in one band, they lined up on the horizon like beads)
                double b = base - 34 * hash(s.id(), 911);
                cloud(buf, pose, cam, s, Math.min(1, s.strength()), b, skyR, skyG, skyB);
            }
        });
    }

    /** The rain shaft: a vertical sheet facing the camera, in streaks. */
    static void shaft(VertexConsumer buf, PoseStack.Pose pose, Vec3 cam, Shower s, double rainy, double base, double ux, double uz,
                      double leanPerBlock, double time, double sr, double sg, double sb) {
        // near or under it, vanilla's rain takes over
        double near = Math.max(0, Math.min(1, (s.dist() - s.r() * 0.6) / 40));
        double alpha = 0.38 * rainy * near;
        if (alpha < 0.01) return;
        double h = Math.max(8, base - s.ground()), lean = leanPerBlock * h;
        double tx = s.x(), tz = s.z(), gx = s.x() + ux * lean, gz = s.z() + uz * lean;
        // the sheet's across-direction: horizontal, square to the line of sight
        double vx = tx - cam.x, vz = tz - cam.z, vl = Math.max(1e-6, Math.hypot(vx, vz));
        double rx = -vz / vl, rz = vx / vl;
        double w = s.r() * 0.62;
        int strips = 10;
        int[] col = s.thunder() ? new int[]{(int) (78 * sr), (int) (80 * sg), (int) (92 * sb)} : new int[]{(int) (138 * sr), (int) (146 * sg), (int) (160 * sb)};
        for (int k = 0; k < strips; k++) {
            double u0 = -1 + 2.0 * k / strips, u1 = -1 + 2.0 * (k + 1) / strips;
            // soft sides (a cosine across), and streaks that shift slowly
            double side0 = Math.cos(Math.PI / 2 * u0), side1 = Math.cos(Math.PI / 2 * u1);
            double streak = 0.6 + 0.4 * hash(s.id(), k + (int) (time / 7) * 31);
            int at0 = (int) (255 * alpha * side0 * streak), at1 = (int) (255 * alpha * side1 * streak);
            // top half: full; bottom: fading a little towards the ground
            double my = base - h * 0.55, mx = tx + (gx - tx) * 0.55, mz = tz + (gz - tz) * 0.55;
            quad(buf, pose, cam,
                tx + rx * w * u0, base, tz + rz * w * u0, (int) (at0 * 0.5),
                tx + rx * w * u1, base, tz + rz * w * u1, (int) (at1 * 0.5),
                mx + rx * w * u1, my, mz + rz * w * u1, at1,
                mx + rx * w * u0, my, mz + rz * w * u0, at0, col);
            quad(buf, pose, cam,
                mx + rx * w * u0, my, mz + rz * w * u0, at0,
                mx + rx * w * u1, my, mz + rz * w * u1, at1,
                gx + rx * w * 0.9 * u1, s.ground(), gz + rz * w * 0.9 * u1, (int) (at1 * 0.8),
                gx + rx * w * 0.9 * u0, s.ground(), gz + rz * w * 0.9 * u0, (int) (at0 * 0.8), col);
        }
    }

    /** The cloud: textured puffs heaped over the cell (flat-bottomed, billowing up), darker below. */
    static void cloud(VertexConsumer buf, PoseStack.Pose pose, Vec3 cam, Shower s, double strength, double base, double sr, double sg, double sb) {
        int n = 14 + (int) (s.r() / 10);
        double top = (14 + s.r() * 0.22) * (s.thunder() ? 1.7 : 1);   // (bigger showers tower higher)
        double[][] puffs = new double[n][];
        for (int k = 0; k < n; k++) {
            double ang = 2 * Math.PI * hash(s.id(), 3 * k), rad = s.r() * 0.8 * Math.sqrt(hash(s.id(), 3 * k + 1));
            double size = s.r() * (0.22 + 0.2 * hash(s.id(), 7 * k + 5)) * (0.75 + 0.25 * strength);
            // the base is flat: puffs sit on it, the middle ones heaped higher
            double y = base + size * 0.35 + top * Math.pow(hash(s.id(), 3 * k + 2), 1.3) * (1 - 0.6 * rad / s.r());
            double px = s.x() + rad * Math.cos(ang), pz = s.z() + rad * Math.sin(ang);
            puffs[k] = new double[]{px, y, pz, size, -Math.hypot(px - cam.x, Math.hypot(y - cam.y, pz - cam.z)), k};
        }
        java.util.Arrays.sort(puffs, (p, q) -> Double.compare(p[4], q[4]));   // (far to near)
        double a = Math.min(0.9, 0.45 + 0.5 * strength);
        for (double[] p : puffs) {
            double shade = (p[1] - base) / Math.max(1, top + p[3]);   // 0 at the base, 1 at the top
            double g = s.thunder() ? 70 + 60 * shade : 120 + 80 * shade;
            int[] c = {(int) Math.min(255, g * sr), (int) Math.min(255, g * sg), (int) Math.min(255, (g + 10) * sb)};
            // near the camera a puff fades out (AdventurAgent: from inside the layer they looked like grey shards)
            double near = Math.max(0, Math.min(1, (-p[4] - p[3] * 0.6) / (p[3] * 1.2)));
            int variant = (int) (hash(s.id(), 11 * (int) p[5] + 3) * 4) & 3;
            puff(buf, pose, cam, p[0], p[1], p[2], p[3], (int) (255 * a * near), c, variant, hash(s.id(), 13 * (int) p[5]) > 0.5);
        }
    }

    /** A camera-facing textured puff (one of four in the atlas, maybe mirrored), upright. */
    static void puff(VertexConsumer buf, PoseStack.Pose pose, Vec3 cam, double x, double y, double z, double size, int alpha, int[] c,
                     int variant, boolean mirror) {
        if (alpha < 2) return;
        double vx = cam.x - x, vy = cam.y - y, vz = cam.z - z, vl = Math.max(1e-6, Math.sqrt(vx * vx + vy * vy + vz * vz));
        vx /= vl;
        vy /= vl;
        vz /= vl;
        double rx = -vz, rz = vx, rl = Math.hypot(rx, rz);
        if (rl < 1e-4) {
            rx = 1;
            rz = 0;
            rl = 1;
        }
        rx /= rl;
        rz /= rl;
        double ux = -rz * vy, uy = rz * vx - rx * vz, uz = rx * vy;
        float u0 = (variant & 1) * 0.5f, v0 = (variant >> 1) * 0.5f, u1 = u0 + 0.5f, v1 = v0 + 0.5f;
        if (mirror) {
            float t = u0;
            u0 = u1;
            u1 = t;
        }
        double h = size, w = size;
        // corners: bottom-left, bottom-right, top-right, top-left (texture v grows downwards)
        vtx(buf, pose, cam, x - rx * w - ux * h, y - uy * h, z - rz * w - uz * h, u0, v1, c, alpha);
        vtx(buf, pose, cam, x + rx * w - ux * h, y - uy * h, z + rz * w - uz * h, u1, v1, c, alpha);
        vtx(buf, pose, cam, x + rx * w + ux * h, y + uy * h, z + rz * w + uz * h, u1, v0, c, alpha);
        vtx(buf, pose, cam, x - rx * w + ux * h, y + uy * h, z - rz * w + uz * h, u0, v0, c, alpha);
    }

    static void vtx(VertexConsumer buf, PoseStack.Pose pose, Vec3 cam, double x, double y, double z, float u, float v, int[] c, int a) {
        buf.addVertex(pose, (float) (x - cam.x), (float) (y - cam.y), (float) (z - cam.z)).setUv(u, v).setColor(c[0], c[1], c[2], (int) (a * fade));
    }

    static void quad(VertexConsumer buf, PoseStack.Pose pose, Vec3 cam,
                     double x0, double y0, double z0, int a0, double x1, double y1, double z1, int a1,
                     double x2, double y2, double z2, int a2, double x3, double y3, double z3, int a3, int[] c) {
        buf.addVertex(pose, (float) (x0 - cam.x), (float) (y0 - cam.y), (float) (z0 - cam.z)).setColor(c[0], c[1], c[2], (int) (a0 * fade));
        buf.addVertex(pose, (float) (x1 - cam.x), (float) (y1 - cam.y), (float) (z1 - cam.z)).setColor(c[0], c[1], c[2], (int) (a1 * fade));
        buf.addVertex(pose, (float) (x2 - cam.x), (float) (y2 - cam.y), (float) (z2 - cam.z)).setColor(c[0], c[1], c[2], (int) (a2 * fade));
        buf.addVertex(pose, (float) (x3 - cam.x), (float) (y3 - cam.y), (float) (z3 - cam.z)).setColor(c[0], c[1], c[2], (int) (a3 * fade));
    }
}
