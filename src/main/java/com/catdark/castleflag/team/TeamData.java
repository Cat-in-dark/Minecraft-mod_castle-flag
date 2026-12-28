package com.catdark.castleflag.team;

import com.mojang.logging.LogUtils;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.saveddata.SavedData;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Authoritative, persistent registry of player -> team assignments.
 * Stored in the overworld's {@code data/castleflag_teams.dat} via vanilla {@link SavedData},
 * so assignments survive restarts and also cover players who are currently offline.
 * (That matters for the "first free team" rule: a team with only offline members is still occupied.)
 * <p>
 * Players are keyed by UUID. On offline-mode ("unlicensed") servers that UUID is derived by the
 * server from the username, exactly like vanilla player data - no Mojang authentication is involved.
 * The last known username is stored next to each UUID purely so debug commands can show
 * meaningful names for offline players.
 */
public class TeamData extends SavedData {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int FORMAT_VERSION = 1;

    /** Mutable per-player record. {@link FlagTeam#NEUTRAL} records exist for everyone who ever logged in while the mod was present. */
    public static final class PlayerRecord {
        private String lastKnownName;
        private FlagTeam team;

        PlayerRecord(String lastKnownName, FlagTeam team) {
            this.lastKnownName = lastKnownName;
            this.team = team;
        }

        public String lastKnownName() {
            return lastKnownName;
        }

        public FlagTeam team() {
            return team;
        }
    }

    /**
     * One placed flag in the tier tree (persisted). Tier 1 is a team's main flag;
     * tier 2 flags hang under a tier 1, tier 3 flags under a tier 2 (max 2 children each).
     * {@code team} is the current holder (flips on capture); {@code ownerTeam} is the team
     * that placed the flag and never changes — recapturing your own flag is always allowed,
     * while conquering an enemy's flag is gated by its children (see TeamService).
     */
    public static final class FlagRecord {
        private final String dimension;
        private final int x;
        private final int y;
        private final int z;
        private final int tier;
        private FlagTeam team;
        private final FlagTeam ownerTeam;
        /** Key ({@link #key()}) of the parent flag, or {@code null} for a tier 1 main flag. */
        @Nullable
        private final String parentKey;
        /**
         * Set when the founding team's kingdom fell (its tier 1 flag was taken): the flag is
         * irrevocably the conqueror's and the founding team can never recapture it.
         */
        private boolean sealed;
        /**
         * Relocation home: the territory (dimension + center + radius) this flag was first
         * picked up from by a transfer. A transferred flag may only be placed again inside
         * this circle, and the home never moves afterwards - so a flag cannot creep across
         * the map by repeated 150-block hops. {@code null} dimension means "no home yet".
         */
        @Nullable
        private final String homeDimension;
        private final int homeX;
        private final int homeZ;
        private final double homeRadius;
        /**
         * Martial law (declared with a goat horn at range by an enemy player): while active,
         * the enemy-territory block-break slowdown on this flag is reduced. Ends when the
         * flag is captured or the declaring player leaves the outer horn distance.
         */
        private boolean martialLaw;
        /** UUID (serialized) of the player who declared martial law, or {@code null} when inactive. */
        @Nullable
        private String martialLawPlayer;
        /** Cached {@link #key()}: dimension/x/y/z are final, so the key never changes. */
        private final String key;

        FlagRecord(String dimension, int x, int y, int z, int tier, FlagTeam team, FlagTeam ownerTeam,
                   @Nullable String parentKey, boolean sealed,
                   @Nullable String homeDimension, int homeX, int homeZ, double homeRadius,
                   boolean martialLaw, @Nullable String martialLawPlayer) {
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
            this.tier = tier;
            this.team = team;
            this.ownerTeam = ownerTeam;
            this.parentKey = parentKey;
            this.sealed = sealed;
            this.homeDimension = homeDimension;
            this.homeX = homeX;
            this.homeZ = homeZ;
            this.homeRadius = homeRadius;
            this.martialLaw = martialLaw;
            this.martialLawPlayer = martialLawPlayer;
            this.key = dimension + "|" + x + "|" + y + "|" + z;
        }

