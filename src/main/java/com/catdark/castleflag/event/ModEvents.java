package com.catdark.castleflag.event;

import com.catdark.castleflag.CastleFlagMod;
import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.team.TeamData;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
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

    @SubscribeEvent
    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        if (event.getState().getBlock() instanceof CastleFlagBlock) {
            if (event.getPlayer().getAbilities().instabuild) {
                return; // Creative mode may break flags (cleanup, world editing, tests)
            }
            event.setCanceled(true);
            if (event.getPlayer() instanceof ServerPlayer player) {
                player.sendSystemMessage(Component.translatable("message.castleflag.break_creative_only")
                        .withStyle(ChatFormatting.RED));
            }
            return;
        }

        // At a 100% slowdown blocks cannot be destroyed at all inside enemy territory.
        // BreakSpeed alone (below) already covers Survival; this also stops Creative insta-mine.
        if (!(event.getPlayer() instanceof ServerPlayer player)
                || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        TeamData data = TeamService.getData(level);
        if (TeamService.effectiveFlagAreaBlockBreakSlowdown(data) >= 1.0D
                && TeamService.isInEnemyFlagTerritory(player, data,
                        event.getPos().getX() + 0.5D, event.getPos().getZ() + 0.5D)) {
            event.setCanceled(true);
        }
    }

    /**
     * Slows block breaking for opposing-team players inside a flag's territory.
     * Server-side only: the server computes break progress, so this also defeats insta-mine
     * (a 1.0 slowdown zeroes the speed). Creative insta-break bypasses speed entirely and is
     * handled by the full-slowdown cancellation in {@link #onBlockBreak} instead.
     */
    @SubscribeEvent
    public static void onBreakSpeed(PlayerEvent.BreakSpeed event) {
        if (!(event.getEntity() instanceof ServerPlayer player)
                || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        TeamData data = TeamService.getData(level);
        double slowdown = TeamService.effectiveFlagAreaBlockBreakSlowdown(data);
        if (slowdown <= 0.0D) {
            return;
        }
        double x = event.getPosition().map(pos -> pos.getX() + 0.5D).orElse(player.getX());
        double z = event.getPosition().map(pos -> pos.getZ() + 0.5D).orElse(player.getZ());
        if (!TeamService.isInEnemyFlagTerritory(player, data, x, z)) {
            return;
        }
        event.setNewSpeed(Math.max(0.0F, event.getOriginalSpeed() * (float) (1.0D - slowdown)));
    }

    /** Opposing-team players cannot open storage blocks (anything exposing an item handler) inside a flag's territory. */
    @SubscribeEvent
    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer player)
                || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        BlockEntity blockEntity = level.getBlockEntity(event.getPos());
        if (blockEntity == null
                || blockEntity.getCapability(ForgeCapabilities.ITEM_HANDLER).isPresent() == false) {
            return;
        }
        TeamData data = TeamService.getData(level);
        if (TeamService.isInEnemyFlagTerritory(player, data,
                event.getPos().getX() + 0.5D, event.getPos().getZ() + 0.5D)) {
            event.setCanceled(true);
            player.sendSystemMessage(Component.translatable("message.castleflag.storage_interact_blocked")
                    .withStyle(ChatFormatting.RED));
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        TeamService.clearFlagAnchors();
    }
}
