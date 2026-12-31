package com.catdark.castleflag.command;

import com.catdark.castleflag.CastleFlagMod;
import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.block.CastleFlagBlockEntity;
import com.catdark.castleflag.config.CastleFlagConfig;
import com.catdark.castleflag.network.ModNetwork;
import com.catdark.castleflag.team.FlagTeam;
import com.catdark.castleflag.team.GenerationCatalog;
import com.catdark.castleflag.team.TeamData;
import com.catdark.castleflag.team.TeamService;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The {@code /castleflag} command tree.
 * <pre>
 * /castleflag                                    own team (players) / usage hint (console)
 * /castleflag list                               debug: who belongs to which team (incl. offline players)
 * /castleflag flags                              (permission 2) debug: dump the flag registry (tier/parent/children/block status)
 * /castleflag gen [info]                         (permission 2) debug: generation state of the aimed flag
 * /castleflag gen speed|quantity|capacity|quality (permission 2) debug: set one generation upgrade level on the aimed flag
 * /castleflag gen max|reset|unlockall|fill       (permission 2) debug: max all upgrades / wipe generation / unlock all resources / fill storage with coal
 * /castleflag info [player]                      team of a player + team sizes
 * /castleflag assign &lt;player&gt; &lt;team1|team2|neutral&gt;   (permission 2) force-set a team, bypassing "first free"
 * /castleflag clear &lt;player&gt;                        (permission 2) back to neutral
 * /castleflag clearOffline &lt;name&gt;                   (permission 2) drop a stored record by username (offline-mode name changes)
 * /castleflag config maxDistance                   show effective limit, its source and the centre
 * /castleflag config maxDistance &lt;value&gt;           (permission 2) set limit now (0 = unlimited), stored in world data
 * /castleflag config maxDistance reset             (permission 2) remove the override, config file value applies again
 * </pre>
 */