        public String dimension() {
            return dimension;
        }

        public int x() {
            return x;
        }

        public int y() {
            return y;
        }

        public int z() {
            return z;
        }

        public int tier() {
            return tier;
        }

        public FlagTeam team() {
            return team;
        }

        public FlagTeam ownerTeam() {
            return ownerTeam;
        }

        @Nullable
        public String parentKey() {
            return parentKey;
        }

        /** Whether this flag was irrevocably lost with its kingdom's fall (see field doc). */
        public boolean sealed() {
            return sealed;
        }

        /** Dimension of the relocation home territory, or {@code null} if the flag was never transferred. */
        @Nullable
        public String homeDimension() {
            return homeDimension;
        }

        public int homeX() {
            return homeX;
        }

        public int homeZ() {
            return homeZ;
        }

        public double homeRadius() {
            return homeRadius;
        }

        /** Whether this flag has a relocation home (see field doc). */
        public boolean hasHome() {
            return homeDimension != null;
        }

        /** Whether martial law is currently declared on this flag (see field doc). */
        public boolean martialLaw() {
            return martialLaw;
        }

        /** UUID (serialized) of the player who declared martial law, or {@code null} when inactive. */
        @Nullable
        public String martialLawPlayer() {
            return martialLawPlayer;
        }

        /** Copy of this record under a different parent (used when the parent flag relocates). */
        FlagRecord withParentKey(@Nullable String newParentKey) {
            return new FlagRecord(dimension, x, y, z, tier, team, ownerTeam, newParentKey, sealed,
                    homeDimension, homeX, homeZ, homeRadius, martialLaw, martialLawPlayer);
        }

        /** Unique flag key: dimension + lower-half position (cached at construction). */
        public String key() {
            return key;
        }
    }

    private final Map<UUID, PlayerRecord> records = new HashMap<>();
    private final List<FlagRecord> flags = new ArrayList<>();
    /** Key index over {@link #flags} (mirrors list membership exactly) so lookups never scan the list. */
    private final Map<String, FlagRecord> flagsByKey = new HashMap<>();
    /** Cached member counts, kept in sync by {@link #setTeam}/{@link #remove}/load so {@link #count} never scans. */
    private int team1Count = 0;
    private int team2Count = 0;

    private void adjustTeamCount(FlagTeam team, int delta) {
        if (team == FlagTeam.TEAM_1) {
            team1Count += delta;
        } else if (team == FlagTeam.TEAM_2) {
            team2Count += delta;
        }
    }

    /**
     * Runtime distance-limit override set through {@code /castleflag config}.
     * {@code -1} means "no override, use the config file value". Stored here (world data)
     * so a command-set limit survives restarts without editing the config file.
     */
    private int distanceOverride = -1;

    /** Runtime capture-radius override in blocks, or {@code -1} when the config file value applies. Set via {@code /castleflag config captureRadius}. */
    private double captureRadiusOverride = -1.0D;

    /** Runtime capture vertical-tolerance override in blocks, or {@code -1} when the config file value applies. Set via {@code /castleflag config captureHeight}. */
    private double captureVerticalRadiusOverride = -1.0D;

    /** Runtime capture-time override in seconds, or {@code -1} when the config file value applies. Set via {@code /castleflag config captureTime}. */
    private int captureTimeOverride = -1;

    /** Runtime flag-transfer-time override in seconds, or {@code -1} when the config file value applies. Set via {@code /castleflag config transferTime}. */
    private int transferTimeOverride = -1;

    /** Runtime flag-area radius override in blocks, or {@code -1} when the config file value applies. Set via {@code /castleflag config flagAreaRadius}. */
    private double flagAreaRadiusOverride = -1.0D;

    /** Runtime enemy block-break slowdown override (0..1), or {@code -1} when the config file value applies. Set via {@code /castleflag config flagAreaSlowdown}. */
    private double flagAreaSlowdownOverride = -1.0D;

    /** Runtime tier child min-radius override in blocks, or {@code -1} when the config file value applies. Set via {@code /castleflag config tierMinRadius}. */
    private double tierMinRadiusOverride = -1.0D;

