package com.catdark.castleflag.network;

import com.catdark.castleflag.client.FlagInfoScreen;
import com.catdark.castleflag.team.FlagTeam;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * Server -&gt; client packet asking the client to open the flag info screen for one flag.
 * Sent when a player right-clicks a flag currently held by their own team
 * (see {@code ModEvents.onFlagRightClick}); the tier/team data comes from the registry
 * record (or the block state for flags without a record, where tier is {@code 0}).
 * The screen itself lives in {@link FlagInfoScreen}; this handler only runs on the
 * logical client (the packet is registered PLAY_TO_CLIENT).
 */
public final class FlagInfoPacket {
    private final int tier;
    private final FlagTeam currentTeam;
    private final FlagTeam ownerTeam;
    private final boolean sealed;

    public FlagInfoPacket(int tier, FlagTeam currentTeam, FlagTeam ownerTeam, boolean sealed) {
        this.tier = tier;
        this.currentTeam = currentTeam;
        this.ownerTeam = ownerTeam;
        this.sealed = sealed;
    }

    public int tier() {
        return tier;
    }

    public FlagTeam currentTeam() {
        return currentTeam;
    }

    public FlagTeam ownerTeam() {
        return ownerTeam;
    }

    public boolean sealed() {
        return sealed;
    }

    public static void encode(FlagInfoPacket packet, FriendlyByteBuf buf) {
        buf.writeVarInt(packet.tier);
        buf.writeVarInt(packet.currentTeam.ordinal());
        buf.writeVarInt(packet.ownerTeam.ordinal());
        buf.writeBoolean(packet.sealed);
    }

    public static FlagInfoPacket decode(FriendlyByteBuf buf) {
        return new FlagInfoPacket(
                buf.readVarInt(),
                teamByOrdinal(buf.readVarInt()),
                teamByOrdinal(buf.readVarInt()),
                buf.readBoolean());
    }

    private static FlagTeam teamByOrdinal(int ordinal) {
        FlagTeam[] teams = FlagTeam.values();
        return ordinal >= 0 && ordinal < teams.length ? teams[ordinal] : FlagTeam.NEUTRAL;
    }

    public static void handle(FlagInfoPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        if (context.getDirection().getReceptionSide().isClient()) {
            context.enqueueWork(() -> FlagInfoScreen.open(
                    packet.tier, packet.currentTeam, packet.ownerTeam, packet.sealed));
        }
        context.setPacketHandled(true);
    }
}
