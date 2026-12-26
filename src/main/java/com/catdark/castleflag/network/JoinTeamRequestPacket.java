package com.catdark.castleflag.network;

import com.catdark.castleflag.block.CastleFlagBlock;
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
 * Client -> server packet: a neutral player confirmed (in {@code JoinConfirmScreen})
 * joining the team that currently holds the tier 1 flag at the given position.
 * The server re-validates everything before assigning: the sender must still be neutral,
 * standing in the flag's dimension, and the flag must still be a tier 1 main flag held by
 * a non-neutral team. Assignment reuses {@code TeamService.assignFromFlagPlacement}, so
 * scoreboard mirroring, the confirmation chat message and the optional broadcast behave
 * exactly like joining by placing a flag.
 */
public final class JoinTeamRequestPacket {
    private final ResourceLocation dimension;
    private final BlockPos pos;

    public JoinTeamRequestPacket(ResourceLocation dimension, BlockPos pos) {
        this.dimension = dimension;
        this.pos = pos;
    }

    public static void encode(JoinTeamRequestPacket packet, FriendlyByteBuf buf) {
        buf.writeResourceLocation(packet.dimension);
        buf.writeBlockPos(packet.pos);
    }

    public static JoinTeamRequestPacket decode(FriendlyByteBuf buf) {
        return new JoinTeamRequestPacket(buf.readResourceLocation(), buf.readBlockPos());
    }

    public static void handle(JoinTeamRequestPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            ServerPlayer player = context.getSender();
            if (player == null) {
                return;
            }
            ServerLevel level = player.getServer().getLevel(
                    ResourceKey.create(Registries.DIMENSION, packet.dimension));
            if (level == null || player.level() != level) {
                return;
            }
            BlockState state = level.getBlockState(packet.pos);
            if (!(state.getBlock() instanceof CastleFlagBlock)
                    || state.getValue(CastleFlagBlock.HALF) != DoubleBlockHalf.LOWER) {
                return;
            }
            TeamData data = TeamService.getData(level);
            if (!data.getTeam(player.getUUID()).isNeutral()) {
                return; // only neutrals join this way; team members keep their team
            }
            TeamData.FlagRecord record = TeamService.findFlagAt(data, level, packet.pos);
            if (record == null || record.tier() != 1 || record.team().isNeutral()) {
                return; // only a tier 1 main flag invites neutrals in
            }
            TeamService.assignFromFlagPlacement(player, record.team());
        });
        context.setPacketHandled(true);
    }
}
