package com.catdark.castleflag.registry;

import com.catdark.castleflag.CastleFlagMod;
import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.item.CastleFlagBlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

/**
 * Registers the castle-flag block and its item ({@code castleflag:castle_flag}).
 * There is intentionally no crafting recipe yet: the flag is handed out through the
 * Creative inventory (Functional Blocks) or with {@code /give @s castleflag:castle_flag}.
 */
public final class ModBlocks {
    public static final DeferredRegister<Block> BLOCKS =
            DeferredRegister.create(ForgeRegistries.BLOCKS, CastleFlagMod.MODID);
    public static final DeferredRegister<Item> ITEMS =
            DeferredRegister.create(ForgeRegistries.ITEMS, CastleFlagMod.MODID);

    public static final RegistryObject<Block> CASTLE_FLAG = BLOCKS.register("castle_flag", CastleFlagBlock::new);
    public static final RegistryObject<Item> CASTLE_FLAG_ITEM = ITEMS.register("castle_flag",
            () -> new CastleFlagBlockItem(CASTLE_FLAG.get(), new Item.Properties()));

    private ModBlocks() {
    }

    public static void register(IEventBus modEventBus) {
        BLOCKS.register(modEventBus);
        ITEMS.register(modEventBus);
    }
}
