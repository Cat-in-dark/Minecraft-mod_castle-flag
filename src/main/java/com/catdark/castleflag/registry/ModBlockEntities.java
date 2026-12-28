package com.catdark.castleflag.registry;

import com.catdark.castleflag.CastleFlagMod;
import com.catdark.castleflag.block.CastleFlagBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

/**
 * Registers the castle-flag block entity, which stores per-flag capture progress
 * (see {@code CastleFlagBlockEntity}) in the flag block's NBT.
 */
public final class ModBlockEntities {
    public static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITY_TYPES =
            DeferredRegister.create(ForgeRegistries.BLOCK_ENTITY_TYPES, CastleFlagMod.MODID);

    public static final RegistryObject<BlockEntityType<CastleFlagBlockEntity>> CASTLE_FLAG =
            BLOCK_ENTITY_TYPES.register("castle_flag",
                    () -> BlockEntityType.Builder.of(CastleFlagBlockEntity::new, ModBlocks.CASTLE_FLAG.get()).build(null));

    private ModBlockEntities() {
    }

    public static void register(IEventBus modEventBus) {
        BLOCK_ENTITY_TYPES.register(modEventBus);
    }
}
