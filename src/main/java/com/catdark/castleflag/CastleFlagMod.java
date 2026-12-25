package com.catdark.castleflag;

import com.catdark.castleflag.config.CastleFlagConfig;
import com.catdark.castleflag.network.ModNetwork;
import com.catdark.castleflag.registry.ModBlockEntities;
import com.catdark.castleflag.registry.ModBlocks;
import com.mojang.logging.LogUtils;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraftforge.event.BuildCreativeModeTabContentsEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

/**
 * Castle Flag: place a flag to join one of two teams.
 * <p>
 * The first player to place a flag joins team 1, the next neutral player joins team 2,
 * and once both teams have at least one member no new neutral player can take a team
 * by placing a flag. The mod is fully server-side in its logic and does not talk to
 * Mojang authentication services, so it works unchanged on offline-mode servers.
 */
@Mod(CastleFlagMod.MODID)
public class CastleFlagMod {
    public static final String MODID = "castleflag";
    private static final Logger LOGGER = LogUtils.getLogger();

    // Forge 47.2.0 instantiates @Mod classes through a no-arg constructor
    // (FMLModContainer.constructMod). The FMLJavaModLoadingContext constructor
    // parameter was only added in later Forge versions, so use the static get().
    public CastleFlagMod() {
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();

        ModBlocks.register(modEventBus);
        ModBlockEntities.register(modEventBus);
        ModNetwork.register();
        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, CastleFlagConfig.SPEC);

        // No crafting recipe yet: put the flag into the Creative inventory so it can be tested.
        modEventBus.addListener(this::addCreativeModeTabsContents);

        LOGGER.info("CastleFlag loaded (mod id: {})", MODID);
    }

    private void addCreativeModeTabsContents(BuildCreativeModeTabContentsEvent event) {
        if (event.getTabKey() == CreativeModeTabs.FUNCTIONAL_BLOCKS) {
            event.accept(ModBlocks.CASTLE_FLAG_ITEM.get());
        }
    }
}
