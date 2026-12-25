package com.catdark.castleflag.event;

import com.catdark.castleflag.CastleFlagMod;
import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.team.TeamData;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Forge-bus hooks:
 * <ul>
 *   <li>on login, refresh the stored player record (name/team) so debug commands stay accurate;</li>
 *   <li>on flag placement, re-check the distance limit and team availability as a safety net
 *       for any placement path that bypasses {@code CastleFlagBlockItem}.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = CastleFlagMod.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ModEvents {

    private ModEvents() {
    }

    @SubscribeEvent
    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            TeamService.touchPlayer(player);
        }
    }

    @SubscribeEvent
    public static void onEntityPlace(BlockEvent.EntityPlaceEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        if (!(event.getPlacedBlock().getBlock() instanceof CastleFlagBlock)) {
            return;
        }
        if (!(player.level() instanceof ServerLevel level)) {
            return;
        }
        TeamData data = TeamService.getData(level);
        TeamService.BlockReason blocked = TeamService.checkPlacement(level, player, event.getPos(), data);
        if (blocked != TeamService.BlockReason.NONE) {
            event.setCanceled(true);
            TeamService.sendBlockedMessage(player, blocked, event.getPos(), data);
        }
    }
}
