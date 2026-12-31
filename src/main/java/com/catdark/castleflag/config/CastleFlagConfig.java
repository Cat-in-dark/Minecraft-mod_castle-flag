package com.catdark.castleflag.config;

import net.minecraftforge.common.ForgeConfigSpec;

import java.util.List;

/**
 * Server-side configuration ({@code <world>/serverconfig/castleflag-server.toml}).
 * <p>
 * Only read on the (logical) server: flag placement rules are enforced server-side,
 * so these values are never queried from client code.
 */
public final class CastleFlagConfig {
    private static final ForgeConfigSpec.Builder BUILDER = new ForgeConfigSpec.Builder();

    public static final ForgeConfigSpec.IntValue MAX_FLAG_PLACEMENT_DISTANCE = BUILDER
            .comment("Maximum horizontal distance (in blocks) from the flag placement center",
                    "where a castle flag may be placed. Measured on the X/Z plane from the center below.",
                    "The limit applies to every flag, founding tier 1 included; beyond it is the wild lands.",
                    "0 = unlimited. Can also be changed at runtime with:",
                    "/castleflag config maxDistance <value>  (command value wins over this file)",
                    "/castleflag config maxDistance reset    (fall back to this file)")
            .defineInRange("flagPlacement.maxDistanceFromOrigin", 20000, 0, 1_000_000);

    public static final ForgeConfigSpec.IntValue PLACEMENT_CENTER_X = BUILDER
            .comment("X coordinate of the flag placement center. 0 is the world origin, as requested.",
                    "Both coordinates together can also be changed at runtime with:",
                    "/castleflag config center <x> <z>  (command value wins over this file)",
                    "/castleflag config center reset      (fall back to this file)")
            .defineInRange("flagPlacement.centerX", 0, -30_000_000, 30_000_000);

    public static final ForgeConfigSpec.IntValue PLACEMENT_CENTER_Z = BUILDER
            .comment("Z coordinate of the flag placement center. 0 is the world origin, as requested.")
            .defineInRange("flagPlacement.centerZ", 0, -30_000_000, 30_000_000);

    public static final ForgeConfigSpec.BooleanValue ALLOW_OPERATORS_BYPASS_DISTANCE = BUILDER
            .comment("If true, operators (permission level 2 and up) may place castle flags",
                    "beyond the distance limit. Default false: the limit applies to everyone.")
            .define("flagPlacement.allowOperatorsBypassDistanceLimit", false);

    public static final ForgeConfigSpec.BooleanValue BROADCAST_TEAM_ASSIGNMENT = BUILDER
            .comment("Broadcast a chat message to all online players when a player joins a team by placing a castle flag.")
            .define("broadcastTeamAssignment", true);

    public static final ForgeConfigSpec.DoubleValue CAPTURE_RADIUS = BUILDER
            .comment("Horizontal radius (in blocks) of a flag's capture zone, measured from the flag block center on the X/Z plane.",
                    "An opposing team's player inside this zone captures the flag; see capture time below.",
                    "Can also be changed at runtime with /castleflag config captureRadius <value>.")
            .defineInRange("flagCapture.radius", 3.0D, 0.5D, 64.0D);

    public static final ForgeConfigSpec.DoubleValue CAPTURE_VERTICAL_RADIUS = BUILDER
            .comment("Vertical tolerance (in blocks) of a flag's capture zone, measured from the flag's center height.",
                    "A player only counts as inside the capture zone when their height differs from the flag's",
                    "center height by at most this many blocks (in addition to the horizontal radius above), so",
                    "players high above or far below the flag cannot capture or block a capture.",
                    "Can also be changed at runtime with /castleflag config captureHeight <value>.")
            .defineInRange("flagCapture.verticalRadius", 2.0D, 0.5D, 64.0D);

