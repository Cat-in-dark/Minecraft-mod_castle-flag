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

    private final Map<UUID, PlayerRecord> records = new HashMap<>();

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

    /** Runtime flag-area radius override in blocks, or {@code -1} when the config file value applies. Set via {@code /castleflag config flagAreaRadius}. */
    private double flagAreaRadiusOverride = -1.0D;

    /** Runtime enemy block-break slowdown override (0..1), or {@code -1} when the config file value applies. Set via {@code /castleflag config flagAreaSlowdown}. */
    private double flagAreaSlowdownOverride = -1.0D;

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
        if (team.isNeutral()) {
            return 0;
        }
        int count = 0;
        for (PlayerRecord record : records.values()) {
            if (record.team == team) {
                count++;
            }
        }
        return count;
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
        return count(FlagTeam.TEAM_1) + count(FlagTeam.TEAM_2);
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
            if (records.remove(uuid) != null) {
                setDirty();
            }
            return;
        }
        PlayerRecord record = records.get(uuid);
        if (record == null) {
            records.put(uuid, new PlayerRecord(name, team));
        } else {
            record.lastKnownName = name;
            record.team = team;
        }
        setDirty();
    }

    /** Completely removes a player's record (used by the admin offline cleanup command). */
    public boolean remove(UUID uuid) {
        boolean removed = records.remove(uuid) != null;
        if (removed) {
            setDirty();
        }
        return removed;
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

    /** Runtime capture-time override in seconds, or {@code -1} when the config file value applies. */
    public int getCaptureTimeOverride() {
        return captureTimeOverride;
    }

    public void setCaptureTimeOverride(int override) {
        this.captureTimeOverride = override;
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
        if (tag.contains("flagAreaRadiusOverride")) {
            data.flagAreaRadiusOverride = tag.getDouble("flagAreaRadiusOverride");
        }
        if (tag.contains("flagAreaSlowdownOverride")) {
            data.flagAreaSlowdownOverride = tag.getDouble("flagAreaSlowdownOverride");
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
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag) {
        tag.putInt("version", FORMAT_VERSION);
        tag.putInt("distanceOverride", distanceOverride);
        tag.putDouble("captureRadiusOverride", captureRadiusOverride);
        tag.putDouble("captureVerticalRadiusOverride", captureVerticalRadiusOverride);
        tag.putInt("captureTimeOverride", captureTimeOverride);
        tag.putDouble("flagAreaRadiusOverride", flagAreaRadiusOverride);
        tag.putDouble("flagAreaSlowdownOverride", flagAreaSlowdownOverride);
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
