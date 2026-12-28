package com.catdark.castleflag.client;

import com.catdark.castleflag.CastleFlagMod;
import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.network.ClientTerritoryCache;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.List;

/**
 * Client-only boundary visuals, deliberately dimmer than the vanilla world border.
 *
 * <p>Three boundaries exist:
 * <ul>
 *   <li>The flag-placement limit around the configured centre (usually the world origin).
 *       Its wall is a tall, murky red shimmering cylinder (a dim force-field curtain at the
 *       boundary itself, not a screen effect); beyond the limit the wall surrounds the
 *       player and a "wild lands" caption is shown at the top of the screen. This part is
 *       always on - a player in the wild lands has no flag screen to toggle it from.</li>
 *   <li>The capture zone of every known flag: a green strip (a quarter block tall) at the
 *       flag's centre height, radius {@code captureRadius}. Always visible to every player
 *       (no toggle), for flags in the player's current dimension.</li>
 *   <li>The flag territory ({@code flagArea}): a translucent white cylinder slice around
 *       the flag with white rim circles and vertical seams. The territory itself is a
 *       horizontal circle with no height limit; the slice is drawn around the flag's
 *       height so the boundary is visible from the ground.</li>
 * </ul>
 *
 * <p>The per-flag visuals are toggled from the flag info screen ("Show boundaries");
 * the radii/limit snapshot comes from {@code FlagInfoPacket} (the client never reads the
 * server config). The placement-limit part falls back to the synced
 * {@link ClientTerritoryCache} values when only the always-on warning is active.
 */
@Mod.EventBusSubscriber(modid = CastleFlagMod.MODID, value = Dist.CLIENT)
public final class BoundaryVisuals {
    // -- Toggle state (set by the flag info screen's boundaries button) --
    private static volatile boolean showing;
    private static volatile ResourceLocation dimension;
    private static volatile BlockPos flagPos;
    private static volatile double captureRadius;
    private static volatile double flagAreaRadius;
    private static volatile int snapshotMaxDistance;
    private static volatile int snapshotCenterX;
    private static volatile int snapshotCenterZ;

    private BoundaryVisuals() {
    }

    public static synchronized void show(ResourceLocation dim, BlockPos pos, double captureRadius,
                                         double flagAreaRadius, int maxDistance, int centerX, int centerZ) {
        dimension = dim;
        flagPos = pos.immutable();
        BoundaryVisuals.captureRadius = captureRadius;
        BoundaryVisuals.flagAreaRadius = flagAreaRadius;
        snapshotMaxDistance = maxDistance;
        snapshotCenterX = centerX;
        snapshotCenterZ = centerZ;
        showing = true;
    }

    public static void hide() {
        showing = false;
    }

    /** Forget the toggle (logout, or the flag it points at is gone). */
    public static void clear() {
        showing = false;
        dimension = null;
        flagPos = null;
    }

    public static boolean isShowing(ResourceLocation dim, BlockPos pos) {
        return showing && dim != null && dim.equals(dimension) && pos != null && pos.equals(flagPos);
    }

    // ------------------------------------------------------------------ world render

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        Level level = mc.level;
        ResourceLocation dimLoc = level.dimension().location();
        boolean toggledHere = showing && flagPos != null && dimension != null
                && dimension.equals(dimLoc);

        // Placement-limit wall parameters: the toggle snapshot while a flag's visuals are
        // on in this dimension, otherwise the synced cache (always-on wild-lands warning).
        int limit;
        int centerX;
        int centerZ;
        if (toggledHere) {
            limit = snapshotMaxDistance;
            centerX = snapshotCenterX;
            centerZ = snapshotCenterZ;
        } else {
            limit = ClientTerritoryCache.placementLimit();
            centerX = ClientTerritoryCache.placementCenterX();
            centerZ = ClientTerritoryCache.placementCenterZ();
        }
        boolean outsideLimit = limit > 0 && horizontalDistance(mc.player.getX(), mc.player.getZ(),
                centerX + 0.5D, centerZ + 0.5D) > limit;
        boolean drawWall = limit > 0 && (toggledHere || outsideLimit);
        // Capture rings are always visible to everyone: every flag the server has synced
        // to this client gets one, in its own dimension, with the synced effective radius.
        double syncedCaptureRadius = ClientTerritoryCache.captureRadius();
        List<ClientTerritoryCache.Anchor> syncedAnchors = ClientTerritoryCache.anchors();
        boolean anyCapture = false;
        if (syncedCaptureRadius >= 0.0D) {
            for (ClientTerritoryCache.Anchor anchor : syncedAnchors) {
                if (anchor.dimension().equals(dimLoc)) {
                    anyCapture = true;
                    break;
                }
            }
        }
        if (!drawWall && !toggledHere && !anyCapture) {
            return;
        }

