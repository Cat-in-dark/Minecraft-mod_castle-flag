package com.catdark.castleflag.team;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.StringRepresentable;
import javax.annotation.Nullable;

import java.util.Locale;

/**
 * A castle-flag team a player can belong to.
 * <p>
 * Every player starts as {@link #NEUTRAL} (no team). Placing a castle flag moves a
 * neutral player into the first free team ({@link #TEAM_1} before {@link #TEAM_2}),
 * see {@code TeamService}. The serialized name is used both in the flag block state
 * ({@code team=team1} etc.) and in the saved team data file.
 */
public enum FlagTeam implements StringRepresentable {
    NEUTRAL("neutral", ChatFormatting.GRAY, null),
    TEAM_1("team1", ChatFormatting.RED, "cf_team1"),
    TEAM_2("team2", ChatFormatting.BLUE, "cf_team2");

    private final String serializedName;
    private final ChatFormatting color;
    /** Name of the vanilla scoreboard team, or {@code null} for neutral players. */
    @Nullable
    private final String scoreboardName;

    FlagTeam(String serializedName, ChatFormatting color, @Nullable String scoreboardName) {
        this.serializedName = serializedName;
        this.color = color;
        this.scoreboardName = scoreboardName;
    }

    @Override
    public String getSerializedName() {
        return serializedName;
    }

    public ChatFormatting color() {
        return color;
    }

    /** Scoreboard team name, or {@code null} when the player belongs to no team. */
    @Nullable
    public String scoreboardName() {
        return scoreboardName;
    }

    public boolean isNeutral() {
        return this == NEUTRAL;
    }

    /** Colored, translatable display name, e.g. "Team 1" / "Команда 1". */
    public MutableComponent displayName() {
        return Component.translatable("castleflag.team." + serializedName).withStyle(color);
    }

    /**
     * Returns the first team that currently has no members, checking team 1 first.
     * Used when a neutral player places a castle flag.
     *
     * @return the first free team, or {@link #NEUTRAL} if both teams already have members
     */
    public static FlagTeam firstFreeTeam(int team1Members, int team2Members) {
        if (team1Members <= 0) {
            return TEAM_1;
        }
        if (team2Members <= 0) {
            return TEAM_2;
        }
        return NEUTRAL;
    }

    /** Looks up a team by its serialized name ({@code neutral}/{@code team1}/{@code team2}). Unknown values degrade to {@link #NEUTRAL} so corrupted save data cannot crash loading. */
    public static FlagTeam bySerializedName(String name) {
        if (name == null) {
            return NEUTRAL;
        }
        // Switch instead of a values() scan: values() clones the array on every call and
        // this runs per record while loading saves / block entities.
        return switch (name) {
            case "team1" -> TEAM_1;
            case "team2" -> TEAM_2;
            default -> NEUTRAL;
        };
    }

    /**
     * Parses a team argument typed in a command.
     *
     * @return the team, or {@code null} if the argument is not a known team name
     */
    @Nullable
    public static FlagTeam fromCommandArg(@Nullable String arg) {
        if (arg == null) {
            return null;
        }
        return switch (arg.toLowerCase(Locale.ROOT)) {
            case "team1" -> TEAM_1;
            case "team2" -> TEAM_2;
            case "neutral" -> NEUTRAL;
            default -> null;
        };
    }
}
