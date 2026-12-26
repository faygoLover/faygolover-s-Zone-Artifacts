package faygolover.zoneartifacts.client.tesla;

import faygolover.zoneartifacts.client.GlowRenderType;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

/**
 * Lightning geometry for the Tesla, drawn into a {@code GlowRenderType.ARC} buffer (additive,
 * unlit, back faces culled). The jitter and camera-facing ribbon are the same technique Electra's
 * {@code AnomalyArcRenderer} uses; kept as a separate copy with alpha support so Electra's
 * renderer stays untouched.
 */
public final class LightningDraw {

    private LightningDraw() {
    }

    /** A polyline from {@code start} to {@code end}, jittered sideways with a sine envelope so it
     *  always lands exactly on both ends however jagged the middle gets. */
    public static Vec3[] jittered(Vec3 start, Vec3 end, RandomSource rand, int segments, double jitterFraction) {
        Vec3 dir = end.subtract(start);
        double len = dir.length();
        Vec3[] points = new Vec3[segments + 1];
        if (len < 1.0E-4) {
            for (int i = 0; i <= segments; i++) points[i] = start;
            return points;
        }
        Vec3 dirNorm = dir.scale(1.0 / len);
        Vec3 arbitrary = Math.abs(dirNorm.y) < 0.9 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0);
        Vec3 perp1 = dirNorm.cross(arbitrary).normalize();
        Vec3 perp2 = dirNorm.cross(perp1).normalize();

