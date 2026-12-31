package com.catdark.castleflag.network;

import com.catdark.castleflag.client.GenerationScreen;
import com.catdark.castleflag.team.GenerationCatalog;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Server -&gt; client packet carrying a full generation snapshot of one flag: upgrade
 * levels, storage contents, unlocked/selected resources, fixed next-level costs and
 * the current run status. Sent in answer to {@link GenerationOpenRequestPacket} and
 * after every {@link GenerationActionPacket}; the client opens (or refreshes) the
 * generation screen from it. Registered PLAY_TO_CLIENT.
 */
public final class GenerationStatePacket {
    private final ResourceLocation dimension;
    private final BlockPos pos;
    private final int speed;
    private final int quantity;
    private final int capacity;
    private final int quality;
    private final int slotLimit;
    private final int storageSlotsPerLevel;
    private final int cycleSecondsLeft;
    private final int statusOrdinal;
    /** One entry per storage slot (empty slots are ItemStack.EMPTY). */
    private final List<ItemStack> storage;
    private final List<String> unlocked;
    private final List<String> selected;
    /** Fixed next-level cost per upgrade, indexed by {@link GenerationCatalog.Upgrade#ordinal()}. */
    private final List<List<GenerationCatalog.ItemCost>> costs;
    /** True when the receiving player has generation debug mode on (unlocks/upgrades are free). */
    private final boolean debugFree;

    public GenerationStatePacket(ResourceLocation dimension, BlockPos pos,
                                 int speed, int quantity, int capacity, int quality,
                                 int slotLimit, int storageSlotsPerLevel, int cycleSecondsLeft, int statusOrdinal,
                                 List<ItemStack> storage, List<String> unlocked, List<String> selected,
                                 List<List<GenerationCatalog.ItemCost>> costs, boolean debugFree) {
        this.dimension = dimension;
        this.pos = pos;
        this.speed = speed;
        this.quantity = quantity;
        this.capacity = capacity;
        this.quality = quality;
        this.slotLimit = slotLimit;
        this.storageSlotsPerLevel = storageSlotsPerLevel;
        this.cycleSecondsLeft = cycleSecondsLeft;
        this.statusOrdinal = statusOrdinal;
        this.storage = storage;
        this.unlocked = unlocked;
        this.selected = selected;
        this.costs = costs;
        this.debugFree = debugFree;
    }

    public ResourceLocation dimension() {
        return dimension;
    }

    public BlockPos pos() {
        return pos;
    }

    public int levelOf(GenerationCatalog.Upgrade upgrade) {
        return switch (upgrade) {
            case SPEED -> speed;
            case QUANTITY -> quantity;
            case CAPACITY -> capacity;
            case QUALITY -> quality;
        };
    }

    public int slotLimit() {
        return slotLimit;
    }

    public int storageSlotsPerLevel() {
        return storageSlotsPerLevel;
    }

    public int cycleSecondsLeft() {
        return cycleSecondsLeft;
    }

    public GenerationCatalog.GenStatus status() {
        GenerationCatalog.GenStatus[] values = GenerationCatalog.GenStatus.values();
        return statusOrdinal >= 0 && statusOrdinal < values.length
                ? values[statusOrdinal] : GenerationCatalog.GenStatus.NO_RESOURCES;
    }

    public List<ItemStack> storage() {
        return storage;
    }

    public List<String> unlocked() {
        return unlocked;
    }

    public List<String> selected() {
        return selected;
    }

    public List<GenerationCatalog.ItemCost> costOf(GenerationCatalog.Upgrade upgrade) {
        int ordinal = upgrade.ordinal();
        return ordinal < costs.size() ? costs.get(ordinal) : List.of();
    }

    /** True when the receiving player has generation debug mode on (unlocks/upgrades are free). */
    public boolean debugFree() {
        return debugFree;
    }

