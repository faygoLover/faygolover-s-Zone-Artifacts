package faygolover.zoneartifacts.client.fantom;

import faygolover.flrender.render.LatePass;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import faygolover.zoneartifacts.ZoneArtifacts;
import faygolover.zoneartifacts.anomaly.AnomalyTypeIds;
import faygolover.zoneartifacts.client.ClientAnomalyCache;
import faygolover.zoneartifacts.client.GlowRenderType;
import faygolover.zoneartifacts.client.tesla.LightningDraw;
import faygolover.zoneartifacts.config.ModCommonConfig;
import faygolover.zoneartifacts.network.SyncAnomaliesPacket;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;

/**
 * Phantom light: pale blue-white lights, each drawn out upright a little, set tightly in five close upright lines (the two outer ones
 * shorter), the row across the way the GM faced when placing it, standing on the anomaly's block.
 * Each flickers on its own like a flame or an arc, twitching a little. Seen from afar they shine;
 * coming near, they fade, and at {@code goneAt} there is nothing.
 */
@Mod.EventBusSubscriber(modid = ZoneArtifacts.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class FantomClient {

    private static final double FAR = 220.0;

    private FantomClient() {
    }

    /** For the light it casts ({@code AnomalyLight}): each phantom row's middle, its size and how much of it shows from here. */
    public static void lights(Vec3 cam, LightSink out) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        double gone = ModCommonConfig.FANTOM_GONE_AT.get();
        double full = Math.max(gone + 1.0, ModCommonConfig.FANTOM_FULL_AT.get());
        for (SyncAnomaliesPacket.Entry entry : ClientAnomalyCache.entriesFor(mc.level.dimension())) {
            if (!entry.visible() || !AnomalyTypeIds.FANTOM.equals(entry.typeId())) continue;
            Vec3 mid = new Vec3(entry.pos().getX() + 0.5, entry.pos().getY() + entry.size() * 0.5, entry.pos().getZ() + 0.5);
            float fade = (float) Mth.clamp((mid.distanceTo(cam) - gone) / (full - gone), 0.0, 1.0);
            if (fade > 0.01f) out.add(mid, entry.size(), fade);
        }
    }

    public interface LightSink {
        void add(Vec3 pos, double size, float fade);
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (LatePass.deferred(event)) return;
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        Vec3 cam = event.getCamera().getPosition();
        float partial = event.getPartialTick();
        float time = (mc.level.getGameTime() % 72000L) + partial;
        double gone = ModCommonConfig.FANTOM_GONE_AT.get();
        double full = Math.max(gone + 1.0, ModCommonConfig.FANTOM_FULL_AT.get());
        PoseStack poseStack = null;
        MultiBufferSource.BufferSource buffers = null;
        VertexConsumer vc = null;
        Matrix4f m = null;
        for (SyncAnomaliesPacket.Entry entry : ClientAnomalyCache.entriesFor(mc.level.dimension())) {
            if (!entry.visible()) continue;
            if (!AnomalyTypeIds.FANTOM.equals(entry.typeId())) continue;
            Vec3 base = new Vec3(entry.pos().getX() + 0.5, entry.pos().getY(), entry.pos().getZ() + 0.5);
            double size = entry.size();
            Vec3 mid = base.add(0.0, size * 0.5, 0.0);
            double dist = mid.distanceTo(cam);
            if (dist > FAR) continue;
            float fade = (float) Mth.clamp((dist - gone) / (full - gone), 0.0, 1.0);
            fade = fade * fade * (3.0f - 2.0f * fade);
            if (fade <= 0.01f) continue;
            // Behind the camera: hundreds of lights per anomaly, nothing of them on screen.
            double reach = size * 2.0 / 7.0 + 1.0 + Math.max(1.0, dist / 40.0);
            if (event.getFrustum() != null && !event.getFrustum().isVisible(new net.minecraft.world.phys.AABB(
                    base.x - reach, base.y - reach, base.z - reach, base.x + reach, base.y + size * 1.2 + reach, base.z + reach))) continue;
            if (vc == null) {
                poseStack = event.getPoseStack();
                poseStack.pushPose();
                poseStack.translate(-cam.x, -cam.y, -cam.z);
                m = poseStack.last().pose();
                buffers = mc.renderBuffers().bufferSource();
                vc = buffers.getBuffer(GlowRenderType.GLOW);
            }
            double yaw = Math.toRadians(entry.yaw());
            Vec3 across = new Vec3(Math.cos(yaw), 0.0, Math.sin(yaw));
            int perLine = Mth.clamp(5 + entry.intensity() * 3, 3, 60);
            // Lines close together, lights close along them (some nearly running into one another).
            double spacing = size / 7.0;
            float glowScale = (float) Math.max(1.0, dist / 40.0); // stays visible far off
            int seedBase = entry.pos().hashCode();
            for (int line = 0; line < 5; line++) {
                boolean outer = line == 0 || line == 4;
                double height = size * (outer ? 0.62 : 1.0);
                int n = outer ? Math.max(2, (int) Math.round(perLine * 0.62)) : perLine;
                Vec3 foot = base.add(across.scale((line - 2) * spacing)).add(0.0, outer ? size * 0.19 : 0.0, 0.0);
                for (int k = 0; k < n; k++) {
                    float seed = seedBase * 0.013f + line * 17.3f + k * 5.1f;
                    // Unevenly along the line: here and there two almost touch.
                    double y = height * Mth.clamp((k + 0.5 + 0.38 * Mth.sin(seed * 12.9898f)) / n, 0.0, 1.0);
                    // A flame's flicker, now and then an arc's twitch.
                    float flick = 0.55f + 0.3f * Mth.sin(time * 0.37f + seed) + 0.15f * Mth.sin(time * 1.13f + seed * 2.0f);
                    boolean spark = Mth.sin(time * 0.071f + seed * 3.3f) > 0.985f;
                    if (spark) flick = 1.3f;
                    double jx = 0.02 * Mth.sin(time * 0.9f + seed) + (spark ? 0.06 * Mth.sin(time * 7.0f + seed) : 0.0);
                    double jy = 0.02 * Mth.sin(time * 0.7f + seed * 1.7f);
                    Vec3 p = foot.add(across.scale(jx)).add(0.0, y + jy, 0.0);
                    int halo = (int) (60 * fade * flick);
                    int core = (int) Math.min(255, 220 * fade * flick);
                    LightningDraw.glow(m, vc, p, 0.3 * glowScale, cam, 110, 165, 255, halo, 12);
                    faygolover.zoneartifacts.client.render.Halo.add(p, 0.75 * glowScale, 0.45f, 0.62f, 1.0f, 0.22f * fade * Math.min(flick, 1.0f));
                    // Each light drawn out upright a little (a short streak rather than a dot).
                    double stretch = 0.035 * glowScale;
                    LightningDraw.glow(m, vc, p.add(0.0, stretch, 0.0), 0.05 * glowScale, cam, 215, 238, 255, core, 10);
                    LightningDraw.glow(m, vc, p, 0.055 * glowScale, cam, 225, 242, 255, core, 10);
                    LightningDraw.glow(m, vc, p.add(0.0, -stretch, 0.0), 0.05 * glowScale, cam, 215, 238, 255, core, 10);
                }
            }
        }
        if (vc != null) {
            buffers.endBatch(GlowRenderType.GLOW);
            poseStack.popPose();
        }
    }
}