@Mod.EventBusSubscriber(modid = CastleFlagMod.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class CastleFlagCommands {

    private CastleFlagCommands() {
    }

    @SubscribeEvent
    public static void register(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("castleflag")
                .executes(context -> root(context.getSource()))
                .then(Commands.literal("list")
                        .executes(context -> list(context.getSource())))
                .then(Commands.literal("flags")
                        .requires(source -> source.hasPermission(2))
                        .executes(context -> flags(context.getSource())))
                .then(Commands.literal("gen")
                        .requires(source -> source.hasPermission(2))
                        .executes(context -> genInfo(context.getSource()))
                        .then(Commands.literal("info")
                                .executes(context -> genInfo(context.getSource())))
                        .then(genLevelCommand("speed", GenerationCatalog.Upgrade.SPEED, 10))
                        .then(genLevelCommand("quantity", GenerationCatalog.Upgrade.QUANTITY, 10))
                        .then(genLevelCommand("capacity", GenerationCatalog.Upgrade.CAPACITY, 10))
                        .then(genLevelCommand("quality", GenerationCatalog.Upgrade.QUALITY, 2))
                        .then(Commands.literal("max")
                                .executes(context -> genMax(context.getSource())))
                        .then(Commands.literal("reset")
                                .executes(context -> genReset(context.getSource())))
                        .then(Commands.literal("unlockall")
                                .executes(context -> genUnlockAll(context.getSource())))
                        .then(Commands.literal("fill")
                                .executes(context -> genFill(context.getSource()))))
                .then(Commands.literal("info")
                        .executes(context -> info(context.getSource(), context.getSource().getPlayerOrException()))
                        .then(Commands.argument("player", EntityArgument.player())
                                .executes(context -> info(context.getSource(), EntityArgument.getPlayer(context, "player")))))
                .then(Commands.literal("assign")
                        .requires(source -> source.hasPermission(2))
                        .then(Commands.argument("player", EntityArgument.player())
                                .then(Commands.argument("team", StringArgumentType.string())
                                        .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                                new String[]{"team1", "team2", "neutral"}, builder))
                                        .executes(context -> assign(context.getSource(),
                                                EntityArgument.getPlayer(context, "player"),
                                                StringArgumentType.getString(context, "team"))))))
                .then(Commands.literal("clear")
                        .requires(source -> source.hasPermission(2))
                        .then(Commands.argument("player", EntityArgument.player())
                                .executes(context -> clear(context.getSource(),
                                        EntityArgument.getPlayer(context, "player")))))
                .then(Commands.literal("clearOffline")
                        .requires(source -> source.hasPermission(2))
                        .then(Commands.argument("name", StringArgumentType.string())
                                .executes(context -> clearOffline(context.getSource(),
                                        StringArgumentType.getString(context, "name")))))
                .then(Commands.literal("config")
                        .executes(context -> showConfigSummary(context.getSource()))
                        .then(Commands.literal("maxDistance")
                                .executes(context -> showMaxDistance(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetMaxDistance(context.getSource())))
                                .then(Commands.argument("distance", IntegerArgumentType.integer(0, 1_000_000))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setMaxDistance(context.getSource(),
                                                IntegerArgumentType.getInteger(context, "distance")))))
                        .then(Commands.literal("center")
                                .executes(context -> showCenter(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetCenter(context.getSource())))
                                .then(Commands.argument("x", IntegerArgumentType.integer(-30_000_000, 30_000_000))
                                        .requires(source -> source.hasPermission(2))
                                        .then(Commands.argument("z", IntegerArgumentType.integer(-30_000_000, 30_000_000))
                                                .executes(context -> setCenter(context.getSource(),
                                                        IntegerArgumentType.getInteger(context, "x"),
                                                        IntegerArgumentType.getInteger(context, "z"))))))
                        .then(Commands.literal("captureRadius")
                                .executes(context -> showCaptureRadius(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetCaptureRadius(context.getSource())))
                                .then(Commands.argument("radius", DoubleArgumentType.doubleArg(0.5D, 64.0D))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setCaptureRadius(context.getSource(),
                                                DoubleArgumentType.getDouble(context, "radius")))))
                        .then(Commands.literal("captureTime")
                                .executes(context -> showCaptureTime(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetCaptureTime(context.getSource())))
                                .then(Commands.argument("seconds", IntegerArgumentType.integer(1, 3600))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setCaptureTime(context.getSource(),
                                                IntegerArgumentType.getInteger(context, "seconds")))))
                        .then(Commands.literal("transferTime")
                                .executes(context -> showTransferTime(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetTransferTime(context.getSource())))
                                .then(Commands.argument("seconds", IntegerArgumentType.integer(0, 3600))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setTransferTime(context.getSource(),
                                                IntegerArgumentType.getInteger(context, "seconds")))))
                        .then(Commands.literal("captureHeight")
                                .executes(context -> showCaptureHeight(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetCaptureHeight(context.getSource())))
                                .then(Commands.argument("height", DoubleArgumentType.doubleArg(0.5D, 64.0D))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setCaptureHeight(context.getSource(),
                                                DoubleArgumentType.getDouble(context, "height")))))
                        .then(Commands.literal("tierMinRadius")
                                .executes(context -> showTierMinRadius(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetTierMinRadius(context.getSource())))
                                .then(Commands.argument("minRadius", DoubleArgumentType.doubleArg(0.5D, 10000.0D))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setTierMinRadius(context.getSource(),
                                                DoubleArgumentType.getDouble(context, "minRadius")))))
                        .then(Commands.literal("tierMaxRadius")
                                .executes(context -> showTierMaxRadius(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetTierMaxRadius(context.getSource())))
                                .then(Commands.argument("maxRadius", DoubleArgumentType.doubleArg(0.5D, 10000.0D))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setTierMaxRadius(context.getSource(),
                                                DoubleArgumentType.getDouble(context, "maxRadius")))))
                        .then(Commands.literal("flagAreaRadius")
                                .executes(context -> showFlagAreaRadius(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetFlagAreaRadius(context.getSource())))
                                .then(Commands.argument("radius", DoubleArgumentType.doubleArg(0.5D, 1000.0D))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setFlagAreaRadius(context.getSource(),
                                                DoubleArgumentType.getDouble(context, "radius")))))
                        .then(Commands.literal("flagAreaSlowdown")
                                .executes(context -> showFlagAreaSlowdown(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetFlagAreaSlowdown(context.getSource())))
                                .then(Commands.argument("slowdown", DoubleArgumentType.doubleArg(0.0D, 1.0D))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setFlagAreaSlowdown(context.getSource(),
                                                DoubleArgumentType.getDouble(context, "slowdown")))))
                        .then(Commands.literal("warRange")
                                .executes(context -> showWarRange(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetWarRange(context.getSource())))
                                .then(Commands.argument("range", DoubleArgumentType.doubleArg(0.5D, 100000.0D))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setWarRange(context.getSource(),
                                                DoubleArgumentType.getDouble(context, "range")))))
                        .then(Commands.literal("warTolerance")
                                .executes(context -> showWarTolerance(context.getSource()))
                                .then(Commands.literal("reset")
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> resetWarTolerance(context.getSource())))
                                .then(Commands.argument("tolerance", DoubleArgumentType.doubleArg(0.0D, 100000.0D))
                                        .requires(source -> source.hasPermission(2))
                                        .executes(context -> setWarTolerance(context.getSource(),
                                                DoubleArgumentType.getDouble(context, "tolerance")))))));
    }

    // ------------------------------------------------------------------ feedback helpers

    private static void send(CommandSourceStack source, Component message, boolean logToConsole) {
        source.sendSuccess(() -> message, logToConsole);
    }

    private static String playerName(ServerPlayer player) {
        return player.getGameProfile().getName();
    }

    private static String knownName(TeamData data, UUID uuid) {
        String name = data.lastKnownName(uuid);
        return name != null ? name : "?";
    }

    private static Component memberLine(MinecraftServer server, TeamData data, UUID uuid) {
        boolean online = server.getPlayerList().getPlayer(uuid) != null;
        Component status = online
                ? Component.translatable("commands.castleflag.list.online")
                : Component.translatable("commands.castleflag.list.offline");
        return Component.translatable("commands.castleflag.list.member",
                knownName(data, uuid), status, uuid.toString());
    }

    private static int countOnlineNeutrals(MinecraftServer server, TeamData data) {
        int count = 0;
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            if (data.getTeam(online.getUUID()).isNeutral()) {
                count++;
            }
        }
        return count;
    }

    // ------------------------------------------------------------------ /castleflag

    private static int root(CommandSourceStack source) throws CommandSyntaxException {
        if (source.getEntity() instanceof ServerPlayer player) {
            return info(source, player);
        }
        send(source, Component.translatable("commands.castleflag.root.hint"), true);
        return 1;
    }

    // ------------------------------------------------------------------ list / info

    private static int list(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        TeamData data = TeamService.getData(server);

        send(source, Component.translatable("commands.castleflag.list.header")
                .withStyle(ChatFormatting.GOLD), false);

        for (FlagTeam team : new FlagTeam[]{FlagTeam.TEAM_1, FlagTeam.TEAM_2}) {
            List<UUID> members = data.memberIds(team);
            send(source, Component.translatable("commands.castleflag.list.team_header",
                    team.displayName(), members.size()), false);
            if (members.isEmpty()) {
                send(source, Component.translatable("commands.castleflag.list.empty")
                        .withStyle(ChatFormatting.GRAY), false);
            } else {
                for (UUID uuid : members) {
                    send(source, memberLine(server, data, uuid), false);
                }
            }
        }

        // Neutral players who never logged in while the mod was running cannot be listed from storage,
        // so this section is honestly limited to "currently online and without a team".
        send(source, Component.translatable("commands.castleflag.list.neutral_header",
                countOnlineNeutrals(server, data)), false);
        boolean anyNeutralOnline = false;
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            if (data.getTeam(online.getUUID()).isNeutral()) {
                anyNeutralOnline = true;
                send(source, memberLine(server, data, online.getUUID()), false);
            }
        }
        if (!anyNeutralOnline) {
            send(source, Component.translatable("commands.castleflag.list.empty")
                    .withStyle(ChatFormatting.GRAY), false);
        }
        return 1;
    }

    /** Debug dump of the flag registry: every record with tier, holder/owner, parent, child count and block status. */
    private static int flags(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        TeamData data = TeamService.getData(server);
        List<TeamData.FlagRecord> flags = data.flags();

        send(source, Component.literal("Castle flag registry: " + flags.size() + " record(s)")
                .withStyle(ChatFormatting.GOLD), false);
        int index = 0;
        for (TeamData.FlagRecord flag : flags) {
            index++;
            send(source, Component.literal("#" + index
                    + " tier=" + flag.tier()
                    + " team=" + flag.team()
                    + " owner=" + flag.ownerTeam()
                    + " pos=" + flag.x() + "," + flag.y() + "," + flag.z()
                    + " dim=" + flag.dimension()
                    + " parent=" + (flag.parentKey() == null ? "-" : flag.parentKey())
                    + " children=" + TeamService.childCount(data, flag.key())
                    + " sealed=" + flag.sealed()
                    + " martial=" + flag.martialLaw()
                    + " block=" + TeamService.flagBlockStatus(flag, server)).withStyle(ChatFormatting.GRAY), false);
        }
        return flags.size();
    }

    private static int info(CommandSourceStack source, ServerPlayer target) {
        MinecraftServer server = source.getServer();
        TeamData data = TeamService.getData(server);
        FlagTeam team = data.getTeam(target.getUUID());

        MutableComponent teamLine = Component.translatable("commands.castleflag.info.player",
                playerName(target), team.displayName());
        send(source, teamLine, false);
        send(source, Component.translatable("commands.castleflag.info.counts",
                data.count(FlagTeam.TEAM_1), data.count(FlagTeam.TEAM_2),
                countOnlineNeutrals(server, data)), false);
        return 1;
    }

    // ------------------------------------------------------------------ assign / clear (admin)

    private static int assign(CommandSourceStack source, ServerPlayer target, String teamArg) {
        FlagTeam team = FlagTeam.fromCommandArg(teamArg);
        if (team == null) {
            source.sendFailure(Component.translatable("commands.castleflag.assign.invalid_team", teamArg)
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        MinecraftServer server = source.getServer();
        TeamService.assign(server, target.getUUID(), playerName(target), team);
        send(source, Component.translatable("commands.castleflag.assign.success",
                playerName(target), team.displayName()), true);
        target.sendSystemMessage(Component.translatable("commands.castleflag.assign.target", team.displayName())
                .withStyle(team.color()));
        return 1;
    }

    private static int clear(CommandSourceStack source, ServerPlayer target) {
        MinecraftServer server = source.getServer();
        TeamData data = TeamService.getData(server);
        FlagTeam previous = data.getTeam(target.getUUID());
        if (previous.isNeutral()) {
            send(source, Component.translatable("commands.castleflag.clear.already_neutral",
                    playerName(target)), true);
            return 0;
        }
        TeamService.clear(server, target.getUUID(), playerName(target));
        send(source, Component.translatable("commands.castleflag.clear.success",
                playerName(target), previous.displayName()), true);
        target.sendSystemMessage(Component.translatable("commands.castleflag.clear.target")
                .withStyle(ChatFormatting.GRAY));
        return 1;
    }

    /**
     * Removes a stored record by username. This exists for offline-mode servers:
     * there a player's UUID is derived from the username, so after a name change the old
     * record would keep occupying a team slot forever unless an operator removes it.
     */
    private static int clearOffline(CommandSourceStack source, String nameArg) {
        MinecraftServer server = source.getServer();
        TeamData data = TeamService.getData(server);
        Optional<UUID> found = data.findByName(nameArg);
        if (found.isEmpty()) {
            source.sendFailure(Component.translatable("commands.castleflag.clear_offline.not_found", nameArg)
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        UUID uuid = found.get();
        FlagTeam previous = data.getTeam(uuid);
        String knownName = knownName(data, uuid);
        TeamService.clear(server, uuid, knownName);
        send(source, Component.translatable("commands.castleflag.clear_offline.success",
                knownName, previous.displayName()), true);
        return 1;
    }

    // ------------------------------------------------------------------ config maxDistance

    private static int showMaxDistance(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        TeamData data = TeamService.getData(server);
        int override = data.getDistanceOverride();
        int configValue = CastleFlagConfig.maxDistanceFromOrigin();
        int effective = TeamService.effectiveMaxDistance(data);

        send(source, Component.translatable("commands.castleflag.config.effective",
                TeamService.describeLimit(effective)), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                TeamService.describeLimit(configValue)), true);
        send(source, Component.translatable("commands.castleflag.config.center",
                TeamService.effectiveCenterX(data), TeamService.effectiveCenterZ(data)), true);
        if (source.getEntity() instanceof ServerPlayer player) {
            int distance = (int) Math.floor(TeamService.horizontalDistance(player.blockPosition(), data));
            send(source, Component.translatable("commands.castleflag.config.your_distance", distance), true);
        }
        return 1;
    }

    private static int setMaxDistance(CommandSourceStack source, int distance) {
        TeamData data = TeamService.getData(source.getServer());
        data.setDistanceOverride(distance);
        ModNetwork.requestSync(); // the client "wild lands" visuals follow the new limit
        send(source, Component.translatable("commands.castleflag.config.set_success",
                TeamService.describeLimit(distance)), true);
        return 1;
    }

    private static int resetMaxDistance(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setDistanceOverride(-1);
        ModNetwork.requestSync(); // the client "wild lands" visuals follow the new limit
        send(source, Component.translatable("commands.castleflag.config.reset_success",
                TeamService.describeLimit(CastleFlagConfig.maxDistanceFromOrigin())), true);
        return 1;
    }

    // ------------------------------------------------------------------ config placement centre

    private static int showCenter(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        send(source, Component.translatable("commands.castleflag.config.center.effective",
                TeamService.effectiveCenterX(data), TeamService.effectiveCenterZ(data)), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                data.hasCenterOverride()
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.center.config_value",
                CastleFlagConfig.centerX(), CastleFlagConfig.centerZ()), true);
        return 1;
    }

    private static int setCenter(CommandSourceStack source, int x, int z) {
        TeamData data = TeamService.getData(source.getServer());
        data.setCenterOverride(x, z);
        ModNetwork.requestSync(); // the client "wild lands" wall follows the new centre
        send(source, Component.translatable("commands.castleflag.config.center.set_success", x, z), true);
        return 1;
    }

    private static int resetCenter(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.clearCenterOverride();
        ModNetwork.requestSync(); // the client "wild lands" wall follows the centre again
        send(source, Component.translatable("commands.castleflag.config.center.reset_success",
                CastleFlagConfig.centerX(), CastleFlagConfig.centerZ()), true);
        return 1;
    }

    // ------------------------------------------------------------------ config capture radius / time

    private static int showConfigSummary(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        send(source, Component.translatable("commands.castleflag.config.effective",
                TeamService.describeLimit(TeamService.effectiveMaxDistance(data))), true);
        send(source, Component.translatable("commands.castleflag.config.center.effective",
                TeamService.effectiveCenterX(data), TeamService.effectiveCenterZ(data)), true);
        send(source, Component.translatable("commands.castleflag.config.capture_radius.effective",
                TeamService.describeCaptureRadius(TeamService.effectiveCaptureRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.capture_height.effective",
                TeamService.describeCaptureRadius(TeamService.effectiveCaptureVerticalRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.capture_time.effective",
                Component.literal(Integer.toString(TeamService.effectiveCaptureTimeSeconds(data)))), true);
        send(source, Component.translatable("commands.castleflag.config.transfer_time.effective",
                Component.literal(Integer.toString(TeamService.effectiveTransferTimeSeconds(data)))), true);
        send(source, Component.translatable("commands.castleflag.config.tier_min_radius.effective",
                TeamService.describeDouble(TeamService.effectiveTierMinRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.tier_max_radius.effective",
                TeamService.describeDouble(TeamService.effectiveTierMaxRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.flag_area_radius.effective",
                TeamService.describeDouble(TeamService.effectiveFlagAreaRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.flag_area_slowdown.effective",
                TeamService.describeDouble(TeamService.effectiveFlagAreaBlockBreakSlowdown(data))), true);
        send(source, Component.translatable("commands.castleflag.config.war_range.effective",
                TeamService.describeDouble(TeamService.effectiveMartialLawRange(data))), true);
        send(source, Component.translatable("commands.castleflag.config.war_tolerance.effective",
                TeamService.describeDouble(TeamService.effectiveMartialLawTolerance(data))), true);
        return 1;
    }

    private static int showCaptureRadius(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        double override = data.getCaptureRadiusOverride();
        send(source, Component.translatable("commands.castleflag.config.capture_radius.effective",
                TeamService.describeCaptureRadius(TeamService.effectiveCaptureRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                TeamService.describeCaptureRadius(CastleFlagConfig.captureRadius())), true);
        return 1;
    }

    private static int setCaptureRadius(CommandSourceStack source, double radius) {
        TeamData data = TeamService.getData(source.getServer());
        data.setCaptureRadiusOverride(radius);
        ModNetwork.requestSync(); // the always-visible capture rings follow the new radius
        send(source, Component.translatable("commands.castleflag.config.capture_radius.set_success",
                TeamService.describeCaptureRadius(radius)), true);
        return 1;
    }

    private static int resetCaptureRadius(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setCaptureRadiusOverride(-1.0D);
        ModNetwork.requestSync(); // the always-visible capture rings follow the new radius
        send(source, Component.translatable("commands.castleflag.config.capture_radius.reset_success",
                TeamService.describeCaptureRadius(CastleFlagConfig.captureRadius())), true);
        return 1;
    }

    private static int showCaptureHeight(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        double override = data.getCaptureVerticalRadiusOverride();
        send(source, Component.translatable("commands.castleflag.config.capture_height.effective",
                TeamService.describeCaptureRadius(TeamService.effectiveCaptureVerticalRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                TeamService.describeCaptureRadius(CastleFlagConfig.captureVerticalRadius())), true);
        return 1;
    }

    private static int setCaptureHeight(CommandSourceStack source, double height) {
        TeamData data = TeamService.getData(source.getServer());
        data.setCaptureVerticalRadiusOverride(height);
        send(source, Component.translatable("commands.castleflag.config.capture_height.set_success",
                TeamService.describeCaptureRadius(height)), true);
        return 1;
    }

    private static int resetCaptureHeight(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setCaptureVerticalRadiusOverride(-1.0D);
        send(source, Component.translatable("commands.castleflag.config.capture_height.reset_success",
                TeamService.describeCaptureRadius(CastleFlagConfig.captureVerticalRadius())), true);
        return 1;
    }

    // ------------------------------------------------------------------ config flag tiers

    private static int showTierMinRadius(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        double override = data.getTierMinRadiusOverride();
        send(source, Component.translatable("commands.castleflag.config.tier_min_radius.effective",
                TeamService.describeDouble(TeamService.effectiveTierMinRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                TeamService.describeDouble(CastleFlagConfig.tierMinChildRadius())), true);
        return 1;
    }

    private static int setTierMinRadius(CommandSourceStack source, double radius) {
        TeamData data = TeamService.getData(source.getServer());
        data.setTierMinRadiusOverride(radius);
        send(source, Component.translatable("commands.castleflag.config.tier_min_radius.set_success",
                TeamService.describeDouble(radius)), true);
        return 1;
    }

    private static int resetTierMinRadius(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setTierMinRadiusOverride(-1.0D);
        send(source, Component.translatable("commands.castleflag.config.tier_min_radius.reset_success",
                TeamService.describeDouble(CastleFlagConfig.tierMinChildRadius())), true);
        return 1;
    }

    private static int showTierMaxRadius(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        double override = data.getTierMaxRadiusOverride();
        send(source, Component.translatable("commands.castleflag.config.tier_max_radius.effective",
                TeamService.describeDouble(TeamService.effectiveTierMaxRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                TeamService.describeDouble(CastleFlagConfig.tierMaxChildRadius())), true);
        return 1;
    }

    private static int setTierMaxRadius(CommandSourceStack source, double radius) {
        TeamData data = TeamService.getData(source.getServer());
        data.setTierMaxRadiusOverride(radius);
        send(source, Component.translatable("commands.castleflag.config.tier_max_radius.set_success",
                TeamService.describeDouble(radius)), true);
        return 1;
    }

    private static int resetTierMaxRadius(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setTierMaxRadiusOverride(-1.0D);
        send(source, Component.translatable("commands.castleflag.config.tier_max_radius.reset_success",
                TeamService.describeDouble(CastleFlagConfig.tierMaxChildRadius())), true);
        return 1;
    }

    private static int showCaptureTime(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        int override = data.getCaptureTimeOverride();
        send(source, Component.translatable("commands.castleflag.config.capture_time.effective",
                Component.literal(Integer.toString(TeamService.effectiveCaptureTimeSeconds(data)))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                Component.literal(Integer.toString(CastleFlagConfig.captureTimeSeconds()))), true);
        return 1;
    }

    private static int setCaptureTime(CommandSourceStack source, int seconds) {
        TeamData data = TeamService.getData(source.getServer());
        data.setCaptureTimeOverride(seconds);
        send(source, Component.translatable("commands.castleflag.config.capture_time.set_success",
                Component.literal(Integer.toString(seconds))), true);
        return 1;
    }

    private static int resetCaptureTime(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setCaptureTimeOverride(-1);
        send(source, Component.translatable("commands.castleflag.config.capture_time.reset_success",
                Component.literal(Integer.toString(CastleFlagConfig.captureTimeSeconds()))), true);
        return 1;
    }

    private static int showTransferTime(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        int override = data.getTransferTimeOverride();
        send(source, Component.translatable("commands.castleflag.config.transfer_time.effective",
                Component.literal(Integer.toString(TeamService.effectiveTransferTimeSeconds(data)))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                Component.literal(Integer.toString(CastleFlagConfig.transferTimeSeconds()))), true);
        return 1;
    }

    private static int setTransferTime(CommandSourceStack source, int seconds) {
        TeamData data = TeamService.getData(source.getServer());
        data.setTransferTimeOverride(seconds);
        send(source, Component.translatable("commands.castleflag.config.transfer_time.set_success",
                Component.literal(Integer.toString(seconds))), true);
        return 1;
    }

    private static int resetTransferTime(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setTransferTimeOverride(-1);
        send(source, Component.translatable("commands.castleflag.config.transfer_time.reset_success",
                Component.literal(Integer.toString(CastleFlagConfig.transferTimeSeconds()))), true);
        return 1;
    }

    // ------------------------------------------------------------------ config flag territory

    private static int showFlagAreaRadius(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        double override = data.getFlagAreaRadiusOverride();
        send(source, Component.translatable("commands.castleflag.config.flag_area_radius.effective",
                TeamService.describeDouble(TeamService.effectiveFlagAreaRadius(data))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                TeamService.describeDouble(CastleFlagConfig.flagAreaRadius())), true);
        return 1;
    }

    private static int setFlagAreaRadius(CommandSourceStack source, double radius) {
        TeamData data = TeamService.getData(source.getServer());
        data.setFlagAreaRadiusOverride(radius);
        ModNetwork.requestSync();
        send(source, Component.translatable("commands.castleflag.config.flag_area_radius.set_success",
                TeamService.describeDouble(radius)), true);
        return 1;
    }

    private static int resetFlagAreaRadius(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setFlagAreaRadiusOverride(-1.0D);
        ModNetwork.requestSync();
        send(source, Component.translatable("commands.castleflag.config.flag_area_radius.reset_success",
                TeamService.describeDouble(CastleFlagConfig.flagAreaRadius())), true);
        return 1;
    }

    private static int showFlagAreaSlowdown(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        double override = data.getFlagAreaSlowdownOverride();
        send(source, Component.translatable("commands.castleflag.config.flag_area_slowdown.effective",
                TeamService.describeDouble(TeamService.effectiveFlagAreaBlockBreakSlowdown(data))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                TeamService.describeDouble(CastleFlagConfig.flagAreaBlockBreakSlowdown())), true);
        return 1;
    }

    private static int setFlagAreaSlowdown(CommandSourceStack source, double slowdown) {
        TeamData data = TeamService.getData(source.getServer());
        data.setFlagAreaSlowdownOverride(slowdown);
        ModNetwork.requestSync();
        send(source, Component.translatable("commands.castleflag.config.flag_area_slowdown.set_success",
                TeamService.describeDouble(slowdown)), true);
        return 1;
    }

    private static int resetFlagAreaSlowdown(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setFlagAreaSlowdownOverride(-1.0D);
        ModNetwork.requestSync();
        send(source, Component.translatable("commands.castleflag.config.flag_area_slowdown.reset_success",
                TeamService.describeDouble(CastleFlagConfig.flagAreaBlockBreakSlowdown())), true);
        return 1;
    }

    // ------------------------------------------------------------------ martial law (goat horn)

    private static int showWarRange(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        double override = data.getMartialLawRangeOverride();
        send(source, Component.translatable("commands.castleflag.config.war_range.effective",
                TeamService.describeDouble(TeamService.effectiveMartialLawRange(data))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                TeamService.describeDouble(CastleFlagConfig.martialLawRange())), true);
        return 1;
    }

    private static int setWarRange(CommandSourceStack source, double range) {
        TeamData data = TeamService.getData(source.getServer());
        data.setMartialLawRangeOverride(range);
        send(source, Component.translatable("commands.castleflag.config.war_range.set_success",
                TeamService.describeDouble(range)), true);
        return 1;
    }

    private static int resetWarRange(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setMartialLawRangeOverride(-1.0D);
        send(source, Component.translatable("commands.castleflag.config.war_range.reset_success",
                TeamService.describeDouble(CastleFlagConfig.martialLawRange())), true);
        return 1;
    }

    private static int showWarTolerance(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        double override = data.getMartialLawToleranceOverride();
        send(source, Component.translatable("commands.castleflag.config.war_tolerance.effective",
                TeamService.describeDouble(TeamService.effectiveMartialLawTolerance(data))), true);
        send(source, Component.translatable("commands.castleflag.config.source",
                override >= 0
                        ? Component.translatable("commands.castleflag.config.source_command")
                        : Component.translatable("commands.castleflag.config.source_config")), true);
        send(source, Component.translatable("commands.castleflag.config.config_value",
                TeamService.describeDouble(CastleFlagConfig.martialLawTolerance())), true);
        return 1;
    }

    private static int setWarTolerance(CommandSourceStack source, double tolerance) {
        TeamData data = TeamService.getData(source.getServer());
        data.setMartialLawToleranceOverride(tolerance);
        send(source, Component.translatable("commands.castleflag.config.war_tolerance.set_success",
                TeamService.describeDouble(tolerance)), true);
        return 1;
    }

    private static int resetWarTolerance(CommandSourceStack source) {
        TeamData data = TeamService.getData(source.getServer());
        data.setMartialLawToleranceOverride(-1.0D);
        send(source, Component.translatable("commands.castleflag.config.war_tolerance.reset_success",
                TeamService.describeDouble(CastleFlagConfig.martialLawTolerance())), true);
        return 1;
    }

    // ------------------------------------------------------------------ generation admin (debug)

    /**
     * The flag under the player's crosshair (either half), for the debug commands below.
     * Aiming range is generous because these exist to speed up upgrade testing.
     */
    private static CastleFlagBlockEntity aimedFlagBe(ServerPlayer player) {
        HitResult hit = player.pick(64.0D, 1.0F, false);
        if (hit instanceof BlockHitResult blockHit) {
            BlockPos pos = blockHit.getBlockPos();
            BlockState state = player.level().getBlockState(pos);
            if (state.getBlock() instanceof CastleFlagBlock) {
                BlockPos lower = state.getValue(CastleFlagBlock.HALF) == DoubleBlockHalf.UPPER
                        ? pos.below() : pos;
                if (player.level().getBlockEntity(lower) instanceof CastleFlagBlockEntity flagBe) {
                    return flagBe;
                }
            }
        }
        return null;
    }

    /** The aimed flag, with a failure message when the player is not aiming at one. */
    private static CastleFlagBlockEntity requireAimedFlag(CommandSourceStack source) throws CommandSyntaxException {
        CastleFlagBlockEntity flagBe = aimedFlagBe(source.getPlayerOrException());
        if (flagBe == null) {
            source.sendFailure(Component.translatable("commands.castleflag.gen.no_flag")
                    .withStyle(ChatFormatting.RED));
        }
        return flagBe;
    }

    /** {@code /castleflag gen <speed|quantity|capacity|quality> <level>} builder (shared by the four tracks). */
    private static LiteralArgumentBuilder<CommandSourceStack> genLevelCommand(
            String name, GenerationCatalog.Upgrade upgrade, int maxLevel) {
        return Commands.literal(name)
                .then(Commands.argument("level", IntegerArgumentType.integer(0, maxLevel))
                        .executes(context -> genSetLevel(context.getSource(), upgrade,
                                IntegerArgumentType.getInteger(context, "level"))));
    }

    private static int genSetLevel(CommandSourceStack source, GenerationCatalog.Upgrade upgrade, int level)
            throws CommandSyntaxException {
        CastleFlagBlockEntity flagBe = requireAimedFlag(source);
        if (flagBe == null) {
            return 0;
        }
        flagBe.ensureGenerationInitialized(source.getLevel().getRandom());
        flagBe.setGenerationLevelAdmin(upgrade, level);
        send(source, Component.translatable("commands.castleflag.gen.level_set", upgrade.key(), level), true);
        return 1;
    }

    private static int genMax(CommandSourceStack source) throws CommandSyntaxException {
        CastleFlagBlockEntity flagBe = requireAimedFlag(source);
        if (flagBe == null) {
            return 0;
        }
        flagBe.ensureGenerationInitialized(source.getLevel().getRandom());
        for (GenerationCatalog.Upgrade upgrade : GenerationCatalog.Upgrade.values()) {
            flagBe.setGenerationLevelAdmin(upgrade, upgrade.maxLevel());
        }
        send(source, Component.translatable("commands.castleflag.gen.maxed"), true);
        return 1;
    }

    private static int genReset(CommandSourceStack source) throws CommandSyntaxException {
        CastleFlagBlockEntity flagBe = requireAimedFlag(source);
        if (flagBe == null) {
            return 0;
        }
        flagBe.resetGenerationAdmin(source.getLevel().getRandom());
        send(source, Component.translatable("commands.castleflag.gen.reset"), true);
        return 1;
    }

    private static int genUnlockAll(CommandSourceStack source) throws CommandSyntaxException {
        CastleFlagBlockEntity flagBe = requireAimedFlag(source);
        if (flagBe == null) {
            return 0;
        }
        flagBe.ensureGenerationInitialized(source.getLevel().getRandom());
        flagBe.unlockAllGenerationAdmin();
        send(source, Component.translatable("commands.castleflag.gen.unlocked_all"), true);
        return 1;
    }

    private static int genFill(CommandSourceStack source) throws CommandSyntaxException {
        CastleFlagBlockEntity flagBe = requireAimedFlag(source);
        if (flagBe == null) {
            return 0;
        }
        flagBe.fillGenerationStorageAdmin(source.getLevel().getRandom());
        send(source, Component.translatable("commands.castleflag.gen.filled"), true);
        return 1;
    }

    private static int genInfo(CommandSourceStack source) throws CommandSyntaxException {
        CastleFlagBlockEntity flagBe = requireAimedFlag(source);
        if (flagBe == null) {
            return 0;
        }
        flagBe.ensureGenerationInitialized(source.getLevel().getRandom());
        send(source, Component.translatable("commands.castleflag.gen.info_header")
                .withStyle(ChatFormatting.GOLD), false);
        send(source, Component.literal(flagBe.generationDebugSummary()).withStyle(ChatFormatting.GRAY), false);
        return 1;
    }
}