    public static final ForgeConfigSpec.IntValue CAPTURE_TIME_SECONDS = BUILDER
            .comment("Seconds an opposing player must stay inside the capture zone (without any flag-team player inside)",
                    "to capture the flag. When the capturing player leaves, progress regresses at the same speed.",
                    "Can also be changed at runtime with /castleflag config captureTime <seconds>.")
            .defineInRange("flagCapture.timeSeconds", 200, 1, 3600);

    public static final ForgeConfigSpec.DoubleValue TIER_MIN_CHILD_RADIUS = BUILDER
            .comment("Minimum horizontal distance (in blocks) from a parent flag at which a next-tier flag may be placed.",
                    "Flags form a tier tree per team: tier 1 (the main flag) -> up to 2 tier 2 children -> up to 2 tier 3",
                    "children each. A new flag must sit within [minChildRadius, maxChildRadius] of exactly one parent",
                    "flag (its zone must not overlap any other flag's zone). Can also be changed at runtime with",
                    "/castleflag config tierMinRadius <value>.")
            .defineInRange("flagTiers.minChildRadius", 1300.0D, 0.5D, 10000.0D);

    public static final ForgeConfigSpec.DoubleValue TIER_MAX_CHILD_RADIUS = BUILDER
            .comment("Maximum horizontal distance (in blocks) from a parent flag at which a next-tier flag may be placed.",
                    "See minChildRadius above. Can also be changed at runtime with /castleflag config tierMaxRadius <value>.")
            .defineInRange("flagTiers.maxChildRadius", 1400.0D, 0.5D, 10000.0D);

    public static final ForgeConfigSpec.BooleanValue BROADCAST_CAPTURE_EVENTS = BUILDER
            .comment("Broadcast a chat message to all online players when a flag capture starts or completes.")
            .define("broadcastCaptureEvents", true);

    public static final ForgeConfigSpec.DoubleValue FLAG_AREA_RADIUS = BUILDER
            .comment("Horizontal radius (in blocks) of a flag's territory, measured from the flag block center on the X/Z plane.",
                    "Inside an enemy flag's territory, block breaking is slowed down (see below)",
                    "and storage blocks cannot be opened. Can also be changed at runtime with:",
                    "/castleflag config flagAreaRadius <value>")
            .defineInRange("flagArea.radius", 150.0D, 0.5D, 1000.0D);

    public static final ForgeConfigSpec.DoubleValue FLAG_AREA_BLOCK_BREAK_SLOWDOWN = BUILDER
            .comment("How much slower players of the opposing team break blocks inside a flag territory.",
                    "Factor from 0.0 (no effect) to 1.0 (100% slowdown: blocks cannot be destroyed at all, insta-mine included).",
                    "Note: at values below 1.0, Creative-mode players still insta-break as usual.",
                    "Can also be changed at runtime with /castleflag config flagAreaSlowdown <value>.")
            .defineInRange("flagArea.blockBreakSlowdown", 1.0D, 0.0D, 1.0D);

    public static final ForgeConfigSpec.ConfigValue<List<? extends String>> FLAG_AREA_PLACE_WHITELIST = BUILDER
            .comment("Item IDs (namespace:path) that players of the opposing team MAY still place inside an enemy",
                    "flag's territory, even though building there is otherwise blocked. Defaults to torch-like light",
                    "items you place by hand (torches, lanterns, candles). Regular blocks, ladders and TNT are NOT",
                    "suitable defaults. Add item IDs here to allow more (for example \"minecraft:lever\"); an empty",
                    "list allows nothing. The list is synced to clients with the territory state, so edits reach",
                    "online players at their next sync (for example on re-login).",
                    "Note: existing worlds keep the list already written into their serverconfig file.")
            .defineListAllowEmpty("flagArea.placeWhitelist", List.of(
                    "minecraft:torch",
                    "minecraft:soul_torch",
                    "minecraft:redstone_torch",
                    "minecraft:lantern",
                    "minecraft:soul_lantern",
                    "minecraft:candle",
                    "minecraft:white_candle",
                    "minecraft:orange_candle",
                    "minecraft:magenta_candle",
                    "minecraft:light_blue_candle",
                    "minecraft:yellow_candle",
                    "minecraft:lime_candle",
                    "minecraft:pink_candle",
                    "minecraft:gray_candle",
                    "minecraft:light_gray_candle",
                    "minecraft:cyan_candle",
                    "minecraft:purple_candle",
                    "minecraft:blue_candle",
                    "minecraft:brown_candle",
                    "minecraft:green_candle",
                    "minecraft:red_candle",
                    "minecraft:black_candle"), element -> element instanceof String);

