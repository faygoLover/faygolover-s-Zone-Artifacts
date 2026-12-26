package faygolover.zoneartifacts.client.chem;

import faygolover.zoneartifacts.client.render.ZaShaders;
import faygolover.flrender.render.LatePass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import faygolover.zoneartifacts.ZoneArtifacts;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

/**
 * Gas: soft, ragged, non-glowing puffs (plain alpha blending, lit by the world's light, so they
 * look like heavy vapour rather than light). Loose puffs drift, settle towards a height and fade
 * ({@link #add}); anything can also hand in puffs for just this frame ({@link #addFrameSource}), e.g.
 * the Chemical Comet's churning body. Drawn back to front after the clouds.
 */
@Mod.EventBusSubscriber(modid = ZoneArtifacts.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class Gas {

    private static final int MAX_PUFFS = 1500;
    private static final int SEGMENTS = 14;
    private static final int HI_SEGMENTS = 10;

    private static final double[] SEG_ANG = new double[SEGMENTS + 1];
    private static final double[] SEG_COS = new double[SEGMENTS + 1];
    private static final double[] SEG_SIN = new double[SEGMENTS + 1];
    private static final double[] HI_COS = new double[HI_SEGMENTS + 1];
    private static final double[] HI_SIN = new double[HI_SEGMENTS + 1];

    static {
        for (int i = 0; i <= SEGMENTS; i++) {
            double t = Math.PI * 2.0 * i / SEGMENTS;
            SEG_ANG[i] = t;
            SEG_COS[i] = Math.cos(t);
            SEG_SIN[i] = Math.sin(t);
        }
        for (int i = 0; i <= HI_SEGMENTS; i++) {
            double t = Math.PI * 2.0 * i / HI_SEGMENTS;
            HI_COS[i] = Math.cos(t);
            HI_SIN[i] = Math.sin(t);
        }
    }

    // Reusable scratch arrays for puff() / drop() (render thread only).
    private static final double[] RIM_MX = new double[SEGMENTS + 1];
    private static final double[] RIM_MY = new double[SEGMENTS + 1];
    private static final double[] RIM_MZ = new double[SEGMENTS + 1];
    private static final double[] RIM_OX = new double[SEGMENTS + 1];
    private static final double[] RIM_OY = new double[SEGMENTS + 1];
    private static final double[] RIM_OZ = new double[SEGMENTS + 1];
    private static final double[] RIM_EX = new double[SEGMENTS + 1];
    private static final double[] RIM_EY = new double[SEGMENTS + 1];
    private static final double[] RIM_EZ = new double[SEGMENTS + 1];
    private static final List<FramePuff> FRAME = new ArrayList<>(256);
    private static final BlockPos.MutableBlockPos LIGHT_POS = new BlockPos.MutableBlockPos();

    /** One puff. Colours are RGB; {@code alpha} is its peak opacity. */
    public static final class Puff {
        Vec3 pos;
        Vec3 prev;
        Vec3 vel;
        double size0;
        double size1;
        long born;
        int life;
        float alpha;
        int inner;
        int outer;
        /** Settles towards this height (NaN: free). */
        double settleY = Double.NaN;
        double drag = 0.94;
        float seed;
        /** Never darker than this (a faint glow of its own). */
        float minLight;
        /** Fades in daylight (hard to see by day). */
        boolean dayFade;

        public Puff(Vec3 pos, Vec3 vel, double size0, double size1, long born, int life, float alpha, int inner, int outer, float seed) {
            this.pos = pos;
            this.prev = pos;
            this.vel = vel;
            this.size0 = size0;
            this.size1 = size1;
            this.born = born;
            this.life = life;
            this.alpha = alpha;
            this.inner = inner;
            this.outer = outer;
            this.seed = seed;
        }

        public Puff settle(double y) {
            this.settleY = y;
            return this;
        }

        public Puff drag(double drag) {
            this.drag = drag;
            return this;
        }

        public Puff glow(float minLight) {
            this.minLight = minLight;
            return this;
        }

        public Puff dayFade() {
            this.dayFade = true;
            return this;
        }
    }

    /** A puff drawn for one frame only: world position, radius, peak alpha, colours. {@code liquid}:
     *  not vapour but a quivering drop of liquid — smooth-edged, glossy, faintly glowing. */
    public record FramePuff(Vec3 pos, double radius, float alpha, int inner, int outer, float seed, boolean liquid,
                            float minLight, boolean dayFade) {
        public FramePuff(Vec3 pos, double radius, float alpha, int inner, int outer, float seed) {
            this(pos, radius, alpha, inner, outer, seed, false, 0.0f, false);
        }

        public FramePuff(Vec3 pos, double radius, float alpha, int inner, int outer, float seed, boolean liquid) {
            this(pos, radius, alpha, inner, outer, seed, liquid, 0.0f, false);
        }
    }

    private static final List<Puff> PUFFS = new ArrayList<>();
    private static final List<Consumer<List<FramePuff>>> FRAME_SOURCES = new ArrayList<>();
    private static ClientLevel lastLevel;

    private Gas() {
    }

    public static void add(Puff puff) {
        if (PUFFS.size() >= MAX_PUFFS) PUFFS.remove(0);
        PUFFS.add(puff);
    }

    /** Registers something that hands in puffs every frame (called once, at class init of the source). */
    public static void addFrameSource(Consumer<List<FramePuff>> source) {
        FRAME_SOURCES.add(source);
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != lastLevel) {
            PUFFS.clear();
            lastLevel = mc.level;
        }
        if (mc.level == null || mc.isPaused()) return;
        long now = mc.level.getGameTime();
        for (Iterator<Puff> it = PUFFS.iterator(); it.hasNext(); ) {
            Puff p = it.next();
            if (now - p.born > p.life) {
                it.remove();
                continue;
            }
            p.prev = p.pos;
            Vec3 v = p.vel.scale(p.drag);
            if (!Double.isNaN(p.settleY)) v = v.add(0.0, (p.settleY - p.pos.y) * 0.03 - v.y * 0.1, 0.0);
            p.vel = v;
            p.pos = p.pos.add(v);
        }
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (LatePass.deferred(event)) return;
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_WEATHER) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) return;
        float partial = event.getPartialTick();
        long now = level.getGameTime();
        float time = (now % 72000L) + partial;

        List<FramePuff> frame = FRAME;
        frame.clear();
        for (Consumer<List<FramePuff>> source : FRAME_SOURCES) source.accept(frame);
        for (Puff p : PUFFS) {
            float age = (now - p.born + partial) / (float) p.life;
            if (age < 0.0f || age > 1.0f) continue;
            float in = Math.min(1.0f, (now - p.born + partial) / 8.0f);
            float out = age < 0.65f ? 1.0f : (1.0f - age) / 0.35f;
            double grow = 1.0 - (1.0 - age) * (1.0 - age);
            frame.add(new FramePuff(p.prev.lerp(p.pos, partial), Mth.lerp(grow, p.size0, p.size1), p.alpha * in * out,
                    p.inner, p.outer, p.seed, false, p.minLight, p.dayFade));
        }
        if (frame.isEmpty()) return;

        Vec3 cam = event.getCamera().getPosition();
        Frustum frustum = event.getFrustum();
        frame.removeIf(f -> {
            Vec3 pos = f.pos();
            if (faygolover.zoneartifacts.client.ClientAnomalyCache.hiddenAt(pos)) return true;
            if (frustum != null) {
                double pad = f.radius() * 1.5 + 0.5;
                if (!frustum.isVisible(new AABB(pos.x - pad, pos.y - pad, pos.z - pad, pos.x + pad, pos.y + pad, pos.z + pad))) {
                    return true;
                }
            }
            return false;
        });
        if (frame.isEmpty()) return;
        frame.sort(Comparator.comparingDouble((FramePuff f) -> f.pos().distanceToSqr(cam)).reversed());

        PoseStack poseStack = lateStagePose(event);
        poseStack.translate(-cam.x, -cam.y, -cam.z);
        Matrix4f m = poseStack.last().pose();
        RenderSystem.setShader(ZaShaders::puff);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(515); // GL_LEQUAL
        RenderSystem.depthMask(false);
        BufferBuilder buffer = Tesselator.getInstance().getBuilder();
        buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        float skyDarken = level.getSkyDarken(partial);
        for (FramePuff f : frame) {
            if (f.alpha() <= 0.004f || f.radius() < 0.01) continue;
            if (f.liquid()) {
                drop(buffer, m, f, cam, Math.max(0.6f, light(level, f.pos(), partial)), time);
                continue;
            }
            float alpha = f.alpha();
            if (f.dayFade()) {
                // Hard to see by day: fades the more daylight falls on it.
                Vec3 pos = f.pos();
                int packed = LevelRenderer.getLightColor(level, LIGHT_POS.set(Mth.floor(pos.x), Mth.floor(pos.y), Mth.floor(pos.z)));
                float day = LightTexture.sky(packed) / 15.0f * skyDarken;
                alpha *= (1.0f - 0.7f * day);
                if (alpha <= 0.004f) continue;
            }
            puff(buffer, m, f, alpha, cam, Math.max(f.minLight(), light(level, f.pos(), partial)), time);
        }
        frame.clear();
        BufferUploader.drawWithShader(buffer.end());
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        RenderSystem.disableBlend();
    }

    /**
     * The pose for drawing in world space at the late stages (after the clouds): vanilla has already
     * put the camera's rotation into the model-view matrix there, and the event's pose has it too —
     * undo the first so it isn't applied twice.
     */
    public static PoseStack lateStagePose(RenderLevelStageEvent event) {
        Matrix4f base = new Matrix4f(RenderSystem.getModelViewMatrix()).invert().mul(event.getPoseStack().last().pose());
        PoseStack poseStack = new PoseStack();
        poseStack.last().pose().set(base);
        return poseStack;
    }

    /** 0.15..1: the world's light where the puff is (gas doesn't glow). */
    private static float light(ClientLevel level, Vec3 p, float partial) {
        return faygolover.zoneartifacts.client.ZoneLight.at(level, p, partial);
    }

    /** A camera-facing ragged disc: dense middle, a ring at 55 %, a soft torn rim. */
    private static void puff(BufferBuilder buffer, Matrix4f m, FramePuff f, float alpha, Vec3 cam, float light, float time) {
        Vec3 c = f.pos();
        double cx = c.x, cy = c.y, cz = c.z;
        double tcx = cam.x - cx, tcy = cam.y - cy, tcz = cam.z - cz;
        double len2 = tcx * tcx + tcy * tcy + tcz * tcz;
        if (len2 < 1.0E-6) return;
        double invLen = 1.0 / Math.sqrt(len2);
        tcx *= invLen; tcy *= invLen; tcz *= invLen;

        // right = normalize(toCam x up)
        double rx, ry, rz;
        if (Math.abs(tcy) < 0.95) {
            rx = -tcz; ry = 0.0; rz = tcx;
        } else {
            rx = 0.0; ry = tcz; rz = -tcy;
        }
        double rInv = 1.0 / Math.sqrt(rx * rx + ry * ry + rz * rz);
        rx *= rInv; ry *= rInv; rz *= rInv;
        // upOnPlane = right x toCam (already unit length since right ⊥ toCam and both unit)
        double ux = ry * tcz - rz * tcy;
        double uy = rz * tcx - rx * tcz;
        double uz = rx * tcy - ry * tcx;

        int a0 = (int) (255 * Mth.clamp(alpha, 0.0f, 1.0f));
        int a1 = (int) (a0 * 0.8f);
        int in = shade(f.inner(), light);
        int mid = shade(mix(f.inner(), f.outer(), 0.5f), light);
        int out = shade(f.outer(), light);
        int inR = (in >> 16) & 0xFF, inG = (in >> 8) & 0xFF, inB = in & 0xFF;
        int midR = (mid >> 16) & 0xFF, midG = (mid >> 8) & 0xFF, midB = mid & 0xFF;
        int outR = (out >> 16) & 0xFF, outG = (out >> 8) & 0xFF, outB = out & 0xFF;

        double r = f.radius();
        float seed = f.seed();
        for (int i = 0; i <= SEGMENTS; i++) {
            double w = rim(SEG_ANG[i], seed, time);
            double dx = rx * SEG_COS[i] + ux * SEG_SIN[i];
            double dy = ry * SEG_COS[i] + uy * SEG_SIN[i];
            double dz = rz * SEG_COS[i] + uz * SEG_SIN[i];
            double rm = r * 0.55 * w;
            double ro = r * w;
            RIM_MX[i] = cx + dx * rm;
            RIM_MY[i] = cy + dy * rm;
            RIM_MZ[i] = cz + dz * rm;
            RIM_OX[i] = cx + dx * ro;
            RIM_OY[i] = cy + dy * ro;
            RIM_OZ[i] = cz + dz * ro;
        }
        float fcx = (float) cx, fcy = (float) cy, fcz = (float) cz;
        // Inner fan: 2 slices per quad.
        for (int i = 0; i < SEGMENTS; i += 2) {
            int i1 = i + 1, i2 = i + 2;
            buffer.vertex(m, fcx, fcy, fcz).color(inR, inG, inB, a0).endVertex();
            buffer.vertex(m, (float) RIM_MX[i], (float) RIM_MY[i], (float) RIM_MZ[i]).color(midR, midG, midB, a1).endVertex();
            buffer.vertex(m, (float) RIM_MX[i1], (float) RIM_MY[i1], (float) RIM_MZ[i1]).color(midR, midG, midB, a1).endVertex();
            buffer.vertex(m, (float) RIM_MX[i2], (float) RIM_MY[i2], (float) RIM_MZ[i2]).color(midR, midG, midB, a1).endVertex();
        }
        // Outer ring: 1 quad per slice.
        for (int i = 0; i < SEGMENTS; i++) {
            int i1 = i + 1;
            buffer.vertex(m, (float) RIM_MX[i], (float) RIM_MY[i], (float) RIM_MZ[i]).color(midR, midG, midB, a1).endVertex();
            buffer.vertex(m, (float) RIM_OX[i], (float) RIM_OY[i], (float) RIM_OZ[i]).color(outR, outG, outB, 0).endVertex();
            buffer.vertex(m, (float) RIM_OX[i1], (float) RIM_OY[i1], (float) RIM_OZ[i1]).color(outR, outG, outB, 0).endVertex();
            buffer.vertex(m, (float) RIM_MX[i1], (float) RIM_MY[i1], (float) RIM_MZ[i1]).color(midR, midG, midB, a1).endVertex();
        }
    }

    /**
     * A drop of liquid facing the camera: a soft, quivering edge that melts into the gas round it,
     * a little clearer in the middle and denser towards the rim, a faint highlight up and to one
     * side. (Was an opaque disc with a dark outline — read as a cartoon.)
     */
    private static void drop(BufferBuilder buffer, Matrix4f m, FramePuff f, Vec3 cam, float light, float time) {
        Vec3 c = f.pos();
        double cx = c.x, cy = c.y, cz = c.z;
        double tcx = cam.x - cx, tcy = cam.y - cy, tcz = cam.z - cz;
        double len2 = tcx * tcx + tcy * tcy + tcz * tcz;
        if (len2 < 1.0E-6) return;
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

        float a = 255 * Mth.clamp(f.alpha(), 0.0f, 1.0f);
        int core = shade(f.inner(), light);
        int rim = shade(mix(f.inner(), f.outer(), 0.45f), light * 0.92f);
        int coreR = (core >> 16) & 0xFF, coreG = (core >> 8) & 0xFF, coreB = core & 0xFF;
        int rimR = (rim >> 16) & 0xFF, rimG = (rim >> 8) & 0xFF, rimB = rim & 0xFF;

        double r = f.radius();
        double fx = cx + tcx * (r * 0.02);
        double fy = cy + tcy * (r * 0.02);
        double fz = cz + tcz * (r * 0.02);
        float seed = f.seed();
        for (int i = 0; i <= SEGMENTS; i++) {
            double w = wobble(SEG_ANG[i], seed, time);
            double dx = rx * SEG_COS[i] + ux * SEG_SIN[i];
            double dy = ry * SEG_COS[i] + uy * SEG_SIN[i];
            double dz = rz * SEG_COS[i] + uz * SEG_SIN[i];
            double rm = r * 0.55 * w;
            double ro = r * 0.92 * w;
            double re = r * 1.3 * w;
            RIM_MX[i] = fx + dx * rm;
            RIM_MY[i] = fy + dy * rm;
            RIM_MZ[i] = fz + dz * rm;
            RIM_OX[i] = fx + dx * ro;
            RIM_OY[i] = fy + dy * ro;
            RIM_OZ[i] = fz + dz * ro;
            RIM_EX[i] = fx + dx * re;
            RIM_EY[i] = fy + dy * re;
            RIM_EZ[i] = fz + dz * re;
        }
        int aMid = (int) (a * 0.78f);
        int aIn = (int) (a * 0.85f);
        int aRim = (int) (a * 0.93f);
        float ffx = (float) fx, ffy = (float) fy, ffz = (float) fz;
        // Inner fan: 2 slices per quad.
        for (int i = 0; i < SEGMENTS; i += 2) {
            int i1 = i + 1, i2 = i + 2;
            buffer.vertex(m, ffx, ffy, ffz).color(coreR, coreG, coreB, aMid).endVertex();
            buffer.vertex(m, (float) RIM_MX[i], (float) RIM_MY[i], (float) RIM_MZ[i]).color(coreR, coreG, coreB, aIn).endVertex();
            buffer.vertex(m, (float) RIM_MX[i1], (float) RIM_MY[i1], (float) RIM_MZ[i1]).color(coreR, coreG, coreB, aIn).endVertex();
            buffer.vertex(m, (float) RIM_MX[i2], (float) RIM_MY[i2], (float) RIM_MZ[i2]).color(coreR, coreG, coreB, aIn).endVertex();
        }
        for (int i = 0; i < SEGMENTS; i++) {
            int i1 = i + 1;
            buffer.vertex(m, (float) RIM_MX[i], (float) RIM_MY[i], (float) RIM_MZ[i]).color(coreR, coreG, coreB, aIn).endVertex();
            buffer.vertex(m, (float) RIM_OX[i], (float) RIM_OY[i], (float) RIM_OZ[i]).color(rimR, rimG, rimB, aRim).endVertex();
            buffer.vertex(m, (float) RIM_OX[i1], (float) RIM_OY[i1], (float) RIM_OZ[i1]).color(rimR, rimG, rimB, aRim).endVertex();
            buffer.vertex(m, (float) RIM_MX[i1], (float) RIM_MY[i1], (float) RIM_MZ[i1]).color(coreR, coreG, coreB, aIn).endVertex();
            buffer.vertex(m, (float) RIM_OX[i], (float) RIM_OY[i], (float) RIM_OZ[i]).color(rimR, rimG, rimB, aRim).endVertex();
            buffer.vertex(m, (float) RIM_EX[i], (float) RIM_EY[i], (float) RIM_EZ[i]).color(rimR, rimG, rimB, 0).endVertex();
            buffer.vertex(m, (float) RIM_EX[i1], (float) RIM_EY[i1], (float) RIM_EZ[i1]).color(rimR, rimG, rimB, 0).endVertex();
            buffer.vertex(m, (float) RIM_OX[i1], (float) RIM_OY[i1], (float) RIM_OZ[i1]).color(rimR, rimG, rimB, aRim).endVertex();
        }
        // A faint, soft gloss (2 slices per quad).
        double hcx = fx + tcx * (r * 0.01) - rx * (r * 0.3) + ux * (r * 0.32);
        double hcy = fy + tcy * (r * 0.01) - ry * (r * 0.3) + uy * (r * 0.32);
        double hcz = fz + tcz * (r * 0.01) - rz * (r * 0.3) + uz * (r * 0.32);
        double hr = r * 0.17;
        double hrx = hr * 1.3;
        int hi = shade(0xF2FFD8, Math.min(1.0f, light + 0.2f));
        int hiR = (hi >> 16) & 0xFF, hiG = (hi >> 8) & 0xFF, hiB = hi & 0xFF;
        int hiA = (int) (a * 0.3f);
        float fhcx = (float) hcx, fhcy = (float) hcy, fhcz = (float) hcz;
        for (int i = 0; i < HI_SEGMENTS; i += 2) {
            int i1 = i + 1, i2 = i + 2;
            buffer.vertex(m, fhcx, fhcy, fhcz).color(hiR, hiG, hiB, hiA).endVertex();
            buffer.vertex(m, (float) (hcx + rx * (HI_COS[i] * hrx) + ux * (HI_SIN[i] * hr)),
                    (float) (hcy + ry * (HI_COS[i] * hrx) + uy * (HI_SIN[i] * hr)),
                    (float) (hcz + rz * (HI_COS[i] * hrx) + uz * (HI_SIN[i] * hr))).color(hiR, hiG, hiB, 0).endVertex();
            buffer.vertex(m, (float) (hcx + rx * (HI_COS[i1] * hrx) + ux * (HI_SIN[i1] * hr)),
                    (float) (hcy + ry * (HI_COS[i1] * hrx) + uy * (HI_SIN[i1] * hr)),
                    (float) (hcz + rz * (HI_COS[i1] * hrx) + uz * (HI_SIN[i1] * hr))).color(hiR, hiG, hiB, 0).endVertex();
            buffer.vertex(m, (float) (hcx + rx * (HI_COS[i2] * hrx) + ux * (HI_SIN[i2] * hr)),
                    (float) (hcy + ry * (HI_COS[i2] * hrx) + uy * (HI_SIN[i2] * hr)),
                    (float) (hcz + rz * (HI_COS[i2] * hrx) + uz * (HI_SIN[i2] * hr))).color(hiR, hiG, hiB, 0).endVertex();
        }
    }

    /** The drop's quivering edge: several slow waves, so it never settles into a clean circle. */
    private static double wobble(double angle, float seed, float time) {
        return 1.0 + 0.06 * Math.sin(angle * 3.0 + time * 0.2 + seed) + 0.04 * Math.sin(angle * 5.0 - time * 0.27)
                + 0.025 * Math.sin(angle * 8.0 + time * 0.41 + seed * 2.3);
    }

    /** Torn, slowly changing edge. */
    private static double rim(double angle, float seed, float time) {
        return 0.8 + 0.12 * Math.sin(angle * 3.0 + seed + time * 0.03) + 0.08 * Math.sin(angle * 5.0 + seed * 1.7 - time * 0.05);
    }

    private static void put(BufferBuilder buffer, Matrix4f m, Vec3 p, int rgb, int alpha) {
        buffer.vertex(m, (float) p.x, (float) p.y, (float) p.z)
                .color((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF, alpha).endVertex();
    }

    private static int shade(int rgb, float light) {
        int r = (int) (((rgb >> 16) & 0xFF) * light);
        int g = (int) (((rgb >> 8) & 0xFF) * light);
        int b = (int) ((rgb & 0xFF) * light);
        return (r << 16) | (g << 8) | b;
    }

    public static int mix(int a, int b, float t) {
        int r = (int) Mth.lerp(t, (a >> 16) & 0xFF, (b >> 16) & 0xFF);
        int g = (int) Mth.lerp(t, (a >> 8) & 0xFF, (b >> 8) & 0xFF);
        int bl = (int) Mth.lerp(t, a & 0xFF, b & 0xFF);
        return (r << 16) | (g << 8) | bl;
    }
}
