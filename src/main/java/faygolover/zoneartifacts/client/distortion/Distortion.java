package faygolover.zoneartifacts.client.distortion;

import faygolover.flrender.render.LatePass;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import faygolover.zoneartifacts.ZoneArtifacts;
import faygolover.zoneartifacts.config.ModClientConfig;
import faygolover.zoneartifacts.client.render.ZaShaders;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Air distortion without shaders of our own: once a frame (only while some patch is in view) the
 * frame drawn so far is copied into a texture, and each patch is drawn as a mesh showing that copy
 * — every point of it shows the picture from a slightly shifted spot, so the air looks bent. The
 * rim of every patch shows exactly what's there, so it has no outline.
 * <ul>
 *     <li>{@link Lens} — round, facing the camera: pinch, twist, ripples, a band (Voronka, Plesh,
 *     Comets, the Razlom's jet);</li>
 *     <li>{@link Haze} — an upright sheet turned to the camera: rising heat shimmer (Zharka, Iney,
 *     the Razlom's flame) or a twisting whirl (Karusel).</li>
 * </ul>
 * Patches come from {@link DistortionSources}. Off with {@code airDistortion = false} in the
 * client config.
 */
@Mod.EventBusSubscriber(modid = ZoneArtifacts.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class Distortion {

    private static final int MAX_PATCHES = 16;
    private static final double MAX_DISTANCE = 48.0;

    @Nullable
    private static TextureTarget copy;

    // Reusable scratch buffers (render thread only).
    private static final List<Patch> PATCHES = new ArrayList<>();
    private static final List<Patch> READY = new ArrayList<>();
    private static final List<Patch> SPLIT = new ArrayList<>();
    private static final double[] POINT_OUT = new double[7];
    private static final Vector4f TMP_V4 = new Vector4f();
    private static float[] bufPx = new float[0];
    private static float[] bufPy = new float[0];
    private static float[] bufPz = new float[0];
    private static float[] bufU = new float[0];
    private static float[] bufV = new float[0];
    private static float[] bufA = new float[0];
    private static final double[][] CIRCLE_CACHE = new double[65][];

    private static double[] circle(int segments) {
        double[] c = segments < CIRCLE_CACHE.length ? CIRCLE_CACHE[segments] : null;
        if (c == null) {
            c = new double[(segments + 1) * 3];
            for (int j = 0; j <= segments; j++) {
                double a = Math.PI * 2.0 * j / segments;
                c[j * 3] = a;
                c[j * 3 + 1] = Math.cos(a);
                c[j * 3 + 2] = Math.sin(a);
            }
            if (segments < CIRCLE_CACHE.length) CIRCLE_CACHE[segments] = c;
        }
        return c;
    }

    private static void ensureBuffers(int count) {
        if (bufPx.length >= count) return;
        bufPx = new float[count];
        bufPy = new float[count];
        bufPz = new float[count];
        bufU = new float[count];
        bufV = new float[count];
        bufA = new float[count];
    }

    private Distortion() {
    }

    // ==== patches ==================================================================================

    /** One distorted patch: a grid of points, each with where it's drawn, where it samples the
     *  picture from, and how opaque it is. */
    public abstract static class Patch {
        final Vec3 anchor;
        final double size;
        final double blur;
        /** Colours coming apart through it (red one way, blue the other), in screen fractions. */
        double chroma;
        /** Per-pixel refraction only: how hard the air boils in it (0 calm, ~1 hard). */
        double boil = 0.15;

        Patch(Vec3 anchor, double size, double blur) {
            this.anchor = anchor;
            this.size = size;
            this.blur = blur;
        }

        abstract int rows();

        abstract int cols();

        /** Sets up for this camera; false to skip the patch. */
        abstract boolean prepare(Vec3 cam);

        /** Point (i, j): out[0..2] drawn at, out[3..5] sampled from (world), out[6] alpha. */
        abstract void point(int i, int j, double[] out);

        public Patch chroma(double amount) {
            this.chroma = amount;
            return this;
        }

        /** Per-pixel refraction only: the air boils in it (0 calm, ~1 hard). */
        public Patch boil(double amount) {
            this.boil = amount;
            return this;
        }
    }

    /** Round, facing the camera. {@code pinch}: shows what's further out, drawing things towards
     *  the center (0 none, under 3); {@code twist}: radians at the center; {@code ripple}: waves
     *  running in (phase grows with time); {@code bump} at {@code bumpAt}: a band of stronger
     *  refraction (negative = magnified). Sizes relative to the radius. */
    public static final class Lens extends Patch {
        private final double radius0;
        private final double pinch;
        private final double twist;
        private final double ripple;
        private final double ripplePhase;
        private final double bump;
        private final double bumpAt;
        private final double bumpWidth;
        private final float alpha;
        private final int rings;
        private final int segments;
        /** Churning inside (0 none): the picture boils, pushed in and out and round, strongest
         *  half way out — the edge and the middle stay calm. */
        private double churn;
        /** Phase of the churning and of the rim's waves (grows with time). */
        private double churnPhase;
        /** The band of stronger refraction runs round in waves this deep (fraction of the radius). */
        private double rimWave;
        private double radius;
        private double rx, ry, rz;
        private double ux, uy, uz;
        private double[] circle;

        public Lens(Vec3 c, double radius, double pinch, double twist, double ripple, double ripplePhase,
                    double bump, double bumpAt, double bumpWidth, double blur, float alpha, int rings, int segments) {
            super(c, radius, blur);
            this.radius0 = radius;
            this.pinch = pinch;
            this.twist = twist;
            this.ripple = ripple;
            this.ripplePhase = ripplePhase;
            this.bump = bump;
            this.bumpAt = bumpAt;
            this.bumpWidth = bumpWidth;
            this.alpha = alpha;
            this.rings = rings;
            this.segments = segments;
        }

        /** Boiling inside ({@code amount}, about 0.05..0.3) and a wavy rim ({@code rimWave}, fraction of
         *  the radius); {@code phase} grows with time. */
        public Lens churn(double amount, double rimWave, double phase) {
            this.churn = amount;
            this.rimWave = rimWave;
            this.churnPhase = phase;
            return this;
        }

        /** A plain shimmer: ripples only. */
        public static Lens shimmer(Vec3 c, double radius, double ripple, double phase, float alpha) {
            return new Lens(c, radius, 0.0, 0.0, ripple, phase, 0.0, 0.8, 0.1, 0.0, alpha, 10, 24);
        }

        @Override
        int rows() {
            return rings;
        }

        @Override
        int cols() {
            return segments;
        }

        @Override
        boolean prepare(Vec3 cam) {
            double tcx = cam.x - anchor.x;
            double tcy = cam.y - anchor.y;
            double tcz = cam.z - anchor.z;
            double dist = Math.sqrt(tcx * tcx + tcy * tcy + tcz * tcz);
            // Must stay in front of the camera: shrink it when you're close (or inside).
            radius = Math.min(radius0, dist * 0.7);
            if (radius < 0.15 || alpha <= 0.004f) return false;
            double inv = 1.0 / dist;
            tcx *= inv; tcy *= inv; tcz *= inv;
            if (Math.abs(tcy) < 0.95) {
                rx = -tcz; ry = 0.0; rz = tcx;
            } else {
                rx = 0.0; ry = tcz; rz = -tcy;
            }
            double rInv = 1.0 / Math.sqrt(rx * rx + ry * ry + rz * rz);
            rx *= rInv; ry *= rInv; rz *= rInv;
            ux = ry * tcz - rz * tcy;
            uy = rz * tcx - rx * tcz;
            uz = rx * tcy - ry * tcx;
            circle = circle(segments);
            return true;
        }

        @Override
        void point(int i, int j, double[] out) {
            double x = i / (double) rings;
            double r = x * radius;
            double inner = (1.0 - x) * (1.0 - x);
            int ci = j * 3;
            double a = circle[ci];
            double cosA = circle[ci + 1];
            double sinA = circle[ci + 2];
            double at = bumpAt;
            if (rimWave > 0.0) at += rimWave * (Math.sin(4.0 * a + churnPhase * 0.9) + 0.5 * Math.sin(7.0 * a - churnPhase * 1.3));
            double s = r * (1.0 + pinch * inner);
            if (ripple != 0.0) {
                s += radius * ripple * Math.sin(Math.PI * 2.0 * (3.0 * x + ripplePhase)) * 4.0 * x * (1.0 - x);
            }
            if (bump != 0.0) {
                double bd = (x - at) / bumpWidth;
                double x2 = x * x;
                double x4 = x2 * x2;
                double x8 = x4 * x4;
                s += radius * bump * Math.exp(-(bd * bd)) * (1.0 - x8);
            }
            double as = a + twist * inner;
            if (churn > 0.0) {
                double env = 4.0 * x * (1.0 - x);
                s += radius * churn * env * (0.6 * Math.sin(3.0 * a + churnPhase * 1.3 + 6.0 * x)
                        + 0.4 * Math.sin(5.0 * a - churnPhase * 2.1 + 11.0 * x));
                as += churn * 1.6 * env * Math.sin(2.0 * a - churnPhase * 1.7 + 8.0 * x);
            }
            double cosAs = (as == a) ? cosA : Math.cos(as);
            double sinAs = (as == a) ? sinA : Math.sin(as);
            double ax = anchor.x, ay = anchor.y, az = anchor.z;
            double pr = cosA * r, pu = sinA * r;
            double qr = cosAs * s, qu = sinAs * s;
            out[0] = ax + rx * pr + ux * pu;
            out[1] = ay + ry * pr + uy * pu;
            out[2] = az + rz * pr + uz * pu;
            out[3] = ax + rx * qr + ux * qu;
            out[4] = ay + ry * qr + uy * qu;
            out[5] = az + rz * qr + uz * qu;
            // A soft rim: the refraction fades out over the outer quarter.
            float edge = (float) Mth.clamp((x - 0.75) / 0.25, 0.0, 1.0);
            out[6] = alpha * (1.0f - edge * edge * (3.0f - 2.0f * edge));
        }
    }

    /** An upright sheet from {@code base} (bottom middle), turned to the camera around the vertical.
     *  Heat: waves rising through it; whirl: bands swinging sideways, turning. {@code amplitude} in blocks. */
    public static final class Haze extends Patch {
        private final double width;
        private final double height;
        private final double amplitude;
        private final double phase;
        private final double waves;
        private final boolean whirl;
        private final float alpha;
        private final double seed;
        private double rx, rz;

        public Haze(Vec3 base, double width, double height, double amplitude, double phase, double waves,
                    boolean whirl, float alpha, double seed) {
            super(base.add(0.0, height * 0.5, 0.0), Math.max(width, height) * 0.5, 0.0);
            this.width = width;
            this.height = height;
            this.amplitude = amplitude;
            this.phase = phase;
            this.waves = waves;
            this.whirl = whirl;
            this.alpha = alpha;
            this.seed = seed;
        }

        @Override
        int rows() {
            return 12;
        }

        @Override
        int cols() {
            return 8;
        }

        @Override
        boolean prepare(Vec3 cam) {
            double dx = cam.x - anchor.x;
            double dz = cam.z - anchor.z;
            double h = Math.sqrt(dx * dx + dz * dz);
            if (h < width * 0.6 + 0.2 || alpha <= 0.004f || amplitude <= 1.0E-4) return false;
            rx = -dz / h;
            rz = dx / h;
            return true;
        }

        @Override
        void point(int i, int j, double[] out) {
            double v = i / (double) rows();          // 0 bottom .. 1 top
            double u = j / (double) cols() * 2.0 - 1.0; // -1 .. 1 across
            double uSpan = u * width * 0.5;
            double px = anchor.x + rx * uSpan;
            double py = anchor.y + (v - 0.5) * height;
            double pz = anchor.z + rz * uSpan;
            double env = (1.0 - u * u) * Math.sin(Math.PI * Math.min(1.0, v * 1.15));
            double dx;
            double dy;
            if (whirl) {
                double w = Math.PI * 2.0 * (v * waves + phase) + u * Math.PI * 1.5 + seed;
                dx = amplitude * env * Math.sin(w);
                dy = amplitude * 0.25 * env * Math.cos(w * 1.3);
            } else {
                double w = Math.PI * 2.0 * (v * waves - phase) + seed;
                dx = amplitude * env * Math.sin(w + u * 2.1);
                dy = amplitude * 0.4 * env * Math.sin(w * 0.7 + u * 3.3);
            }
            float fu = (float) Mth.clamp((Math.abs(u) - 0.7) / 0.3, 0.0, 1.0);
            float fTop = (float) Mth.clamp((v - 0.75) / 0.25, 0.0, 1.0);
            float fBottom = (float) Mth.clamp(v / 0.08, 0.0, 1.0);
            out[0] = px;
            out[1] = py;
            out[2] = pz;
            out[3] = px + rx * dx;
            out[4] = py + dy;
            out[5] = pz + rz * dx;
            out[6] = alpha * (1.0f - fu * fu * (3.0f - 2.0f * fu)) * (1.0f - fTop * fTop * (3.0f - 2.0f * fTop)) * fBottom;
        }
    }

    // ==== drawing ==================================================================================

    /** After the translucent layer (so water and glass are in the picture), after the anomalies'
     *  debris (normal priority) and before their dark shapes (lowest). */
    @SubscribeEvent(priority = EventPriority.LOW)
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (LatePass.deferred(event)) return;
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !ModClientConfig.airDistortion()) return;
        Vec3 cam = event.getCamera().getPosition();
        Frustum frustum = event.getFrustum();
        long now = mc.level.getGameTime();
        float partial = event.getPartialTick();

        List<Patch> patches = PATCHES;
        patches.clear();
        DistortionSources.collect(mc, patches, now, partial, cam);
        patches.removeIf(p -> {
            if (faygolover.zoneartifacts.client.ClientAnomalyCache.hiddenAt(p.anchor)) return true;
            double dx = p.anchor.x - cam.x;
            double dy = p.anchor.y - cam.y;
            double dz = p.anchor.z - cam.z;
            if (dx * dx + dy * dy + dz * dz > MAX_DISTANCE * MAX_DISTANCE) return true;
            if (frustum != null) {
                double pad = p.size + 0.5;
                if (!frustum.isVisible(new AABB(p.anchor.x - pad, p.anchor.y - pad, p.anchor.z - pad,
                        p.anchor.x + pad, p.anchor.y + pad, p.anchor.z + pad))) return true;
            }
            return false;
        });
        if (patches.isEmpty()) return;
        int limit = patches.size();
        if (limit > MAX_PATCHES) {
            patches.sort(Comparator.comparingDouble(p -> p.anchor.distanceToSqr(cam)));
            limit = MAX_PATCHES;
        }
        List<Patch> ready = READY;
        ready.clear();
        for (int i = 0; i < limit; i++) {
            Patch p = patches.get(i);
            if (p.prepare(cam)) ready.add(p);
        }
        patches.clear();
        if (ready.isEmpty()) return;

        Matrix4f pose = new Matrix4f(event.getPoseStack().last().pose());
        Matrix4f toScreen = new Matrix4f(RenderSystem.getProjectionMatrix()).mul(RenderSystem.getModelViewMatrix()).mul(pose);
        if (!grab(mc)) {
            ready.clear();
            return;
        }

        RenderSystem.setShaderTexture(0, copy.getColorTextureId());
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(515); // GL_LEQUAL
        RenderSystem.depthMask(false);
        ShaderInstance pixel = ModClientConfig.pixelDistortion() ? ZaShaders.distort() : null;
        if (pixel != null) {
            // Per pixel: one pass, the boiling, the colours apart and the blur worked out in the shader.
            pixel.safeGetUniform("ZaTime").set((now % 72000L + partial) / 20.0f);
            pixel.safeGetUniform("ZaAspect").set(copy.width / (float) Math.max(1, copy.height));
            RenderSystem.setShader(() -> pixel);
            BufferBuilder buffer = Tesselator.getInstance().getBuilder();
            buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            for (Patch p : ready) {
                drawPixel(buffer, pose, toScreen, cam, p);
            }
            ready.clear();
            BufferUploader.drawWithShader(buffer.end());
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            RenderSystem.disableBlend();
            return;
        }
        RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
        BufferBuilder buffer = Tesselator.getInstance().getBuilder();
        buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        List<Patch> split = SPLIT;
        split.clear();
        for (Patch p : ready) {
            draw(buffer, pose, toScreen, cam, p, 0.0f, 0.0f, 1.0f);
            if (p.blur > 1.0E-4) {
                // Blur (the air goes cloudy): the same picture a few times, slightly shifted.
                float b = (float) p.blur;
                draw(buffer, pose, toScreen, cam, p, b, 0.0f, 0.3f);
                draw(buffer, pose, toScreen, cam, p, -b, 0.0f, 0.3f);
                draw(buffer, pose, toScreen, cam, p, 0.0f, b, 0.3f);
                draw(buffer, pose, toScreen, cam, p, 0.0f, -b, 0.3f);
            }
            if (p.chroma > 1.0E-5) split.add(p);
        }
        ready.clear();
        BufferUploader.drawWithShader(buffer.end());
        if (!split.isEmpty()) {
            // Red shifted one way, blue the other: only that channel is written each time.
            RenderSystem.colorMask(true, false, false, false);
            buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            for (Patch p : split) draw(buffer, pose, toScreen, cam, p, (float) p.chroma, (float) (p.chroma * 0.4), 1.0f);
            BufferUploader.drawWithShader(buffer.end());
            RenderSystem.colorMask(false, false, true, false);
            buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            for (Patch p : split) draw(buffer, pose, toScreen, cam, p, (float) -p.chroma, (float) (-p.chroma * 0.4), 1.0f);
            BufferUploader.drawWithShader(buffer.end());
            RenderSystem.colorMask(true, true, true, true);
            split.clear();
        }
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        RenderSystem.disableBlend();
    }

    /** Per-pixel mode: the patch once, its boiling / colours apart / blur in the vertex colour (see distort.fsh). */
    private static void drawPixel(BufferBuilder buffer, Matrix4f pose, Matrix4f toScreen, Vec3 cam, Patch patch) {
        float r = (float) Mth.clamp(patch.boil, 0.0, 1.0);
        float g = (float) Mth.clamp(patch.chroma / 0.03, 0.0, 1.0);
        float b = (float) Mth.clamp(patch.blur / 0.02, 0.0, 1.0);
        draw(buffer, pose, toScreen, cam, patch, 0.0f, 0.0f, 1.0f, r, g, b);
    }

    private static void draw(BufferBuilder buffer, Matrix4f pose, Matrix4f toScreen, Vec3 cam, Patch patch,
                             float du, float dv, float alphaScale) {
        draw(buffer, pose, toScreen, cam, patch, du, dv, alphaScale, 1.0f, 1.0f, 1.0f);
    }

    private static void draw(BufferBuilder buffer, Matrix4f pose, Matrix4f toScreen, Vec3 cam, Patch patch,
                             float du, float dv, float alphaScale, float cr, float cg, float cb) {
        int rows = patch.rows();
        int cols = patch.cols();
        int stride = cols + 1;
        ensureBuffers((rows + 1) * stride);
        double[] out = POINT_OUT;
        Vector4f tmp = TMP_V4;
        double camX = cam.x, camY = cam.y, camZ = cam.z;
        for (int i = 0; i <= rows; i++) {
            int row = i * stride;
            for (int j = 0; j <= cols; j++) {
                patch.point(i, j, out);
                int idx = row + j;
                bufPx[idx] = (float) (out[0] - camX);
                bufPy[idx] = (float) (out[1] - camY);
                bufPz[idx] = (float) (out[2] - camZ);
                tmp.set((float) (out[3] - camX), (float) (out[4] - camY), (float) (out[5] - camZ), 1.0f);
                toScreen.transform(tmp);
                float w = Math.max(1.0E-4f, tmp.w);
                bufU[idx] = tmp.x / w * 0.5f + 0.5f + du;
                bufV[idx] = tmp.y / w * 0.5f + 0.5f + dv;
                bufA[idx] = (float) out[6] * alphaScale;
            }
        }
        for (int i = 0; i < rows; i++) {
            int r0 = i * stride;
            int r1 = (i + 1) * stride;
            for (int j = 0; j < cols; j++) {
                int i00 = r0 + j;
                int i10 = r1 + j;
                int i11 = r1 + j + 1;
                int i01 = r0 + j + 1;
                if (bufA[i00] <= 0.004f && bufA[i10] <= 0.004f && bufA[i11] <= 0.004f && bufA[i01] <= 0.004f) continue;
                vertex(buffer, pose, i00, cr, cg, cb);
                vertex(buffer, pose, i10, cr, cg, cb);
                vertex(buffer, pose, i11, cr, cg, cb);
                vertex(buffer, pose, i01, cr, cg, cb);
            }
        }
    }

    private static void vertex(BufferBuilder buffer, Matrix4f pose, int idx, float cr, float cg, float cb) {
        buffer.vertex(pose, bufPx[idx], bufPy[idx], bufPz[idx]).uv(bufU[idx], bufV[idx])
                .color(cr, cg, cb, bufA[idx]).endVertex();
    }

    /** Copies the main frame into {@link #copy} (alpha forced to 1), leaving the GL bindings as they were. */
    private static boolean grab(Minecraft mc) {
        RenderTarget main = mc.getMainRenderTarget();
        if (main.width <= 0 || main.height <= 0) return false;
        int prevRead = GlStateManager._getInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GlStateManager._getInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (copy == null) {
            copy = new TextureTarget(main.width, main.height, false, Minecraft.ON_OSX);
            copy.setFilterMode(GL11.GL_LINEAR);
        } else if (copy.width != main.width || copy.height != main.height) {
            copy.resize(main.width, main.height, Minecraft.ON_OSX);
            copy.setFilterMode(GL11.GL_LINEAR);
        }
        GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, main.frameBufferId);
        GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, copy.frameBufferId);
        GlStateManager._glBlitFrameBuffer(0, 0, main.width, main.height, 0, 0, copy.width, copy.height,
                GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
        // The frame's alpha isn't always 1 (the sky, for one): make the copy opaque.
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, copy.frameBufferId);
        RenderSystem.colorMask(false, false, false, true);
        RenderSystem.clearColor(0.0f, 0.0f, 0.0f, 1.0f);
        RenderSystem.clear(GL11.GL_COLOR_BUFFER_BIT, Minecraft.ON_OSX);
        RenderSystem.colorMask(true, true, true, true);
        GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
        GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
        RenderSystem.viewport(0, 0, main.width, main.height);
        return true;
    }
}