        Vec3 camPos = mc.gameRenderer.getMainCamera().getPosition();
        PoseStack poseStack = event.getPoseStack();

        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(false);
        // NOTE: shader fog distances are deliberately NOT touched here. Pushing them out
        // for a "blueprint through fog" look leaks into everything drawn after this stage
        // in the same frame (clouds, particles, weather lose their fog and look broken),
        // and RenderSystem exposes no getters to restore the level's values. Boundaries
        // simply fade with the normal fog instead - the parts near the player stay clear.
        try {
            if (drawWall) {
                drawPlacementWall(poseStack, camPos, level, centerX + 0.5D, centerZ + 0.5D, limit);
            }
            if (syncedCaptureRadius >= 0.0D) {
                double playerX = mc.player.getX();
                double playerZ = mc.player.getZ();
                for (ClientTerritoryCache.Anchor anchor : syncedAnchors) {
                    if (!anchor.dimension().equals(dimLoc)) {
                        continue;
                    }
                    double dx = playerX - (anchor.pos().getX() + 0.5D);
                    double dz = playerZ - (anchor.pos().getZ() + 0.5D);
                    if (dx * dx + dz * dz > 1024.0D * 1024.0D) {
                        continue; // far beyond any render distance; would be pure fog anyway
                    }
                    if (!level.hasChunkAt(anchor.pos())
                            || !(level.getBlockState(anchor.pos()).getBlock() instanceof CastleFlagBlock)) {
                        continue; // unloaded chunk, or a stale anchor whose flag is already gone
                    }
                    drawCaptureRing(poseStack, camPos, anchor.pos(), syncedCaptureRadius);
                }
            }
            if (toggledHere) {
                // Stop drawing for a flag that is no longer there (e.g. broken in Creative).
                if (level.hasChunkAt(flagPos)
                        && !(level.getBlockState(flagPos).getBlock() instanceof CastleFlagBlock)) {
                    clear();
                } else {
                    drawFlagArea(poseStack, camPos, flagPos, flagAreaRadius);
                    if (syncedCaptureRadius < 0.0D) {
                        // No sync yet: fall back to the toggle snapshot for this one flag.
                        drawCaptureRing(poseStack, camPos, flagPos, captureRadius);
                    }
                }
            }
        } finally {
            RenderSystem.depthMask(true);
            RenderSystem.disableBlend();
            RenderSystem.enableCull();
            RenderSystem.enableDepthTest();
            RenderSystem.lineWidth(1.0F);
        }
    }

    /**
     * Tall murky-red cylinder at the placement limit; alpha fades towards the build limits.
     * Moving brightness waves run up the wall and around its circumference, so it reads as a
     * shimmering energy-field curtain at the boundary (dimmer than the world border).
     */
    private static void drawPlacementWall(PoseStack poseStack, Vec3 cam, Level level,
                                          double centerX, double centerZ, double radius) {
        int segments = 128;
        double yBottom = level.getMinBuildHeight();
        double yTop = level.getMaxBuildHeight();
        int bands = 18;
        double maxAlpha = 0.14D;
        double time = System.currentTimeMillis() * 0.004D;
        // Segment points and per-segment shimmer factors do not depend on the band:
        // computing them once avoids 18x redundant trig per frame.
        double[] segX = new double[segments + 1];
        double[] segZ = new double[segments + 1];
        float[] segFactor = new float[segments];
        for (int i = 0; i <= segments; i++) {
            double a = 2.0D * Math.PI * i / segments;
            segX[i] = centerX + radius * Math.cos(a);
            segZ[i] = centerZ + radius * Math.sin(a);
        }
        double timeAround = time * 1.7D;
        for (int i = 0; i < segments; i++) {
            double waveAround = 0.85D + 0.15D * Math.sin(timeAround - i * 0.6D);
            segFactor[i] = (float) (waveAround * (i % 2 == 0 ? 1.0D : 0.6D));
        }
        BufferBuilder builder = Tesselator.getInstance().getBuilder();
        builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (int band = 0; band < bands; band++) {
            double t0 = (double) band / bands;
            double t1 = (double) (band + 1) / bands;
            // Fade in/out at the extremes so the wall has no hard top/bottom edge.
            double fade = Math.min(1.0D, Math.min(t0, 1.0D - t1) * 3.0D + 0.25D);
            double y0 = yBottom + (yTop - yBottom) * t0;
            double y1 = yBottom + (yTop - yBottom) * t1;
            double waveY = 0.75D + 0.25D * Math.sin(time - y0 * 0.45D); // waves travelling up-down
            double bandAlpha = maxAlpha * fade * waveY;
            for (int i = 0; i < segments; i++) {
                float alpha = (float) (bandAlpha * segFactor[i]);
                vertex(builder, poseStack, cam, segX[i], y0, segZ[i],
                        1.0F, 0.16F, 0.10F, alpha);
                vertex(builder, poseStack, cam, segX[i + 1], y0, segZ[i + 1],
                        1.0F, 0.16F, 0.10F, alpha);
                vertex(builder, poseStack, cam, segX[i + 1], y1, segZ[i + 1],
                        1.0F, 0.16F, 0.10F, alpha);
                vertex(builder, poseStack, cam, segX[i], y1, segZ[i],
                        1.0F, 0.16F, 0.10F, alpha);
            }
        }
        BufferUploader.drawWithShader(builder.end());
    }

    /** Green quarter-block strip at the flag's centre height (midpoint of the two-block flag). */
    private static void drawCaptureRing(PoseStack poseStack, Vec3 cam, BlockPos pos, double radius) {
        if (radius <= 0.0D) {
            return;
        }
        double centerX = pos.getX() + 0.5D;
        double centerZ = pos.getZ() + 0.5D;
        double centerY = pos.getY() + 1.0D;
        double y0 = centerY - 0.125D;
        double y1 = centerY + 0.125D;
        int segments = (int) Math.max(48, Math.min(180, Math.ceil(2.0D * Math.PI * radius)));
        // Ring points once: the strip and both rims reuse them instead of re-trigging.
        double[] segX = new double[segments + 1];
        double[] segZ = new double[segments + 1];
        for (int i = 0; i <= segments; i++) {
            double a = 2.0D * Math.PI * i / segments;
            segX[i] = centerX + radius * Math.cos(a);
            segZ[i] = centerZ + radius * Math.sin(a);
        }
        // translucent strip
        BufferBuilder quads = Tesselator.getInstance().getBuilder();
        quads.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (int i = 0; i < segments; i++) {
            vertex(quads, poseStack, cam, segX[i], y0, segZ[i],
                    0.25F, 1.0F, 0.30F, 0.30F);
            vertex(quads, poseStack, cam, segX[i + 1], y0, segZ[i + 1],
                    0.25F, 1.0F, 0.30F, 0.30F);
            vertex(quads, poseStack, cam, segX[i + 1], y1, segZ[i + 1],
                    0.25F, 1.0F, 0.30F, 0.30F);
            vertex(quads, poseStack, cam, segX[i], y1, segZ[i],
                    0.25F, 1.0F, 0.30F, 0.30F);
        }
        BufferUploader.drawWithShader(quads.end());
        // bright top/bottom rims so the thin strip reads clearly
        RenderSystem.lineWidth(2.0F);
        BufferBuilder lines = Tesselator.getInstance().getBuilder();
        lines.begin(VertexFormat.Mode.LINES, DefaultVertexFormat.POSITION_COLOR);
        for (int i = 0; i < segments; i++) {
            line(lines, poseStack, cam,
                    segX[i], y1, segZ[i],
                    segX[i + 1], y1, segZ[i + 1],
                    0.45F, 1.0F, 0.45F, 0.85F);
            line(lines, poseStack, cam,
                    segX[i], y0, segZ[i],
                    segX[i + 1], y0, segZ[i + 1],
                    0.45F, 1.0F, 0.45F, 0.85F);
        }
        BufferUploader.drawWithShader(lines.end());
        RenderSystem.lineWidth(1.0F);
    }

    /** Translucent white territory slice: faint faces, white rim circles and vertical seams. */
    private static void drawFlagArea(PoseStack poseStack, Vec3 cam, BlockPos pos, double radius) {
        if (radius <= 0.0D) {
            return;
        }
        double centerX = pos.getX() + 0.5D;
        double centerZ = pos.getZ() + 0.5D;
        // Three rim heights so the boundary is findable from the ground: just above the
        // flag's base plane, at the flag's centre height (walking height), and 16 up.
        double y0 = pos.getY() + 0.06D;
        double yMid = pos.getY() + 1.0D;
        double y1 = pos.getY() + 16.0D;
        int segments = (int) Math.max(64, Math.min(256, Math.ceil(2.0D * Math.PI * radius / 4.0D)));
        // Ring points once: the faces and all three rims reuse them.
        double[] segX = new double[segments + 1];
        double[] segZ = new double[segments + 1];
        for (int i = 0; i <= segments; i++) {
            double a = 2.0D * Math.PI * i / segments;
            segX[i] = centerX + radius * Math.cos(a);
            segZ[i] = centerZ + radius * Math.sin(a);
        }
        // faint white faces
        BufferBuilder quads = Tesselator.getInstance().getBuilder();
        quads.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (int i = 0; i < segments; i++) {
            vertex(quads, poseStack, cam, segX[i], y0, segZ[i],
                    1.0F, 1.0F, 1.0F, 0.07F);
            vertex(quads, poseStack, cam, segX[i + 1], y0, segZ[i + 1],
                    1.0F, 1.0F, 1.0F, 0.07F);
            vertex(quads, poseStack, cam, segX[i + 1], y1, segZ[i + 1],
                    1.0F, 1.0F, 1.0F, 0.07F);
            vertex(quads, poseStack, cam, segX[i], y1, segZ[i],
                    1.0F, 1.0F, 1.0F, 0.07F);
        }
        BufferUploader.drawWithShader(quads.end());
        // white rim circles at the base plane, the flag-centre height and the top edge
        RenderSystem.lineWidth(2.0F);
        BufferBuilder rims = Tesselator.getInstance().getBuilder();
        rims.begin(VertexFormat.Mode.LINES, DefaultVertexFormat.POSITION_COLOR);
        for (int i = 0; i < segments; i++) {
            line(rims, poseStack, cam,
                    segX[i], y1, segZ[i],
                    segX[i + 1], y1, segZ[i + 1],
                    1.0F, 1.0F, 1.0F, 0.80F);
            line(rims, poseStack, cam,
                    segX[i], yMid, segZ[i],
                    segX[i + 1], yMid, segZ[i + 1],
                    1.0F, 1.0F, 1.0F, 0.90F);
            line(rims, poseStack, cam,
                    segX[i], y0, segZ[i],
                    segX[i + 1], y0, segZ[i + 1],
                    1.0F, 1.0F, 1.0F, 0.80F);
        }
        BufferUploader.drawWithShader(rims.end());
        // vertical seams every 15 degrees, to give the faces a panelled "edges" feel
        RenderSystem.lineWidth(1.0F);
        BufferBuilder seams = Tesselator.getInstance().getBuilder();
        seams.begin(VertexFormat.Mode.LINES, DefaultVertexFormat.POSITION_COLOR);
        for (int i = 0; i < 24; i++) {
            double a = 2.0D * Math.PI * i / 24;
            line(seams, poseStack, cam,
                    centerX + radius * Math.cos(a), y0, centerZ + radius * Math.sin(a),
                    centerX + radius * Math.cos(a), y1, centerZ + radius * Math.sin(a),
                    1.0F, 1.0F, 1.0F, 0.45F);
        }
        BufferUploader.drawWithShader(seams.end());
    }

    private static void vertex(BufferBuilder builder, PoseStack poseStack, Vec3 cam,
                               double x, double y, double z, float r, float g, float b, float a) {
        builder.vertex(poseStack.last().pose(), (float) (x - cam.x), (float) (y - cam.y), (float) (z - cam.z))
                .color(r, g, b, a)
                .endVertex();
    }

    private static void line(BufferBuilder builder, PoseStack poseStack, Vec3 cam,
                             double x0, double y0, double z0, double x1, double y1, double z1,
                             float r, float g, float b, float a) {
        vertex(builder, poseStack, cam, x0, y0, z0, r, g, b, a);
        vertex(builder, poseStack, cam, x1, y1, z1, r, g, b, a);
    }

    // ------------------------------------------------------------------ wild-lands HUD

    @SubscribeEvent
    public static void onRenderGui(RenderGuiOverlayEvent.Post event) {
        if (event.getOverlay() != VanillaGuiOverlay.HOTBAR.type()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.player.isSpectator()) {
            return;
        }
        int limit = ClientTerritoryCache.placementLimit();
        if (limit <= 0) {
            return; // not synced yet (-1) or unlimited (0)
        }
        double dist = horizontalDistance(mc.player.getX(), mc.player.getZ(),
                ClientTerritoryCache.placementCenterX() + 0.5D,
                ClientTerritoryCache.placementCenterZ() + 0.5D);
        // No screen vignette: the murky red belongs to the boundary wall itself (see
        // drawPlacementWall). The only HUD element is the caption beyond the limit.
        if (dist <= limit) {
            return;
        }
        GuiGraphics graphics = event.getGuiGraphics();
        int width = mc.getWindow().getGuiScaledWidth();
        Component text = Component.translatable("overlay.castleflag.wild_lands");
        int textWidth = mc.font.width(text.getString());
        int x = width / 2 - textWidth / 2;
        graphics.fill(x - 8, 7, x + textWidth + 8, 21, 0x70000000);
        graphics.drawCenteredString(mc.font, text, width / 2, 10, 0xFFFFB3A6);
    }

    private static double horizontalDistance(double x, double z, double centerX, double centerZ) {
        double dx = x - centerX;
        double dz = z - centerZ;
        return Math.sqrt(dx * dx + dz * dz);
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        clear();
    }
}
