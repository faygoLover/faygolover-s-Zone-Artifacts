package faygolover.zoneartifacts.client.kisel;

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
import faygolover.zoneartifacts.anomaly.Kisel;
import faygolover.zoneartifacts.anomaly.Razlom;
import faygolover.zoneartifacts.client.ClientAnomalyCache;
import faygolover.zoneartifacts.client.GlowRenderType;
import faygolover.zoneartifacts.client.ZoneLoopSound;
import faygolover.zoneartifacts.client.chem.Gas;
import faygolover.zoneartifacts.config.ModClientConfig;
import faygolover.zoneartifacts.network.SyncAnomaliesPacket;
import faygolover.zoneartifacts.registry.ModParticles;
import faygolover.zoneartifacts.registry.ModSounds;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Kisel's look and sound: a puddle of thick, dark green liquid. Its glow isn't spread over the whole
 * of it but sits in a few seething spots (more of them the bigger it is): there the liquid is lighter,
 * glowing bubbles rise and burst, and a soft green light falls on the ground and walls close by
 * (faked: additive patches on the surfaces). When something is in it, it seethes: it builds out in tongues,
 * new seething spots open up, the old ones boil harder and glow brighter, steam rises. A quiet
 * bubbling loop, louder while it seethes; of several Kisels close together only the nearest few
 * are heard, the nearest the loudest, each at its own pitch (the hiss is the server's).
 */
@Mod.EventBusSubscriber(modid = ZoneArtifacts.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class KiselClient {

    private static final double VISIBLE_RADIUS = 48.0;
    private static final int RINGS = 10;
    private static final int SEGMENTS = 36;
    private static final int BLOB_SEGS = 14;
    private static final int PATCH_SEGS = 12;
    /** How many Kisels are heard at once, and how loud each by closeness rank. */
    private static final float[] RANK_GAIN = {1.0f, 0.4f, 0.2f};
    private static final int GLOW_RGB = 0x4CD01E;
    private static final RandomSource RANDOM = RandomSource.create();

    private static final double[] SEG_PHI = new double[SEGMENTS + 1];
    private static final double[] SEG_COS = new double[SEGMENTS + 1];
    private static final double[] SEG_SIN = new double[SEGMENTS + 1];
    private static final double[] BLOB_ANG = new double[BLOB_SEGS + 1];
    private static final double[] BLOB_COS = new double[BLOB_SEGS + 1];
    private static final double[] BLOB_SIN = new double[BLOB_SEGS + 1];
    private static final double[] PATCH_COS = new double[PATCH_SEGS + 1];
    private static final double[] PATCH_SIN = new double[PATCH_SEGS + 1];

    static {
        for (int j = 0; j <= SEGMENTS; j++) {
            double phi = Math.PI * 2.0 * j / SEGMENTS;
            SEG_PHI[j] = phi;
            SEG_COS[j] = Math.cos(phi);
            SEG_SIN[j] = Math.sin(phi);
        }
        for (int i = 0; i <= BLOB_SEGS; i++) {
            double a = Math.PI * 2.0 * i / BLOB_SEGS;
            BLOB_ANG[i] = a;
            BLOB_COS[i] = Math.cos(a);
            BLOB_SIN[i] = Math.sin(a);
        }
        for (int i = 0; i <= PATCH_SEGS; i++) {
            double a = Math.PI * 2.0 * i / PATCH_SEGS;
            PATCH_COS[i] = Math.cos(a);
            PATCH_SIN[i] = Math.sin(a);
        }
    }

    // Reusable scratch buffers for surface() (render thread only).
    private static final int GRID_SIZE = (RINGS + 1) * (SEGMENTS + 1);
    private static final float[] SX = new float[GRID_SIZE];
    private static final float[] SY = new float[GRID_SIZE];
    private static final float[] SZ = new float[GRID_SIZE];
    private static final int[] SCOL = new int[GRID_SIZE];
    private static final int[] SAL = new int[GRID_SIZE];
    private static final double[] OUTLINE_R = new double[SEGMENTS + 1];
    private static final double[] BLOB_R = new double[BLOB_SEGS + 1];
    private static float[] hotWeights = new float[32];
    private static final List<State> VISIBLE = new ArrayList<>();

    private record LightSpot(double x, double y, double z, double tx, double ty, double tz, double bx, double by, double bz, double distance) {
    }

    /** A seething spot: offset from the centre, its radius, and whether it only opens while seething. */
    private record Hot(double dx, double dz, double radius, boolean extra, List<LightSpot> spots) {
    }

    private static final class State {
        SyncAnomaliesPacket.Entry entry;
        double surfaceY;
        float activity;
        float prevActivity;
        int nextScan;
        float scannedSize = -1.0f;
        List<Hot> hots = List.of();
        int rank;
        @Nullable
        ZoneLoopSound loop;
    }

    private static final Map<BlockPos, State> STATES = new HashMap<>();

    /** For the light it casts ({@code AnomalyLight}): each puddle's middle at its surface, its size and how bright it glows now. */
    public static void lights(LightSink out, float partial) {
        for (State st : STATES.values()) {
            if (st.entry == null || !st.entry.visible()) continue;
            AABB zone = AnomalyGeometry.box(st.entry);
            float act = Mth.lerp(partial, st.prevActivity, st.activity);
            out.add((zone.minX + zone.maxX) * 0.5, st.surfaceY + 0.3, (zone.minZ + zone.maxZ) * 0.5, st.entry.size(), act);
        }
    }

    /** Where a light goes. */
    public interface LightSink {
        void add(double x, double y, double z, double size, float activity);
    }

    private KiselClient() {
    }

    /** The puddle at rest reaches just past where stepping wakes it. */
    private static double restRadius(SyncAnomaliesPacket.Entry entry) {
        return Kisel.reactRadius(entry.size()) * 1.04;
    }

    /** How much of a spot shows at this activity (the extra ones open up as it seethes). */
    private static float weight(Hot hot, float activity) {
        if (!hot.extra()) return 1.0f;
        float t = Mth.clamp((activity - 0.15f) / 0.6f, 0.0f, 1.0f);
        return t * t * (3.0f - 2.0f * t);
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            STATES.clear();
            return;
        }
        if (mc.isPaused()) return;
        long now = level.getGameTime();
        Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
        Set<BlockPos> seen = new HashSet<>();
        for (SyncAnomaliesPacket.Entry entry : ClientAnomalyCache.entriesFor(level.dimension())) {
            if (!AnomalyTypeIds.KISEL.equals(entry.typeId())) continue;
            if (Vec3.atCenterOf(entry.pos()).distanceToSqr(cam) > VISIBLE_RADIUS * VISIBLE_RADIUS) continue;
            seen.add(entry.pos());
            State state = STATES.computeIfAbsent(entry.pos(), p -> new State());
            state.entry = entry;
            if (--state.nextScan <= 0 || state.scannedSize != entry.size()) {
                scan(level, state);
                state.nextScan = 80 + RANDOM.nextInt(20);
            }
            state.prevActivity = state.activity;
            state.activity = entry.active() ? Math.min(1.0f, state.activity + 0.08f) : Math.max(0.0f, state.activity - 0.02f);

            AABB zone = AnomalyGeometry.box(entry);
            Vec3 c = zone.getCenter();
            float act = state.activity;
            int eff = ModClientConfig.effective(entry.intensity());
            for (Hot hot : state.hots) {
                float w = weight(hot, act);
                if (w <= 0.01f) continue;
                double rate = (0.07 + 0.3 * act) * (eff / 3.0) * w * Math.max(0.6, hot.radius() / 0.3);
                int n = (int) rate + (RANDOM.nextDouble() < rate - (int) rate ? 1 : 0);
                for (int i = 0; i < n; i++) {
                    double bx = c.x + hot.dx() + RANDOM.nextGaussian() * hot.radius() * 0.35;
                    double bz = c.z + hot.dz() + RANDOM.nextGaussian() * hot.radius() * 0.35;
                    faygolover.zoneartifacts.client.ClientAnomalyCache.particle(level, ModParticles.KISEL_BUBBLE.get(), bx, state.surfaceY + 0.02, bz,
                            0.0, 0.004 + 0.008 * act, 0.0);
                }
                if (act > 0.25f && RANDOM.nextInt(14) == 0) {
                    // Steam off the seething spot.
                    Gas.add(new Gas.Puff(new Vec3(c.x + hot.dx() + RANDOM.nextGaussian() * 0.15, state.surfaceY + 0.1,
                            c.z + hot.dz() + RANDOM.nextGaussian() * 0.15),
                            new Vec3(0.0, 0.025 + RANDOM.nextDouble() * 0.02, 0.0), 0.15, 0.55, now, 30 + RANDOM.nextInt(20),
                            0.2f * act * w, 0x9CD86A, 0xC8F0A0, RANDOM.nextFloat() * 10f).drag(0.96).glow(0.4f));
                }
            }
        }
        STATES.keySet().removeIf(pos -> !seen.contains(pos));

        // Sound: only the nearest few, the nearest the loudest (so it can still be found by ear).
        List<State> byDistance = new ArrayList<>(STATES.values());
        byDistance.sort(Comparator.comparingDouble(st -> Vec3.atCenterOf(st.entry.pos()).distanceToSqr(cam)));
        for (int i = 0; i < byDistance.size(); i++) {
            State state = byDistance.get(i);
            state.rank = i;
            if (i >= RANK_GAIN.length || (state.loop != null && !state.loop.isStopped())) continue;
            BlockPos pos = state.entry.pos();
            AABB zone = AnomalyGeometry.centeredAabb(pos, state.entry.size());
            Vec3 c = zone.getCenter();
            float pitch = 0.85f + ((pos.hashCode() >>> 3) % 31) / 100.0f;
            state.loop = new ZoneLoopSound(ModSounds.KISEL_IDLE.get(), new Vec3(c.x, state.surfaceY + 0.2, c.z),
                    () -> STATES.get(pos) == state && state.rank < RANK_GAIN.length,
                    () -> (0.35 + 0.4 * state.activity) * RANK_GAIN[Math.min(state.rank, RANK_GAIN.length - 1)]).pitch(pitch);
            mc.getSoundManager().play(state.loop);
        }
    }

    /** The surface; where the seething spots are; and where each one's light falls. */
    private static void scan(ClientLevel level, State state) {
        AABB zone = AnomalyGeometry.box(state.entry);
        Vec3 c = zone.getCenter();
        Double ground = Razlom.groundY(level, c.x, c.z, zone.maxY, zone.minY - 3.0);
        state.surfaceY = (ground != null ? ground : zone.minY) + 0.06;
        state.scannedSize = state.entry.size();

        double size = state.entry.size();
        double rest = restRadius(state.entry);
        Kisel.Tongue[] tongues = Kisel.tongues(state.entry.pos().asLong());
        int base = Mth.clamp((int) Math.round(0.5 + 0.55 * size * size), 1, 10);
        int extra = Math.max(1, Math.round(base * 0.7f));
        RandomSource shape = RandomSource.create(state.entry.pos().asLong() * 0x9E3779B97F4A7C15L);
        List<double[]> placed = new ArrayList<>();
        List<Hot> hots = new ArrayList<>();
        for (int i = 0; i < base + extra; i++) {
            boolean isExtra = i >= base;
            double hr = Math.min(0.45, 0.2 + 0.07 * size) * (0.8 + 0.4 * shape.nextDouble());
            double dx = 0.0, dz = 0.0;
            for (int attempt = 0; attempt < 8; attempt++) {
                double a = shape.nextDouble() * Math.PI * 2.0;
                double d = rest * 0.62 * Math.sqrt(shape.nextDouble());
                if (isExtra) {
                    // New spots open up out in the tongues it builds while seething.
                    Kisel.Tongue t = tongues[(i - base) % tongues.length];
                    a = t.angle() + (shape.nextDouble() - 0.5) * t.width();
                    d = rest + Kisel.reactRadius(size) * t.reach() * (0.35 + 0.35 * shape.nextDouble());
                }
                if (base == 1 && i == 0) d *= 0.4;
                dx = Math.cos(a) * d;
                dz = Math.sin(a) * d;
                boolean clear = true;
                for (double[] o : placed) {
                    if (Math.hypot(o[0] - dx, o[1] - dz) < (o[2] + hr) * 0.8) {
                        clear = false;
                        break;
                    }
                }
                if (clear) break;
            }
            placed.add(new double[]{dx, dz, hr});
            Vec3 from = new Vec3(c.x + dx, state.surfaceY + 0.25, c.z + dz);
            double reach = Math.min(3.0, 1.2 + 0.3 * size);
            List<LightSpot> spots = new ArrayList<>();
            int rays = 14;
            for (int k = 0; k < rays; k++) {
                // Out and down, a little above the horizon.
                double y = -1.0 + 1.25 * (k + 0.5) / rays;
                double r = Math.sqrt(Math.max(0.0, 1.0 - y * y));
                double phi = k * 2.399963 + i;
                Vec3 dir = new Vec3(Math.cos(phi) * r, y, Math.sin(phi) * r);
                BlockHitResult hit = Razlom.clipBlocks(level, from, from.add(dir.scale(reach)));
                if (hit.getType() == HitResult.Type.MISS) continue;
                Vec3 n = Vec3.atLowerCornerOf(hit.getDirection().getNormal());
                Vec3 loc = hit.getLocation().add(n.scale(0.01));
                Vec3 helper = Math.abs(n.y) > 0.9 ? new Vec3(1, 0, 0) : new Vec3(0, 1, 0);
                Vec3 t = n.cross(helper).normalize();
                Vec3 b = n.cross(t).normalize();
                spots.add(new LightSpot(loc.x, loc.y, loc.z, t.x, t.y, t.z, b.x, b.y, b.z, hit.getLocation().distanceTo(from)));
            }
            hots.add(new Hot(dx, dz, hr, isExtra, spots));
        }
        state.hots = hots;
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (LatePass.deferred(event)) return;
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS || STATES.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        float partial = event.getPartialTick();
        float time = (mc.level.getGameTime() % 72000L) + partial;
        Vec3 cam = event.getCamera().getPosition();
        Frustum frustum = event.getFrustum();
        List<State> visible = VISIBLE;
        visible.clear();
        for (State state : STATES.values()) {
            if (!state.entry.visible()) continue;
            if (frustum != null) {
                AABB zone = AnomalyGeometry.box(state.entry);
                double reach = Kisel.maxReach(state.entry.size()) - Kisel.reactRadius(state.entry.size())
                        + Math.min(3.0, 1.2 + 0.3 * state.entry.size()) + 0.7; // tongues, then their light on the walls
                if (!frustum.isVisible(new AABB(zone.minX - reach, Math.min(zone.minY, state.surfaceY) - reach, zone.minZ - reach,
                        zone.maxX + reach, Math.max(zone.maxY, state.surfaceY) + reach, zone.maxZ + reach))) continue;
            }
            visible.add(state);
        }
        if (visible.isEmpty()) return;

        PoseStack poseStack = event.getPoseStack();
        poseStack.pushPose();
        poseStack.translate(-cam.x, -cam.y, -cam.z);
        Matrix4f m = poseStack.last().pose();

        // The liquid itself (lighter where it seethes).
        RenderSystem.setShader(ZaShaders::soft);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(515); // GL_LEQUAL
        RenderSystem.depthMask(false);
        BufferBuilder body = Tesselator.getInstance().getBuilder();
        body.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (State state : visible) {
            surface(body, m, state, time, Mth.lerp(partial, state.prevActivity, state.activity));
        }
        BufferUploader.drawWithShader(body.end());
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        RenderSystem.disableBlend();

        // The glow of its seething spots, and their light on what's close by.
        MultiBufferSource.BufferSource bufferSource = mc.renderBuffers().bufferSource();
        VertexConsumer glow = bufferSource.getBuffer(GlowRenderType.GLOW);
        for (State state : visible) {
            float act = Mth.lerp(partial, state.prevActivity, state.activity);
            AABB zone = AnomalyGeometry.box(state.entry);
            double cx = (zone.minX + zone.maxX) * 0.5;
            double cz = (zone.minZ + zone.maxZ) * 0.5;
            float strength = 0.16f + 0.24f * act;
            double reach = Math.min(3.0, 1.2 + 0.3 * state.entry.size());
            int i = 0;
            for (Hot hot : state.hots) {
                float w = weight(hot, act);
                i++;
                if (w <= 0.01f) continue;
                // Slow, gentle breathing of each spot on its own (no flicker).
                float breath = 0.9f + 0.1f * Mth.sin(time * 0.02f + i * 1.7f);
                double hx = cx + hot.dx();
                double hy = state.surfaceY + 0.008;
                double hz = cz + hot.dz();
                blob(glow, m, hx, hy, hz, hot.radius() * (0.9 + 0.25 * act), GLOW_RGB, (int) (255 * strength * w * breath), i, time);
                blob(glow, m, hx, hy + 0.002, hz, hot.radius() * 0.45, 0x8CFF50, (int) (255 * strength * 0.7f * w * breath), i + 7, time);
                for (LightSpot spot : hot.spots()) {
                    double k = 1.0 - spot.distance() / reach;
                    if (k <= 0.0) continue;
                    int a = (int) (Mth.clamp(strength * w * (float) (k * k) * 0.3f, 0.0f, 1.0f) * 255);
                    if (a <= 2) continue;
                    patch(glow, m, spot, 0.35 + 0.35 * (1.0 - k), GLOW_RGB, a);
                }
            }
        }
        visible.clear();
        bufferSource.endBatch(GlowRenderType.GLOW);
        poseStack.popPose();
    }

    /** The puddle: dark liquid with a soft torn rim, lighter around its seething spots. */
    private static void surface(VertexConsumer buffer, Matrix4f m, State state, float time, float activity) {
        AABB zone = AnomalyGeometry.box(state.entry);
        double cx = (zone.minX + zone.maxX) * 0.5;
        double cz = (zone.minZ + zone.maxZ) * 0.5;
        long seed = state.entry.pos().asLong();
        Kisel.Tongue[] tongues = Kisel.tongues(seed);
        double y0 = state.surfaceY;
        List<Hot> hots = state.hots;
        int hotCount = hots.size();
        if (hotWeights.length < hotCount) hotWeights = new float[hotCount];
        for (int h = 0; h < hotCount; h++) {
            hotWeights[h] = weight(hots.get(h), activity);
        }
        // Compute outline radius once per sector (not once per ring x sector).
        double size = state.entry.size();
        for (int j = 0; j <= SEGMENTS; j++) {
            OUTLINE_R[j] = Kisel.outline(size, seed, tongues, SEG_PHI[j], activity);
        }
        int stride = SEGMENTS + 1;
        for (int i = 0; i <= RINGS; i++) {
            double rho = i / (double) RINGS;
            float fade = (float) Math.min(1.0, (1.0 - rho) / 0.25);
            int baseColor = rho < 0.5 ? 0x2A7A14 : 0x1D540D;
            int alpha = i == RINGS ? 0 : (int) (255 * (0.55 + 0.35 * fade));
            int row = i * stride;
            for (int j = 0; j <= SEGMENTS; j++) {
                double r = rho * OUTLINE_R[j];
                double dx = SEG_COS[j] * r;
                double dz = SEG_SIN[j] * r;
                double x = cx + dx;
                double z = cz + dz;
                double heat = 0.0;
                for (int h = 0; h < hotCount; h++) {
                    float w = hotWeights[h];
                    if (w <= 0.0f) continue;
                    Hot hot = hots.get(h);
                    double invRad = 1.0 / (hot.radius() * 1.3);
                    double hdx = (dx - hot.dx()) * invRad;
                    double hdz = (dz - hot.dz()) * invRad;
                    double d2 = hdx * hdx + hdz * hdz;
                    if (d2 < 1.0) heat = Math.max(heat, (1.0 - d2) * w);
                }
                double wave = 0.005 * Math.sin(x * 4.0 + time * 0.09) * Math.sin(z * 4.3 - time * 0.07) * (1.0 + 2.0 * heat * activity);
                int idx = row + j;
                SX[idx] = (float) x;
                SY[idx] = (float) (y0 + wave);
                SZ[idx] = (float) z;
                SCOL[idx] = mix(baseColor, 0x48A824, (float) (heat * (0.55 + 0.3 * activity)));
                SAL[idx] = alpha;
            }
        }
        for (int i = 0; i < RINGS; i++) {
            int r0 = i * stride;
            int r1 = (i + 1) * stride;
            for (int j = 0; j < SEGMENTS; j++) {
                put(buffer, m, r0 + j);
                put(buffer, m, r1 + j);
                put(buffer, m, r1 + j + 1);
                put(buffer, m, r0 + j + 1);
            }
        }
    }

    /** A soft, slightly lumpy glowing blob lying flat on the surface (2 fan slices per quad). */
    private static void blob(VertexConsumer buffer, Matrix4f m, double cx, double cy, double cz,
                             double radius, int rgb, int alpha, int seed, float time) {
        if (alpha <= 2) return;
        int cr = (rgb >> 16) & 0xFF;
        int cg = (rgb >> 8) & 0xFF;
        int cb = rgb & 0xFF;
        int ca = Mth.clamp(alpha, 0, 255);
        float fcx = (float) cx, fcy = (float) cy, fcz = (float) cz;
        double phase = seed + time * 0.01;
        for (int i = 0; i <= BLOB_SEGS; i++) {
            BLOB_R[i] = radius * (0.85 + 0.15 * Math.sin(BLOB_ANG[i] * 3.0 + phase));
        }
        for (int i = 0; i < BLOB_SEGS; i += 2) {
            int i1 = i + 1;
            int i2 = i + 2;
            buffer.vertex(m, fcx, fcy, fcz).color(cr, cg, cb, ca).endVertex();
            buffer.vertex(m, (float) (cx + BLOB_COS[i] * BLOB_R[i]), fcy, (float) (cz + BLOB_SIN[i] * BLOB_R[i])).color(cr, cg, cb, 0).endVertex();
            buffer.vertex(m, (float) (cx + BLOB_COS[i1] * BLOB_R[i1]), fcy, (float) (cz + BLOB_SIN[i1] * BLOB_R[i1])).color(cr, cg, cb, 0).endVertex();
            buffer.vertex(m, (float) (cx + BLOB_COS[i2] * BLOB_R[i2]), fcy, (float) (cz + BLOB_SIN[i2] * BLOB_R[i2])).color(cr, cg, cb, 0).endVertex();
        }
    }

    /** A soft round patch of light lying on a surface (2 fan slices per quad, precomputed basis). */
    private static void patch(VertexConsumer buffer, Matrix4f m, LightSpot s, double radius, int rgb, int alpha) {
        int cr = (rgb >> 16) & 0xFF;
        int cg = (rgb >> 8) & 0xFF;
        int cb = rgb & 0xFF;
        int ca = Mth.clamp(alpha, 0, 255);
        double cx = s.x(), cy = s.y(), cz = s.z();
        double tx = s.tx() * radius, ty = s.ty() * radius, tz = s.tz() * radius;
        double bx = s.bx() * radius, by = s.by() * radius, bz = s.bz() * radius;
        float fcx = (float) cx, fcy = (float) cy, fcz = (float) cz;
        for (int i = 0; i < PATCH_SEGS; i += 2) {
            int i1 = i + 1;
            int i2 = i + 2;
            buffer.vertex(m, fcx, fcy, fcz).color(cr, cg, cb, ca).endVertex();
            buffer.vertex(m, (float) (cx + tx * PATCH_COS[i] + bx * PATCH_SIN[i]),
                    (float) (cy + ty * PATCH_COS[i] + by * PATCH_SIN[i]),
                    (float) (cz + tz * PATCH_COS[i] + bz * PATCH_SIN[i])).color(cr, cg, cb, 0).endVertex();
            buffer.vertex(m, (float) (cx + tx * PATCH_COS[i1] + bx * PATCH_SIN[i1]),
                    (float) (cy + ty * PATCH_COS[i1] + by * PATCH_SIN[i1]),
                    (float) (cz + tz * PATCH_COS[i1] + bz * PATCH_SIN[i1])).color(cr, cg, cb, 0).endVertex();
            buffer.vertex(m, (float) (cx + tx * PATCH_COS[i2] + bx * PATCH_SIN[i2]),
                    (float) (cy + ty * PATCH_COS[i2] + by * PATCH_SIN[i2]),
                    (float) (cz + tz * PATCH_COS[i2] + bz * PATCH_SIN[i2])).color(cr, cg, cb, 0).endVertex();
        }
    }

    private static int mix(int a, int b, float t) {
        t = Mth.clamp(t, 0.0f, 1.0f);
        int r = (int) Mth.lerp(t, (a >> 16) & 0xFF, (b >> 16) & 0xFF);
        int g = (int) Mth.lerp(t, (a >> 8) & 0xFF, (b >> 8) & 0xFF);
        int bl = (int) Mth.lerp(t, a & 0xFF, b & 0xFF);
        return (r << 16) | (g << 8) | bl;
    }

    private static void put(VertexConsumer buffer, Matrix4f m, int idx) {
        int rgb = SCOL[idx];
        buffer.vertex(m, SX[idx], SY[idx], SZ[idx])
                .color((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF, Mth.clamp(SAL[idx], 0, 255)).endVertex();
    }
}
