package com.catdark.castleflag.team;

import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.block.CastleFlagBlockEntity;
import com.catdark.castleflag.config.CastleFlagConfig;
import com.catdark.castleflag.network.ClientTerritoryCache;
import com.catdark.castleflag.network.GenerationActionPacket;
import com.catdark.castleflag.network.ModNetwork;
import com.catdark.castleflag.registry.ModBlocks;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.Team;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.lang.ref.WeakReference;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * All gameplay rules around teams and flag placement, in one place:
 * first-free-team assignment, the distance limit around the world origin,
 * persistence through {@link TeamData} and mirroring into vanilla scoreboard teams
 * (so team membership and colours show up in the tab list).
 * <p>
 * Everything here runs on the logical server only. Team identity is the player's UUID;
 * nothing ever asks Mojang services who the player is, which is what makes the mod
 * work the same on offline-mode ("unlicensed") servers.
 */
public final class TeamService {
    /** File name (without extension) of the saved team registry inside the overworld data folder. */
    public static final String DATA_NAME = "castleflag_teams";

    /** A placed flag known to the server runtime (used for territory checks). The team is read live from the block state. */
    public record FlagAnchor(ServerLevel level, BlockPos pos) {
    }

    /**
     * Server-runtime registry of placed flags, maintained by {@code CastleFlagBlockEntity}
     * lifecycle callbacks (register on load into a chunk, unregister on removal).
     * Not persisted: anchors are rebuilt as flag chunks load after a restart.
     * Copy-on-write: mutations (chunk load/unload) are rare, while territory checks iterate
     * this set on every block-break event - iteration is a lock-free snapshot of the
     * backing array, so hot loops never copy the set or contend on a lock.
     */
    private static final Set<FlagAnchor> FLAG_ANCHORS = new CopyOnWriteArraySet<>();
    public static void registerFlagAnchor(ServerLevel level, BlockPos pos) {
        synchronized (FLAG_ANCHORS) {
            FLAG_ANCHORS.add(new FlagAnchor(level, pos.immutable()));
        }
    }

    public static void unregisterFlagAnchor(ServerLevel level, BlockPos pos) {
        synchronized (FLAG_ANCHORS) {
            FLAG_ANCHORS.remove(new FlagAnchor(level, pos.immutable()));
        }
    }

    public static void clearFlagAnchors() {
        synchronized (FLAG_ANCHORS) {
            FLAG_ANCHORS.clear();
        }
    }

    /** Snapshot of the currently registered flag anchors (used to build client territory sync packets). */
    public static List<FlagAnchor> flagAnchors() {
        synchronized (FLAG_ANCHORS) {
            return new ArrayList<>(FLAG_ANCHORS);
        }
    }

    /**
     * Live view of the anchor set for the hot territory loops: copy-on-write iteration is a
     * snapshot of the backing array - no copy, no lock, no concurrent-modification risk.
     * Callers must not mutate the returned set.
     */
    static Iterable<FlagAnchor> flagAnchorsView() {
        return FLAG_ANCHORS;
    }

    /** Why a flag placement may be blocked. {@link #NONE} means placement is allowed. */
    public enum BlockReason {
        NONE,
        TOO_FAR,
        NO_FREE_TEAM
    }

    /**
     * Outcome of resolving a placement for a player, without changing any state yet.
     *
     * @param team          team the placed flag should show (the player's current team, the first free team, or neutral when blocked)
     * @param newlyAssigned true when placing this flag would newly move a neutral player into {@code team}
     * @param blockedReason why placement must be denied, or {@link BlockReason#NONE}
     */
    public record PlacementDecision(FlagTeam team, boolean newlyAssigned, BlockReason blockedReason) {
        public boolean blocked() {
            return blockedReason != BlockReason.NONE;
        }
    }

    private TeamService() {
    }

    // ------------------------------------------------------------------ storage access

    /**
     * Returns the (single, global) team registry. It always lives in the overworld data
     * storage, no matter which dimension the caller is in, so teams are global across dimensions.
     */
    /** Last resolved registry, tied to its server instance (weakly, so a closed world can be GC'd). */
    private record DataCache(WeakReference<MinecraftServer> serverRef, TeamData data) {
    }

    private static volatile DataCache lastDataCache;

    public static TeamData getData(MinecraftServer server) {
        // Fast path: this runs per flag-tick and per block-break event, and resolving it
        // through the level map + data-storage computeIfAbsent every call is pure overhead.
        // The cache is keyed by server identity, so a different world (new server instance)
        // always misses and re-resolves through the authoritative storage below.
        DataCache cached = lastDataCache;
        if (cached != null && cached.serverRef().get() == server) {
            return cached.data();
        }
        ServerLevel overworld = server.getLevel(Level.OVERWORLD);
        if (overworld == null) {
            throw new IllegalStateException("CastleFlag: overworld level is not loaded yet");
        }
        DimensionDataStorage storage = overworld.getDataStorage();
        // computeIfAbsent loads castleflag_teams.dat from disk on first access in this session
        // (or creates a fresh registry via TeamData::new when there is no file yet).
        TeamData result = storage.computeIfAbsent(TeamData::load, TeamData::new, DATA_NAME);
        lastDataCache = new DataCache(new WeakReference<>(server), result);
        return result;
    }

    public static TeamData getData(ServerLevel level) {
        MinecraftServer server = level.getServer();
        if (server == null) {
            throw new IllegalStateException("CastleFlag: level has no server");
        }
        return getData(server);
    }

    // ------------------------------------------------------------------ login / bookkeeping

