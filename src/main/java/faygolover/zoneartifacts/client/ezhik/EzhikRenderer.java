package faygolover.zoneartifacts.client.ezhik;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import faygolover.zoneartifacts.block.EzhikBlockEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.model.data.ModelData;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.List;

/**
 * The Hedgehog: an urchin buried in the host block — every spike runs out of one centre under the
 * face, all alike, and only the part that pierces the face is seen: long in the middle, the rim ones
 * mere stubs. They wear the host block's texture (mapped as if it were still the flat face) and
 * tint, lit by the world. Slowly: all lean together as the centre drifts aside, now and then the
 * centre sinks and they all draw in, rings of shortening run out from the middle, and each changes
 * its length a little on its own. No trembling.
 */
public class EzhikRenderer implements BlockEntityRenderer<EzhikBlockEntity> {

    private static final int SEGMENTS = 8;
    private static final float[] RING_T = {0.0f, 0.35f, 0.65f, 0.84f, 0.95f, 1.0f};
    private static final float[] RING_R = {1.0f, 0.96f, 0.8f, 0.55f, 0.28f, 0.0f};

    private static final double[] SEG_COS = new double[SEGMENTS + 1];
    private static final double[] SEG_SIN = new double[SEGMENTS + 1];
    private static final int GRID = RING_T.length * (SEGMENTS + 1);
    private static final double[] PX = new double[GRID];
    private static final double[] PY = new double[GRID];
    private static final double[] PZ = new double[GRID];
    private static final float[] NX = new float[GRID];
    private static final float[] NY = new float[GRID];
    private static final float[] NZ = new float[GRID];

    static {
        for (int s = 0; s <= SEGMENTS; s++) {
            double a = Math.PI * 2.0 * s / SEGMENTS;
            SEG_COS[s] = Math.cos(a);
            SEG_SIN[s] = Math.sin(a);
        }
    }

    private record HoleCache(long seed, int count, double radius, double[] data) {
    }

    private static final java.util.Map<EzhikBlockEntity, HoleCache> HOLE_CACHE = new java.util.WeakHashMap<>();

    public EzhikRenderer(BlockEntityRendererProvider.Context context) {
    }

    @Override
    public void render(EzhikBlockEntity be, float partialTick, PoseStack poseStack, MultiBufferSource buffers,
                       int packedLight, int packedOverlay) {
        Level level = be.getLevel();
        if (level == null) return;
        Direction facing = be.facing();
        BlockPos hostPos = be.getBlockPos().relative(facing.getOpposite());
        BlockState host = level.getBlockState(hostPos);
        if (host.isAir()) return;

        Minecraft mc = Minecraft.getInstance();
        BakedModel model = mc.getBlockRenderer().getBlockModel(host);
        List<BakedQuad> quads = model.getQuads(host, facing, RandomSource.create(42L), ModelData.EMPTY, null);
        TextureAtlasSprite sprite = quads.isEmpty() ? model.getParticleIcon(ModelData.EMPTY) : quads.get(0).getSprite();
        int tint = 0xFFFFFF;
        if (!quads.isEmpty() && quads.get(0).isTinted()) {
            tint = mc.getBlockColors().getColor(host, level, hostPos, quads.get(0).getTintIndex());
        }
        int cr = (tint >> 16) & 0xFF;
        int cg = (tint >> 8) & 0xFF;
        int cb = tint & 0xFF;

        // The face's frame: n out of the host, t and b along it; c its middle.
        Vec3 n = Vec3.atLowerCornerOf(facing.getNormal());
        Vec3 t = Math.abs(n.y) > 0.9 ? new Vec3(1, 0, 0) : new Vec3(0, 1, 0);
        Vec3 b = n.cross(t);
        Vec3 c = new Vec3(0.5, 0.5, 0.5).subtract(n.scale(0.5));

        float time = (level.getGameTime() % 72000L) + partialTick;
        double speed = be.speed();
        double r = be.radius();
        int count = Mth.clamp(8 + be.intensity() * 6, 6, 90);
        VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(InventoryMenu.BLOCK_ATLAS));
        PoseStack.Pose pose = poseStack.last();
        Matrix4f m = pose.pose();
        Matrix3f nm = pose.normal();

