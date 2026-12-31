package com.catdark.castleflag.block;

import com.catdark.castleflag.config.CastleFlagConfig;
import com.catdark.castleflag.network.GenerationStatePacket;
import com.catdark.castleflag.network.ModNetwork;
import com.catdark.castleflag.registry.ModBlockEntities;
import com.catdark.castleflag.team.FlagTeam;
import com.catdark.castleflag.team.GenerationCatalog;
import com.catdark.castleflag.team.TeamData;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import javax.annotation.Nullable;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-flag capture state, ticked on the server while the flag chunk is loaded.
 * <p>
 * Rules (radius / time configurable in {@code flagCapture}, see config and
 * {@code /castleflag config captureRadius|captureTime}):
 * <ul>
 *   <li>an opposing team's player inside the capture zone (horizontal radius + vertical tolerance around the flag);
 *       conquering (not recapturing) a flag additionally requires one of its child flags to already be held by their team
 *       captures it over the capture time — provided no player of the flag's own team is inside;</li>
 *   <li>if a player of the flag's team (or, for a neutral flag, of the other enemy team) is inside,
 *       the capture is held: progress neither grows nor shrinks;</li>
 *   <li>if the capturing player leaves the zone, progress regresses at the same speed it grew;</li>
 *   <li>at 100% the flag flips to the capturing team and the progress resets.</li>
 * </ul>
 * Progress and capturing team are saved in the block entity NBT, so an unfinished
 * capture survives restarts and chunk unloads. Neutral players never take part.
 */
public class CastleFlagBlockEntity extends BlockEntity {
    private double captureProgress = 0.0D;
    private FlagTeam capturingTeam = FlagTeam.NEUTRAL;
    /** Ticks until the relocation completes, or {@code -1} when no transfer is running. */
    private int transferTicksLeft = -1;
    private FlagTeam transferTeam = FlagTeam.NEUTRAL;
    private int tickCounter = 0;
    /** Registry for this BE's level, resolved once (a BE never changes level or position). */
    @Nullable
    private TeamData cachedData;
    /** This flag's registry key, built once (position is fixed for the BE's lifetime). */
    @Nullable
    private String cachedKey;

    // ---------------------------------------------------------- passive resource generation
    // Persisted in this block entity's NBT (see saveGenerationTo/loadGenerationFrom).
    // Generation ticks only while this chunk is loaded; unloaded flags produce nothing.

    /** False until first ensured (fresh flag or pre-generation save): defaults are then seeded lazily. */
    private boolean genInitialized = false;
    /** Internal storage slots (size follows the capacity upgrade); empty slots hold ItemStack.EMPTY. */
    private final List<ItemStack> genStorage = new ArrayList<>();
    /** Item ids unlocked for generation on this flag. */
    private final Set<String> genUnlocked = new HashSet<>();
    /** Ordered generation list (what cycle picks randomly choose from). */
    private final List<String> genSelected = new ArrayList<>();
    private int genSpeed = 0;
    private int genQuantity = 0;
    private int genCapacity = 0;
    private int genQuality = 0;
    /** Ticks until the next generation cycle. */
    private int genCycleTicksLeft = 0;
    /**
     * Cached "nothing from the generation list fits in storage" state, recomputed on every
     * storage/list mutation (see refreshGenStorageBlocked) so the per-tick path stays O(1).
     */
    private boolean genStorageBlocked = false;
    /** Fixed cost of each upgrade's next level (absent entry = maxed or not generated yet). */
    private final Map<GenerationCatalog.Upgrade, List<GenerationCatalog.ItemCost>> genCosts =
            new EnumMap<>(GenerationCatalog.Upgrade.class);
    /** Transient (not saved): whether the previous tick was progressing, to announce pauses only once. */
    private boolean wasProgressing = false;

