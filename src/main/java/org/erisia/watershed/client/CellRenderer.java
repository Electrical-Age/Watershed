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
        list.sort((p, q) -> Double.compare(q.dist(), p.dist()));   // (back to front)
        double wu = f.windU(), wv = f.windV(), wm = Math.max(1e-6, Math.hypot(wu, wv));
        double climate = f.climate();
        double time = (mc.level.getGameTime() % 24000) / 20.0;
        e.getSubmitNodeCollector().submitCustomGeometry(e.getPoseStack(), RenderTypes.debugQuads(), (pose, buf) -> {
            for (Shower s : list) {
                double strength = Math.min(1, s.strength());
                // each its own base height (AdventurAgent: all in one band, they lined up on the horizon like beads)
                double b = base - 34 * hash(s.id(), 911);
                shaft(buf, pose, cam, s, strength * Math.min(1, climate * 1.2), b, wu / wm, wv / wm, Math.min(0.27, wm * 0.03), time, skyR, skyG, skyB);
                cloud(buf, pose, cam, s, strength, b, skyR, skyG, skyB);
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

    /** The cloud: soft puffs heaped over the cell, darker below. */
    static void cloud(VertexConsumer buf, PoseStack.Pose pose, Vec3 cam, Shower s, double strength, double base, double sr, double sg, double sb) {
        int n = 9 + (int) (s.r() / 18);
        double top = (14 + s.r() * 0.22) * (s.thunder() ? 1.7 : 1);   // (bigger showers tower higher)
        // puffs from far to near (a rough sort within the cell)
        double[][] puffs = new double[n][];
        for (int k = 0; k < n; k++) {
            double ang = 2 * Math.PI * hash(s.id(), 3 * k), rad = s.r() * 0.75 * Math.sqrt(hash(s.id(), 3 * k + 1));
            double y = base + top * Math.pow(hash(s.id(), 3 * k + 2), 1.4) * (1 - 0.5 * rad / s.r());
            double size = s.r() * (0.32 + 0.22 * hash(s.id(), 7 * k + 5)) * (0.75 + 0.25 * strength);
            double px = s.x() + rad * Math.cos(ang), pz = s.z() + rad * Math.sin(ang);
            puffs[k] = new double[]{px, y, pz, size, -Math.hypot(px - cam.x, Math.hypot(y - cam.y, pz - cam.z))};
        }
        java.util.Arrays.sort(puffs, (p, q) -> Double.compare(p[4], q[4]));
        double a = Math.min(0.85, 0.35 + 0.55 * strength);
        for (double[] p : puffs) {
            double shade = (p[1] - base) / Math.max(1, top);   // 0 at the base, 1 at the top
            double g = s.thunder() ? 52 + 50 * shade : 96 + 70 * shade;
            int[] c = {(int) (g * sr), (int) (g * sg), (int) ((g + 8) * sb)};
            puff(buf, pose, cam, p[0], p[1], p[2], p[3], (int) (255 * a), c);
        }
    }

    /** A camera-facing disc: opaque-ish in the middle, fading to nothing at the rim. */
    static void puff(VertexConsumer buf, PoseStack.Pose pose, Vec3 cam, double x, double y, double z, double size, int alpha, int[] c) {
        double vx = cam.x - x, vy = cam.y - y, vz = cam.z - z, vl = Math.max(1e-6, Math.sqrt(vx * vx + vy * vy + vz * vz));
        vx /= vl;
        vy /= vl;
        vz /= vl;
        // right = v x up, normalised (up = (0, 1, 0)); then up' = right x v
        double rx = -vz, rz = vx, rl = Math.hypot(rx, rz);
        if (rl < 1e-4) {
            rx = 1;
            rz = 0;
            rl = 1;
        }
        rx /= rl;
        rz /= rl;
        double ux = -rz * vy, uy = rz * vx - rx * vz, uz = rx * vy;   // right x v with right.y = 0
        for (int k = 0; k < RIM; k++) {
            double a0 = 2 * Math.PI * k / RIM, a1 = 2 * Math.PI * (k + 1) / RIM;
            double c0 = Math.cos(a0), s0 = Math.sin(a0), c1 = Math.cos(a1), s1 = Math.sin(a1);
            double i = 0.55;   // the solid core's share of the radius
            // core wedge
            quad(buf, pose, cam, x, y, z, alpha, x, y, z, alpha,
                x + size * i * (rx * c1 + ux * s1), y + size * i * uy * s1, z + size * i * (rz * c1 + uz * s1), alpha,
                x + size * i * (rx * c0 + ux * s0), y + size * i * uy * s0, z + size * i * (rz * c0 + uz * s0), alpha, c);
            // soft rim
            quad(buf, pose, cam,
                x + size * i * (rx * c0 + ux * s0), y + size * i * uy * s0, z + size * i * (rz * c0 + uz * s0), alpha,
                x + size * i * (rx * c1 + ux * s1), y + size * i * uy * s1, z + size * i * (rz * c1 + uz * s1), alpha,
                x + size * (rx * c1 + ux * s1), y + size * uy * s1, z + size * (rz * c1 + uz * s1), 0,
                x + size * (rx * c0 + ux * s0), y + size * uy * s0, z + size * (rz * c0 + uz * s0), 0, c);
        }
    }

    static void quad(VertexConsumer buf, PoseStack.Pose pose, Vec3 cam,
                     double x0, double y0, double z0, int a0, double x1, double y1, double z1, int a1,
                     double x2, double y2, double z2, int a2, double x3, double y3, double z3, int a3, int[] c) {
        buf.addVertex(pose, (float) (x0 - cam.x), (float) (y0 - cam.y), (float) (z0 - cam.z)).setColor(c[0], c[1], c[2], a0);
        buf.addVertex(pose, (float) (x1 - cam.x), (float) (y1 - cam.y), (float) (z1 - cam.z)).setColor(c[0], c[1], c[2], a1);
        buf.addVertex(pose, (float) (x2 - cam.x), (float) (y2 - cam.y), (float) (z2 - cam.z)).setColor(c[0], c[1], c[2], a2);
        buf.addVertex(pose, (float) (x3 - cam.x), (float) (y3 - cam.y), (float) (z3 - cam.z)).setColor(c[0], c[1], c[2], a3);
    }
}