    public static void encode(GenerationStatePacket packet, FriendlyByteBuf buf) {
        buf.writeResourceLocation(packet.dimension);
        buf.writeBlockPos(packet.pos);
        buf.writeVarInt(packet.speed);
        buf.writeVarInt(packet.quantity);
        buf.writeVarInt(packet.capacity);
        buf.writeVarInt(packet.quality);
        buf.writeVarInt(packet.slotLimit);
        buf.writeVarInt(packet.storageSlotsPerLevel);
        buf.writeVarInt(packet.cycleSecondsLeft);
        buf.writeVarInt(packet.statusOrdinal);
        buf.writeVarInt(packet.storage.size());
        for (ItemStack stack : packet.storage) {
            if (stack.isEmpty()) {
                buf.writeBoolean(false);
            } else {
                buf.writeBoolean(true);
                ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                buf.writeUtf(id == null ? "" : id.toString());
                buf.writeVarInt(stack.getCount());
            }
        }
        writeStringList(buf, packet.unlocked);
        writeStringList(buf, packet.selected);
        for (GenerationCatalog.Upgrade upgrade : GenerationCatalog.Upgrade.values()) {
            List<GenerationCatalog.ItemCost> cost = packet.costOf(upgrade);
            buf.writeVarInt(cost.size());
            for (GenerationCatalog.ItemCost entry : cost) {
                buf.writeUtf(entry.itemId());
                buf.writeVarInt(entry.count());
            }
        }
        buf.writeBoolean(packet.debugFree);
    }

    public static GenerationStatePacket decode(FriendlyByteBuf buf) {
        ResourceLocation dimension = buf.readResourceLocation();
        BlockPos pos = buf.readBlockPos();
        int speed = buf.readVarInt();
        int quantity = buf.readVarInt();
        int capacity = buf.readVarInt();
        int quality = buf.readVarInt();
        int slotLimit = buf.readVarInt();
        int storageSlotsPerLevel = buf.readVarInt();
        int cycleSecondsLeft = buf.readVarInt();
        int statusOrdinal = buf.readVarInt();
        int slotCount = buf.readVarInt();
        List<ItemStack> storage = new ArrayList<>(slotCount);
        for (int i = 0; i < slotCount; i++) {
            if (!buf.readBoolean()) {
                storage.add(ItemStack.EMPTY);
            } else {
                storage.add(decodeStack(buf.readUtf(), buf.readVarInt()));
            }
        }
        List<String> unlocked = readStringList(buf);
        List<String> selected = readStringList(buf);
        List<List<GenerationCatalog.ItemCost>> costs = new ArrayList<>();
        for (int u = 0; u < GenerationCatalog.Upgrade.values().length; u++) {
            int size = buf.readVarInt();
            List<GenerationCatalog.ItemCost> cost = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                cost.add(new GenerationCatalog.ItemCost(buf.readUtf(), buf.readVarInt()));
            }
            costs.add(cost);
        }
        boolean debugFree = buf.readBoolean();
        return new GenerationStatePacket(dimension, pos, speed, quantity, capacity, quality,
                slotLimit, storageSlotsPerLevel, cycleSecondsLeft, statusOrdinal,
                storage, unlocked, selected, costs, debugFree);
    }

    private static ItemStack decodeStack(String itemId, int count) {
        // resolveItem never returns the registry default (AIR) for unknown ids.
        @Nullable Item item = TeamService.resolveItem(itemId);
        return item == null ? ItemStack.EMPTY : new ItemStack(item, count);
    }

    private static void writeStringList(FriendlyByteBuf buf, List<String> values) {
        buf.writeVarInt(values.size());
        for (String value : values) {
            buf.writeUtf(value);
        }
    }

    private static List<String> readStringList(FriendlyByteBuf buf) {
        int size = buf.readVarInt();
        List<String> values = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            values.add(buf.readUtf());
        }
        return values;
    }

    public static void handle(GenerationStatePacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        if (context.getDirection().getReceptionSide().isClient()) {
            context.enqueueWork(() -> GenerationScreen.open(packet));
        }
        context.setPacketHandled(true);
    }
}
