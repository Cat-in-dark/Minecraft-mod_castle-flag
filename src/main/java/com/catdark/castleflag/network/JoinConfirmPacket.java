package com.catdark.castleflag.network;

import com.catdark.castleflag.client.JoinConfirmScreen;
import com.catdark.castleflag.team.FlagTeam;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * Server -> client packet asking a neutral player to confirm joining the team that
 * currently holds a tier 1 (main) flag they just right-clicked. Carries the flag's
 * lower-half position (echoed back in {@link JoinTeamRequestPacket}), the holding team
 * they would join and the founding team (shown when the flag was conquered).
 * The confirmation screen lives in {@link JoinConfirmScreen}; this handler only runs on
 * the logical client (the packet is registered PLAY_TO_CLIENT).
 */
public final class JoinConfirmPacket {
    private final ResourceLocation dimension;
    private final BlockPos pos;
    private final FlagTeam team;
    private final FlagTeam ownerTeam;

    public JoinConfirmPacket(ResourceLocation dimension, BlockPos pos, FlagTeam team, FlagTeam ownerTeam) {
        this.dimension = dimension;
        this.pos = pos;
        this.team = team;
        this.ownerTeam = ownerTeam;
    }

    public static void encode(JoinConfirmPacket packet, FriendlyByteBuf buf) {
        buf.writeResourceLocation(packet.dimension);
        buf.writeBlockPos(packet.pos);
        buf.writeVarInt(packet.team.ordinal());
        buf.writeVarInt(packet.ownerTeam.ordinal());
    }

    public static JoinConfirmPacket decode(FriendlyByteBuf buf) {
        return new JoinConfirmPacket(
                buf.readResourceLocation(),
                buf.readBlockPos(),
                teamByOrdinal(buf.readVarInt()),
                teamByOrdinal(buf.readVarInt()));
    }

    private static FlagTeam teamByOrdinal(int ordinal) {
        FlagTeam[] teams = FlagTeam.values();
        return ordinal >= 0 && ordinal < teams.length ? teams[ordinal] : FlagTeam.NEUTRAL;
    }

    public static void handle(JoinConfirmPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        if (context.getDirection().getReceptionSide().isClient()) {
            context.enqueueWork(() -> JoinConfirmScreen.open(
                    packet.dimension, packet.pos, packet.team, packet.ownerTeam));
        }
        context.setPacketHandled(true);
    }
}