    /**
     * Refreshes the stored record of a freshly logged-in player and re-syncs their
     * scoreboard team entry (entries are keyed by username, which can differ from last time
     * on offline-mode servers).
     */
    public static void touchPlayer(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) {
            return;
        }
        TeamData data = getData(server);
        String previousName = data.lastKnownName(player.getUUID());
        data.recordLogin(player.getUUID(), player.getGameProfile().getName());
        Scoreboard scoreboard = server.getScoreboard();
        if (previousName != null && !previousName.equals(player.getGameProfile().getName())) {
            scoreboard.removePlayerFromTeam(previousName);
        }
        syncScoreboard(server, player.getGameProfile().getName(), data.getTeam(player.getUUID()));
    }

    // ------------------------------------------------------------------ assignment

    /**
     * Assigns a team and mirrors it into the scoreboard. Sends no chat messages;
     * callers decide what to tell the affected players.
     */
    public static void assign(MinecraftServer server, UUID uuid, String name, FlagTeam team) {
        TeamData data = getData(server);
        data.setTeam(uuid, name, team);
        syncScoreboard(server, name, team);
    }

    /** Removes a player from their team (back to neutral) and from the scoreboard team. */
    public static void clear(MinecraftServer server, UUID uuid, String name) {
        TeamData data = getData(server);
        data.remove(uuid);
        syncScoreboard(server, name, FlagTeam.NEUTRAL);
    }

    /**
     * Called after a neutral player successfully placed a castle flag and thereby joined a team:
     * persists the assignment, mirrors it into the scoreboard, tells the player and
     * (optionally, see config) everybody else.
     */
    public static void assignFromFlagPlacement(ServerPlayer player, FlagTeam team) {
        MinecraftServer server = player.level().getServer();
        if (server == null) {
            return;
        }
        assign(server, player.getUUID(), player.getGameProfile().getName(), team);
        player.sendSystemMessage(Component.translatable("message.castleflag.team_assigned", team.displayName())
                .withStyle(team.color()));
        if (CastleFlagConfig.broadcastTeamAssignment()) {
            Component broadcast = Component.translatable("message.castleflag.team_assigned_broadcast",
                    player.getGameProfile().getName(), team.displayName());
            for (ServerPlayer online : server.getPlayerList().getPlayers()) {
                if (online != player) {
                    online.sendSystemMessage(broadcast);
                }
            }
        }
    }

    // ------------------------------------------------------------------ placement rules

    /**
     * Decides what placing a flag would do for this player, without changing state:
     * team members keep their team, neutral players get the first free team,
     * and neutral players are blocked when both teams already have at least one member.
     */
    public static PlacementDecision resolvePlacement(TeamData data, UUID uuid) {
        FlagTeam current = data.getTeam(uuid);
        if (!current.isNeutral()) {
            return new PlacementDecision(current, false, BlockReason.NONE);
        }
        FlagTeam free = FlagTeam.firstFreeTeam(data.count(FlagTeam.TEAM_1), data.count(FlagTeam.TEAM_2));
        if (free.isNeutral()) {
            return new PlacementDecision(FlagTeam.NEUTRAL, false, BlockReason.NO_FREE_TEAM);
        }
        return new PlacementDecision(free, true, BlockReason.NONE);
    }

    /**
     * Full placement check: first the distance limit around the centre, then team availability.
     */
    public static BlockReason checkPlacement(ServerLevel level, ServerPlayer player, BlockPos pos, TeamData data) {
        if (!isWithinPlacementLimit(player, pos, data)) {
            return BlockReason.TOO_FAR;
        }
        return resolvePlacement(data, player.getUUID()).blockedReason();
    }

    /** Sends the rejection message matching a {@link BlockReason} to the player. */
    public static void sendBlockedMessage(ServerPlayer player, BlockReason reason, BlockPos pos, TeamData data) {
        switch (reason) {
            case TOO_FAR -> player.sendSystemMessage(Component.translatable("message.castleflag.flag_too_far",
                    (int) Math.floor(horizontalDistance(pos, data)),
                    effectiveMaxDistance(data)).withStyle(ChatFormatting.RED));
            case NO_FREE_TEAM -> player.sendSystemMessage(Component.translatable("message.castleflag.no_free_team")
                    .withStyle(ChatFormatting.RED));
            case NONE -> {
                // placement is allowed, nothing to report
            }
        }
    }

    // ------------------------------------------------------------------ distance limit

    /** Effective limit: a command-set override stored in world data wins over the config file. {@code 0} means unlimited. */
    public static int effectiveMaxDistance(TeamData data) {
        int override = data.getDistanceOverride();
        return override >= 0 ? override : CastleFlagConfig.maxDistanceFromOrigin();
    }

    /** Effective placement-centre X: a command-set override ({@code /castleflag config center}) wins over the config file. */
    public static int effectiveCenterX(TeamData data) {
        return data.hasCenterOverride() ? data.getCenterOverrideX() : CastleFlagConfig.centerX();
    }

    /** Effective placement-centre Z: a command-set override ({@code /castleflag config center}) wins over the config file. */
    public static int effectiveCenterZ(TeamData data) {
        return data.hasCenterOverride() ? data.getCenterOverrideZ() : CastleFlagConfig.centerZ();
    }

    public static boolean isWithinPlacementLimit(ServerPlayer player, BlockPos pos, TeamData data) {
        if (CastleFlagConfig.allowOperatorsBypassDistanceLimit()
                && player.createCommandSourceStack().hasPermission(2)) {
            return true;
        }
        int limit = effectiveMaxDistance(data);
        if (limit <= 0) {
            return true;
        }
        long dx = (long) pos.getX() - effectiveCenterX(data);
        long dz = (long) pos.getZ() - effectiveCenterZ(data);
        long limitSquared = (long) limit * (long) limit;
        return dx * dx + dz * dz <= limitSquared;
    }

    /** Horizontal (X/Z) distance from the effective placement centre to the given position, in blocks. */
    public static double horizontalDistance(BlockPos pos, TeamData data) {
        double dx = (double) pos.getX() - effectiveCenterX(data);
        double dz = (double) pos.getZ() - effectiveCenterZ(data);
        return Math.sqrt(dx * dx + dz * dz);
    }

    // ------------------------------------------------------------------ scoreboard mirror

    /**
     * Mirrors a player's team into the vanilla scoreboard teams {@code cf_team1}/{@code cf_team2}
     * so membership is visible in the tab list. The {@link TeamData} registry stays authoritative;
     * scoreboard entries are re-synced on login and on every assignment.
     */
    private static void syncScoreboard(MinecraftServer server, String playerName, FlagTeam team) {
        Scoreboard scoreboard = server.getScoreboard();
        if (team.isNeutral() || team.scoreboardName() == null) {
            scoreboard.removePlayerFromTeam(playerName);
            return;
        }
        PlayerTeam scoreboardTeam = scoreboard.getPlayerTeam(team.scoreboardName());
        if (scoreboardTeam == null) {
            scoreboardTeam = scoreboard.addPlayerTeam(team.scoreboardName());
        }
        scoreboardTeam.setColor(team.color());
        scoreboardTeam.setDisplayName(team.displayName());
        // Scores are stored by username; leave whatever team the name was in before, then join the right one.
        scoreboard.removePlayerFromTeam(playerName);
        scoreboard.addPlayerToTeam(playerName, scoreboardTeam);
    }

    /** Human-readable limit for messages: a number, or "unlimited (0)" for the unlimited case. */
    public static Component describeLimit(int limit) {
        if (limit <= 0) {
            return Component.translatable("commands.castleflag.config.unlimited");
        }
        return Component.literal(Integer.toString(limit));
    }

    // ------------------------------------------------------------------ capture settings

    /** Effective capture-zone radius: a command-set override stored in world data wins over the config file. */
    public static double effectiveCaptureRadius(TeamData data) {
        double override = data.getCaptureRadiusOverride();
        return override >= 0 ? override : CastleFlagConfig.captureRadius();
    }

    /** Effective capture-zone vertical tolerance: a command-set override stored in world data wins over the config file. */
    public static double effectiveCaptureVerticalRadius(TeamData data) {
        double override = data.getCaptureVerticalRadiusOverride();
        return override >= 0 ? override : CastleFlagConfig.captureVerticalRadius();
    }

    /** Effective capture time in seconds: a command-set override stored in world data wins over the config file. */
    public static int effectiveCaptureTimeSeconds(TeamData data) {
        int override = data.getCaptureTimeOverride();
        return override >= 0 ? override : CastleFlagConfig.captureTimeSeconds();
    }

    /** Effective flag-transfer time in seconds: a command-set override stored in world data wins over the config file. */
    public static int effectiveTransferTimeSeconds(TeamData data) {
        int override = data.getTransferTimeOverride();
        return override >= 0 ? override : CastleFlagConfig.transferTimeSeconds();
    }

    /** Formats a duration in seconds as {@code m:ss} for transfer messages and the info screen button. */
    public static String formatTransferTime(int totalSeconds) {
        int seconds = Math.max(0, totalSeconds);
        return (seconds / 60) + ":" + String.format("%02d", seconds % 60);
    }

    /** Formats a capture radius for messages: "3" for whole numbers, "2.5" otherwise. */
    public static String formatCaptureRadius(double radius) {
        if (radius == Math.rint(radius)) {
            return Long.toString((long) radius);
        }
        return Double.toString(radius);
    }

    public static Component describeCaptureRadius(double radius) {
        return Component.literal(formatCaptureRadius(radius));
    }

    // ------------------------------------------------------------------ flag tiers (kingdom tree)

    /** Effective minimum distance from a parent flag for placing a next-tier flag. */
    public static double effectiveTierMinRadius(TeamData data) {
        double override = data.getTierMinRadiusOverride();
        return override >= 0 ? override : CastleFlagConfig.tierMinChildRadius();
    }

    /** Effective maximum distance from a parent flag for placing a next-tier flag (never below the minimum). */
    public static double effectiveTierMaxRadius(TeamData data) {
        double override = data.getTierMaxRadiusOverride();
        double value = override >= 0 ? override : CastleFlagConfig.tierMaxChildRadius();
        return Math.max(value, effectiveTierMinRadius(data));
    }

    private static double horizontalDistance(double x1, double z1, double x2, double z2) {
        double dx = x1 - x2;
        double dz = z1 - z2;
        return Math.sqrt(dx * dx + dz * dz);
    }

    /** Deepest tier in the tree: flags of this tier never parent children (no tier 4+). */
    public static final int MAX_FLAG_TIER = 3;

    /** Why a tier-tree placement may be blocked. {@link #NONE} means placement is allowed. */
    public enum TierBlockReason {
        NONE,
        INTERSECTING_ZONES,
        TOO_CLOSE_TO_PARENT,
        PARENT_FULL,
        ENEMY_PARENT_ZONE,
        TEAM_HAS_MAIN_FLAG,
        MAX_TIER_ZONE
    }

    /**
     * Outcome of resolving which tier/parent a flag placed at a position would get.
     *
     * @param tier       tier of the new flag (1..3) when allowed, 0 when blocked
     * @param parentKey  key of the parent flag, or {@code null} for a tier 1 main flag
     * @param reason     why placement is blocked, or {@link TierBlockReason#NONE}
     */
    public record TierPlacement(int tier, @Nullable String parentKey, TierBlockReason reason) {
        public boolean allowed() {
            return reason == TierBlockReason.NONE;
        }

        public static TierPlacement blocked(TierBlockReason reason) {
            return new TierPlacement(0, null, reason);
        }
    }

    private static final String OVERWORLD_DIMENSION = "minecraft:overworld";

    /** Registry key for a flag whose lower half sits at {@code pos} in {@code level}. */
    public static String flagKey(ServerLevel level, BlockPos pos) {
        // Overworld shortcut: flagKey runs on hot paths (every flag tick, territory checks),
        // and the constant avoids a ResourceLocation toString per call there.
        String dimension = level.dimension() == Level.OVERWORLD
                ? OVERWORLD_DIMENSION
                : level.dimension().location().toString();
        return dimension + "|" + pos.getX() + "|" + pos.getY() + "|" + pos.getZ();
    }

    /**
     * Drops registry records whose flag block no longer exists (orphans left behind by older
     * bugs or world edits): only records in loaded chunks can be judged, flags in unloaded
     * chunks are always kept. Keeps child counts - and therefore the parent-full and
     * capture-gate checks - honest: a record without a block is not a child flag.
     */
    /** Placement always prunes for itself (stale records must never count as parents/children). */
    public static void pruneStaleFlags(TeamData data, ServerLevel level) {
        pruneStaleFlags(data, level, true);
    }

    /** Nano-time of the last periodic (block-entity driven) prune. */
    private static long lastPeriodicPruneNanos = 0L;

    /**
     * The periodic variant (from flag block entities) runs at most once per 5 seconds
     * server-wide: every loaded flag used to trigger a full registry scan every 100 ticks,
     * which is quadratic in the number of loaded flags for zero benefit - one scan covers
     * every dimension's loaded chunks just as well a few seconds later.
     */
    public static void pruneStaleFlags(TeamData data, ServerLevel level, boolean force) {
        if (!force) {
            long now = System.nanoTime();
            if (now - lastPeriodicPruneNanos < 5_000_000_000L) {
                return;
            }
            lastPeriodicPruneNanos = now;
        }
        String dimension = level.dimension().location().toString();
        for (TeamData.FlagRecord flag : data.flags()) {
            if (!flag.dimension().equals(dimension)) {
                continue;
            }
            BlockPos pos = new BlockPos(flag.x(), flag.y(), flag.z());
            if (!level.hasChunkAt(pos)) {
                continue; // cannot judge flags in unloaded chunks, never force-load them here
            }
            BlockState state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof CastleFlagBlock)
                    || state.getValue(CastleFlagBlock.HALF) != DoubleBlockHalf.LOWER) {
                data.removeFlag(flag.key());
            }
        }
    }

    /**
     * Debug helper for {@code /castleflag flags}: {@code "ok"} if the record's flag block
     * exists, {@code "MISSING"} if its chunk is loaded but the block is gone,
     * {@code "unloaded"} if the chunk is not loaded, {@code "no-level"} if the dimension
     * is not registered on this server.
     */
    public static String flagBlockStatus(TeamData.FlagRecord flag, MinecraftServer server) {
        ResourceLocation location = ResourceLocation.tryParse(flag.dimension());
        if (location == null) {
            return "no-level";
        }
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, location));
        if (level == null) {
            return "no-level";
        }
        BlockPos pos = new BlockPos(flag.x(), flag.y(), flag.z());
        if (!level.hasChunkAt(pos)) {
            return "unloaded";
        }
        BlockState state = level.getBlockState(pos);
        boolean ok = state.getBlock() instanceof CastleFlagBlock
                && state.getValue(CastleFlagBlock.HALF) == DoubleBlockHalf.LOWER;
        return ok ? "ok" : "MISSING";
    }

    /**
     * Decides the tier (and parent) for a flag a player of {@code flagTeam} wants to place at {@code pos}:
     * <ul>
     *   <li>inside the zone of a max-tier ({@link #MAX_FLAG_TIER}) flag -&gt; blocked outright:
     *       max-tier zones are exclusive, nothing is placed inside them (this is what keeps
     *       "tier 4" flags from ever appearing);</li>
     *   <li>inside the zones of two or more flags below max tier -&gt; blocked (parent ambiguous);</li>
     *   <li>the only parent in range is enemy-owned, too close, or already has 2 real
     *       children -&gt; blocked, else the new flag becomes its child at the next tier;</li>
     *   <li>outside every zone -&gt; a new tier 1 main flag, unless the team already has one.</li>
     * </ul>
     * Distances are horizontal, measured between block centers. Stale registry records (blocks
     * long gone) are pruned first so they never count as children or parents.
     */
    public static TierPlacement resolveTierPlacement(TeamData data, ServerLevel level, BlockPos pos, FlagTeam flagTeam) {
        pruneStaleFlags(data, level);

        String dimension = level.dimension().location().toString();
        double minRadius = effectiveTierMinRadius(data);
        double maxRadius = effectiveTierMaxRadius(data);
        double cx = pos.getX() + 0.5D;
        double cz = pos.getZ() + 0.5D;

        // A placement may be resolved more than once for the same click (item + place-event
        // safety net), and a later pass may already see this very flag registered by an earlier
        // one. Never count the flag at the candidate position as its own parent/main flag -
        // and, in the parent-full check below, not as its parent's child either: counting the
        // just-registered flag made a second child look like a full parent and undo itself.
        String selfKey = flagKey(level, pos);

        TeamData.FlagRecord onlyParent = null;
        double onlyParentDistance = 0.0D;
        int candidates = 0;
        boolean insideMaxTierZone = false;
        for (TeamData.FlagRecord flag : data.flagsLive()) {
            if (!flag.dimension().equals(dimension) || flag.key().equals(selfKey)) {
                continue;
            }
            double dist = horizontalDistance(cx, cz, flag.x() + 0.5D, flag.z() + 0.5D);
            if (dist > maxRadius) {
                continue;
            }
            if (flag.tier() >= MAX_FLAG_TIER) {
                // Max-tier zones are exclusive: nothing may be placed inside them, whoever's
                // flag it is - no children (that would be a tier above max), no new main flag.
                insideMaxTierZone = true;
                continue;
            }
            candidates++;
            onlyParent = flag;
            onlyParentDistance = dist;
        }

        if (insideMaxTierZone) {
            return TierPlacement.blocked(TierBlockReason.MAX_TIER_ZONE);
        }
        if (candidates >= 2) {
            // Inside the zones of several flags at once: the parent would be ambiguous.
            return TierPlacement.blocked(TierBlockReason.INTERSECTING_ZONES);
        }
        if (candidates == 1) {
            if (onlyParent.team() != flagTeam) {
                return TierPlacement.blocked(TierBlockReason.ENEMY_PARENT_ZONE);
            }
            if (onlyParentDistance < minRadius) {
                return TierPlacement.blocked(TierBlockReason.TOO_CLOSE_TO_PARENT);
            }
            if (childCount(data, onlyParent.key(), selfKey) >= 2) {
                return TierPlacement.blocked(TierBlockReason.PARENT_FULL);
            }
            return new TierPlacement(onlyParent.tier() + 1, onlyParent.key(), TierBlockReason.NONE);
        }
        // Outside every zone: only a brand-new main flag fits here.
        for (TeamData.FlagRecord flag : data.flagsLive()) {
            if (flag.dimension().equals(dimension) && flag.tier() == 1 && flag.ownerTeam() == flagTeam
                    && !flag.key().equals(selfKey)) {
                return TierPlacement.blocked(TierBlockReason.TEAM_HAS_MAIN_FLAG);
            }
        }
        return new TierPlacement(1, null, TierBlockReason.NONE);
    }

    /** Number of registered direct children of the given flag. */
    public static int childCount(TeamData data, String parentKey) {
        return childCount(data, parentKey, null);
    }

    /**
     * Number of registered direct children of the given flag, ignoring the record with key
     * {@code excludeKey} (may be {@code null}). Placement resolution passes the candidate
     * flag's own key: a second resolution pass (place-event safety net) runs after the item
     * already registered the flag, and the flag must not count as its own parent's child.
     */
    public static int childCount(TeamData data, String parentKey, @Nullable String excludeKey) {
        return data.childCount(parentKey, excludeKey);
    }

    /** Whether the given flag has any registered direct children (leaf flags are never capture-gated). */
    public static boolean hasAnyChild(TeamData data, String parentKey) {
        return childCount(data, parentKey) > 0;
    }

    /** Whether any direct child of the given flag is currently held by {@code team} (capture gate). */
    public static boolean hasChildHeldBy(TeamData data, String parentKey, FlagTeam team) {
        return data.hasChildHeldBy(parentKey, team);
    }

    /** Persists a freshly placed flag into the tier tree. */
    public static void registerPlacedFlag(ServerLevel level, BlockPos pos, FlagTeam team, TierPlacement placement) {
        TeamData data = getData(level);
        data.addFlag(new TeamData.FlagRecord(
                level.dimension().location().toString(),
                pos.getX(), pos.getY(), pos.getZ(),
                placement.tier(), team, team, placement.parentKey(), false, null, 0, 0, 0.0D, false, null));
    }

    /** The registered flag at the given lower-half position, or {@code null} (e.g. flags placed via {@code /setblock}). */
    @Nullable
    public static TeamData.FlagRecord findFlagAt(TeamData data, ServerLevel level, BlockPos pos) {
        return data.findFlag(flagKey(level, pos));
    }

    /** Removes the flag at the position from the tier tree (creative break, explosion, ...). */
    public static void unregisterFlagAt(ServerLevel level, BlockPos pos) {
        getData(level).removeFlag(flagKey(level, pos));
    }

    /** Records a capture: the given flag's current holder team flips. */
    public static void updateFlagTeamAt(TeamData data, ServerLevel level, BlockPos pos, FlagTeam team) {
        data.updateFlagTeam(flagKey(level, pos), team);
    }

    /**
     * Kingdom fallen: every flag founded by {@code fallenOwner} (any dimension) flips to the
     * capturing team the moment the enemy main (tier 1) flag is taken. The registry is updated
     * for all of them; blocks flip immediately where their chunk is loaded and are left to the
     * block-entity reconciliation (record team wins over block state) elsewhere, so a distant
     * capture never force-loads chunks. {@code exceptKey} is the flag whose capture triggered
     * the fall (already flipped by the caller). Every flag of the fallen kingdom is also sealed:
     * its founding team can never recapture it. Returns how many flags actually changed hands.
     */
    public static int transferFallenKingdomFlags(ServerLevel level, FlagTeam fallenOwner, FlagTeam newTeam,
                                                  String exceptKey) {
        TeamData data = getData(level);
        int flipped = 0;
        for (TeamData.FlagRecord flag : data.flags()) {
            if (flag.ownerTeam() != fallenOwner) {
                continue;
            }
            // The fall is final for every flag this kingdom founded - including the main flag
            // itself and flags the attacker already held: the loser can never take them back.
            data.markSealed(flag.key());
            data.clearMartialLaw(flag.key()); // taken with the kingdom - martial law ends
            if (flag.key().equals(exceptKey) || flag.team() == newTeam) {
                continue;
            }
            data.updateFlagTeam(flag.key(), newTeam);
            flipped++;
            flipFlagBlocks(level, flag, newTeam);
        }
        return flipped;
    }

    /** Flips both halves' TEAM property to {@code team} if the flag's chunk is already loaded. */
    private static void flipFlagBlocks(ServerLevel currentLevel, TeamData.FlagRecord flag, FlagTeam team) {
        ServerLevel level = resolveLevel(currentLevel, flag.dimension());
        if (level == null) {
            return;
        }
        BlockPos pos = new BlockPos(flag.x(), flag.y(), flag.z());
        if (!level.hasChunkAt(pos)) {
            return; // never force-load a chunk for a distant flip; reconciliation fixes it on load
        }
        BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof CastleFlagBlock)
                || state.getValue(CastleFlagBlock.HALF) != DoubleBlockHalf.LOWER
                || state.getValue(CastleFlagBlock.TEAM) == team) {
            return;
        }
        level.setBlock(pos, state.setValue(CastleFlagBlock.TEAM, team), Block.UPDATE_ALL);
        // The cloth lives on the upper half: it must flip colour together with the lower half.
        BlockPos above = pos.above();
        BlockState aboveState = level.getBlockState(above);
        if (aboveState.getBlock() instanceof CastleFlagBlock
                && aboveState.getValue(CastleFlagBlock.HALF) == DoubleBlockHalf.UPPER
                && aboveState.getValue(CastleFlagBlock.TEAM) != team) {
            level.setBlock(above, aboveState.setValue(CastleFlagBlock.TEAM, team), Block.UPDATE_ALL);
        }
    }

    /** The level matching a record's dimension string, or {@code null} if it is not loaded/registered. */
    @Nullable
    private static ServerLevel resolveLevel(ServerLevel currentLevel, String dimension) {
        if (dimension.equals(currentLevel.dimension().location().toString())) {
            return currentLevel;
        }
        ResourceLocation location = ResourceLocation.tryParse(dimension);
        if (location == null) {
            return null;
        }
        return currentLevel.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, location));
    }

    // ------------------------------------------------------------------ flag transfer (relocation)

    /**
     * Registry keys of transferred-flag placements currently going through
     * {@code CastleFlagBlockItem.placeBlock}. The place-event safety net consumes its entry to
     * skip the normal tier/distance resolution for that one placement (the item already
     * validated the relocation-home circle instead). Main-thread only, like the rest of
     * placement handling.
     */
    private static final Set<String> TRANSFERRED_PLACEMENTS = new HashSet<>();

    /** Marks the placement at {@code key} as a relocation (see field doc). */
    public static void markTransferredPlacement(String key) {
        synchronized (TRANSFERRED_PLACEMENTS) {
            TRANSFERRED_PLACEMENTS.add(key);
        }
    }

    /** Removes and returns whether {@code key} was marked as a relocation placement. */
    public static boolean consumeTransferredPlacement(String key) {
        synchronized (TRANSFERRED_PLACEMENTS) {
            return TRANSFERRED_PLACEMENTS.remove(key);
        }
    }

    /**
     * Identity of a flag being carried between pickup and re-placement, stored in the flag
     * item's tag: its tier/team/owner/parent/seal survive the move, and {@code oldKey} lets
     * the re-placement re-point its children's parent links to the new position key.
     * {@code homeDimension/homeX/homeZ/homeRadius} is the relocation home circle (the
     * territory the flag was first picked up from - it never moves afterwards).
     * {@code generation} is the block entity's generation snapshot (storage, levels,
     * unlocks, fixed costs), carried so a relocated flag keeps producing where it stood.
     */
    public record TransferredFlag(int tier, FlagTeam team, FlagTeam ownerTeam, @Nullable String parentKey,
                                  boolean sealed, String oldKey,
                                  String homeDimension, int homeX, int homeZ, double homeRadius,
                                  @Nullable CompoundTag generation) {
    }

    /**
     * Builds the flag item handed to a player when a transfer completes: a plain castle flag
     * item whose tag carries the flag's identity. The relocation home is fixed here - the
     * record's existing home if it has one, otherwise the territory around its current
     * position - and never changes afterwards, so repeated transfers cannot creep further
     * than the original circle.
     */
    public static ItemStack buildTransferredFlagStack(TeamData data, TeamData.FlagRecord record,
                                                      @Nullable CompoundTag generationTag) {
        ItemStack stack = new ItemStack(ModBlocks.CASTLE_FLAG_ITEM.get());
        String homeDimension = record.homeDimension();
        int homeX = record.homeX();
        int homeZ = record.homeZ();
        double homeRadius = record.homeRadius();
        if (!record.hasHome()) {
            homeDimension = record.dimension();
            homeX = record.x();
            homeZ = record.z();
            homeRadius = effectiveFlagAreaRadius(data);
        }
        CompoundTag tag = new CompoundTag();
        tag.putInt("cfTier", record.tier());
        tag.putString("cfTeam", record.team().getSerializedName());
        tag.putString("cfOwner", record.ownerTeam().getSerializedName());
        tag.putString("cfParent", record.parentKey() == null ? "" : record.parentKey());
        tag.putBoolean("cfSealed", record.sealed());
        tag.putString("cfOldKey", record.key());
        tag.putString("cfHomeDim", homeDimension);
        tag.putInt("cfHomeX", homeX);
        tag.putInt("cfHomeZ", homeZ);
        tag.putDouble("cfHomeRadius", homeRadius);
        if (generationTag != null) {
            tag.put("cfGen", generationTag);
        }
        stack.setTag(tag);
        return stack;
    }

    /** Parses the carried-flag identity from an item stack, or {@code null} for a plain flag item. */
    @Nullable
    public static TransferredFlag parseTransferredFlag(ItemStack stack) {
        if (stack == null || !stack.hasTag()) {
            return null;
        }
        CompoundTag tag = stack.getTag();
        if (tag == null || !tag.contains("cfTier")) {
            return null;
        }
        String parent = tag.getString("cfParent");
        return new TransferredFlag(
                tag.getInt("cfTier"),
                FlagTeam.bySerializedName(tag.getString("cfTeam")),
                FlagTeam.bySerializedName(tag.getString("cfOwner")),
                parent.isEmpty() ? null : parent,
                tag.getBoolean("cfSealed"),
                tag.getString("cfOldKey"),
                tag.getString("cfHomeDim"),
                tag.getInt("cfHomeX"),
                tag.getInt("cfHomeZ"),
                tag.getDouble("cfHomeRadius"),
                tag.contains("cfGen") ? tag.getCompound("cfGen") : null);
    }

    /** Whether {@code pos} lies inside the relocation home circle (same dimension + radius). */
    public static boolean isWithinHomeArea(ServerLevel level, BlockPos pos, TransferredFlag transferred) {
        if (!level.dimension().location().toString().equals(transferred.homeDimension())) {
            return false;
        }
        double dist = horizontalDistance(pos.getX() + 0.5D, pos.getZ() + 0.5D,
                transferred.homeX() + 0.5D, transferred.homeZ() + 0.5D);
        return dist <= transferred.homeRadius();
    }

    /**
     * Re-registers a relocated flag at its new position with its preserved identity (tier,
     * teams, parent, seal, home) and re-points its children's parent links from the old key.
     */
    public static void registerTransferredFlag(ServerLevel level, BlockPos pos, TransferredFlag transferred) {
        TeamData data = getData(level);
        String newKey = flagKey(level, pos);
        data.addFlag(new TeamData.FlagRecord(
                level.dimension().location().toString(),
                pos.getX(), pos.getY(), pos.getZ(),
                transferred.tier(), transferred.team(), transferred.ownerTeam(), transferred.parentKey(),
                transferred.sealed(), transferred.homeDimension(), transferred.homeX(), transferred.homeZ(),
                transferred.homeRadius(), false, null));
        data.reparentChildren(transferred.oldKey(), newKey);
    }

    // ------------------------------------------------------------------ resource generation (packets)

    /** Players with generation debug mode on (session-only): unlock/buy costs are skipped for them. */
    private static final Set<UUID> GENERATION_DEBUG_PLAYERS = new CopyOnWriteArraySet<>();

    /** Toggles generation debug mode for a player; returns the new state. */
    public static boolean toggleGenerationDebug(UUID playerId) {
        if (GENERATION_DEBUG_PLAYERS.remove(playerId)) {
            return false;
        }
        GENERATION_DEBUG_PLAYERS.add(playerId);
        return true;
    }

    /** Whether the player has generation debug mode on (free unlocks/upgrades in the flag UI). */
    public static boolean isGenerationDebug(UUID playerId) {
        return GENERATION_DEBUG_PLAYERS.contains(playerId);
    }

    /**
     * Resolves a registry id to an item without ever falling back to the registry default
     * (the item registry's {@code get} returns AIR for unknown ids, which must never leak
     * into generation storage or the UI). Tries the optional lookup, then the plain lookup,
     * then a scan by registry-key string as a last resort.
     */
    @Nullable
    public static Item resolveItem(String itemId) {
        ResourceLocation id = ResourceLocation.tryParse(itemId);
        if (id == null) {
            return null;
        }
        Item item = BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        if (item != null && item != Items.AIR) {
            return item;
        }
        item = BuiltInRegistries.ITEM.get(id);
        if (item != null && item != Items.AIR) {
            return item;
        }
        for (ResourceLocation key : BuiltInRegistries.ITEM.keySet()) {
            if (key.toString().equals(itemId)) {
                Item found = BuiltInRegistries.ITEM.get(key);
                if (found != null && found != Items.AIR) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * Resolves the flag a player may manage generation for: a lower-half castle flag whose
     * current holder team (registry record, falling back to the block state) is the player's
     * team. {@code null} when anything does not line up.
     */
    @Nullable
    private static CastleFlagBlockEntity resolveManagedFlag(ServerPlayer player, ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof CastleFlagBlock)
                || state.getValue(CastleFlagBlock.HALF) != DoubleBlockHalf.LOWER) {
            return null;
        }
        if (!(level.getBlockEntity(pos) instanceof CastleFlagBlockEntity flagBe)) {
            return null;
        }
        TeamData data = getData(level);
        TeamData.FlagRecord record = findFlagAt(data, level, pos);
        FlagTeam holder = record != null ? record.team() : state.getValue(CastleFlagBlock.TEAM);
        if (holder.isNeutral() || data.getTeam(player.getUUID()) != holder) {
            return null;
        }
        return flagBe;
    }

    /** The level for a generation packet, or {@code null} when the player is not in that dimension. */
    @Nullable
    private static ServerLevel generationLevel(ServerPlayer player, ResourceLocation dimension) {
        ServerLevel level = player.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, dimension));
        return level == null || player.level() != level ? null : level;
    }

    /** Answers a generation-screen open request with a fresh snapshot (own-team holders only). */
    public static void handleGenerationOpen(ServerPlayer player, ResourceLocation dimension, BlockPos pos) {
        ServerLevel level = generationLevel(player, dimension);
        if (level == null) {
            return;
        }
        CastleFlagBlockEntity flagBe = resolveManagedFlag(player, level, pos);
        if (flagBe != null) {
            ModNetwork.sendGenerationState(player,
                    flagBe.buildGenerationState(dimension, pos, level.getRandom(), isGenerationDebug(player.getUUID())));
        }
    }

    /**
     * Applies one generation action after full server-side validation, then re-sends the
     * snapshot so the screen reflects costs, balances and storage exactly.
     */
    public static void handleGenerationAction(ServerPlayer player, GenerationActionPacket packet) {
        ServerLevel level = generationLevel(player, packet.dimension());
        if (level == null) {
            return;
        }
        CastleFlagBlockEntity flagBe = resolveManagedFlag(player, level, packet.pos());
        if (flagBe == null) {
            return;
        }
        flagBe.ensureGenerationInitialized(level.getRandom());
        switch (packet.action()) {
            case GenerationActionPacket.ACTION_TOGGLE_RESOURCE ->
                    flagBe.toggleGenerationResource(packet.stringArg());
            case GenerationActionPacket.ACTION_UNLOCK_RESOURCE ->
                    flagBe.unlockGenerationResource(packet.stringArg(), player);
            case GenerationActionPacket.ACTION_BUY_UPGRADE -> {
                GenerationCatalog.Upgrade upgrade = upgradeByKey(packet.stringArg());
                if (upgrade != null) {
                    flagBe.buyGenerationUpgrade(upgrade, player, level.getRandom());
                }
            }
            case GenerationActionPacket.ACTION_TAKE_SLOT ->
                    flagBe.takeGenerationSlot(packet.intArg(), player);
            case GenerationActionPacket.ACTION_TAKE_ALL ->
                    flagBe.takeAllGeneration(player);
            default -> {
                // Unknown action: ignore it, but still refresh the snapshot below.
            }
        }
        ModNetwork.sendGenerationState(player,
                flagBe.buildGenerationState(packet.dimension(), packet.pos(), level.getRandom(),
                        isGenerationDebug(player.getUUID())));
    }

    @Nullable
    private static GenerationCatalog.Upgrade upgradeByKey(String key) {
        for (GenerationCatalog.Upgrade upgrade : GenerationCatalog.Upgrade.values()) {
            if (upgrade.key().equals(key)) {
                return upgrade;
            }
        }
        return null;
    }

    /** Sends the rejection message matching a blocked tier placement. */
    public static void sendTierBlockedMessage(ServerPlayer player, TierPlacement placement, TeamData data) {
        switch (placement.reason()) {
            case INTERSECTING_ZONES -> player.sendSystemMessage(Component.translatable(
                    "message.castleflag.tier_intersecting_zones").withStyle(ChatFormatting.RED));
            case TOO_CLOSE_TO_PARENT -> player.sendSystemMessage(Component.translatable(
                    "message.castleflag.tier_too_close",
                    (int) Math.ceil(effectiveTierMinRadius(data))).withStyle(ChatFormatting.RED));
            case PARENT_FULL -> player.sendSystemMessage(Component.translatable(
                    "message.castleflag.tier_parent_full").withStyle(ChatFormatting.RED));
            case ENEMY_PARENT_ZONE -> player.sendSystemMessage(Component.translatable(
                    "message.castleflag.tier_enemy_zone").withStyle(ChatFormatting.RED));
            case TEAM_HAS_MAIN_FLAG -> player.sendSystemMessage(Component.translatable(
                    "message.castleflag.tier_team_has_main").withStyle(ChatFormatting.RED));
            case MAX_TIER_ZONE -> player.sendSystemMessage(Component.translatable(
                    "message.castleflag.tier_max_zone", MAX_FLAG_TIER).withStyle(ChatFormatting.RED));
            case NONE -> {
                // placement is allowed, nothing to report
            }
        }
    }

    // ------------------------------------------------------------------ flag territory

    /** Effective flag-territory radius: a command-set override stored in world data wins over the config file. */
    public static double effectiveFlagAreaRadius(TeamData data) {
        double override = data.getFlagAreaRadiusOverride();
        return override >= 0 ? override : CastleFlagConfig.flagAreaRadius();
    }

    /** Effective enemy block-break slowdown (0..1): a command-set override stored in world data wins over the config file. 1.0 means blocks cannot be destroyed. */
    public static double effectiveFlagAreaBlockBreakSlowdown(TeamData data) {
        double override = data.getFlagAreaSlowdownOverride();
        double value = override >= 0 ? override : CastleFlagConfig.flagAreaBlockBreakSlowdown();
        return Math.max(0.0D, Math.min(1.0D, value));
    }

    // ------------------------------------------------------------------ enemy-territory place whitelist

    /** Item IDs (as written in the config list) that opposing-team players may place in enemy territory. */
    public static List<String> placeWhitelist() {
        return new ArrayList<>(CastleFlagConfig.flagAreaPlaceWhitelist());
    }

    /** Whether the item with this registry id is on the place-whitelist (config file, server side). */
    public static boolean isPlaceWhitelisted(String itemId) {
        return itemId != null && CastleFlagConfig.flagAreaPlaceWhitelist().contains(itemId);
    }

    /**
     * Whether the block just placed by this player comes from a whitelisted item, so the
     * enemy-territory build block must let it through. The placed item is normally still in
     * the player's hand (both hands checked); as a fallback, any registered block item for
     * this block whose id is whitelisted counts (placements not made from a held item).
     */
    public static boolean isWhitelistedPlacement(ServerPlayer player, Block placedBlock) {
        ItemStack[] hands = {player.getMainHandItem(), player.getOffhandItem()};
        for (ItemStack stack : hands) {
            if (stack.getItem() instanceof BlockItem blockItem && blockItem.getBlock() == placedBlock) {
                ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                if (id != null && isPlaceWhitelisted(id.toString())) {
                    return true;
                }
            }
        }
        for (Item item : BuiltInRegistries.ITEM) {
            if (item instanceof BlockItem blockItem && blockItem.getBlock() == placedBlock) {
                ResourceLocation id = BuiltInRegistries.ITEM.getKey(item);
                if (id != null && isPlaceWhitelisted(id.toString())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Client twin: whether this item is on the server-synced place-whitelist (see {@link ClientTerritoryCache}). */
    public static boolean isPlaceWhitelistedClient(Item item) {
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(item);
        return id != null && ClientTerritoryCache.isPlaceWhitelisted(id.toString());
    }

    // ------------------------------------------------------------------ martial law

    /** Slowdown reduction (in factor points) on a flag under martial law: 20% of the 0..1 scale, clamped at 0. */
    public static final double MARTIAL_LAW_SLOWDOWN_REDUCTION = 0.20D;

    /** Effective horn range for declaring martial law: a command-set override wins over the config file. */
    public static double effectiveMartialLawRange(TeamData data) {
        double override = data.getMartialLawRangeOverride();
        return override >= 0 ? override : CastleFlagConfig.martialLawRange();
    }

    /** Effective horn tolerance around the martial-law range: a command-set override wins over the config file. */
    public static double effectiveMartialLawTolerance(TeamData data) {
        double override = data.getMartialLawToleranceOverride();
        return override >= 0 ? override : CastleFlagConfig.martialLawTolerance();
    }

    /**
     * The martial-law target for a horn blow: the nearest flag held by the opposing team
     * whose horizontal distance from the player lies within
     * {@code [range - tolerance, range + tolerance]} (the outer bound is also where martial
     * law later ends). {@code null} when no enemy flag is in that annulus in this dimension.
     */
    @Nullable
    public static TeamData.FlagRecord findMartialLawTarget(TeamData data, ServerLevel level, ServerPlayer player) {
        FlagTeam playerTeam = data.getTeam(player.getUUID());
        if (playerTeam.isNeutral()) {
            return null;
        }
        double range = effectiveMartialLawRange(data);
        double tolerance = effectiveMartialLawTolerance(data);
        double minDist = Math.max(0.0D, range - tolerance);
        double maxDist = range + tolerance;
        String dimension = level.dimension().location().toString();
        TeamData.FlagRecord best = null;
        double bestDist = Double.MAX_VALUE;
        for (TeamData.FlagRecord flag : data.flagsLive()) {
            if (!dimension.equals(flag.dimension()) || flag.team().isNeutral() || flag.team() == playerTeam) {
                continue;
            }
            double dist = horizontalDistance(player.getX(), player.getZ(), flag.x() + 0.5D, flag.z() + 0.5D);
            if (dist < minDist || dist > maxDist || dist >= bestDist) {
                continue;
            }
            best = flag;
            bestDist = dist;
        }
        return best;
    }

    /**
     * Periodic martial-law upkeep (called about once a second from the server tick):
     * martial law ends when the declaring player has logged out, changed dimension, or moved
     * farther than {@code range + tolerance} from the flag. (Capture resets it in the block
     * entity.) Returns whether anything changed, so the caller can request a territory sync.
     */
    public static boolean tickMartialLaw(MinecraftServer server) {
        TeamData data = getData(server);
        double outer = effectiveMartialLawRange(data) + effectiveMartialLawTolerance(data);
        boolean changed = false;
        for (TeamData.FlagRecord flag : data.flagsLive()) {
            if (!flag.martialLaw()) {
                continue;
            }
            ServerPlayer activator = null;
            String uuidText = flag.martialLawPlayer();
            if (uuidText != null) {
                try {
                    activator = server.getPlayerList().getPlayer(UUID.fromString(uuidText));
                } catch (IllegalArgumentException ignored) {
                    activator = null;
                }
            }
            boolean clear = activator == null;
            boolean outOfRange = false;
            if (activator != null) {
                ResourceLocation dimension = ResourceLocation.tryParse(flag.dimension());
                if (dimension == null || !activator.level().dimension().location().equals(dimension)) {
                    clear = true;
                } else if (horizontalDistance(activator.getX(), activator.getZ(),
                        flag.x() + 0.5D, flag.z() + 0.5D) > outer) {
                    clear = true;
                    outOfRange = true;
                }
            }
            if (clear) {
                data.clearMartialLaw(flag.key());
                changed = true;
                if (outOfRange && activator != null) {
                    activator.sendSystemMessage(Component.translatable("message.castleflag.martial_law_ended",
                            flag.x(), flag.y(), flag.z()).withStyle(ChatFormatting.GOLD));
                }
            }
        }
        return changed;
    }

    /**
     * The enemy-territory block-break slowdown factor at a position for this player:
     * {@code 0} outside enemy territory, otherwise the effective slowdown, reduced by
     * {@link #MARTIAL_LAW_SLOWDOWN_REDUCTION} (clamped at 0) when any overlapping enemy
     * flag is under martial law. Server-authoritative twin of the client calculation.
     */
    public static double territorySlowdownFor(ServerPlayer player, TeamData data, double x, double z) {
        FlagTeam playerTeam = data.getTeam(player.getUUID());
        if (playerTeam.isNeutral()) {
            return 0.0D;
        }
        if (!(player.level() instanceof ServerLevel level)) {
            return 0.0D;
        }
        double base = effectiveFlagAreaBlockBreakSlowdown(data);
        if (base <= 0.0D) {
            return 0.0D;
        }
        double radius = effectiveFlagAreaRadius(data);
        double radiusSq = radius * radius;
        boolean inside = false;
        for (FlagAnchor anchor : flagAnchorsView()) {
            if (anchor.level() != level) {
                continue;
            }
            double dx = x - (anchor.pos().getX() + 0.5D);
            double dz = z - (anchor.pos().getZ() + 0.5D);
            if (dx * dx + dz * dz > radiusSq) {
                continue;
            }
            BlockState flagState = level.getBlockState(anchor.pos());
            if (!(flagState.getBlock() instanceof CastleFlagBlock)) {
                continue;
            }
            FlagTeam flagTeam = flagState.getValue(CastleFlagBlock.TEAM);
            if (flagTeam.isNeutral() || flagTeam == playerTeam) {
                continue;
            }
            TeamData.FlagRecord record = findFlagAt(data, level, anchor.pos());
            if (record != null && record.martialLaw()) {
                // Inside enemy territory under martial law: the result is fully decided.
                return Math.max(0.0D, base - MARTIAL_LAW_SLOWDOWN_REDUCTION);
            }
            inside = true;
        }
        if (!inside) {
            return 0.0D;
        }
        return base;
    }

    /** Client twin of {@link #territorySlowdownFor} using the synced territory state (anchors carry their martial-law state). */
    public static double territorySlowdownForClient(Player player, double x, double z) {
        FlagTeam playerTeam = teamFromScoreboard(player);
        if (playerTeam.isNeutral()) {
            return 0.0D;
        }
        double base = ClientTerritoryCache.slowdown();
        if (base <= 0.0D) {
            return 0.0D;
        }
        double radius = ClientTerritoryCache.radius();
        if (radius < 0.0D) {
            return 0.0D; // no sync received yet
        }
        double radiusSq = radius * radius;
        ResourceLocation dimension = player.level().dimension().location();
        boolean inside = false;
        for (ClientTerritoryCache.Anchor anchor : ClientTerritoryCache.anchors()) {
            if (anchor.team().isNeutral() || anchor.team() == playerTeam) {
                continue;
            }
            if (!anchor.dimension().equals(dimension)) {
                continue;
            }
            double dx = x - (anchor.pos().getX() + 0.5D);
            double dz = z - (anchor.pos().getZ() + 0.5D);
            if (dx * dx + dz * dz <= radiusSq) {
                if (anchor.martialLaw()) {
                    // Inside enemy territory under martial law: result decided (server twin does the same).
                    return Math.max(0.0D, base - MARTIAL_LAW_SLOWDOWN_REDUCTION);
                }
                inside = true;
            }
        }
        if (!inside) {
            return 0.0D;
        }
        return base;
    }

    public static Component describeDouble(double value) {
        return Component.literal(formatCaptureRadius(value));
    }

    /**
     * Is the given position inside the territory of a flag belonging to the team opposing
     * the player's team? Territory is a horizontal circle of the configured radius around each flag.
     * Neutral players have no opposing team and are never affected.
     */
    public static boolean isInEnemyFlagTerritory(ServerPlayer player, TeamData data, double x, double z) {
        FlagTeam playerTeam = data.getTeam(player.getUUID());
        if (playerTeam.isNeutral()) {
            return false;
        }
        if (!(player.level() instanceof ServerLevel level)) {
            return false;
        }
        double radius = effectiveFlagAreaRadius(data);
        double radiusSq = radius * radius;
        for (FlagAnchor anchor : flagAnchorsView()) {
            if (anchor.level() != level) {
                continue;
            }
            double dx = x - (anchor.pos().getX() + 0.5D);
            double dz = z - (anchor.pos().getZ() + 0.5D);
            if (dx * dx + dz * dz > radiusSq) {
                continue;
            }
            BlockState flagState = level.getBlockState(anchor.pos());
            if (flagState.getBlock() instanceof CastleFlagBlock) {
                FlagTeam flagTeam = flagState.getValue(CastleFlagBlock.TEAM);
                if (!flagTeam.isNeutral() && flagTeam != playerTeam) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Client-side variant of {@link #isInEnemyFlagTerritory(ServerPlayer, TeamData, double, double)}:
     * uses the territory state synced from the server ({@link ClientTerritoryCache}) and the player's
     * scoreboard team, both of which the client knows. Applying the very same slowdown to the client's
     * own crack prediction keeps it in step with the authoritative server progress — without this the
     * client predicts breaks finishing early and the server logs "Mismatch in destroy block pos".
     */
    public static boolean isInEnemyFlagTerritoryClient(Player player, double x, double z) {
        FlagTeam playerTeam = teamFromScoreboard(player);
        if (playerTeam.isNeutral()) {
            return false;
        }
        double radius = ClientTerritoryCache.radius();
        if (radius < 0.0D) {
            return false; // no sync received yet
        }
        double radiusSq = radius * radius;
        ResourceLocation dimension = player.level().dimension().location();
        for (ClientTerritoryCache.Anchor anchor : ClientTerritoryCache.anchors()) {
            if (anchor.team().isNeutral() || anchor.team() == playerTeam) {
                continue;
            }
            if (!anchor.dimension().equals(dimension)) {
                continue;
            }
            double dx = x - (anchor.pos().getX() + 0.5D);
            double dz = z - (anchor.pos().getZ() + 0.5D);
            if (dx * dx + dz * dz <= radiusSq) {
                return true;
            }
        }
        return false;
    }

    /** The player's team as known from the synced vanilla scoreboard teams (client-safe; server code uses {@link TeamData}). */
    public static FlagTeam teamFromScoreboard(Player player) {
        Team team = player.getTeam();
        if (team == null) {
            return FlagTeam.NEUTRAL;
        }
        // Direct comparisons instead of a values() scan (values() clones its array and
        // this runs on every client block-break speed event).
        String teamName = team.getName();
        if (FlagTeam.TEAM_1.scoreboardName().equals(teamName)) {
            return FlagTeam.TEAM_1;
        }
        if (FlagTeam.TEAM_2.scoreboardName().equals(teamName)) {
            return FlagTeam.TEAM_2;
        }
        return FlagTeam.NEUTRAL;
    }
}