        for (int j = 0; j <= segments; j++) {
            double t = j / (double) segments;
            Vec3 base = start.add(dir.scale(t));
            if (j == 0 || j == segments) {
                points[j] = base;
            } else {
                double scale = Math.sin(Math.PI * t) * len * jitterFraction;
                double a = (rand.nextDouble() - 0.5) * 2.0 * scale;
                double b = (rand.nextDouble() - 0.5) * 2.0 * scale;
                points[j] = base.add(perp1.scale(a)).add(perp2.scale(b));
            }
        }
        return points;
    }

    /** Each segment as a quad turned toward the camera around the segment's own axis. Winding is
     *  counter-clockwise as seen from the camera, so the quads survive back-face culling. */
    public static void ribbon(Matrix4f matrix, VertexConsumer buffer, Vec3[] points, float halfWidth,
                              int r, int g, int b, int a, Vec3 camPos) {
        double camX = camPos.x, camY = camPos.y, camZ = camPos.z;
        for (int i = 0; i < points.length - 1; i++) {
            Vec3 pa = points[i];
            Vec3 pb = points[i + 1];
            double ax = pa.x, ay = pa.y, az = pa.z;
            double bx = pb.x, by = pb.y, bz = pb.z;

            double tcx = camX - (ax + bx) * 0.5;
            double tcy = camY - (ay + by) * 0.5;
            double tcz = camZ - (az + bz) * 0.5;
            double toCamLen2 = tcx * tcx + tcy * tcy + tcz * tcz;
            if (toCamLen2 < 1.0E-8) continue;
            double invCam = 1.0 / Math.sqrt(toCamLen2);
            tcx *= invCam; tcy *= invCam; tcz *= invCam;

            double sdx = bx - ax, sdy = by - ay, sdz = bz - az;
            double segLen2 = sdx * sdx + sdy * sdy + sdz * sdz;
            if (segLen2 < 1.0E-8) continue;
            double invSeg = 1.0 / Math.sqrt(segLen2);
            sdx *= invSeg; sdy *= invSeg; sdz *= invSeg;

            double sx = sdy * tcz - sdz * tcy;
            double sy = sdz * tcx - sdx * tcz;
            double sz = sdx * tcy - sdy * tcx;
            double sideLen2 = sx * sx + sy * sy + sz * sz;
            if (sideLen2 < 1.0E-8) continue;
            double scale = halfWidth / Math.sqrt(sideLen2);
            sx *= scale; sy *= scale; sz *= scale;

            buffer.vertex(matrix, (float) (ax - sx), (float) (ay - sy), (float) (az - sz)).color(r, g, b, a).endVertex();
            buffer.vertex(matrix, (float) (ax + sx), (float) (ay + sy), (float) (az + sz)).color(r, g, b, a).endVertex();
            buffer.vertex(matrix, (float) (bx + sx), (float) (by + sy), (float) (bz + sz)).color(r, g, b, a).endVertex();
            buffer.vertex(matrix, (float) (bx - sx), (float) (by - sy), (float) (bz - sz)).color(r, g, b, a).endVertex();
        }
    }

    /**
     * A soft round glow facing the camera: a fan from a bright center fading to fully transparent
     * at the rim. One quad covers two fan slices (its two triangles share the center), wound so the
     * front faces the camera. No objects per vertex: Fantom draws hundreds of these per frame.
     */
    public static void glow(Matrix4f matrix, VertexConsumer buffer, Vec3 center, double radius, Vec3 camPos,
                            int r, int g, int b, int centerAlpha, int slices) {
        double cx = center.x, cy = center.y, cz = center.z;
        double tcx = camPos.x - cx, tcy = camPos.y - cy, tcz = camPos.z - cz;
        double len2 = tcx * tcx + tcy * tcy + tcz * tcz;
        if (len2 < 1.0E-8 || radius <= 0) return;
        double invLen = 1.0 / Math.sqrt(len2);
        tcx *= invLen; tcy *= invLen; tcz *= invLen;

        double rx, ry, rz;
        if (Math.abs(tcy) < 0.95) {
            rx = -tcz; ry = 0.0; rz = tcx;
        } else {
            rx = 0.0; ry = tcz; rz = -tcy;
        }
        double rInv = 1.0 / Math.sqrt(rx * rx + ry * ry + rz * rz);
        rx *= rInv; ry *= rInv; rz *= rInv;
        double ux = ry * tcz - rz * tcy;
        double uy = rz * tcx - rx * tcz;
        double uz = rx * tcy - ry * tcx;

        double[] circle = circle(slices);
        float fcx = (float) cx, fcy = (float) cy, fcz = (float) cz;
        for (int i = 0; i < slices; i += 2) {
            buffer.vertex(matrix, fcx, fcy, fcz).color(r, g, b, centerAlpha).endVertex();
            int i2 = Math.min(i + 2, slices);
            double u2 = circle[i2 * 2] * radius, v2 = circle[i2 * 2 + 1] * radius;
            buffer.vertex(matrix, (float) (cx + rx * u2 + ux * v2), (float) (cy + ry * u2 + uy * v2),
                    (float) (cz + rz * u2 + uz * v2)).color(r, g, b, 0).endVertex();
            int i1 = i + 1;
            double u1 = circle[i1 * 2] * radius, v1 = circle[i1 * 2 + 1] * radius;
            buffer.vertex(matrix, (float) (cx + rx * u1 + ux * v1), (float) (cy + ry * u1 + uy * v1),
                    (float) (cz + rz * u1 + uz * v1)).color(r, g, b, 0).endVertex();
            double u0 = circle[i * 2] * radius, v0 = circle[i * 2 + 1] * radius;
            buffer.vertex(matrix, (float) (cx + rx * u0 + ux * v0), (float) (cy + ry * u0 + uy * v0),
                    (float) (cz + rz * u0 + uz * v0)).color(r, g, b, 0).endVertex();
        }
    }

    /** cos, sin of each rim point by slice count (render thread only). */
    private static final double[][] CIRCLES = new double[65][];

    private static double[] circle(int slices) {
        double[] c = slices < CIRCLES.length ? CIRCLES[slices] : null;
        if (c == null) {
            c = new double[(slices + 1) * 2];
            for (int i = 0; i <= slices; i++) {
                double angle = 2.0 * Math.PI * i / slices;
                c[i * 2] = Math.cos(angle);
                c[i * 2 + 1] = Math.sin(angle);
            }
            if (slices < CIRCLES.length) CIRCLES[slices] = c;
        }
        return c;
    }

    private static void rim(VertexConsumer buffer, Matrix4f matrix, Vec3 center, Vec3 right, Vec3 up, double radius,
                            double[] circle, int i, int r, int g, int b) {
        double u = circle[i * 2] * radius, v = circle[i * 2 + 1] * radius;
        buffer.vertex(matrix, (float) (center.x + right.x * u + up.x * v), (float) (center.y + right.y * u + up.y * v),
                (float) (center.z + right.z * u + up.z * v)).color(r, g, b, 0).endVertex();
    }

    private static void vertex(VertexConsumer buffer, Matrix4f matrix, Vec3 pos, int r, int g, int b, int a) {
        buffer.vertex(matrix, (float) pos.x, (float) pos.y, (float) pos.z).color(r, g, b, a).endVertex();
    }
}
