package com.catdark.castleflag.network;

import com.catdark.castleflag.team.FlagTeam;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Server -&gt; client packet carrying the full flag-territory state: every known flag anchor
 * (dimension, position, current team) plus the effective territory radius and enemy
 * block-break slowdown. Sent on login and whenever the state changes (flag placed/broken,
 * capture completed, {@code /castleflag config flagAreaRadius|flagAreaSlowdown} changed).
 * <p>
 * The client caches it in {@link ClientTerritoryCache} so its block-break prediction uses
 * the very same slowdown as the authoritative server calculation.
 */
public final class TerritorySyncPacket {
    /** One flag anchor entry in the sync payload. */
    public record Entry(ResourceLocation dimension, BlockPos pos, FlagTeam team, boolean martialLaw) {
    }

    private final double radius;
    private final double slowdown;
    private final double captureRadius;
    private final int maxDistance;
    private final int centerX;
    private final int centerZ;
    private final List<Entry> anchors;
    private final List<String> placeWhitelist;

    public TerritorySyncPacket(double radius, double slowdown, double captureRadius,
                               int maxDistance, int centerX, int centerZ,
                               List<Entry> anchors, List<String> placeWhitelist) {
        this.radius = radius;
        this.slowdown = slowdown;
        this.captureRadius = captureRadius;
        this.maxDistance = maxDistance;
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.anchors = anchors;
        this.placeWhitelist = placeWhitelist;
    }

    public double radius() {
        return radius;
    }

    public double slowdown() {
        return slowdown;
    }

    /** Effective capture-zone radius, for the always-visible capture rings. */
    public double captureRadius() {
        return captureRadius;
    }

    /** Effective placement distance limit in blocks ({@code 0} = unlimited). */
    public int maxDistance() {
        return maxDistance;
    }

    public int centerX() {
        return centerX;
    }

    public int centerZ() {
        return centerZ;
    }

    public List<Entry> anchors() {
        return anchors;
    }

    /** Item IDs whitelisted for placement in enemy territory (config list), for the client's prediction guard. */
    public List<String> placeWhitelist() {
        return placeWhitelist;
    }

    public static void encode(TerritorySyncPacket packet, FriendlyByteBuf buf) {
        buf.writeDouble(packet.radius);
        buf.writeDouble(packet.slowdown);
        buf.writeDouble(packet.captureRadius);
        buf.writeVarInt(packet.maxDistance);
        buf.writeVarInt(packet.centerX);
        buf.writeVarInt(packet.centerZ);
        buf.writeVarInt(packet.anchors.size());
        for (Entry entry : packet.anchors) {
            buf.writeResourceLocation(entry.dimension());
            buf.writeBlockPos(entry.pos());
            buf.writeVarInt(entry.team().ordinal());
            buf.writeBoolean(entry.martialLaw());
        }
        buf.writeVarInt(packet.placeWhitelist.size());
        for (String itemId : packet.placeWhitelist) {
            buf.writeUtf(itemId);
        }
    }

    public static TerritorySyncPacket decode(FriendlyByteBuf buf) {
        double radius = buf.readDouble();
        double slowdown = buf.readDouble();
        double captureRadius = buf.readDouble();
        int maxDistance = buf.readVarInt();
        int centerX = buf.readVarInt();
        int centerZ = buf.readVarInt();
        int count = buf.readVarInt();
        List<Entry> anchors = new ArrayList<>(count);
        FlagTeam[] teams = FlagTeam.values();
        for (int i = 0; i < count; i++) {
            ResourceLocation dimension = buf.readResourceLocation();
            BlockPos pos = buf.readBlockPos();
            int teamOrdinal = buf.readVarInt();
            FlagTeam team = teamOrdinal >= 0 && teamOrdinal < teams.length ? teams[teamOrdinal] : FlagTeam.NEUTRAL;
            boolean martialLaw = buf.readBoolean();
            anchors.add(new Entry(dimension, pos, team, martialLaw));
        }
        int whitelistSize = buf.readVarInt();
        List<String> placeWhitelist = new ArrayList<>(whitelistSize);
        for (int i = 0; i < whitelistSize; i++) {
            placeWhitelist.add(buf.readUtf());
        }
        return new TerritorySyncPacket(radius, slowdown, captureRadius, maxDistance, centerX, centerZ,
                anchors, placeWhitelist);
    }

    public static void handle(TerritorySyncPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            List<ClientTerritoryCache.Anchor> anchors = new ArrayList<>(packet.anchors.size());
            for (Entry entry : packet.anchors) {
                anchors.add(new ClientTerritoryCache.Anchor(entry.dimension(), entry.pos(), entry.team(), entry.martialLaw()));
            }
            ClientTerritoryCache.replace(anchors, packet.radius, packet.slowdown, packet.captureRadius,
                    packet.maxDistance, packet.centerX, packet.centerZ, packet.placeWhitelist);
        });
        context.setPacketHandled(true);
    }
}