    /** Runtime tier child max-radius override in blocks, or {@code -1} when the config file value applies. Set via {@code /castleflag config tierMaxRadius}. */
    private double tierMaxRadiusOverride = -1.0D;

    /** Runtime martial-law horn range override in blocks, or {@code -1} when the config file value applies. Set via {@code /castleflag config warRange}. */
    private double martialLawRangeOverride = -1.0D;

    /** Runtime martial-law horn tolerance override in blocks, or {@code -1} when the config file value applies. Set via {@code /castleflag config warTolerance}. */
    private double martialLawToleranceOverride = -1.0D;

    /**
     * Runtime placement-centre override (both coordinates, set together via
     * {@code /castleflag config center <x> <z>}). Coordinates can be negative, so presence
     * is tracked by the boolean instead of a sentinel value.
     */
    private boolean centerOverrideSet = false;
    private int centerOverrideX = 0;
    private int centerOverrideZ = 0;

    public TeamData() {
    }

    // ------------------------------------------------------------------ players

    public FlagTeam getTeam(UUID uuid) {
        PlayerRecord record = records.get(uuid);
        return record == null ? FlagTeam.NEUTRAL : record.team;
    }

    /** Last username seen for this player, or {@code null} if the player is unknown. */
    @Nullable
    public String lastKnownName(UUID uuid) {
        PlayerRecord record = records.get(uuid);
        return record == null ? null : record.lastKnownName;
    }

    /** Number of players (online and offline) assigned to the given team. Neutral is never counted here. */
    public int count(FlagTeam team) {
        if (team == FlagTeam.TEAM_1) {
            return team1Count;
        }
        if (team == FlagTeam.TEAM_2) {
            return team2Count;
        }
        return 0;
    }

    /** UUIDs of all players in the given team, sorted by last known name for stable debug output. */
    public List<UUID> memberIds(FlagTeam team) {
        List<UUID> members = new ArrayList<>();
        if (!team.isNeutral()) {
            for (Map.Entry<UUID, PlayerRecord> entry : records.entrySet()) {
                if (entry.getValue().team == team) {
                    members.add(entry.getKey());
                }
            }
        }
        members.sort(Comparator.comparing(
                (UUID uuid) -> records.get(uuid).lastKnownName.toLowerCase(Locale.ROOT)));
        return members;
    }

    /** Number of players that currently have a non-neutral team. */
    public int totalAssigned() {
        return team1Count + team2Count;
    }

    // ------------------------------------------------------------------ flags (tier tree)

    /** All registered flags (all dimensions), as a copy safe to iterate. */
    public List<FlagRecord> flags() {
        return new ArrayList<>(flags);
    }

    /**
     * The live flag list for same-package read-only scans (placement resolution, martial-law
     * upkeep): avoids a fresh copy per scan. Callers must not structurally modify the
     * registry while iterating it.
     */
    List<FlagRecord> flagsLive() {
        return flags;
    }

    /** The registered flag with the given key, or {@code null} (index lookup, no list scan). */
    @Nullable
    public FlagRecord findFlag(String key) {
        return flagsByKey.get(key);
    }

    /** Adds (or replaces, by key) a flag record. */
    public void addFlag(FlagRecord flag) {
        flags.removeIf(existing -> existing.key().equals(flag.key()));
        flags.add(flag);
        flagsByKey.put(flag.key(), flag);
        setDirty();
    }

    /** Removes the flag with the given key. Returns whether anything was removed. */
    public boolean removeFlag(String key) {
        boolean removed = flags.removeIf(flag -> flag.key().equals(key));
        if (removed) {
            flagsByKey.remove(key);
            setDirty();
        }
        return removed;
    }

    /**
     * Number of registered direct children of the given flag, ignoring the record with key
     * {@code excludeKey} (may be {@code null}). Iterates the live list (no copy): callers must
     * not structurally modify the registry while this runs.
     */
    public int childCount(String parentKey, @Nullable String excludeKey) {
        int count = 0;
        for (FlagRecord flag : flags) {
            if (parentKey.equals(flag.parentKey) && !flag.key().equals(excludeKey)) {
                count++;
            }
        }
        return count;
    }