    public static final ForgeConfigSpec.DoubleValue MARTIAL_LAW_RANGE = BUILDER
            .comment("Distance (in blocks, horizontal) from the nearest enemy flag at which",
                    "blowing a goat horn declares martial law on that flag: the horn must be",
                    "used within this distance plus/minus the tolerance below. Martial law",
                    "reduces the enemy-territory block-break slowdown on that flag by 20",
                    "percentage points (never below 0) and ends when the flag is captured or",
                    "the declaring player moves farther than range + tolerance from it.",
                    "Can also be changed at runtime with /castleflag config warRange <value>.")
            .defineInRange("flagMartialLaw.range", 1000.0D, 0.5D, 100000.0D);

    public static final ForgeConfigSpec.DoubleValue MARTIAL_LAW_TOLERANCE = BUILDER
            .comment("Tolerance (in blocks) around flagMartialLaw.range for declaring martial",
                    "law with the goat horn: usable between range - tolerance and",
                    "range + tolerance from the nearest enemy flag. The same outer bound",
                    "(range + tolerance) is also where martial law ends when the declaring",
                    "player walks away. 0 = the exact range only.",
                    "Can also be changed at runtime with /castleflag config warTolerance <value>.")
            .defineInRange("flagMartialLaw.tolerance", 200.0D, 0.0D, 100000.0D);

    public static final ForgeConfigSpec.IntValue TRANSFER_TIME_SECONDS = BUILDER
            .comment("Seconds a flag relocation (transfer from the flag info screen) takes.",
                    "While the timer runs, at least one player of the flag's team must stay inside the flag's",
                    "territory (flagArea radius); otherwise the relocation is interrupted. On completion the flag",
                    "goes into the nearest such player's inventory and may only be placed again within the",
                    "territory it came from (its previous flagArea, which never moves). 0 = instant relocation.",
                    "Can also be changed at runtime with /castleflag config transferTime <seconds>.")
            .defineInRange("flagTransfer.timeSeconds", 600, 0, 3600);

    public static final ForgeConfigSpec.IntValue GENERATION_BASE_CYCLE_SECONDS = BUILDER
            .comment("Base seconds between two passive resource-generation cycles of a flag at speed level 0.",
                    "Each speed level multiplies the interval by 0.9 (minimum 1 second). Generation only runs",
                    "while the flag's chunk is loaded. Per-resource amounts and category weights are in code:")
            .defineInRange("generation.baseCycleSeconds", 20, 1, 3600);

    public static final ForgeConfigSpec.IntValue GENERATION_SLOT_LIMIT = BUILDER
            .comment("Maximum number of resources in a flag's generation list (how many resources the random",
                    "cycle pick chooses from).")
            .defineInRange("generation.slotLimit", 6, 1, 20);

    public static final ForgeConfigSpec.IntValue GENERATION_STORAGE_BASE_SLOTS = BUILDER
            .comment("Storage slots of a freshly placed flag (before capacity upgrades).")
            .defineInRange("generation.storageBaseSlots", 9, 1, 54);

    public static final ForgeConfigSpec.IntValue GENERATION_STORAGE_SLOTS_PER_LEVEL = BUILDER
            .comment("Extra storage slots granted by each capacity upgrade level.")
            .defineInRange("generation.storageSlotsPerLevel", 3, 0, 10);

