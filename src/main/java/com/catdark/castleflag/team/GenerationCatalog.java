package com.catdark.castleflag.team;

import net.minecraft.util.RandomSource;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Static catalog and balance rules for passive flag resource generation.
 * <p>
 * This is the one place to tune generation: which resources exist, their categories,
 * per-resource output multipliers, unlock costs and the (partly randomized) upgrade
 * costs. Global knobs (cycle time, slot limit, storage size, category weights) live
 * in the server config ({@code generation.*}, see {@code CastleFlagConfig}).
 * <p>
 * Balance sketch: the base output per cycle is {@code 1 + 2 * quantityLevel}; a
 * resource multiplies it by its multiplier (floored, small random spread by tier,
 * minimum 1). At quantity level 7 (base 15) coal (x4) yields roughly a stack per
 * cycle, diamonds (x0.25) a few pieces, and netherite (x0.02) exactly 1.
 */
public final class GenerationCatalog {
    /** Resource value category. Quality level gates which categories can be unlocked/used. */
    public enum Category {
        COMMON,
        ADVANCED,
        RARE
    }

    /** Generation run state, shown in the interface and synced to the client. */
    public enum GenStatus {
        RUNNING,
        NO_RESOURCES,
        NO_COMMON,
        STORAGE_FULL
    }

    /** One purchasable flag upgrade track, with its own level and fixed next-level cost. */
    public enum Upgrade {
        SPEED("speed", 10),
        QUANTITY("quantity", 10),
        CAPACITY("capacity", 10),
        QUALITY("quality", 2);

        private final String key;
        private final int maxLevel;

        Upgrade(String key, int maxLevel) {
            this.key = key;
            this.maxLevel = maxLevel;
        }

        /** Storage key used in block-entity NBT. */
        public String key() {
            return key;
        }

        public int maxLevel() {
            return maxLevel;
        }
    }

    /** An item amount (in storage and/or the player's inventory) used for costs. */
    public record ItemCost(String itemId, int count) {
    }

    /**
     * One generatable resource.
     *
     * @param multiplier output multiplier over the base amount; {@code 0} always yields exactly 1
     * @param unlockCost fixed catalog cost to unlock this resource for a flag (empty = unlocked by default)
     */
    public record ResourceDef(String itemId, Category category, double multiplier, List<ItemCost> unlockCost) {
    }

    /** The resource every new flag starts with unlocked and in its generation list. */
    public static final String DEFAULT_RESOURCE = "minecraft:coal";

    private static ItemCost cost(String itemId, int count) {
        return new ItemCost(itemId, count);
    }

