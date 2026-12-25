package com.catdark.castleflag.network;

import com.catdark.castleflag.CastleFlagMod;
import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.team.FlagTeam;
import com.catdark.castleflag.team.TeamData;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.ArrayList;
import java.util.List;

/**
 * The mod's networking channel. Currently carries a single message:
 * {@link TerritorySyncPacket}, which keeps every client's copy of the flag-territory
 * state in sync with the authoritative server state (see {@link ClientTerritoryCache}).
 */
public final class ModNetwork {
    private static final String PROTOCOL_VERSION = "1";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(CastleFlagMod.MODID, "main"),
            () -> PROTOCOL_VERSION,
            version -> true,
            version -> true);

    private ModNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(0, TerritorySyncPacket.class,
                TerritorySyncPacket::encode, TerritorySyncPacket::decode, TerritorySyncPacket::handle);
    }

    /** Sends the current territory state to one player (used right after login). */
    public static void sendTo(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) {
            return;
        }
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), buildPacket(server));
    }

    /** Sends the current territory state to every online player (used after any territory change). */
    public static void broadcast(MinecraftServer server) {
        if (server == null) {
            return;
        }
        TerritorySyncPacket packet = buildPacket(server);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), packet);
        }
    }

    private static TerritorySyncPacket buildPacket(MinecraftServer server) {
        TeamData data = TeamService.getData(server);
        List<TerritorySyncPacket.Entry> entries = new ArrayList<>();
        for (TeamService.FlagAnchor anchor : TeamService.flagAnchors()) {
            BlockState state = anchor.level().getBlockState(anchor.pos());
            if (!(state.getBlock() instanceof CastleFlagBlock)) {
                continue;
            }
            FlagTeam team = state.getValue(CastleFlagBlock.TEAM);
            entries.add(new TerritorySyncPacket.Entry(
                    anchor.level().dimension().location(), anchor.pos(), team));
        }
        return new TerritorySyncPacket(
                TeamService.effectiveFlagAreaRadius(data),
                TeamService.effectiveFlagAreaBlockBreakSlowdown(data),
                entries);
    }
}
