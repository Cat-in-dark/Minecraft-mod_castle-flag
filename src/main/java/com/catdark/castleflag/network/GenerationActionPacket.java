package com.catdark.castleflag.network;

import com.catdark.castleflag.team.TeamService;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * Client -&gt; server packet: one generation-screen action on the flag at the given
 * lower-half position (toggle a resource in the generation list, unlock a resource,
 * buy an upgrade level, take a storage stack, take everything). The server re-validates
 * flag ownership and every precondition (unlocks, fixed costs, storage contents)
 * before changing anything, then answers with a fresh {@link GenerationStatePacket}.
 * Registered PLAY_TO_SERVER.
 */
public final class GenerationActionPacket {
    public static final int ACTION_TOGGLE_RESOURCE = 0;
    public static final int ACTION_UNLOCK_RESOURCE = 1;
    public static final int ACTION_BUY_UPGRADE = 2;
    public static final int ACTION_TAKE_SLOT = 3;
    public static final int ACTION_TAKE_ALL = 4;

    private final ResourceLocation dimension;
    private final BlockPos pos;
    private final int action;
    /** Item id for toggle/unlock, upgrade key for buy; empty for take actions. */
    private final String stringArg;
    /** Storage slot index for take actions; unused otherwise. */
    private final int intArg;

    public GenerationActionPacket(ResourceLocation dimension, BlockPos pos, int action, String stringArg, int intArg) {
        this.dimension = dimension;
        this.pos = pos;
        this.action = action;
        this.stringArg = stringArg;
        this.intArg = intArg;
    }

    public ResourceLocation dimension() {
        return dimension;
    }

    public BlockPos pos() {
        return pos;
    }

    public int action() {
        return action;
    }

    public String stringArg() {
        return stringArg;
    }

    public int intArg() {
        return intArg;
    }

    public static void encode(GenerationActionPacket packet, FriendlyByteBuf buf) {
        buf.writeResourceLocation(packet.dimension);
        buf.writeBlockPos(packet.pos);
        buf.writeVarInt(packet.action);
        buf.writeUtf(packet.stringArg);
        buf.writeVarInt(packet.intArg);
    }

    public static GenerationActionPacket decode(FriendlyByteBuf buf) {
        return new GenerationActionPacket(buf.readResourceLocation(), buf.readBlockPos(),
                buf.readVarInt(), buf.readUtf(), buf.readVarInt());
    }

    public static void handle(GenerationActionPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        if (context.getDirection().getReceptionSide().isServer()) {
            context.enqueueWork(() -> {
                ServerPlayer player = context.getSender();
                if (player != null && player.getServer() != null) {
                    TeamService.handleGenerationAction(player, packet);
                }
            });
        }
        context.setPacketHandled(true);
    }
}