    /** Whether any direct child of {@code parentKey} is currently held by {@code team}. Live-list scan, no copy. */
    public boolean hasChildHeldBy(String parentKey, FlagTeam team) {
        for (FlagRecord flag : flags) {
            if (parentKey.equals(flag.parentKey) && flag.team == team) {
                return true;
            }
        }
        return false;
    }

    /**
     * Single-pass capture-gate test for {@code parentKey}: the gate is closed for
     * {@code attacker} exactly when the flag has at least one child and none of them is
     * currently held by the attacker (recapturing your own flag is never gated).
     */
    public boolean captureGateClosed(String parentKey, FlagTeam attacker, FlagTeam ownerTeam) {
        if (attacker == ownerTeam) {
            return false;
        }
        boolean anyChild = false;
        for (FlagRecord flag : flags) {
            if (parentKey.equals(flag.parentKey)) {
                if (flag.team == attacker) {
                    return false;
                }
                anyChild = true;
            }
        }
        return anyChild;
    }

    /** Updates the current holder team of a registered flag (on capture). */
    public void updateFlagTeam(String key, FlagTeam team) {
        FlagRecord flag = findFlag(key);
        if (flag != null && flag.team != team) {
            flag.team = team;
            setDirty();
        }
    }

    /** Declares martial law on a flag (the declaring player's serialized UUID is remembered for the range-exit reset). */
    public void setMartialLaw(String key, String playerUuid) {
        FlagRecord flag = findFlag(key);
        if (flag != null && !flag.martialLaw) {
            flag.martialLaw = true;
            flag.martialLawPlayer = playerUuid;
            setDirty();
        }
    }

    /** Ends martial law on a flag (captured, or the declaring player left the outer distance / logged out). */
    public void clearMartialLaw(String key) {
        FlagRecord flag = findFlag(key);
        if (flag != null && flag.martialLaw) {
            flag.martialLaw = false;
            flag.martialLawPlayer = null;
            setDirty();
        }
    }

    /** Marks a flag irrevocably lost with its kingdom: the founding team can never recapture it. */
    public void markSealed(String key) {
        FlagRecord flag = findFlag(key);
        if (flag != null && !flag.sealed) {
            flag.sealed = true;
            setDirty();
        }
    }

    /**
     * Re-points every direct child from one parent key to another. Used when a flag is
     * relocated: its registry key changes with its position, but its children must keep
     * hanging under it in the tier tree.
     */
    public void reparentChildren(String oldParentKey, String newParentKey) {
        for (int i = 0; i < flags.size(); i++) {
            FlagRecord flag = flags.get(i);
            if (oldParentKey.equals(flag.parentKey)) {
                FlagRecord updated = flag.withParentKey(newParentKey);
                flags.set(i, updated);
                flagsByKey.put(updated.key(), updated);
                setDirty();
            }
        }
    }

    /** Finds a known player by (case-insensitive) last known username. Used to clean up stale offline-mode entries. */
    public Optional<UUID> findByName(String name) {
        for (Map.Entry<UUID, PlayerRecord> entry : records.entrySet()) {
            if (entry.getValue().lastKnownName.equalsIgnoreCase(name)) {
                return Optional.of(entry.getKey());
            }
        }
        return Optional.empty();
    }

    /**
     * Creates/refreshes the record of a player that just logged in.
     *
     * @return the previously stored name if it changed (scoreboard entries are name-based and may need cleanup), otherwise {@code null}
     */
    @Nullable
    public String recordLogin(UUID uuid, String name) {
        PlayerRecord record = records.get(uuid);
        if (record == null) {
            records.put(uuid, new PlayerRecord(name, FlagTeam.NEUTRAL));
            setDirty();
            return null;
        }
        if (!record.lastKnownName.equals(name)) {
            String previousName = record.lastKnownName;
            record.lastKnownName = name;
            setDirty();
            return previousName;
        }
        return null;
    }