    /**
     * All generatable resources, grouped by category. Valuable block forms (gold block
     * and friends) are deliberately absent: they can be crafted from the generated
     * ingots/dust instead of shortcutting the economy.
     */
    public static final List<ResourceDef> RESOURCES = List.of(
            // Common: bulk materials, high multipliers.
            new ResourceDef("minecraft:dirt", Category.COMMON, 8.0, List.of(cost("minecraft:dirt", 16))),
            new ResourceDef("minecraft:cobblestone", Category.COMMON, 6.0, List.of(cost("minecraft:cobblestone", 32))),
            new ResourceDef("minecraft:coal", Category.COMMON, 4.0, List.of()),
            new ResourceDef("minecraft:gravel", Category.COMMON, 4.0, List.of(cost("minecraft:gravel", 16))),
            new ResourceDef("minecraft:oak_log", Category.COMMON, 3.0, List.of(cost("minecraft:oak_log", 16))),
            // Advanced: processed minerals.
            new ResourceDef("minecraft:copper_ingot", Category.ADVANCED, 1.5, List.of(cost("minecraft:copper_ingot", 8))),
            new ResourceDef("minecraft:redstone", Category.ADVANCED, 1.5, List.of(cost("minecraft:redstone", 16))),
            new ResourceDef("minecraft:iron_ingot", Category.ADVANCED, 1.0, List.of(cost("minecraft:iron_ingot", 8))),
            new ResourceDef("minecraft:nether_quartz", Category.ADVANCED, 1.0, List.of(cost("minecraft:nether_quartz", 16))),
            new ResourceDef("minecraft:gold_ingot", Category.ADVANCED, 0.75, List.of(cost("minecraft:gold_ingot", 8))),
            new ResourceDef("minecraft:lapis_lazuli", Category.ADVANCED, 0.75, List.of(cost("minecraft:lapis_lazuli", 8))),
            // Rare: low multipliers, tiny or no spread (see producedAmount).
            new ResourceDef("minecraft:ender_pearl", Category.RARE, 0.5, List.of(cost("minecraft:ender_pearl", 8))),
            new ResourceDef("minecraft:blaze_rod", Category.RARE, 0.35, List.of(cost("minecraft:blaze_rod", 4))),
            new ResourceDef("minecraft:diamond", Category.RARE, 0.25, List.of(cost("minecraft:diamond", 4))),
            new ResourceDef("minecraft:emerald", Category.RARE, 0.25, List.of(cost("minecraft:emerald", 4))),
            new ResourceDef("minecraft:shulker_shell", Category.RARE, 0.05, List.of(cost("minecraft:shulker_shell", 2))),
            new ResourceDef("minecraft:netherite_ingot", Category.RARE, 0.02, List.of(cost("minecraft:netherite_ingot", 1)))
    );

    private GenerationCatalog() {
    }

    @Nullable
    public static ResourceDef byId(String itemId) {
        for (ResourceDef def : RESOURCES) {
            if (def.itemId().equals(itemId)) {
                return def;
            }
        }
        return null;
    }

    /** Quality level needed to unlock/use a category: 0 = common, 1 = +advanced, 2 = +rare. */
    public static int requiredQuality(Category category) {
        return switch (category) {
            case COMMON -> 0;
            case ADVANCED -> 1;
            case RARE -> 2;
        };
    }

    // ------------------------------------------------------------------ tuning formulas

    /** Seconds between cycles at the given speed level (x0.9 per level, minimum 1s). */
    public static int cycleSeconds(int baseSeconds, int speedLevel) {
        return Math.max(1, (int) Math.round(baseSeconds * Math.pow(0.9D, speedLevel)));
    }

    /** Base output per cycle before the resource multiplier (1 + 2/level). */
    public static int baseAmount(int quantityLevel) {
        return 1 + 2 * quantityLevel;
    }

    /** Storage slots at the given capacity level. */
    public static int storageSlots(int baseSlots, int slotsPerLevel, int capacityLevel) {
        return baseSlots + slotsPerLevel * capacityLevel;
    }

    /**
     * Amount produced for one cycle: base x multiplier, floored, plus a small spread
     * whose size depends on the multiplier tier (deviation itself is floored too):
     * &gt;= 0.5 -&gt; ±10%, [0.05, 0.5) -&gt; ±5%, &gt; 0 below 0.05 -&gt; none, 0 -&gt; always exactly 1.
     * The result is never below 1.
     */
    public static int producedAmount(ResourceDef def, int base, RandomSource random) {
        double multiplier = def.multiplier();
        if (multiplier <= 0.0D) {
            return 1;
        }
        int floored = (int) Math.floor(base * multiplier);
        double spreadFraction = multiplier >= 0.5D ? 0.10D : (multiplier >= 0.05D ? 0.05D : 0.0D);
        int spread = (int) Math.floor(floored * spreadFraction);
        int delta = spread > 0 ? random.nextInt(spread * 2 + 1) - spread : 0;
        return Math.max(1, floored + delta);
    }

    // ------------------------------------------------------------------ upgrade costs

