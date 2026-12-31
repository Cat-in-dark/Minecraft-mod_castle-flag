package com.catdark.castleflag.network;

import com.catdark.castleflag.team.FlagTeam;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

import java.util.List;
import java.util.Set;

/**
 * Client-side copy of the server's flag-territory state (flag anchors plus the effective
 * radius and block-break slowdown), received through {@link TerritorySyncPacket}.
 * <p>
 * The client uses it to apply the same enemy-territory slowdown to its own block-break
 * prediction that the server applies authoritatively. Without it the client's crack
 * progress runs ahead of the server, which shows up as blocks visually breaking early
 * and "Mismatch in destroy block pos" warnings in the server log.
 * <p>
 * This class intentionally references no client-only Minecraft classes, so it is safe to
 * load on a dedicated server (where it simply stays empty).
 */
public final class ClientTerritoryCache {
    /** One enemy/own flag as known by the client. */
    public record Anchor(ResourceLocation dimension, BlockPos pos, FlagTeam team, boolean martialLaw) {
    }

    private static volatile List<Anchor> anchors = List.of();
    private static volatile double radius = -1.0D;
    private static volatile double slowdown = 0.0D;
    private static volatile double captureRadius = -1.0D;
    private static volatile int placementLimit = -1;
    private static volatile int placementCenterX = 0;
    private static volatile int placementCenterZ = 0;
    /** Item IDs the server allows placing inside enemy territory (config whitelist), synced with the territory state. */
    private static volatile Set<String> placeWhitelist = Set.of();

    private ClientTerritoryCache() {
    }

    public static synchronized void replace(List<Anchor> newAnchors, double newRadius, double newSlowdown,
                                            double newCaptureRadius,
                                            int newPlacementLimit, int newCenterX, int newCenterZ,
                                            List<String> newPlaceWhitelist) {
        anchors = List.copyOf(newAnchors);
        radius = newRadius;
        slowdown = newSlowdown;
        captureRadius = newCaptureRadius;
        placementLimit = newPlacementLimit;
        placementCenterX = newCenterX;
        placementCenterZ = newCenterZ;
        placeWhitelist = Set.copyOf(newPlaceWhitelist);
    }

    public static void clear() {
        anchors = List.of();
        radius = -1.0D;
        slowdown = 0.0D;
        captureRadius = -1.0D;
        placementLimit = -1;
        placementCenterX = 0;
        placementCenterZ = 0;
        placeWhitelist = Set.of();
    }

    /** Whether this item id is on the server-synced enemy-territory place-whitelist. */
    public static boolean isPlaceWhitelisted(String itemId) {
        return itemId != null && placeWhitelist.contains(itemId);
    }

    public static List<Anchor> anchors() {
        return anchors;
    }

    /** Effective territory radius in blocks, or {@code -1} when no sync has arrived yet. */
    public static double radius() {
        return radius;
    }

    /** Effective enemy block-break slowdown (0..1) as synced from the server. */
    public static double slowdown() {
        return slowdown;
    }

    /**
     * Effective capture-zone radius as synced from the server ({@code -1} when no sync has
     * arrived yet). Drives the always-visible capture rings around every known flag.
     */
    public static double captureRadius() {
        return captureRadius;
    }

    /**
     * Effective flag-placement distance limit from the placement centre, as synced from
     * the server: {@code -1} when no sync has arrived yet, {@code 0} = unlimited.
     * Used by the client-side "wild lands" warning visuals.
     */
    public static int placementLimit() {
        return placementLimit;
    }

    public static int placementCenterX() {
        return placementCenterX;
    }

    public static int placementCenterZ() {
        return placementCenterZ;
    }
}
