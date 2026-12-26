package com.catdark.castleflag.network;

import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.block.CastleFlagBlockEntity;
import com.catdark.castleflag.team.TeamData;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * Client -&gt; server packet sent by the "Relocate flag" button of the flag info screen:
 * asks the server to start the relocation timer for the flag at the given lower-half
 * position. The server re-validates everything (flag block + registry record exist,
 * the requesting player belongs to the team currently holding the flag) before
 * {@link CastleFlagBlockEntity#startTransfer} runs. Registered PLAY_TO_SERVER.
 */
public final class TransferRequestPacket {
    private final ResourceLocation dimension;
    private final BlockPos pos;

    public TransferRequestPacket(ResourceLocation dimension, BlockPos pos) {
        this.dimension = dimension;
        this.pos = pos;
    }

    public static void encode(TransferRequestPacket packet, FriendlyByteBuf buf) {
        buf.writeResourceLocation(packet.dimension);
        buf.writeBlockPos(packet.pos);
    }

    public static TransferRequestPacket decode(FriendlyByteBuf buf) {
        return new TransferRequestPacket(buf.readResourceLocation(), buf.readBlockPos());
    }

    public static void handle(TransferRequestPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        if (context.getDirection().getReceptionSide().isServer()) {
            context.enqueueWork(() -> {
                ServerPlayer player = context.getSender();
                if (player == null || player.getServer() == null) {
                    return;
                }
                ServerLevel level = player.getServer().getLevel(
                        ResourceKey.create(Registries.DIMENSION, packet.dimension));
                if (level == null) {
                    return;
                }
                BlockState state = level.getBlockState(packet.pos);
                if (!(state.getBlock() instanceof CastleFlagBlock)
                        || state.getValue(CastleFlagBlock.HALF) != DoubleBlockHalf.LOWER) {
                    return;
                }
                if (!(level.getBlockEntity(packet.pos) instanceof CastleFlagBlockEntity flagBe)) {
                    return;
                }
                TeamData data = TeamService.getData(level);
                TeamData.FlagRecord record = TeamService.findFlagAt(data, level, packet.pos);
                if (record == null) {
                    return; // only registered flags carry a tier/home identity to preserve
                }
                if (data.getTeam(player.getUUID()) != record.team()) {
                    return; // only the holding team may relocate its flag
                }
                flagBe.startTransfer(level, data, record.team());
            });
        }
        context.setPacketHandled(true);
    }
}