    /**
     * Generates the (partly randomized) cost of an upgrade's next level. The result is
     * stored on the flag and stays fixed until purchase. Costs use 2-4 distinct
     * resources; the average total rises with the level even though single entries may
     * not grow monotonically. Early levels ask for common resources, mid levels mix in
     * advanced ones, late levels add rare items.
     */
    public static List<ItemCost> generateUpgradeCost(Upgrade upgrade, int currentLevel, RandomSource random) {
        int nextLevel = currentLevel + 1;
        List<ItemCost> costs = new ArrayList<>();
        Set<String> used = new HashSet<>();
        if (upgrade == Upgrade.QUALITY) {
            // Quality gates whole categories, so its cost leans on the category it opens.
            addCost(costs, used, pickFresh(Category.ADVANCED, used, random), 3 + 2 * nextLevel + random.nextInt(4));
            addCost(costs, used, pickFresh(Category.COMMON, used, random), 12 + 8 * nextLevel + random.nextInt(9));
            addCost(costs, used, pickFresh(Category.COMMON, used, random), 12 + 8 * nextLevel + random.nextInt(9));
            return costs;
        }
        int entries = 2 + (random.nextBoolean() ? 1 : 0) + (nextLevel >= 9 ? 1 : 0);
        Category[] sequence;
        if (nextLevel <= 2) {
            sequence = repeat(Category.COMMON, entries);
        } else if (nextLevel <= 4) {
            sequence = repeat(Category.COMMON, entries - 1);
            sequence = append(sequence, Category.ADVANCED);
        } else if (nextLevel <= 7) {
            sequence = repeat(Category.ADVANCED, entries - 1);
            sequence = append(sequence, Category.COMMON);
        } else {
            sequence = new Category[]{Category.ADVANCED, Category.ADVANCED};
            sequence = appendAll(sequence, repeat(Category.RARE, entries - 2));
        }
        for (Category category : sequence) {
            addCost(costs, used, pickFresh(category, used, random), costAmount(category, nextLevel, random));
        }
        return costs;
    }

    private static int costAmount(Category category, int nextLevel, RandomSource random) {
        return switch (category) {
            case COMMON -> 8 + 4 * nextLevel + random.nextInt(9);
            case ADVANCED -> 2 + 2 * nextLevel + random.nextInt(5);
            case RARE -> 1 + random.nextInt(2) + (nextLevel >= 9 ? 1 : 0);
        };
    }

    private static void addCost(List<ItemCost> costs, Set<String> used, String itemId, int count) {
        used.add(itemId);
        costs.add(new ItemCost(itemId, count));
    }

    private static Category[] repeat(Category category, int times) {
        Category[] result = new Category[Math.max(0, times)];
        for (int i = 0; i < result.length; i++) {
            result[i] = category;
        }
        return result;
    }

    private static Category[] append(Category[] array, Category category) {
        Category[] result = new Category[array.length + 1];
        System.arraycopy(array, 0, result, 0, array.length);
        result[array.length] = category;
        return result;
    }

    private static Category[] appendAll(Category[] array, Category[] categories) {
        Category[] result = new Category[array.length + categories.length];
        System.arraycopy(array, 0, result, 0, array.length);
        System.arraycopy(categories, 0, result, array.length, categories.length);
        return result;
    }

    /** Shuffled copy of one category's resource ids (picking without replacement pairs with the used-set). */
    private static List<String> pool(Category category) {
        List<String> ids = new ArrayList<>();
        for (ResourceDef def : RESOURCES) {
            if (def.category() == category) {
                ids.add(def.itemId());
            }
        }
        return ids;
    }

    /** A random id from the category pool that is not already used in this cost (falls back to any). */
    private static String pickFresh(Category category, Set<String> used, RandomSource random) {
        List<String> ids = pool(category);
        Collections.shuffle(ids, new Random(random.nextLong()));
        for (String id : ids) {
            if (!used.contains(id)) {
                return id;
            }
        }
        return ids.get(0);
    }
}