    /**
     * Assigns a team. Assigning {@link FlagTeam#NEUTRAL} removes the player from the registry,
     * which also frees the team slot if they were its only member.
     */
    public void setTeam(UUID uuid, String name, FlagTeam team) {
        if (team.isNeutral()) {
            PlayerRecord removed = records.remove(uuid);
            if (removed != null) {
                adjustTeamCount(removed.team, -1);
                setDirty();
            }
            return;
        }
        PlayerRecord record = records.get(uuid);
        if (record == null) {
            records.put(uuid, new PlayerRecord(name, team));
            adjustTeamCount(team, 1);
        } else {
            if (record.team != team) {
                adjustTeamCount(record.team, -1);
                adjustTeamCount(team, 1);
            }
            record.lastKnownName = name;
            record.team = team;
        }
        setDirty();
    }

    /** Completely removes a player's record (used by the admin offline cleanup command). */
    public boolean remove(UUID uuid) {
        PlayerRecord removed = records.remove(uuid);
        if (removed != null) {
            adjustTeamCount(removed.team, -1);
            setDirty();
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ distance override

    /** Runtime override in blocks, or {@code -1} when the config file value applies. */
    public int getDistanceOverride() {
        return distanceOverride;
    }

    public void setDistanceOverride(int override) {
        this.distanceOverride = override;
        setDirty();
    }

    /** Runtime capture-radius override in blocks, or {@code -1} when the config file value applies. */
    public double getCaptureRadiusOverride() {
        return captureRadiusOverride;
    }

    public void setCaptureRadiusOverride(double override) {
        this.captureRadiusOverride = override;
        setDirty();
    }

    /** Runtime capture vertical-tolerance override in blocks, or {@code -1} when the config file value applies. */
    public double getCaptureVerticalRadiusOverride() {
        return captureVerticalRadiusOverride;
    }

    public void setCaptureVerticalRadiusOverride(double override) {
        this.captureVerticalRadiusOverride = override;
        setDirty();
    }

    /** Runtime tier child min-radius override in blocks, or {@code -1} when the config file value applies. */
    public double getTierMinRadiusOverride() {
        return tierMinRadiusOverride;
    }

    public void setTierMinRadiusOverride(double override) {
        this.tierMinRadiusOverride = override;
        setDirty();
    }

    /** Runtime tier child max-radius override in blocks, or {@code -1} when the config file value applies. */
    public double getTierMaxRadiusOverride() {
        return tierMaxRadiusOverride;
    }

    public void setTierMaxRadiusOverride(double override) {
        this.tierMaxRadiusOverride = override;
        setDirty();
    }

    /** Runtime martial-law horn range override in blocks, or {@code -1} when the config file value applies. */
    public double getMartialLawRangeOverride() {
        return martialLawRangeOverride;
    }

    public void setMartialLawRangeOverride(double override) {
        this.martialLawRangeOverride = override;
        setDirty();
    }

    /** Runtime martial-law horn tolerance override in blocks, or {@code -1} when the config file value applies. */
    public double getMartialLawToleranceOverride() {
        return martialLawToleranceOverride;
    }

    public void setMartialLawToleranceOverride(double override) {
        this.martialLawToleranceOverride = override;
        setDirty();
    }

    /** Whether a runtime placement-centre override is set (see {@code /castleflag config center}). */
    public boolean hasCenterOverride() {
        return centerOverrideSet;
    }

    public int getCenterOverrideX() {
        return centerOverrideX;
    }

    public int getCenterOverrideZ() {
        return centerOverrideZ;
    }

    /** Sets both centre coordinates at once (the command changes them as a pair). */
    public void setCenterOverride(int x, int z) {
        this.centerOverrideX = x;
        this.centerOverrideZ = z;
        this.centerOverrideSet = true;
        setDirty();
    }

    /** Drops the runtime centre override; the config file centre applies again. */
    public void clearCenterOverride() {
        this.centerOverrideSet = false;
        setDirty();
    }

    /** Runtime capture-time override in seconds, or {@code -1} when the config file value applies. */
    public int getCaptureTimeOverride() {
        return captureTimeOverride;
    }

    public void setCaptureTimeOverride(int override) {
        this.captureTimeOverride = override;
        setDirty();
    }

    /** Runtime transfer-time override in seconds, or {@code -1} when the config file value applies. */
    public int getTransferTimeOverride() {
        return transferTimeOverride;
    }

    public void setTransferTimeOverride(int override) {
        this.transferTimeOverride = override;
        setDirty();
    }

    /** Runtime flag-area radius override in blocks, or {@code -1} when the config file value applies. */
    public double getFlagAreaRadiusOverride() {
        return flagAreaRadiusOverride;
    }

    public void setFlagAreaRadiusOverride(double override) {
        this.flagAreaRadiusOverride = override;
        setDirty();
    }

    /** Runtime enemy block-break slowdown override (0..1), or {@code -1} when the config file value applies. */
    public double getFlagAreaSlowdownOverride() {
        return flagAreaSlowdownOverride;
    }

    public void setFlagAreaSlowdownOverride(double override) {
        this.flagAreaSlowdownOverride = override;
        setDirty();
    }

    // ------------------------------------------------------------------ persistence

    @Nullable
    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    public static TeamData load(CompoundTag tag) {
        TeamData data = new TeamData();
        if (tag.contains("distanceOverride")) {
            data.distanceOverride = tag.getInt("distanceOverride");
        }
        if (tag.contains("captureRadiusOverride")) {
            data.captureRadiusOverride = tag.getDouble("captureRadiusOverride");
        }
        if (tag.contains("captureVerticalRadiusOverride")) {
            data.captureVerticalRadiusOverride = tag.getDouble("captureVerticalRadiusOverride");
        }
        if (tag.contains("captureTimeOverride")) {
            data.captureTimeOverride = tag.getInt("captureTimeOverride");
        }
        if (tag.contains("transferTimeOverride")) {
            data.transferTimeOverride = tag.getInt("transferTimeOverride");
        }
        if (tag.contains("flagAreaRadiusOverride")) {
            data.flagAreaRadiusOverride = tag.getDouble("flagAreaRadiusOverride");
        }
        if (tag.contains("flagAreaSlowdownOverride")) {
            data.flagAreaSlowdownOverride = tag.getDouble("flagAreaSlowdownOverride");
        }
        if (tag.contains("tierMinRadiusOverride")) {
            data.tierMinRadiusOverride = tag.getDouble("tierMinRadiusOverride");
        }
        if (tag.contains("tierMaxRadiusOverride")) {
            data.tierMaxRadiusOverride = tag.getDouble("tierMaxRadiusOverride");
        }
        if (tag.contains("martialLawRangeOverride")) {
            data.martialLawRangeOverride = tag.getDouble("martialLawRangeOverride");
        }
        if (tag.contains("martialLawToleranceOverride")) {
            data.martialLawToleranceOverride = tag.getDouble("martialLawToleranceOverride");
        }
        if (tag.contains("centerOverrideSet")) {
            data.centerOverrideSet = tag.getBoolean("centerOverrideSet");
            data.centerOverrideX = tag.getInt("centerOverrideX");
            data.centerOverrideZ = tag.getInt("centerOverrideZ");
        }
        if (tag.contains("flags")) {
            for (Tag element : tag.getList("flags", Tag.TAG_COMPOUND)) {
                if (!(element instanceof CompoundTag flagTag)) {
                    continue;
                }
                FlagRecord loaded = new FlagRecord(
                        flagTag.getString("dim"),
                        flagTag.getInt("x"),
                        flagTag.getInt("y"),
                        flagTag.getInt("z"),
                        flagTag.getInt("tier"),
                        FlagTeam.bySerializedName(flagTag.getString("team")),
                        FlagTeam.bySerializedName(flagTag.getString("ownerTeam")),
                        emptyToNull(flagTag.getString("parent")),
                        flagTag.getBoolean("sealed"),
                        emptyToNull(flagTag.getString("homeDim")),
                        flagTag.getInt("homeX"),
                        flagTag.getInt("homeZ"),
                        flagTag.getDouble("homeRadius"),
                        flagTag.getBoolean("martial"),
                        emptyToNull(flagTag.getString("martialPlayer")));
                data.flags.add(loaded);
                // First record wins for a duplicated key, mirroring the old list-scan find.
                data.flagsByKey.putIfAbsent(loaded.key(), loaded);
            }
        }
        ListTag players = tag.getList("players", Tag.TAG_COMPOUND);
        for (Tag element : players) {
            if (!(element instanceof CompoundTag playerTag)) {
                continue;
            }
            UUID uuid;
            try {
                uuid = UUID.fromString(playerTag.getString("uuid"));
            } catch (IllegalArgumentException e) {
                LOGGER.warn("CastleFlag: skipping team record with invalid UUID '{}'", playerTag.getString("uuid"));
                continue;
            }
            String name = playerTag.getString("name");
            if (name.isEmpty()) {
                name = "?";
            }
            FlagTeam team = FlagTeam.bySerializedName(playerTag.getString("team"));
            data.records.put(uuid, new PlayerRecord(name, team));
            data.adjustTeamCount(team, 1);
        }
        LOGGER.info("CastleFlag: loaded team registry ({} player record(s), {} flag record(s))",
                data.records.size(), data.flags.size());
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag) {
        tag.putInt("version", FORMAT_VERSION);
        tag.putInt("distanceOverride", distanceOverride);
        tag.putDouble("captureRadiusOverride", captureRadiusOverride);
        tag.putDouble("captureVerticalRadiusOverride", captureVerticalRadiusOverride);
        tag.putInt("captureTimeOverride", captureTimeOverride);
        tag.putInt("transferTimeOverride", transferTimeOverride);
        tag.putDouble("flagAreaRadiusOverride", flagAreaRadiusOverride);
        tag.putDouble("flagAreaSlowdownOverride", flagAreaSlowdownOverride);
        tag.putDouble("tierMinRadiusOverride", tierMinRadiusOverride);
        tag.putDouble("tierMaxRadiusOverride", tierMaxRadiusOverride);
        tag.putDouble("martialLawRangeOverride", martialLawRangeOverride);
        tag.putDouble("martialLawToleranceOverride", martialLawToleranceOverride);
        tag.putBoolean("centerOverrideSet", centerOverrideSet);
        tag.putInt("centerOverrideX", centerOverrideX);
        tag.putInt("centerOverrideZ", centerOverrideZ);
        ListTag flagTags = new ListTag();
        for (FlagRecord flag : flags) {
            CompoundTag flagTag = new CompoundTag();
            flagTag.putString("dim", flag.dimension);
            flagTag.putInt("x", flag.x);
            flagTag.putInt("y", flag.y);
            flagTag.putInt("z", flag.z);
            flagTag.putInt("tier", flag.tier);
            flagTag.putString("team", flag.team.getSerializedName());
            flagTag.putString("ownerTeam", flag.ownerTeam.getSerializedName());
            flagTag.putString("parent", flag.parentKey == null ? "" : flag.parentKey);
            flagTag.putBoolean("sealed", flag.sealed);
            flagTag.putString("homeDim", flag.homeDimension == null ? "" : flag.homeDimension);
            flagTag.putInt("homeX", flag.homeX);
            flagTag.putInt("homeZ", flag.homeZ);
            flagTag.putDouble("homeRadius", flag.homeRadius);
            flagTag.putBoolean("martial", flag.martialLaw);
            flagTag.putString("martialPlayer", flag.martialLawPlayer == null ? "" : flag.martialLawPlayer);
            flagTags.add(flagTag);
        }
        tag.put("flags", flagTags);
        ListTag players = new ListTag();
        for (Map.Entry<UUID, PlayerRecord> entry : records.entrySet()) {
            CompoundTag playerTag = new CompoundTag();
            playerTag.putString("uuid", entry.getKey().toString());
            playerTag.putString("name", entry.getValue().lastKnownName);
            playerTag.putString("team", entry.getValue().team.getSerializedName());
            players.add(playerTag);
        }
        tag.put("players", players);
        return tag;
    }
}
