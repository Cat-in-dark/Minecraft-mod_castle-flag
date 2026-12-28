package com.catdark.castleflag.client;

import com.catdark.castleflag.CastleFlagMod;
import com.catdark.castleflag.network.ClientTerritoryCache;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Client-only housekeeping for the synced territory state: forget it when leaving a
 * world/server so a stale copy can never slow down breaking in an unrelated world
 * before the fresh login sync arrives.
 */
@Mod.EventBusSubscriber(modid = CastleFlagMod.MODID, value = Dist.CLIENT)
public final class ClientTerritoryEvents {

    private ClientTerritoryEvents() {
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        ClientTerritoryCache.clear();
    }
}
