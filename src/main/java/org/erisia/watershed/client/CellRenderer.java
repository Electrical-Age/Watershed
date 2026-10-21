package org.erisia.watershed.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import org.erisia.watershed.Weather;

import java.util.ArrayList;
import java.util.List;

/**
 * Showers seen from afar (notes/hydro/STEP3-PLAN.md): each cell in the feed draws a dark cloud mass under the vanilla
 * clouds (two soft-edged discs) and a rain shaft below it (a translucent cylinder fading towards the ground, leaning
 * a little with the wind). Untextured translucent quads without terrain fog, so they show beyond the view distance,
 * sorted back to front. Near and under a shower the shaft fades out and vanilla's rain takes over.
 */
public final class CellRenderer {
    static final int SEG = 24;

    private CellRenderer() {
    }

    record Shower(double x, double z, double r, double strength, boolean thunder, double dist) {
    }

    public static void submit(SubmitCustomGeometryEvent e) {
        if (!ClientWeather.active()) return;
        var mc = Minecraft.getInstance();
        Weather.Feed f = ClientWeather.feed;
        if (f == null || mc.level == null) return;
        var cam = e.getLevelRenderState().cameraRenderState.pos;
        float cloudH = e.getLevelRenderState().cloudHeight;
        double base = (Float.isNaN(cloudH) || cloudH < 100 ? 192 : cloudH) - 24;
        long dt = mc.level.getGameTime() - ClientWeather.receivedAt;
        float[] a = f.cells();
        List<Shower> list = new ArrayList<>();
        for (int i = 0; i + Weather.Feed.PER <= a.length; i += Weather.Feed.PER) {
            double cx = a[i] + a[i + 2] * dt, cz = a[i + 1] + a[i + 3] * dt;
            double s = a[i + 5] * ClientWeather.envelope(a[i + 8] + dt, a[i + 7]);
            if (s <= 0.02) continue;
            list.add(new Shower(cx, cz, a[i + 4], s, a[i + 6] != 0, Math.hypot(cx - cam.x, cz - cam.z)));
        }
        if (list.isEmpty()) return;
        list.sort((p, q) -> Double.compare(q.dist(), p.dist()));   // (back to front)
        double wu = f.windU(), wv = f.windV(), wm = Math.max(1e-6, Math.hypot(wu, wv));
        double climate = f.climate();
        e.getSubmitNodeCollector().submitCustomGeometry(e.getPoseStack(), RenderTypes.debugQuads(), (pose, buf) -> {
            for (Shower s : list) {
                double strength = Math.min(1, s.strength());
                // the rain shaft: from the cloud base to the ground, leaning downwind (at most ~15 degrees)
                double ground = 64;
                int bx = (int) Math.floor(s.x()), bz = (int) Math.floor(s.z());
                if (mc.level.hasChunk(bx >> 4, bz >> 4)) ground = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, bx, bz);
                double h = Math.max(8, base - ground), lean = Math.min(0.27 * h, wm * 3);
                double lx = wu / wm * lean, lz = wv / wm * lean;
                // near or under it, vanilla's rain takes over
                double near = Math.max(0, Math.min(1, (s.dist() - s.r() * 0.6) / 32));
                double rainy = strength * Math.min(1, climate * 1.2);
                int sa = (int) (255 * 0.32 * rainy * near), sb = (int) (255 * 0.05 * rainy * near);
                int[] rc = s.thunder() ? new int[]{70, 72, 84} : new int[]{120, 128, 140};
                if (sa > 2) {
                    double rt = s.r() * 0.6, rb = s.r() * 0.5;
                    for (int k = 0; k < SEG; k++) {
                        double a0 = 2 * Math.PI * k / SEG, a1 = 2 * Math.PI * (k + 1) / SEG;
                        quad(buf, pose, cam,
                            s.x() + rt * Math.cos(a0), base, s.z() + rt * Math.sin(a0), sa,
                            s.x() + rt * Math.cos(a1), base, s.z() + rt * Math.sin(a1), sa,
                            s.x() + lx + rb * Math.cos(a1), ground, s.z() + lz + rb * Math.sin(a1), sb,
                            s.x() + lx + rb * Math.cos(a0), ground, s.z() + lz + rb * Math.sin(a0), sb, rc);
                    }
                }
                // the cloud mass: a dark disc with a soft rim, twice (a little depth)
                int ca = (int) (255 * Math.min(0.75, 0.25 + 0.5 * strength) * (s.thunder() ? 1.15 : 1));
                int[] cc = s.thunder() ? new int[]{48, 50, 60} : new int[]{92, 96, 106};
                for (int layer = 0; layer < 2; layer++) {
                    double y = base + layer * 7, ri = s.r() * (layer == 0 ? 0.85 : 0.65), ro = s.r() * (layer == 0 ? 1.2 : 1.0);
                    for (int k = 0; k < SEG; k++) {
                        double a0 = 2 * Math.PI * k / SEG, a1 = 2 * Math.PI * (k + 1) / SEG;
                        // inner wedge (a quad with two corners at the centre)
                        quad(buf, pose, cam, s.x(), y, s.z(), ca, s.x(), y, s.z(), ca,
                            s.x() + ri * Math.cos(a1), y, s.z() + ri * Math.sin(a1), ca,
                            s.x() + ri * Math.cos(a0), y, s.z() + ri * Math.sin(a0), ca, cc);
                        // rim, fading out
                        quad(buf, pose, cam, s.x() + ri * Math.cos(a0), y, s.z() + ri * Math.sin(a0), ca,
                            s.x() + ri * Math.cos(a1), y, s.z() + ri * Math.sin(a1), ca,
                            s.x() + ro * Math.cos(a1), y + 2, s.z() + ro * Math.sin(a1), 0,
                            s.x() + ro * Math.cos(a0), y + 2, s.z() + ro * Math.sin(a0), 0, cc);
                    }
                }
            }
        });
    }

    static void quad(VertexConsumer buf, PoseStack.Pose pose, net.minecraft.world.phys.Vec3 cam,
                     double x0, double y0, double z0, int a0, double x1, double y1, double z1, int a1,
                     double x2, double y2, double z2, int a2, double x3, double y3, double z3, int a3, int[] c) {
        buf.addVertex(pose, (float) (x0 - cam.x), (float) (y0 - cam.y), (float) (z0 - cam.z)).setColor(c[0], c[1], c[2], a0);
        buf.addVertex(pose, (float) (x1 - cam.x), (float) (y1 - cam.y), (float) (z1 - cam.z)).setColor(c[0], c[1], c[2], a1);
        buf.addVertex(pose, (float) (x2 - cam.x), (float) (y2 - cam.y), (float) (z2 - cam.z)).setColor(c[0], c[1], c[2], a2);
        buf.addVertex(pose, (float) (x3 - cam.x), (float) (y3 - cam.y), (float) (z3 - cam.z)).setColor(c[0], c[1], c[2], a3);
    }
}