    public CastleFlagBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.CASTLE_FLAG.get(), pos, state);
    }

    @Override
    public void setLevel(Level level) {
        super.setLevel(level);
        // Only the lower half anchors the territory; the upper half's block entity stays inert.
        if (level instanceof ServerLevel serverLevel && isLowerHalf()) {
            TeamService.registerFlagAnchor(serverLevel, this.getBlockPos());
            // Deferred: setLevel runs while chunks load; the packet goes out at end of tick.
            ModNetwork.requestSync();
        }
    }

    @Override
    public void setRemoved() {
        super.setRemoved();
        if (this.level instanceof ServerLevel serverLevel && isLowerHalf()) {
            TeamService.unregisterFlagAnchor(serverLevel, this.getBlockPos());
            // Drop the tier record only when the flag block is actually gone. setRemoved also
            // fires when the chunk unloads / the server stops (the block is still present in
            // chunk data then); deleting the record there wiped the whole registry whenever a
            // world was quit and re-entered, even though every flag still stood. The hasChunkAt
            // guard also makes sure we never force-load a chunk from this callback; a record
            // that does leak (block replaced mid-teardown) is removed by the periodic
            // stale-record pruning in tickCapture.
            BlockPos pos = this.getBlockPos();
            if (serverLevel.hasChunkAt(pos)) {
                BlockState state = serverLevel.getBlockState(pos);
                if (!(state.getBlock() instanceof CastleFlagBlock)
                        || state.getValue(CastleFlagBlock.HALF) != DoubleBlockHalf.LOWER) {
                    TeamService.unregisterFlagAt(serverLevel, pos);
                }
            }
            // Deferred to end of tick, same as in setLevel.
            ModNetwork.requestSync();
        }
    }

    private boolean isLowerHalf() {
        return this.getBlockState().getValue(CastleFlagBlock.HALF) == DoubleBlockHalf.LOWER;
    }

    public double captureProgress() {
        return captureProgress;
    }

    public FlagTeam capturingTeam() {
        return capturingTeam;
    }

    /** Whether a relocation timer is currently running for this flag. */
    public boolean isTransferring() {
        return transferTicksLeft >= 0;
    }

    /** Ticks left until the relocation completes, or {@code -1} when no transfer is running. */
    public int transferTicksLeft() {
        return transferTicksLeft;
    }

    // ------------------------------------------------------------------ persistence

    @Override
    public void saveAdditional(CompoundTag tag) {
        super.saveAdditional(tag);
        tag.putDouble("captureProgress", captureProgress);
        tag.putString("capturingTeam", capturingTeam.getSerializedName());
        tag.putInt("transferTicksLeft", transferTicksLeft);
        tag.putString("transferTeam", transferTeam.getSerializedName());
        saveGenerationTo(tag);
    }

    @Override
    public void load(CompoundTag tag) {
        super.load(tag);
        captureProgress = Math.max(0.0D, Math.min(1.0D, tag.getDouble("captureProgress")));
        capturingTeam = FlagTeam.bySerializedName(tag.getString("capturingTeam"));
        // Absent in saves from before relocation existed: getInt would read 0 ("due now").
        transferTicksLeft = tag.contains("transferTicksLeft") ? tag.getInt("transferTicksLeft") : -1;
        transferTeam = FlagTeam.bySerializedName(tag.getString("transferTeam"));
        loadGenerationFrom(tag);
    }

    // ------------------------------------------------------------------ resource generation

    /**
     * Seeds default generation state on first use (fresh flag, or a save from before this
     * feature existed): coal unlocked and selected, storage sized, next-level upgrade
     * costs generated and fixed. Afterwards it only pads storage to the current capacity
     * and fills any missing next-level cost, so it is safe to call every tick/action.
     */
    public void ensureGenerationInitialized(RandomSource random) {
        if (!genInitialized) {
            genUnlocked.add(GenerationCatalog.DEFAULT_RESOURCE);
            if (!genSelected.contains(GenerationCatalog.DEFAULT_RESOURCE)) {
                genSelected.add(GenerationCatalog.DEFAULT_RESOURCE);
            }
            genInitialized = true;
            resizeGenStorage();
            for (GenerationCatalog.Upgrade upgrade : GenerationCatalog.Upgrade.values()) {
                if (levelOf(upgrade) < upgrade.maxLevel()) {
                    genCosts.put(upgrade, GenerationCatalog.generateUpgradeCost(upgrade, levelOf(upgrade), random));
                }
            }
            setChanged();
            return;
        }
        resizeGenStorage();
        for (GenerationCatalog.Upgrade upgrade : GenerationCatalog.Upgrade.values()) {
            if (levelOf(upgrade) < upgrade.maxLevel() && !genCosts.containsKey(upgrade)) {
                genCosts.put(upgrade, GenerationCatalog.generateUpgradeCost(upgrade, levelOf(upgrade), random));
                setChanged();
            }
        }
    }

    private int levelOf(GenerationCatalog.Upgrade upgrade) {
        return switch (upgrade) {
            case SPEED -> genSpeed;
            case QUANTITY -> genQuantity;
            case CAPACITY -> genCapacity;
            case QUALITY -> genQuality;
        };
    }

    private void setLevelOf(GenerationCatalog.Upgrade upgrade, int level) {
        switch (upgrade) {
            case SPEED -> genSpeed = level;
            case QUANTITY -> genQuantity = level;
            case CAPACITY -> genCapacity = level;
            case QUALITY -> genQuality = level;
        }
    }

    private void resizeGenStorage() {
        int target = GenerationCatalog.storageSlots(CastleFlagConfig.generationStorageBaseSlots(),
                CastleFlagConfig.generationStorageSlotsPerLevel(), genCapacity);
        while (genStorage.size() < target) {
            genStorage.add(ItemStack.EMPTY);
        }
        refreshGenStorageBlocked();
    }

    /** Writes all generation state into the given tag (also used for the relocation item snapshot). */
    public void saveGenerationTo(CompoundTag tag) {
        tag.putBoolean("genInitialized", genInitialized);
        tag.putInt("genSpeed", genSpeed);
        tag.putInt("genQuantity", genQuantity);
        tag.putInt("genCapacity", genCapacity);
        tag.putInt("genQuality", genQuality);
        tag.putInt("genCycleTicks", genCycleTicksLeft);
        ListTag storage = new ListTag();
        for (int i = 0; i < genStorage.size(); i++) {
            ItemStack stack = genStorage.get(i);
            if (!stack.isEmpty()) {
                CompoundTag entry = new CompoundTag();
                entry.putInt("Slot", i);
                entry.put("Item", stack.save(new CompoundTag()));
                storage.add(entry);
            }
        }
        tag.put("genStorage", storage);
        ListTag unlocked = new ListTag();
        for (String id : genUnlocked) {
            unlocked.add(StringTag.valueOf(id));
        }
        tag.put("genUnlocked", unlocked);
        ListTag selected = new ListTag();
        for (String id : genSelected) {
            selected.add(StringTag.valueOf(id));
        }
        tag.put("genSelected", selected);
        CompoundTag costs = new CompoundTag();
        for (Map.Entry<GenerationCatalog.Upgrade, List<GenerationCatalog.ItemCost>> entry : genCosts.entrySet()) {
            ListTag list = new ListTag();
            for (GenerationCatalog.ItemCost cost : entry.getValue()) {
                CompoundTag costTag = new CompoundTag();
                costTag.putString("Item", cost.itemId());
                costTag.putInt("Count", cost.count());
                list.add(costTag);
            }
            costs.put(entry.getKey().key(), list);
        }
        tag.put("genCosts", costs);
    }

    /** Reads generation state written by {@link #saveGenerationTo}; absent state stays uninitialized (seeded lazily). */
    public void loadGenerationFrom(CompoundTag tag) {
        genUnlocked.clear();
        genSelected.clear();
        genCosts.clear();
        genStorage.clear();
        genSpeed = 0;
        genQuantity = 0;
        genCapacity = 0;
        genQuality = 0;
        genCycleTicksLeft = 0;
        if (!tag.contains("genInitialized") || !tag.getBoolean("genInitialized")) {
            genInitialized = false;
            refreshGenStorageBlocked();
            return;
        }
        genInitialized = true;
        genSpeed = tag.getInt("genSpeed");
        genQuantity = tag.getInt("genQuantity");
        genCapacity = tag.getInt("genCapacity");
        genQuality = tag.getInt("genQuality");
        genCycleTicksLeft = Math.max(0, tag.getInt("genCycleTicks"));
        resizeGenStorage();
        for (Tag element : tag.getList("genStorage", Tag.TAG_COMPOUND)) {
            if (element instanceof CompoundTag entry && entry.contains("Item")) {
                int slot = entry.getInt("Slot");
                if (slot >= 0 && slot < genStorage.size()) {
                    genStorage.set(slot, ItemStack.of(entry.getCompound("Item")));
                }
            }
        }
        for (Tag element : tag.getList("genUnlocked", Tag.TAG_STRING)) {
            if (element instanceof StringTag id) {
                genUnlocked.add(id.getAsString());
            }
        }
        for (Tag element : tag.getList("genSelected", Tag.TAG_STRING)) {
            if (element instanceof StringTag id) {
                genSelected.add(id.getAsString());
            }
        }
        if (tag.contains("genCosts")) {
            CompoundTag costs = tag.getCompound("genCosts");
            for (GenerationCatalog.Upgrade upgrade : GenerationCatalog.Upgrade.values()) {
                if (costs.contains(upgrade.key())) {
                    List<GenerationCatalog.ItemCost> list = new ArrayList<>();
                    for (Tag element : costs.getList(upgrade.key(), Tag.TAG_COMPOUND)) {
                        if (element instanceof CompoundTag costTag) {
                            list.add(new GenerationCatalog.ItemCost(costTag.getString("Item"), costTag.getInt("Count")));
                        }
                    }
                    genCosts.put(upgrade, list);
                }
            }
        }
        refreshGenStorageBlocked();
    }

    /**
     * Advances the generation timer by one tick. Generation only runs while this chunk is
     * loaded (the block entity does not tick otherwise), and only while the generation
     * list is valid (non-empty with at least one common resource); otherwise the timer holds.
     */
    private void tickGeneration(ServerLevel level) {
        RandomSource random = level.getRandom();
        ensureGenerationInitialized(random);
        if (genSelected.isEmpty() || !hasCommonSelected()) {
            return;
        }
        if (tickCounter % 20 == 0) {
            refreshGenStorageBlocked(); // safety net: one full recompute per second
        }
        if (genStorageBlocked) {
            // Nothing from the list fits anywhere (every slot is occupied by full stacks
            // or by stacks of resources that are not listed): hold the cycle where it is
            // instead of spinning and discarding output. The interface shows this state,
            // and the countdown resumes by itself once space frees up.
            return;
        }
        if (genCycleTicksLeft <= 0) {
            genCycleTicksLeft = generationCycleTicks();
        }
        genCycleTicksLeft--;
        if (genCycleTicksLeft <= 0) {
            runGenerationCycle(random);
            genCycleTicksLeft = generationCycleTicks();
        }
    }

    private int generationCycleTicks() {
        return GenerationCatalog.cycleSeconds(CastleFlagConfig.generationBaseCycleSeconds(), genSpeed) * 20;
    }

    private void runGenerationCycle(RandomSource random) {
        String itemId = pickGenerationResource(random);
        if (itemId == null) {
            return;
        }
        GenerationCatalog.ResourceDef def = GenerationCatalog.byId(itemId);
        if (def == null) {
            return;
        }
        int amount = GenerationCatalog.producedAmount(def, GenerationCatalog.baseAmount(genQuantity), random);
        if (insertIntoStorage(itemId, amount) > 0) {
            setChanged();
        }
    }

    /**
     * Picks one resource from the generation list: first a category by config weight
     * (only categories present in the list take part), then uniformly inside it.
     */
    private @Nullable String pickGenerationResource(RandomSource random) {
        List<GenerationCatalog.ResourceDef> present = new ArrayList<>();
        for (String id : genSelected) {
            GenerationCatalog.ResourceDef def = GenerationCatalog.byId(id);
            if (def != null) {
                present.add(def);
            }
        }
        if (present.isEmpty()) {
            return null;
        }
        double totalWeight = 0.0D;
        for (GenerationCatalog.Category category : GenerationCatalog.Category.values()) {
            if (hasCategory(present, category)) {
                totalWeight += categoryWeight(category);
            }
        }
        if (totalWeight <= 0.0D) {
            return present.get(random.nextInt(present.size())).itemId();
        }
        double roll = random.nextDouble() * totalWeight;
        for (GenerationCatalog.Category category : GenerationCatalog.Category.values()) {
            List<GenerationCatalog.ResourceDef> inCategory = new ArrayList<>();
            for (GenerationCatalog.ResourceDef def : present) {
                if (def.category() == category) {
                    inCategory.add(def);
                }
            }
            if (inCategory.isEmpty()) {
                continue;
            }
            double weight = categoryWeight(category);
            if (roll < weight) {
                return inCategory.get(random.nextInt(inCategory.size())).itemId();
            }
            roll -= weight;
        }
        return present.get(present.size() - 1).itemId();
    }

    private static boolean hasCategory(List<GenerationCatalog.ResourceDef> defs, GenerationCatalog.Category category) {
        for (GenerationCatalog.ResourceDef def : defs) {
            if (def.category() == category) {
                return true;
            }
        }
        return false;
    }

    private static double categoryWeight(GenerationCatalog.Category category) {
        return switch (category) {
            case COMMON -> CastleFlagConfig.generationWeightCommon();
            case ADVANCED -> CastleFlagConfig.generationWeightAdvanced();
            case RARE -> CastleFlagConfig.generationWeightRare();
        };
    }

    private boolean hasCommonSelected() {
        for (String id : genSelected) {
            GenerationCatalog.ResourceDef def = GenerationCatalog.byId(id);
            if (def != null && def.category() == GenerationCatalog.Category.COMMON) {
                return true;
            }
        }
        return false;
    }

    /** Inserts as much of the produced amount as fits (merging stacks first); the overflow is lost. */
    private int insertIntoStorage(String itemId, int amount) {
        // resolveItem never returns the registry default (AIR): unknown ids produce nothing.
        var item = TeamService.resolveItem(itemId);
        if (item == null) {
            return 0;
        }
        int remaining = amount;
        int maxStack = item.getMaxStackSize();
        for (int i = 0; i < genStorage.size() && remaining > 0; i++) {
            ItemStack stack = genStorage.get(i);
            if (!stack.isEmpty() && stack.getItem() == item && stack.getCount() < maxStack) {
                int add = Math.min(maxStack - stack.getCount(), remaining);
                stack.setCount(stack.getCount() + add);
                remaining -= add;
            }
        }
        for (int i = 0; i < genStorage.size() && remaining > 0; i++) {
            if (genStorage.get(i).isEmpty()) {
                int put = Math.min(maxStack, remaining);
                genStorage.set(i, new ItemStack(item, put));
                remaining -= put;
            }
        }
        refreshGenStorageBlocked();
        return amount - remaining;
    }

    /** Current generation run state for the interface (see {@link GenerationCatalog.GenStatus}). */
    public GenerationCatalog.GenStatus generationStatus() {
        if (genSelected.isEmpty()) {
            return GenerationCatalog.GenStatus.NO_RESOURCES;
        }
        if (!hasCommonSelected()) {
            return GenerationCatalog.GenStatus.NO_COMMON;
        }
        if (genStorageBlocked) {
            return GenerationCatalog.GenStatus.STORAGE_FULL;
        }
        return GenerationCatalog.GenStatus.RUNNING;
    }

    /**
     * Whether at least one resource from the generation list could currently fit into
     * storage: an empty slot fits anything; without one, only a partial stack of a
     * listed resource can take more. When nothing fits, the cycle holds (see
     * {@link #tickGeneration}) and the interface explains why instead of silently
     * discarding every produced batch. This full scan is only run at mutation time
     * (see refreshGenStorageBlocked), never per tick.
     */
    private boolean computeCanFitAnySelected() {
        if (genStorage.isEmpty()) {
            return true; // not sized yet (ensure runs before any real check)
        }
        for (ItemStack stack : genStorage) {
            if (stack.isEmpty()) {
                return true;
            }
        }
        for (String itemId : genSelected) {
            Item item = TeamService.resolveItem(itemId);
            if (item == null) {
                continue;
            }
            for (ItemStack stack : genStorage) {
                if (!stack.isEmpty() && stack.getItem() == item && stack.getCount() < stack.getMaxStackSize()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Recomputes {@link #genStorageBlocked} after any storage/list mutation. */
    private void refreshGenStorageBlocked() {
        genStorageBlocked = !computeCanFitAnySelected();
    }

    // ---------------------------------------------------------- generation actions (server-validated by callers)

    /** Adds an unlocked, quality-accessible resource to the generation list, or removes it if present. */
    public boolean toggleGenerationResource(String itemId) {
        GenerationCatalog.ResourceDef def = GenerationCatalog.byId(itemId);
        if (def == null) {
            return false;
        }
        if (genSelected.remove(itemId)) {
            refreshGenStorageBlocked();
            setChanged();
            return true;
        }
        if (!genUnlocked.contains(itemId)) {
            return false;
        }
        if (genQuality < GenerationCatalog.requiredQuality(def.category())) {
            return false;
        }
        if (genSelected.size() >= CastleFlagConfig.generationSlotLimit()) {
            return false;
        }
        genSelected.add(itemId);
        refreshGenStorageBlocked();
        setChanged();
        return true;
    }

    /** Unlocks a resource for its fixed catalog cost, paid from storage and/or the player's inventory. */
    public boolean unlockGenerationResource(String itemId, ServerPlayer player) {
        GenerationCatalog.ResourceDef def = GenerationCatalog.byId(itemId);
        if (def == null || genUnlocked.contains(itemId)) {
            return false;
        }
        if (genQuality < GenerationCatalog.requiredQuality(def.category())) {
            return false;
        }
        boolean debugFree = TeamService.isGenerationDebug(player.getUUID());
        if (!debugFree && !canPayCosts(def.unlockCost(), player)) {
            return false;
        }
        if (!debugFree) {
            payCosts(def.unlockCost(), player);
        }
        genUnlocked.add(itemId);
        setChanged();
        return true;
    }

    /** Buys the next level of an upgrade for its fixed stored cost; generates the following level's cost. */
    public boolean buyGenerationUpgrade(GenerationCatalog.Upgrade upgrade, ServerPlayer player, RandomSource random) {
        int level = levelOf(upgrade);
        if (level >= upgrade.maxLevel()) {
            return false;
        }
        List<GenerationCatalog.ItemCost> cost = genCosts.get(upgrade);
        if (cost == null) {
            cost = GenerationCatalog.generateUpgradeCost(upgrade, level, random);
            genCosts.put(upgrade, cost);
        }
        boolean debugFree = TeamService.isGenerationDebug(player.getUUID());
        if (!debugFree && !canPayCosts(cost, player)) {
            return false;
        }
        if (!debugFree) {
            payCosts(cost, player);
        }
        setLevelOf(upgrade, level + 1);
        if (level + 1 >= upgrade.maxLevel()) {
            genCosts.remove(upgrade);
        } else {
            genCosts.put(upgrade, GenerationCatalog.generateUpgradeCost(upgrade, level + 1, random));
        }
        if (upgrade == GenerationCatalog.Upgrade.CAPACITY) {
            resizeGenStorage();
        }
        setChanged();
        return true;
    }

    /** Moves one whole storage stack into the player's inventory (overflow drops at their feet). */
    public void takeGenerationSlot(int slot, ServerPlayer player) {
        if (slot < 0 || slot >= genStorage.size()) {
            return;
        }
        ItemStack stack = genStorage.get(slot);
        if (stack.isEmpty()) {
            return;
        }
        genStorage.set(slot, ItemStack.EMPTY);
        refreshGenStorageBlocked();
        giveTakenStack(player, stack);
        setChanged();
    }

    /** Moves every storage stack into the player's inventory (overflow drops at their feet). */
    public void takeAllGeneration(ServerPlayer player) {
        boolean tookAny = false;
        for (int i = 0; i < genStorage.size(); i++) {
            ItemStack stack = genStorage.get(i);
            if (!stack.isEmpty()) {
                genStorage.set(i, ItemStack.EMPTY);
                giveTakenStack(player, stack);
                tookAny = true;
            }
        }
        if (tookAny) {
            refreshGenStorageBlocked();
            setChanged();
        }
    }

    private static void giveTakenStack(ServerPlayer player, ItemStack stack) {
        if (!player.getInventory().add(stack)) {
            player.drop(stack, false);
        }
    }

    // Costs are generated with distinct item ids per cost list, so per-entry availability checks are exact.

    private boolean canPayCosts(List<GenerationCatalog.ItemCost> costs, ServerPlayer player) {
        for (GenerationCatalog.ItemCost cost : costs) {
            if (availableItemCount(cost.itemId(), player) < cost.count()) {
                return false;
            }
        }
        return true;
    }

    /** Total count of an item across this flag's storage and the player's whole inventory. */
    private int availableItemCount(String itemId, ServerPlayer player) {
        int total = 0;
        for (ItemStack stack : genStorage) {
            if (isItemId(stack, itemId)) {
                total += stack.getCount();
            }
        }
        var inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (isItemId(stack, itemId)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    /** Deducts a validated cost: flag storage first, then the player's inventory. Call only after {@link #canPayCosts}. */
    private void payCosts(List<GenerationCatalog.ItemCost> costs, ServerPlayer player) {
        for (GenerationCatalog.ItemCost cost : costs) {
            int remaining = cost.count();
            for (int i = 0; i < genStorage.size() && remaining > 0; i++) {
                ItemStack stack = genStorage.get(i);
                if (isItemId(stack, cost.itemId())) {
                    int take = Math.min(stack.getCount(), remaining);
                    stack.setCount(stack.getCount() - take);
                    if (stack.getCount() <= 0) {
                        genStorage.set(i, ItemStack.EMPTY);
                    }
                    remaining -= take;
                }
            }
            var inventory = player.getInventory();
            for (int i = 0; i < inventory.getContainerSize() && remaining > 0; i++) {
                ItemStack stack = inventory.getItem(i);
                if (isItemId(stack, cost.itemId())) {
                    int take = Math.min(stack.getCount(), remaining);
                    stack.setCount(stack.getCount() - take);
                    if (stack.getCount() <= 0) {
                        inventory.setItem(i, ItemStack.EMPTY);
                    }
                    remaining -= take;
                }
            }
        }
        refreshGenStorageBlocked();
        player.getInventory().setChanged();
        setChanged();
    }

    private static boolean isItemId(ItemStack stack, String itemId) {
        if (stack.isEmpty()) {
            return false;
        }
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return id != null && id.toString().equals(itemId);
    }

    /** Full generation snapshot for the interface packet (storage stacks are copied). */
    public GenerationStatePacket buildGenerationState(ResourceLocation dimension, BlockPos pos, RandomSource random,
                                                        boolean debugFree) {
        ensureGenerationInitialized(random);
        List<ItemStack> storageCopy = new ArrayList<>(genStorage.size());
        for (ItemStack stack : genStorage) {
            storageCopy.add(stack.isEmpty() ? ItemStack.EMPTY : stack.copy());
        }
        List<List<GenerationCatalog.ItemCost>> costs = new ArrayList<>();
        for (GenerationCatalog.Upgrade upgrade : GenerationCatalog.Upgrade.values()) {
            costs.add(new ArrayList<>(genCosts.getOrDefault(upgrade, List.of())));
        }
        int secondsLeft = genCycleTicksLeft > 0 ? (genCycleTicksLeft + 19) / 20
                : GenerationCatalog.cycleSeconds(CastleFlagConfig.generationBaseCycleSeconds(), genSpeed);
        return new GenerationStatePacket(dimension, pos, genSpeed, genQuantity, genCapacity, genQuality,
                CastleFlagConfig.generationSlotLimit(), CastleFlagConfig.generationStorageSlotsPerLevel(),
                secondsLeft, generationStatus().ordinal(), storageCopy,
                new ArrayList<>(genUnlocked), new ArrayList<>(genSelected), costs, debugFree);
    }

    // ------------------------------------------------------------------ ticking

    public static void serverTick(Level level, BlockPos pos, BlockState state, CastleFlagBlockEntity flag) {
        flag.tickCapture((ServerLevel) level, pos, state);
    }

    /**
     * Tier-tree capture gate: conquering a flag your team did not place requires at least one of
     * its child flags to currently be held by the attacking team (capture walks down the tree:
     * tier 3 -&gt; its tier 2 -&gt; tier 1). Recapturing your own placed flag is never gated - except
     * for flags sealed by their kingdom's fall, which the founding team can never take back.
     * Flags without registered children (leaf flags, flags placed outside the item flow) are
     * never gated either.
     */
    private static boolean isGateClosed(TeamData data, @Nullable TeamData.FlagRecord record, FlagTeam attacker) {
        if (record == null) {
            return false;
        }
        if (record.sealed() && attacker == record.ownerTeam()) {
            return true; // the kingdom fell: this flag is gone for its founding team for good
        }
        // One pass over the children instead of two registry scans (hasAnyChild + hasChildHeldBy).
        return data.captureGateClosed(record.key(), attacker, record.ownerTeam());
    }

    /** Action-bar hint for a blocked capture: fallen-kingdom flags need a different explanation than the child gate. */
    private static Component captureBlockedMessage(@Nullable TeamData.FlagRecord record, FlagTeam attacker) {
        if (record != null && record.sealed() && attacker == record.ownerTeam()) {
            return Component.translatable("message.castleflag.capture_kingdom_fallen")
                    .withStyle(ChatFormatting.RED);
        }
        return Component.translatable("message.castleflag.capture_blocked_hint").withStyle(ChatFormatting.RED);
    }

    private void tickCapture(ServerLevel level, BlockPos pos, BlockState state) {
        tickCounter++;
        if (tickCounter > 10_000_000) {
            tickCounter = 0;
        }

        if (cachedData == null) {
            cachedData = TeamService.getData(level);
        }
        TeamData data = cachedData;

        // Periodically drop registry records whose flag blocks are gone (orphans from older
        // bugs or world edits) so the child counts behind the capture gate stay honest.
        if (tickCounter % 100 == 0) {
            // Periodic variant: throttled to once per 5s server-wide inside TeamService.
            TeamService.pruneStaleFlags(data, level, false);
        }

        FlagTeam flagTeam = state.getValue(CastleFlagBlock.TEAM);
        if (cachedKey == null) {
            cachedKey = TeamService.flagKey(level, pos);
        }
        TeamData.FlagRecord flagRecord = data.findFlag(cachedKey);

        // The registry is the source of truth for who holds a registered flag. A distant
        // kingdom fall flips records without loading their chunks, so once a chunk (re)loads
        // reconcile the blocks with the record. One tick only: afterwards the states match.
        if (flagRecord != null && !flagRecord.team().isNeutral() && flagRecord.team() != flagTeam) {
            FlagTeam holder = flagRecord.team();
            level.setBlock(pos, state.setValue(CastleFlagBlock.TEAM, holder), Block.UPDATE_ALL);
            BlockPos above = pos.above();
            BlockState aboveState = level.getBlockState(above);
            if (aboveState.getBlock() instanceof CastleFlagBlock
                    && aboveState.getValue(CastleFlagBlock.HALF) == DoubleBlockHalf.UPPER) {
                level.setBlock(above, aboveState.setValue(CastleFlagBlock.TEAM, holder), Block.UPDATE_ALL);
            }
            ModNetwork.requestSync(); // the territory anchor team follows the block state
            return;
        }

        // Relocation countdown runs alongside capture; completion removes this flag block,
        // so stop ticking capture for this tick.
        if (tickTransfer(level, pos, data, flagRecord)) {
            return;
        }

        // Passive resource generation runs alongside capture (only while this chunk ticks).
        tickGeneration(level);

        double radius = TeamService.effectiveCaptureRadius(data);
        int captureSeconds = TeamService.effectiveCaptureTimeSeconds(data);

        double centerX = pos.getX() + 0.5D;
        double centerZ = pos.getZ() + 0.5D;
        double radiusSq = radius * radius;
        // Height check: the zone is a cylinder around the flag, not an infinite column.
        // Players high above or deep below the flag neither capture nor block a capture.
        double centerY = pos.getY() + 1.0D; // midpoint of the two-block flag
        double verticalRadius = TeamService.effectiveCaptureVerticalRadius(data);

        // Zone lists are allocated lazily: with nobody nearby (the common case) a tick
        // allocates nothing. A non-null list is therefore always non-empty.
        List<ServerPlayer> team1InZone = null;
        List<ServerPlayer> team2InZone = null;
        for (ServerPlayer player : level.getServer().getPlayerList().getPlayers()) {
            if (!player.isAlive() || player.isSpectator()) {
                continue;
            }
            double dx = player.getX() - centerX;
            double dz = player.getZ() - centerZ;
            if (dx * dx + dz * dz > radiusSq) {
                continue;
            }
            if (Math.abs(player.getY() - centerY) > verticalRadius) {
                continue;
            }
            FlagTeam playerTeam = data.getTeam(player.getUUID());
            if (playerTeam == FlagTeam.TEAM_1) {
                if (team1InZone == null) {
                    team1InZone = new ArrayList<>();
                }
                team1InZone.add(player);
            } else if (playerTeam == FlagTeam.TEAM_2) {
                if (team2InZone == null) {
                    team2InZone = new ArrayList<>();
                }
                team2InZone.add(player);
            }
        }
        boolean team1Present = team1InZone != null;
        boolean team2Present = team2InZone != null;
        boolean ownPresent = flagTeam == FlagTeam.TEAM_1 ? team1Present
                : (flagTeam == FlagTeam.TEAM_2 && team2Present);

        // No capture in progress yet: an unopposed enemy team in the zone starts one.
        if (capturingTeam.isNeutral() && captureProgress <= 0.0D) {
            FlagTeam enemy = FlagTeam.NEUTRAL;
            if (flagTeam == FlagTeam.TEAM_1 && team2Present && !team1Present) {
                enemy = FlagTeam.TEAM_2;
            } else if (flagTeam == FlagTeam.TEAM_2 && team1Present && !team2Present) {
                enemy = FlagTeam.TEAM_1;
            } else if (flagTeam.isNeutral()) {
                if (team1Present && !team2Present) {
                    enemy = FlagTeam.TEAM_1;
                } else if (team2Present && !team1Present) {
                    enemy = FlagTeam.TEAM_2;
                }
            }
            if (!enemy.isNeutral() && !isGateClosed(data, flagRecord, enemy)) {
                capturingTeam = enemy;
                setChanged();
                List<ServerPlayer> capturers = enemy == FlagTeam.TEAM_1 ? team1InZone : team2InZone;
                notifyCaptureStarted(level, pos, enemy, capturers);
            } else if (!enemy.isNeutral() && tickCounter % 20 == 0) {
                // Tier gate closed: tell the attackers what they must take first (throttled to 1/s).
                List<ServerPlayer> attackers = enemy == FlagTeam.TEAM_1 ? team1InZone : team2InZone;
                Component hint = captureBlockedMessage(flagRecord, enemy);
                for (ServerPlayer attacker : attackers) {
                    attacker.displayClientMessage(hint, true);
                }
            }
        }

        if (capturingTeam.isNeutral()) {
            wasProgressing = false;
            return;
        }

        List<ServerPlayer> capturers = capturingTeam == FlagTeam.TEAM_1 ? team1InZone : team2InZone;
        boolean capturersPresent = capturers != null;
        boolean blockersPresent;
        if (flagTeam.isNeutral()) {
            blockersPresent = capturingTeam == FlagTeam.TEAM_1 ? team2Present : team1Present;
        } else {
            blockersPresent = ownPresent;
        }

        boolean gateClosed = isGateClosed(data, flagRecord, capturingTeam);
        boolean progressing = capturersPresent && !blockersPresent && !gateClosed;
        boolean held = capturersPresent && (blockersPresent || gateClosed);
        double step = (1.0D / 20.0D) / captureSeconds;

        if (progressing) {
            captureProgress += step;
        } else if (!capturersPresent) {
            captureProgress -= step;
        }
        // held: an opposing player in the zone freezes the capture

        if (captureProgress >= 1.0D) {
            completeCapture(level, pos, state, capturers == null ? List.of() : capturers);
            return;
        }
        if (captureProgress <= 0.0D) {
            captureProgress = 0.0D;
            if (!capturersPresent) {
                capturingTeam = FlagTeam.NEUTRAL;
            }
        }
        setChanged();

        if (wasProgressing && held) {
            for (ServerPlayer capturer : capturers) {
                capturer.sendSystemMessage(Component.translatable("message.castleflag.capture_paused")
                        .withStyle(ChatFormatting.YELLOW));
            }
        }
        wasProgressing = progressing;

        if ((captureProgress > 0.0D || (gateClosed && capturersPresent)) && tickCounter % 20 == 0) {
            sendCaptureActionBars(team1InZone, team2InZone, progressing, held, gateClosed, flagRecord);
        }
    }

    // ------------------------------------------------------------------ feedback

    private void notifyCaptureStarted(ServerLevel level, BlockPos pos, FlagTeam team, List<ServerPlayer> capturers) {
        for (ServerPlayer capturer : capturers) {
            capturer.sendSystemMessage(Component.translatable("message.castleflag.capture_started",
                    pos.getX(), pos.getY(), pos.getZ()).withStyle(team.color()));
        }
        if (CastleFlagConfig.broadcastCaptureEvents()) {
            broadcastExcept(level.getServer(), Component.translatable(
                    "message.castleflag.capture_started_broadcast",
                    team.displayName(), pos.getX(), pos.getY(), pos.getZ()), capturers);
        }
    }

    // ------------------------------------------------------------------ transfer (relocation)

    /**
     * Starts the relocation timer for this flag on behalf of {@code team} (its current holder;
     * callers validate that). Progress is interrupted when the record vanishes or changes
     * holder, or when no player of the team stays inside this flag's territory (flagArea).
     * On completion the flag goes into the nearest such player's inventory - see tickTransfer.
     */
    public void startTransfer(ServerLevel level, TeamData data, FlagTeam team) {
        if (isTransferring()) {
            return;
        }
        transferTeam = team;
        transferTicksLeft = TeamService.effectiveTransferTimeSeconds(data) * 20;
        setChanged();
        Component message = Component.translatable("message.castleflag.transfer_started",
                TeamService.formatTransferTime((transferTicksLeft + 19) / 20));
        for (ServerPlayer player : teamPlayersInTerritory(level, this.getBlockPos(), data, team)) {
            player.sendSystemMessage(message);
        }
    }

    /**
     * Advances the relocation timer by one tick. Returns true when the transfer completed
     * and the flag block was removed (callers must stop ticking this block entity).
     */
    private boolean tickTransfer(ServerLevel level, BlockPos pos, TeamData data, @Nullable TeamData.FlagRecord record) {
        if (!isTransferring()) {
            return false;
        }
        ServerPlayer nearest = nearestTeamPlayerInTerritory(level, pos, data, transferTeam);
        // Martial law declared on this flag (war!) also interrupts the relocation.
        if (record == null || record.team() != transferTeam || nearest == null || record.martialLaw()) {
            cancelTransfer(level, data);
            return false;
        }
        if (transferTicksLeft > 0) {
            transferTicksLeft--;
            setChanged();
            return false;
        }
        completeTransfer(level, pos, data, record, nearest);
        return true;
    }

    private void cancelTransfer(ServerLevel level, TeamData data) {
        FlagTeam team = transferTeam;
        transferTicksLeft = -1;
        transferTeam = FlagTeam.NEUTRAL;
        setChanged();
        if (!team.isNeutral()) {
            Component message = Component.translatable("message.castleflag.transfer_cancelled");
            for (ServerPlayer player : level.getServer().getPlayerList().getPlayers()) {
                if (data.getTeam(player.getUUID()) == team) {
                    player.sendSystemMessage(message);
                }
            }
        }
    }

    private void completeTransfer(ServerLevel level, BlockPos pos, TeamData data,
                                  TeamData.FlagRecord record, ServerPlayer receiver) {
        transferTicksLeft = -1;
        transferTeam = FlagTeam.NEUTRAL;
        // Snapshot the flag's identity into the item first; the registry record goes with
        // the block-entity removal below, the item tag carries everything for re-placement.
        // The generation state rides along in the same tag so storage/upgrades survive the move.
        CompoundTag generationTag = new CompoundTag();
        saveGenerationTo(generationTag);
        ItemStack stack = TeamService.buildTransferredFlagStack(data, record, generationTag);
        level.destroyBlock(pos, false);
        BlockPos above = pos.above();
        BlockState aboveState = level.getBlockState(above);
        if (aboveState.getBlock() instanceof CastleFlagBlock
                && aboveState.getValue(CastleFlagBlock.HALF) == DoubleBlockHalf.UPPER) {
            level.destroyBlock(above, false);
        }
        if (!receiver.getInventory().add(stack)) {
            receiver.drop(stack, false);
        }
        receiver.sendSystemMessage(Component.translatable("message.castleflag.transfer_received")
                .withStyle(ChatFormatting.GREEN));
        ModNetwork.requestSync(); // territory anchor removed with the block
    }

    /** Online players of {@code team} inside this flag's territory (horizontal flagArea radius). */
    private static List<ServerPlayer> teamPlayersInTerritory(ServerLevel level, BlockPos pos, TeamData data, FlagTeam team) {
        double radius = TeamService.effectiveFlagAreaRadius(data);
        double radiusSq = radius * radius;
        double centerX = pos.getX() + 0.5D;
        double centerZ = pos.getZ() + 0.5D;
        List<ServerPlayer> result = new ArrayList<>();
        for (ServerPlayer player : level.getServer().getPlayerList().getPlayers()) {
            if (!player.isAlive() || player.isSpectator() || player.level() != level) {
                continue;
            }
            if (data.getTeam(player.getUUID()) != team) {
                continue;
            }
            double distSq = sq(player.getX() - centerX) + sq(player.getZ() - centerZ);
            if (distSq <= radiusSq) {
                result.add(player);
            }
        }
        return result;
    }

    private static @Nullable ServerPlayer nearestTeamPlayerInTerritory(ServerLevel level, BlockPos pos,
                                                                        TeamData data, FlagTeam team) {
        // Single pass: filter and distance in one loop (the list-based variant computed
        // every candidate's distance twice and allocated a list per tick).
        double radius = TeamService.effectiveFlagAreaRadius(data);
        double radiusSq = radius * radius;
        double centerX = pos.getX() + 0.5D;
        double centerZ = pos.getZ() + 0.5D;
        ServerPlayer best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (ServerPlayer player : level.getServer().getPlayerList().getPlayers()) {
            if (!player.isAlive() || player.isSpectator() || player.level() != level) {
                continue;
            }
            if (data.getTeam(player.getUUID()) != team) {
                continue;
            }
            double distSq = sq(player.getX() - centerX) + sq(player.getZ() - centerZ);
            if (distSq <= radiusSq && distSq < bestDistSq) {
                bestDistSq = distSq;
                best = player;
            }
        }
        return best;
    }

    private static double sq(double value) {
        return value * value;
    }

    private void completeCapture(ServerLevel level, BlockPos pos, BlockState state, List<ServerPlayer> capturers) {
        FlagTeam newTeam = capturingTeam;
        level.setBlock(pos, state.setValue(CastleFlagBlock.TEAM, newTeam), Block.UPDATE_ALL);
        // The cloth lives on the upper half: it must flip colour together with the lower half.
        BlockPos above = pos.above();
        BlockState aboveState = level.getBlockState(above);
        if (aboveState.getBlock() instanceof CastleFlagBlock
                && aboveState.getValue(CastleFlagBlock.HALF) == DoubleBlockHalf.UPPER) {
            level.setBlock(above, aboveState.setValue(CastleFlagBlock.TEAM, newTeam), Block.UPDATE_ALL);
        }

        // Persist the flip in the tier tree (owner/tier/parent stay untouched).
        TeamData data = TeamService.getData(level);
        TeamData.FlagRecord record = TeamService.findFlagAt(data, level, pos);
        if (record != null) {
            TeamService.updateFlagTeamAt(data, level, pos, newTeam);
            data.clearMartialLaw(record.key()); // martial law ends when the flag is taken
        }

        // Taking the enemy's main (tier 1) flag topples their whole kingdom: every flag the
        // fallen team founded flips to the capturing team right away. This is gameplay, not
        // messaging, so it does not depend on the capture-broadcast toggle below.
        boolean kingdomFallen = record != null && record.tier() == 1
                && newTeam != record.ownerTeam() && !newTeam.isNeutral();
        if (kingdomFallen) {
            TeamService.transferFallenKingdomFlags(level, record.ownerTeam(), newTeam, record.key());
        }

        captureProgress = 0.0D;
        capturingTeam = FlagTeam.NEUTRAL;
        wasProgressing = false;
        setChanged();

        // The flag changed team: clients must relearn whose territory this is (sent at tick end).
        ModNetwork.requestSync();

        for (ServerPlayer capturer : capturers) {
            capturer.sendSystemMessage(Component.translatable("message.castleflag.capture_complete",
                    newTeam.displayName()).withStyle(newTeam.color()));
        }
        if (CastleFlagConfig.broadcastCaptureEvents()) {
            broadcastExcept(level.getServer(), Component.translatable(
                    "message.castleflag.capture_complete_broadcast",
                    newTeam.displayName(), pos.getX(), pos.getY(), pos.getZ()), capturers);
        }
        // Taking the enemy's main (tier 1) flag means their kingdom has fallen.
        if (kingdomFallen && CastleFlagConfig.broadcastCaptureEvents()) {
            broadcastExcept(level.getServer(), Component.translatable(
                    "message.castleflag.kingdom_fallen", record.ownerTeam().displayName()), List.of());
        }

        level.playSound(null, pos, SoundEvents.PLAYER_LEVELUP, SoundSource.BLOCKS, 1.0F,
                newTeam == FlagTeam.TEAM_1 ? 1.0F : 1.25F);
        float r = newTeam == FlagTeam.TEAM_1 ? 1.0F : 0.25F;
        float g = newTeam == FlagTeam.TEAM_1 ? 0.2F : 0.45F;
        float b = newTeam == FlagTeam.TEAM_1 ? 0.2F : 1.0F;
        level.sendParticles(new DustParticleOptions(new Vector3f(r, g, b), 1.5F),
                pos.getX() + 0.5D, pos.getY() + 1.0D, pos.getZ() + 0.5D,
                40, 1.2D, 0.8D, 1.2D, 0.0D);
    }

    private void sendCaptureActionBars(List<ServerPlayer> team1InZone, List<ServerPlayer> team2InZone,
                                       boolean progressing, boolean held, boolean gated,
                                       @Nullable TeamData.FlagRecord flagRecord) {
        String percent = Math.round(captureProgress * 100.0D) + "%";
        Component message;
        if (gated) {
            message = captureBlockedMessage(flagRecord, capturingTeam);
        } else if (progressing) {
            message = Component.translatable("message.castleflag.capture_progress",
                    percent, capturingTeam.displayName()).withStyle(capturingTeam.color());
        } else if (held) {
            message = Component.translatable("message.castleflag.capture_held", percent)
                    .withStyle(ChatFormatting.YELLOW);
        } else {
            message = Component.translatable("message.castleflag.capture_regressing", percent)
                    .withStyle(ChatFormatting.GRAY);
        }
        if (team1InZone != null) {
            for (ServerPlayer player : team1InZone) {
                player.displayClientMessage(message, true);
            }
        }
        if (team2InZone != null) {
            for (ServerPlayer player : team2InZone) {
                player.displayClientMessage(message, true);
            }
        }
    }

    private static void broadcastExcept(MinecraftServer server, Component message, List<ServerPlayer> excluded) {
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            if (!excluded.contains(online)) {
                online.sendSystemMessage(message);
            }
        }
    }
}
