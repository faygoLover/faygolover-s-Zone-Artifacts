package faygolover.zoneartifacts.client.kamerton;

import faygolover.zoneartifacts.client.render.ZaShaders;
import faygolover.flrender.render.LatePass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import faygolover.zoneartifacts.ZoneArtifacts;
import faygolover.zoneartifacts.anomaly.AnomalyGeometry;
import faygolover.zoneartifacts.anomaly.AnomalyTypeIds;
import faygolover.zoneartifacts.client.ClientAnomalyCache;
import faygolover.zoneartifacts.client.GlowRenderType;
import faygolover.zoneartifacts.client.ZoneLoopSound;
import faygolover.zoneartifacts.client.distortion.Distortion;
import faygolover.zoneartifacts.config.ModClientConfig;
import faygolover.zoneartifacts.network.SyncAnomaliesPacket;
import faygolover.zoneartifacts.registry.ModSounds;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Kamerton's look: a lumpy cloud of thin glass needles, each pointing its own way — pale,
 * translucent, glinting as the eye moves (brightest seen side-on), twinkling here and there. They
 * lean aside round whoever is among them. A quiet high ringing, louder while something moves in it,
 * and a faint shimmer of the air.
 */
@Mod.EventBusSubscriber(modid = ZoneArtifacts.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class KamertonClient {

    private static final double NEAR = 64.0;
    private static final int MAX_NEEDLES = 1500;
    private static final int NEEDLE = 8;

    /** Flat scratch buffer for drawn needles: bx, by, bz, tx, ty, tz, seed, lit (8 floats per needle). */
    private static float[] drawnBuf = new float[256 * 8];
    private static final List<Ball> VISIBLE = new ArrayList<>();

    private static final class Ball {
        SyncAnomaliesPacket.Entry entry;
        float[] needles = new float[0]; // NEEDLE floats each: middle x,y,z (from the centre), direction x,y,z, length, seed
        float activity;
        float prevActivity;
        List<AABB> bodies = new ArrayList<>();
        @Nullable
        ZoneLoopSound ring;
    }

    private static final Map<BlockPos, Ball> BALLS = new HashMap<>();

    private KamertonClient() {
    }

    private static void build(Ball b) {
        double r = b.entry.size() / 2.0;
        int eff = ModClientConfig.effective(b.entry.intensity());
        RandomSource rand = RandomSource.create(b.entry.pos().asLong() * 7919L);
        double scale = Math.min(1.0, r / 2.5) * 0.7 + 0.3;
        // A lumpy cloud rather than a ball: how far it reaches in each direction wanders (a few
        // slow waves over the directions), always within the zone's own ball.
        double[][] lumps = new double[4][4];
        for (double[] l : lumps) {
            Vec3 d = new Vec3(rand.nextGaussian(), rand.nextGaussian(), rand.nextGaussian()).normalize();
            l[0] = d.x;
            l[1] = d.y;
            l[2] = d.z;
            l[3] = 1.5 + rand.nextDouble() * 2.5;
        }
        int n = Mth.clamp((int) (4.0 / 3.0 * Math.PI * r * r * r * 6.5 * eff / 3.0), 20, MAX_NEEDLES);
        float[] arr = new float[n * NEEDLE];
        for (int i = 0; i < n; i++) {
            Vec3 at = new Vec3(rand.nextGaussian(), rand.nextGaussian(), rand.nextGaussian()).normalize();
            double reach = 0.0;
            for (double[] l : lumps) reach += Math.sin((at.x * l[0] + at.y * l[1] + at.z * l[2]) * l[3] + l[3]);
            reach = r * (0.62 + 0.38 * (0.5 + 0.5 * Math.tanh(reach * 0.6)));
            double rho = reach * Math.cbrt(rand.nextDouble());
            // Each one pointing its own way.
            Vec3 dir = new Vec3(rand.nextGaussian(), rand.nextGaussian(), rand.nextGaussian()).normalize();
            int k = i * NEEDLE;
            arr[k] = (float) (at.x * rho);
            arr[k + 1] = (float) (at.y * rho);
            arr[k + 2] = (float) (at.z * rho);
            arr[k + 3] = (float) dir.x;
            arr[k + 4] = (float) dir.y;
            arr[k + 5] = (float) dir.z;
            arr[k + 6] = (float) ((0.22 + rand.nextDouble() * 0.3) * scale);
            arr[k + 7] = rand.nextFloat() * 100.0f;
        }
        b.needles = arr;
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            BALLS.clear();
            return;
        }
        if (mc.isPaused()) return;
        Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
        Set<BlockPos> seen = new HashSet<>();
        for (SyncAnomaliesPacket.Entry entry : ClientAnomalyCache.entriesFor(level.dimension())) {
            if (!AnomalyTypeIds.KAMERTON.equals(entry.typeId())) continue;
            AABB zone = AnomalyGeometry.box(entry);
            if (zone.getCenter().distanceTo(cam) > NEAR + entry.size()) continue;
            seen.add(entry.pos());
            Ball b = BALLS.computeIfAbsent(entry.pos(), p -> new Ball());
            boolean rebuild = b.entry == null || b.entry.size() != entry.size() || b.entry.intensity() != entry.intensity();
            b.entry = entry;
            if (rebuild) build(b);
            b.prevActivity = b.activity;
            b.activity = entry.active() ? Math.min(1.0f, b.activity + 0.1f) : Math.max(0.0f, b.activity - 0.03f);
            b.bodies.clear();
            for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, zone, LivingEntity::isAlive)) {
                b.bodies.add(e.getBoundingBox());
            }
            if (b.ring == null || b.ring.isStopped()) {
                Ball bb = b;
                BlockPos pos = entry.pos();
                b.ring = new ZoneLoopSound(ModSounds.KAMERTON_RING.get(), zone.getCenter(),
                        () -> BALLS.get(pos) == bb, () -> 0.12 + 0.4 * bb.activity);
                mc.getSoundManager().play(b.ring);
            }
        }
        BALLS.keySet().removeIf(p -> !seen.contains(p));
    }

    public static void collect(List<Distortion.Patch> out, long now, float partial) {
        float time = (now % 72000L) + partial;
        for (Ball b : BALLS.values()) {
            if (b.entry == null) continue;
            Vec3 c = AnomalyGeometry.box(b.entry).getCenter();
            out.add(Distortion.Lens.shimmer(c, b.entry.size() / 2.0, 0.012, time * 0.03, 0.7f));
        }
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (LatePass.deferred(event)) return;
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS || BALLS.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        float partial = event.getPartialTick();
        float time = (mc.level.getGameTime() % 72000L) + partial;
        Vec3 cam = event.getCamera().getPosition();
        Frustum frustum = event.getFrustum();
        List<Ball> visible = VISIBLE;
        visible.clear();
        for (Ball b : BALLS.values()) {
            if (b.entry == null || !b.entry.visible()) continue;
            if (frustum != null && !frustum.isVisible(AnomalyGeometry.box(b.entry).inflate(2.0))) continue;
            visible.add(b);
        }
        if (visible.isEmpty()) return;

        PoseStack poseStack = event.getPoseStack();
        poseStack.pushPose();
        poseStack.translate(-cam.x, -cam.y, -cam.z);
        Matrix4f m = poseStack.last().pose();

        // The glass (alpha-blended, no depth writes).
        RenderSystem.setShader(ZaShaders::soft);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(515); // GL_LEQUAL
        RenderSystem.depthMask(false);
        BufferBuilder glass = Tesselator.getInstance().getBuilder();
        glass.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        double camX = cam.x, camY = cam.y, camZ = cam.z;
        int drawnCount = 0;
        for (Ball b : visible) {
            AABB zone = AnomalyGeometry.box(b.entry);
            double cx = (zone.minX + zone.maxX) * 0.5;
            double cy = (zone.minY + zone.maxY) * 0.5;
            double cz = (zone.minZ + zone.maxZ) * 0.5;
            // Glass shows by the light that falls on it (at night only a torch makes it out).
            float lit = faygolover.zoneartifacts.client.ZoneLight.at(mc.level, new Vec3(cx, cy, cz), partial);
            int gr = (int) (205 * lit), gg = (int) (232 * lit), gb = (int) (245 * lit);
            float[] a = b.needles;
            int need = drawnCount + (a.length / NEEDLE);
            if (drawnBuf.length < need * 8) drawnBuf = java.util.Arrays.copyOf(drawnBuf, Math.max(need * 8, drawnBuf.length * 2));
            List<AABB> bodies = b.bodies;
            for (int i = 0; i + NEEDLE - 1 < a.length; i += NEEDLE) {
                double mx = cx + a[i], my = cy + a[i + 1], mz = cz + a[i + 2];
                double halfLen = a[i + 6] * 0.5;
                double hx = a[i + 3] * halfLen, hy = a[i + 4] * halfLen, hz = a[i + 5] * halfLen;
                double bx = mx - hx, by = my - hy, bz = mz - hz;
                double tx = mx + hx, ty = my + hy, tz = mz + hz;
                // Leaning aside round anyone among them.
                for (int bi = 0; bi < bodies.size(); bi++) {
                    AABB body = bodies.get(bi);
                    double midX = (bx + tx) * 0.5, midY = (by + ty) * 0.5, midZ = (bz + tz) * 0.5;
                    double bcx = (body.minX + body.maxX) * 0.5;
                    double bcy = (body.minY + body.maxY) * 0.5;
                    double bcz = (body.minZ + body.maxZ) * 0.5;
                    double ax = midX - bcx, az = midZ - bcz;
                    double reach = Math.max(body.getXsize(), body.getZsize()) * 0.5 + 0.5;
                    double dy = Math.max(0.0, Math.abs(midY - bcy) - body.getYsize() * 0.5);
                    double dh = Math.sqrt(ax * ax + az * az);
                    if (dh < reach && dy < 0.4 && dh > 1.0E-8) {
                        double scale = (reach - dh) * 0.8 / dh;
                        double px = ax * scale, pz = az * scale;
                        bx += px * 0.4; bz += pz * 0.4;
                        tx += px; tz += pz;
                    }
                }
                int o = drawnCount * 8;
                drawnBuf[o] = (float) bx; drawnBuf[o + 1] = (float) by; drawnBuf[o + 2] = (float) bz;
                drawnBuf[o + 3] = (float) tx; drawnBuf[o + 4] = (float) ty; drawnBuf[o + 5] = (float) tz;
                drawnBuf[o + 6] = a[i + 7]; drawnBuf[o + 7] = lit;
                drawnCount++;
                shard(glass, m, bx, by, bz, tx, ty, tz, camX, camY, camZ, gr, gg, gb, 70);
            }
        }
        visible.clear();
        BufferUploader.drawWithShader(glass.end());
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        RenderSystem.disableBlend();

        // The glints (additive).
        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        VertexConsumer glow = buffers.getBuffer(GlowRenderType.GLOW);
        for (int i = 0; i < drawnCount; i++) {
            int o = i * 8;
            double bx = drawnBuf[o], by = drawnBuf[o + 1], bz = drawnBuf[o + 2];
            double tx = drawnBuf[o + 3], ty = drawnBuf[o + 4], tz = drawnBuf[o + 5];
            float seed = drawnBuf[o + 6];
            float lit = drawnBuf[o + 7];
            double ax = tx - bx, ay = ty - by, az = tz - bz;
            double aLen = Math.sqrt(ax * ax + ay * ay + az * az);
            double vx = bx - camX, vy = by - camY, vz = bz - camZ;
            double vLen = Math.sqrt(vx * vx + vy * vy + vz * vz);
            double side = (aLen > 1.0E-8 && vLen > 1.0E-8) ? 1.0 - Math.abs((ax * vx + ay * vy + az * vz) / (aLen * vLen)) : 1.0;
            double side2 = side * side;
            double side6 = side2 * side2 * side2;
            double tw = Math.max(0.0, Math.sin(time * 0.05 + seed));
            double tw2 = tw * tw;
            double tw4 = tw2 * tw2;
            double twinkle = tw4 * tw4 * tw4; // tw^12
            int alpha = (int) (255 * lit * Mth.clamp(0.06 + 0.3 * side6 + 0.6 * twinkle, 0.0, 1.0));
            if (alpha > 4) shard(glow, m, bx, by, bz, tx, ty, tz, camX, camY, camZ, 230, 245, 255, alpha);
        }
        buffers.endBatch(GlowRenderType.GLOW);
        poseStack.popPose();
    }

    /** A thin tapering shard from base to tip, facing the camera. */
    private static void shard(VertexConsumer vc, Matrix4f m, double bx, double by, double bz, double tx, double ty, double tz,
                              double camX, double camY, double camZ, int r, int g, int bl, int a) {
        double ax = tx - bx, ay = ty - by, az = tz - bz;
        double vx = camX - bx, vy = camY - by, vz = camZ - bz;
        double sx = ay * vz - az * vy;
        double sy = az * vx - ax * vz;
        double sz = ax * vy - ay * vx;
        double len2 = sx * sx + sy * sy + sz * sz;
        if (len2 < 1.0E-8) return;
        double scale = 0.018 / Math.sqrt(len2);
        sx *= scale; sy *= scale; sz *= scale;
        int ca = Mth.clamp(a, 0, 255);
        float ftx = (float) tx, fty = (float) ty, ftz = (float) tz;
        vc.vertex(m, (float) (bx + sx), (float) (by + sy), (float) (bz + sz)).color(r, g, bl, ca).endVertex();
        vc.vertex(m, (float) (bx - sx), (float) (by - sy), (float) (bz - sz)).color(r, g, bl, ca).endVertex();
        vc.vertex(m, ftx, fty, ftz).color(r, g, bl, ca).endVertex();
        vc.vertex(m, ftx, fty, ftz).color(r, g, bl, ca).endVertex();
    }
}
