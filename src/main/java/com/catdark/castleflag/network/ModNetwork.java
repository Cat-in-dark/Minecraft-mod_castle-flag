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
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The mod's networking channel. Currently carries two messages:
 * {@link TerritorySyncPacket}, which keeps every client's copy of the flag-territory
 * state in sync with the authoritative server state (see {@link ClientTerritoryCache}),
 * and {@link FlagInfoPacket}, which opens the flag info screen on right-click.
 */
public final class ModNetwork {
    private static final String PROTOCOL_VERSION = "3";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(CastleFlagMod.MODID, "main"),
            () -> PROTOCOL_VERSION,
            version -> true,
            version -> true);

    /**
     * Set whenever the territory state changes; flushed at the end of a server tick
     * (see {@code ModEvents.onServerTick}). Sending synchronously from inside
     * block-entity/chunk loading is unsafe — building the packet reads flag block
     * states, which must never force chunk loads on the loading thread — so changes
     * detected there only record this flag and the broadcast happens from the tick
     * loop, where the main thread is free to run chunk loading and packet handling.
     */
    private static volatile boolean dirty = false;

    private ModNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(0, TerritorySyncPacket.class,
                TerritorySyncPacket::encode, TerritorySyncPacket::decode, TerritorySyncPacket::handle);
        CHANNEL.registerMessage(1, FlagInfoPacket.class,
                FlagInfoPacket::encode, FlagInfoPacket::decode, FlagInfoPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(2, TransferRequestPacket.class,
                TransferRequestPacket::encode, TransferRequestPacket::decode, TransferRequestPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(3, JoinConfirmPacket.class,
                JoinConfirmPacket::encode, JoinConfirmPacket::decode, JoinConfirmPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(4, JoinTeamRequestPacket.class,
                JoinTeamRequestPacket::encode, JoinTeamRequestPacket::decode, JoinTeamRequestPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(5, GenerationOpenRequestPacket.class,
                GenerationOpenRequestPacket::encode, GenerationOpenRequestPacket::decode, GenerationOpenRequestPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(6, GenerationStatePacket.class,
                GenerationStatePacket::encode, GenerationStatePacket::decode, GenerationStatePacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(7, GenerationActionPacket.class,
                GenerationActionPacket::encode, GenerationActionPacket::decode, GenerationActionPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
    }

    /** Sends one player the data for their flag info screen (right-click on an own-team flag). */
    public static void sendFlagInfo(ServerPlayer player, FlagInfoPacket packet) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), packet);
    }

    /** Sends a relocation request from the flag info screen's Relocate button to the server. */
    public static void requestTransfer(TransferRequestPacket packet) {
        CHANNEL.sendToServer(packet);
    }

    /** Sends a neutral player the join-confirmation popup for a tier 1 flag they right-clicked. */
    public static void sendJoinConfirm(ServerPlayer player, JoinConfirmPacket packet) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), packet);
    }

    /** Sends a confirmed join request from the confirmation popup to the server. */
    public static void requestJoinTeam(JoinTeamRequestPacket packet) {
        CHANNEL.sendToServer(packet);
    }

    /** Sends a generation-screen open request (the server answers with a state snapshot). */
    public static void requestGenerationOpen(GenerationOpenRequestPacket packet) {
        CHANNEL.sendToServer(packet);
    }

    /** Sends one generation action (toggle/unlock/buy/take) to the server. */
    public static void requestGenerationAction(GenerationActionPacket packet) {
        CHANNEL.sendToServer(packet);
    }

    /** Sends one player a flag generation snapshot (opens or refreshes their generation screen). */
    public static void sendGenerationState(ServerPlayer player, GenerationStatePacket packet) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), packet);
    }

    /**
     * Records that the territory state changed and must be re-sent to all clients.
     * Safe to call from anywhere (including during chunk loading and login);
     * the actual broadcast happens at the end of the current/next server tick.
     */
    public static void requestSync() {
        dirty = true;
    }

    /** If a sync was requested, sends the current territory state to every online player. Called at the end of each server tick. */
    public static void flushIfDirty(MinecraftServer server) {
        if (!dirty || server == null) {
            return;
        }
        dirty = false;
        TerritorySyncPacket packet = buildPacket(server);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), packet);
        }
    }

    private static TerritorySyncPacket buildPacket(MinecraftServer server) {
        TeamData data = TeamService.getData(server);
        List<TeamService.FlagAnchor> anchors = TeamService.flagAnchors();
        List<TerritorySyncPacket.Entry> entries = new ArrayList<>(anchors.size());
        for (TeamService.FlagAnchor anchor : anchors) {
            // Never force a chunk load while building a packet: getBlockState on an
            // unloaded chunk loads/generates it synchronously, which can deadlock the
            // server main thread when the sync runs while that chunk is still loading.
            if (!anchor.level().hasChunkAt(anchor.pos())) {
                continue;
            }
            BlockState state = anchor.level().getBlockState(anchor.pos());
            if (!(state.getBlock() instanceof CastleFlagBlock)) {
                continue;
            }
            FlagTeam team = state.getValue(CastleFlagBlock.TEAM);
            TeamData.FlagRecord record = TeamService.findFlagAt(data, anchor.level(), anchor.pos());
            boolean martialLaw = record != null && record.martialLaw();
            entries.add(new TerritorySyncPacket.Entry(
                    anchor.level().dimension().location(), anchor.pos(), team, martialLaw));
        }
        return new TerritorySyncPacket(
                TeamService.effectiveFlagAreaRadius(data),
                TeamService.effectiveFlagAreaBlockBreakSlowdown(data),
                TeamService.effectiveCaptureRadius(data),
                TeamService.effectiveMaxDistance(data),
                TeamService.effectiveCenterX(data),
                TeamService.effectiveCenterZ(data),
                entries,
                TeamService.placeWhitelist());
    }
}
