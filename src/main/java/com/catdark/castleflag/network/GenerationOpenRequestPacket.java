package com.catdark.castleflag.network;

import com.catdark.castleflag.team.TeamService;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * Client -&gt; server packet: the player pressed the "Generation" button of the flag
 * info screen. The server re-validates that the flag at the given lower-half position
 * exists and is currently held by the sender's team, then answers with a
 * {@link GenerationStatePacket} snapshot for the generation screen.
 * Registered PLAY_TO_SERVER.
 */
public final class GenerationOpenRequestPacket {
    private final ResourceLocation dimension;
    private final BlockPos pos;

    public GenerationOpenRequestPacket(ResourceLocation dimension, BlockPos pos) {
        this.dimension = dimension;
        this.pos = pos;
    }

    public ResourceLocation dimension() {
        return dimension;
    }

    public BlockPos pos() {
        return pos;
    }

    public static void encode(GenerationOpenRequestPacket packet, FriendlyByteBuf buf) {
        buf.writeResourceLocation(packet.dimension);
        buf.writeBlockPos(packet.pos);
    }

    public static GenerationOpenRequestPacket decode(FriendlyByteBuf buf) {
        return new GenerationOpenRequestPacket(buf.readResourceLocation(), buf.readBlockPos());
    }

    public static void handle(GenerationOpenRequestPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        if (context.getDirection().getReceptionSide().isServer()) {
            context.enqueueWork(() -> {
                ServerPlayer player = context.getSender();
                if (player != null && player.getServer() != null) {
                    TeamService.handleGenerationOpen(player, packet.dimension, packet.pos);
                }
            });
        }
        context.setPacketHandled(true);
    }
}