    public static final ForgeConfigSpec.IntValue GENERATION_WEIGHT_COMMON = BUILDER
            .comment("Category pick weight for common resources. Only categories present in the flag's",
                    "generation list take part; the pick is weighted, then uniform inside the category.")
            .defineInRange("generation.weightCommon", 70, 0, 10000);

    public static final ForgeConfigSpec.IntValue GENERATION_WEIGHT_ADVANCED = BUILDER
            .comment("Category pick weight for advanced resources (see weightCommon).")
            .defineInRange("generation.weightAdvanced", 25, 0, 10000);

    public static final ForgeConfigSpec.IntValue GENERATION_WEIGHT_RARE = BUILDER
            .comment("Category pick weight for rare resources (see weightCommon).")
            .defineInRange("generation.weightRare", 5, 0, 10000);

    public static final ForgeConfigSpec SPEC = BUILDER.build();

    private CastleFlagConfig() {
    }

    public static int maxDistanceFromOrigin() {
        return MAX_FLAG_PLACEMENT_DISTANCE.get();
    }

    public static int centerX() {
        return PLACEMENT_CENTER_X.get();
    }

    public static int centerZ() {
        return PLACEMENT_CENTER_Z.get();
    }

    public static boolean allowOperatorsBypassDistanceLimit() {
        return ALLOW_OPERATORS_BYPASS_DISTANCE.get();
    }

    public static boolean broadcastTeamAssignment() {
        return BROADCAST_TEAM_ASSIGNMENT.get();
    }

    public static double captureRadius() {
        return CAPTURE_RADIUS.get();
    }

    public static double captureVerticalRadius() {
        return CAPTURE_VERTICAL_RADIUS.get();
    }

    public static int captureTimeSeconds() {
        return CAPTURE_TIME_SECONDS.get();
    }

    public static boolean broadcastCaptureEvents() {
        return BROADCAST_CAPTURE_EVENTS.get();
    }

    public static double tierMinChildRadius() {
        return TIER_MIN_CHILD_RADIUS.get();
    }

    public static double tierMaxChildRadius() {
        return TIER_MAX_CHILD_RADIUS.get();
    }

    public static double flagAreaRadius() {
        return FLAG_AREA_RADIUS.get();
    }

    public static double flagAreaBlockBreakSlowdown() {
        return FLAG_AREA_BLOCK_BREAK_SLOWDOWN.get();
    }

    /** Item IDs whitelisted for placement inside enemy flag territory (see {@code flagArea.placeWhitelist}). */
    public static List<? extends String> flagAreaPlaceWhitelist() {
        return FLAG_AREA_PLACE_WHITELIST.get();
    }

    public static int transferTimeSeconds() {
        return TRANSFER_TIME_SECONDS.get();
    }

    public static double martialLawRange() {
        return MARTIAL_LAW_RANGE.get();
    }

    public static double martialLawTolerance() {
        return MARTIAL_LAW_TOLERANCE.get();
    }

    public static int generationBaseCycleSeconds() {
        return GENERATION_BASE_CYCLE_SECONDS.get();
    }

    public static int generationSlotLimit() {
        return GENERATION_SLOT_LIMIT.get();
    }

    public static int generationStorageBaseSlots() {
        return GENERATION_STORAGE_BASE_SLOTS.get();
    }

    public static int generationStorageSlotsPerLevel() {
        return GENERATION_STORAGE_SLOTS_PER_LEVEL.get();
    }

    public static int generationWeightCommon() {
        return GENERATION_WEIGHT_COMMON.get();
    }

    public static int generationWeightAdvanced() {
        return GENERATION_WEIGHT_ADVANCED.get();
    }

    public static int generationWeightRare() {
        return GENERATION_WEIGHT_RARE.get();
    }
}