        // One urchin buried in the block: every spike runs out of the same centre, all alike; only
        // where one pierces the face (its hole) is it seen — long in the middle, a stub at the rim.
        long seed = be.getBlockPos().asLong() * 0x9E3779B97F4A7C15L;
        double ts = time * Math.max(0.0, speed);
        float s0 = (float) ((seed >>> 16) & 0xFFFF) / 6553.6f;
        double depth = be.depth() * r;
        // The centre wanders a little to the side (all spikes lean together)…
        double shiftA = 0.22 * r * Math.sin(ts * 0.0061 + s0);
        double shiftB = 0.22 * r * Math.sin(ts * 0.0047 + s0 * 1.7);
        // …and now and then sinks deeper (all of them draw in).
        double sinkSin = Math.max(0.0, Math.sin(ts * 0.0023 + s0 * 2.3));
        double sink2 = sinkSin * sinkSin;
        double sink4 = sink2 * sink2;
        double sink = depth * 0.9 * (sink4 * sink4);
        double cenX = c.x - n.x * (depth + sink) + t.x * shiftA + b.x * shiftB;
        double cenY = c.y - n.y * (depth + sink) + t.y * shiftA + b.y * shiftB;
        double cenZ = c.z - n.z * (depth + sink) + t.z * shiftA + b.z * shiftB;
        // Every spike this long from the centre: the rim ones just break the surface.
        double length = Math.sqrt(depth * depth + r * r) + 0.12 * r;
        // Rings of shortening running out from the middle, now and then (deep enough to hide them).
        double wm = Math.max(0.0, Math.sin(ts * 0.0035 + s0 * 0.7));
        double waveMood = wm * wm * wm;
        double thick = r * 0.22 + 0.03;
        double invR = 1.0 / Math.max(0.05, r);
        double footOff = 0.06 * r + 0.01;
        double[] holes = holesFor(be, seed, count, r * 0.95);
        for (int i = 0; i < holes.length; i += 4) {
            double rho = holes[i];
            double hxOff = holes[i + 1];
            double hyOff = holes[i + 2];
            double phase = holes[i + 3];
            double hx = c.x + t.x * hxOff + b.x * hyOff;
            double hy = c.y + t.y * hxOff + b.y * hyOff;
            double hz = c.z + t.z * hxOff + b.z * hyOff;
            double dx = hx - cenX, dy = hy - cenY, dz = hz - cenZ;
            double inside = Math.sqrt(dx * dx + dy * dy + dz * dz);
            double invIn = 1.0 / Math.max(1.0E-4, inside);
            double ax = dx * invIn, ay = dy * invIn, az = dz * invIn;
            double own = length * (1.0 + 0.06 * Math.sin(ts * 0.011 + phase));
            double ws = Math.max(0.0, Math.sin(ts * 0.03 - rho * invR * 4.0));
            double ws2 = ws * ws;
            double wave = waveMood * length * 0.75 * (ws2 * ws2);
            double shown = own - wave - inside;
            if (shown <= 0.01) continue;
            // As thick where it comes out as the spike is there (thinner the farther from the centre).
            double baseR = thick * Mth.clamp(1.0 - inside / (own * 1.1), 0.35, 1.0);
            spike(vc, m, nm, sprite, hx - ax * footOff, hy - ay * footOff, hz - az * footOff,
                    ax, ay, az, baseR, shown + footOff, c, t, b, cr, cg, cb, packedLight);
        }
    }

    /** Cached hole layout: 4 doubles per hole (rho, cos*rho, sin*rho, phase). */
    private static double[] holesFor(EzhikBlockEntity be, long seed, int count, double radius) {
        HoleCache cached = HOLE_CACHE.get(be);
        if (cached != null && cached.seed == seed && cached.count == count && Math.abs(cached.radius - radius) < 1.0E-6) {
            return cached.data;
        }
        RandomSource rand = RandomSource.create(seed);
        List<double[]> raw = scatter(rand, count, radius);
        double[] data = new double[raw.size() * 4];
        for (int i = 0; i < raw.size(); i++) {
            double rho = raw.get(i)[0];
            double ang = raw.get(i)[1];
            data[i * 4] = rho;
            data[i * 4 + 1] = Math.cos(ang) * rho;
            data[i * 4 + 2] = Math.sin(ang) * rho;
            data[i * 4 + 3] = rand.nextDouble() * Math.PI * 2.0;
        }
        HOLE_CACHE.put(be, new HoleCache(seed, count, radius, data));
        return data;
    }

    /** Where the holes are: {distance from the middle, angle}, scattered but not on top of each other. */
    private static List<double[]> scatter(RandomSource rand, int count, double radius) {
        List<double[]> out = new ArrayList<>();
        double minGap = radius * 1.6 / Math.sqrt(Math.max(1, count));
        for (int tries = 0; tries < count * 12 && out.size() < count; tries++) {
            double rho = radius * Math.sqrt(rand.nextDouble());
            double ang = rand.nextDouble() * Math.PI * 2.0;
            double x = Math.cos(ang) * rho;
            double y = Math.sin(ang) * rho;
            boolean free = true;
            for (double[] o : out) {
                double dx = Math.cos(o[1]) * o[0] - x;
                double dy = Math.sin(o[1]) * o[0] - y;
                if (dx * dx + dy * dy < minGap * minGap) {
                    free = false;
                    break;
                }
            }
            if (free) out.add(new double[]{rho, ang});
        }
        return out;
    }

    /** A thick, round-tipped spike from {@code (fx, fy, fz)} along {@code (ax, ay, az)}, {@code h} long. */
    private static void spike(VertexConsumer vc, Matrix4f m, Matrix3f nm, TextureAtlasSprite sprite,
                              double fx, double fy, double fz, double ax, double ay, double az,
                              double baseR, double h, Vec3 c, Vec3 t, Vec3 b, int cr, int cg, int cb, int light) {
        double ux, uy, uz;
        if (Math.abs(ay) > 0.9) {
            ux = 0.0; uy = az; uz = -ay;
        } else {
            ux = -az; uy = 0.0; uz = ax;
        }
        double uInv = 1.0 / Math.sqrt(ux * ux + uy * uy + uz * uz);
        ux *= uInv; uy *= uInv; uz *= uInv;
        double vx = ay * uz - az * uy;
        double vy = az * ux - ax * uz;
        double vz = ax * uy - ay * ux;
        int rings = RING_T.length;
        int stride = SEGMENTS + 1;
        double maxR = Math.min(baseR, h * 0.45);
        for (int k = 0; k < rings; k++) {
            double midX = fx + ax * (RING_T[k] * h);
            double midY = fy + ay * (RING_T[k] * h);
            double midZ = fz + az * (RING_T[k] * h);
            double rr = RING_R[k] * maxR;
            double axBias = 0.2 + 0.6 * RING_T[k];
            int row = k * stride;
            for (int s = 0; s <= SEGMENTS; s++) {
                double cs = SEG_COS[s], sn = SEG_SIN[s];
                double dx = ux * cs + vx * sn;
                double dy = uy * cs + vy * sn;
                double dz = uz * cs + vz * sn;
                int idx = row + s;
                PX[idx] = midX + dx * rr;
                PY[idx] = midY + dy * rr;
                PZ[idx] = midZ + dz * rr;
                double nx = dx * 0.8 + ax * axBias;
                double ny = dy * 0.8 + ay * axBias;
                double nz = dz * 0.8 + az * axBias;
                double nInv = 1.0 / Math.sqrt(nx * nx + ny * ny + nz * nz);
                NX[idx] = (float) (nx * nInv);
                NY[idx] = (float) (ny * nInv);
                NZ[idx] = (float) (nz * nInv);
            }
        }
        for (int k = 0; k < rings - 1; k++) {
            int r0 = k * stride;
            int r1 = (k + 1) * stride;
            for (int s = 0; s < SEGMENTS; s++) {
                put(vc, m, nm, sprite, r0 + s, c, t, b, cr, cg, cb, light);
                put(vc, m, nm, sprite, r0 + s + 1, c, t, b, cr, cg, cb, light);
                put(vc, m, nm, sprite, r1 + s + 1, c, t, b, cr, cg, cb, light);
                put(vc, m, nm, sprite, r1 + s, c, t, b, cr, cg, cb, light);
            }
        }
    }

    /** A vertex, textured as if it lay flat on the face (the texture repeating block by block). */
    private static void put(VertexConsumer vc, Matrix4f m, Matrix3f nm, TextureAtlasSprite sprite, int idx,
                            Vec3 c, Vec3 t, Vec3 b, int cr, int cg, int cb, int light) {
        double dx = PX[idx] - c.x, dy = PY[idx] - c.y, dz = PZ[idx] - c.z;
        double s = dx * t.x + dy * t.y + dz * t.z + 0.5;
        double q = dx * b.x + dy * b.y + dz * b.z + 0.5;
        // Repeat per block, mirrored so neighbouring blocks' seams match.
        s = tri(s);
        q = tri(q);
        float u = sprite.getU(s * 16.0);
        float v = sprite.getV(q * 16.0);
        vc.vertex(m, (float) PX[idx], (float) PY[idx], (float) PZ[idx]).color(cr, cg, cb, 255).uv(u, v)
                .overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nm, NX[idx], NY[idx], NZ[idx]).endVertex();
    }

    private static double tri(double w) {
        double f = w - Math.floor(w / 2.0) * 2.0;
        return f <= 1.0 ? f : 2.0 - f;
    }

    @Override
    public boolean shouldRenderOffScreen(EzhikBlockEntity be) {
        return true;
    }

    @Override
    public int getViewDistance() {
        return 64;
    }
}
