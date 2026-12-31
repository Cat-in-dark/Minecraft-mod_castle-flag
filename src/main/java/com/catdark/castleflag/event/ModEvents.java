package com.catdark.castleflag.event;

import com.catdark.castleflag.CastleFlagMod;
import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.block.CastleFlagBlockEntity;
import com.catdark.castleflag.network.ClientTerritoryCache;
import com.catdark.castleflag.network.FlagInfoPacket;
import com.catdark.castleflag.network.JoinConfirmPacket;
import com.catdark.castleflag.network.ModNetwork;
import com.catdark.castleflag.team.FlagTeam;
import com.catdark.castleflag.team.TeamData;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.event.level.ExplosionEvent;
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
            // The client needs the territory state to slow its own break prediction to match the
            // server. Only request a sync here (flushed at tick end for everyone, including this
            // freshly logged-in player) — sending during login/chunk loading is unsafe.
            ModNetwork.requestSync();
        }
    }

    @SubscribeEvent
    public static void onEntityPlace(BlockEvent.EntityPlaceEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        if (!(player.level() instanceof ServerLevel level)) {
            return;
        }
        TeamData data = TeamService.getData(level);

        // Territory build block: the opposing team cannot place anything (blocks, fluids,
        // even flags) inside a flag's territory - except items on the place-whitelist
        // (config flagArea.placeWhitelist, torch-like light items by default; ladders,
        // regular blocks and TNT stay blocked). Checked by target position and for every
        // placed block; neutral players are exempt, mirroring the break/storage rules.
        // The client twin in onRightClickBlock cancels non-whitelisted block-item
        // placements before the packet is sent, so no ghost block flickers.
        if (TeamService.isInEnemyFlagTerritory(player, data,
                event.getPos().getX() + 0.5D, event.getPos().getZ() + 0.5D)
                && !TeamService.isWhitelistedPlacement(player, event.getPlacedBlock().getBlock())) {
            event.setCanceled(true);
            player.sendSystemMessage(Component.translatable("message.castleflag.territory_no_build")
                    .withStyle(ChatFormatting.RED));
            return;
        }

        if (!(event.getPlacedBlock().getBlock() instanceof CastleFlagBlock)) {
            return;
        }
        // The upper half is placed by the block itself (setPlacedBy) as part of the same
        // placement; never second-guess it here.
        if (event.getPlacedBlock().getValue(CastleFlagBlock.HALF) == DoubleBlockHalf.UPPER) {
            return;
        }
        // Relocated flag: the item already validated team + home circle and marked this
        // placement; the normal tier/distance resolution must not second-guess it.
        if (TeamService.consumeTransferredPlacement(TeamService.flagKey(level, event.getPos()))) {
            return;
        }

        // Tier resolution first (non-neutral placements; mirrors CastleFlagBlockItem), then
        // the full placement check below (distance limit for every tier, founding included).
        // This handler only VALIDATES: registering
        // here made a second resolution of the same click see the just-registered flag as its
        // own parent at distance 0 ("too close") and undo a successful placement. Registration
        // happens solely in CastleFlagBlockItem after a successful place.
        TeamService.TierPlacement tier = null;
        FlagTeam placedTeam = event.getPlacedBlock().getValue(CastleFlagBlock.TEAM);
        if (!placedTeam.isNeutral()) {
            tier = TeamService.resolveTierPlacement(data, level, event.getPos(), placedTeam);
            if (!tier.allowed()) {
                event.setCanceled(true);
                TeamService.sendTierBlockedMessage(player, tier, data);
                return;
            }
        }

        TeamService.BlockReason blocked = TeamService.checkPlacement(level, player, event.getPos(), data);
        if (blocked != TeamService.BlockReason.NONE) {
            event.setCanceled(true);
            TeamService.sendBlockedMessage(player, blocked, event.getPos(), data);
            return;
        }
    }

    /**
     * Right-clicking a flag opens its info screen - but only for a player of the team that
     * currently holds the flag (for flags without a registry record, the block-state team).
     * A neutral player right-clicking a tier 1 main flag instead gets a join confirmation
     * popup. Everyone else's click falls through to vanilla (nothing happens on a flag).
     * The interaction is cancelled when the screen opens so no block placement slips
     * through against the flag.
     */
    @SubscribeEvent
    public static void onFlagRightClick(PlayerInteractEvent.RightClickBlock event) {
        if (event.getHand() != InteractionHand.MAIN_HAND) {
            return;
        }
        if (!(event.getEntity() instanceof ServerPlayer player)
                || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        BlockState state = level.getBlockState(event.getPos());
        if (!(state.getBlock() instanceof CastleFlagBlock)) {
            return;
        }
        BlockPos lowerPos = state.getValue(CastleFlagBlock.HALF) == DoubleBlockHalf.UPPER
                ? event.getPos().below() : event.getPos();
        TeamData data = TeamService.getData(level);
        FlagTeam playerTeam = data.getTeam(player.getUUID());
        TeamData.FlagRecord record = TeamService.findFlagAt(data, level, lowerPos);
        FlagTeam currentTeam = record != null ? record.team() : state.getValue(CastleFlagBlock.TEAM);
        if (playerTeam.isNeutral()) {
            // A neutral right-clicking a tier 1 (main) flag may join its holding team,
            // after an explicit confirmation on the client (server re-validates on confirm).
            if (record != null && record.tier() == 1 && !currentTeam.isNeutral()) {
                event.setCanceled(true); // no block placement slips through against the flag
                ModNetwork.sendJoinConfirm(player, new JoinConfirmPacket(
                        level.dimension().location(), lowerPos, currentTeam, record.ownerTeam()));
            }
            return;
        }
        if (currentTeam.isNeutral() || playerTeam != currentTeam) {
            return;
        }
        FlagTeam ownerTeam = record != null ? record.ownerTeam() : currentTeam;
        int tier = record != null ? record.tier() : 0;
        boolean sealed = record != null && record.sealed();
        int transferSecondsLeft = -1;
        if (level.getBlockEntity(lowerPos) instanceof CastleFlagBlockEntity flagBe && flagBe.isTransferring()) {
            transferSecondsLeft = (flagBe.transferTicksLeft() + 19) / 20;
        }
        event.setCanceled(true);
        ModNetwork.sendFlagInfo(player, new FlagInfoPacket(tier, currentTeam, ownerTeam, sealed,
                level.dimension().location(), lowerPos, transferSecondsLeft,
                TeamService.effectiveCaptureRadius(data),
                TeamService.effectiveFlagAreaRadius(data),
                TeamService.effectiveMaxDistance(data),
                TeamService.effectiveCenterX(data), TeamService.effectiveCenterZ(data)));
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
        if (TeamService.territorySlowdownFor(player, data,
                event.getPos().getX() + 0.5D, event.getPos().getZ() + 0.5D) >= 1.0D) {
            event.setCanceled(true);
        }
    }

    /**
     * Martial-law declaration: blowing a goat horn while standing within
     * {@code [range - tolerance, range + tolerance]} of the nearest enemy flag declares
     * martial law on that flag. The holding team is notified with the flag's coordinates;
     * while martial law lasts, the enemy-territory block-break slowdown on that flag is
     * reduced (see {@link TeamService#territorySlowdownFor}). It ends when the flag is
     * captured or the declaring player leaves the outer distance (checked periodically
     * in {@link TeamService#tickMartialLaw}). The horn's own sound/cooldown still play -
     * this handler only observes the use.
     */
    @SubscribeEvent
    public static void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (event.getItemStack().getItem() != Items.GOAT_HORN) {
            return;
        }
        if (!(event.getEntity() instanceof ServerPlayer player)
                || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        TeamData data = TeamService.getData(level);
        TeamData.FlagRecord target = TeamService.findMartialLawTarget(data, level, player);
        if (target == null || target.martialLaw()) {
            return; // no enemy flag in the horn annulus right now, or already under martial law
        }
        data.setMartialLaw(target.key(), player.getUUID().toString());
        ModNetwork.requestSync(); // clients relearn the anchor's martial-law state

        Component coords = Component.translatable("message.castleflag.martial_law_declared",
                target.x(), target.y(), target.z());
        for (ServerPlayer online : level.getServer().getPlayerList().getPlayers()) {
            if (data.getTeam(online.getUUID()) == target.team()) {
                online.sendSystemMessage(coords.copy().withStyle(ChatFormatting.RED));
            }
        }
        player.sendSystemMessage(Component.translatable("message.castleflag.martial_law_activated",
                target.x(), target.y(), target.z()).withStyle(ChatFormatting.GOLD));
    }

    /**
     * Flags are indestructible outside Creative - explosions included: TNT, creepers and
     * wither skulls simply never remove a flag block (both halves stay). Creative breaking
     * is untouched (handled in onBlockBreak above).
     */
    @SubscribeEvent
    public static void onExplode(ExplosionEvent.Detonate event) {
        event.getAffectedBlocks().removeIf(pos ->
                event.getLevel().getBlockState(pos).getBlock() instanceof CastleFlagBlock);
    }

    // (Fire needs no handler: vanilla fire only spreads into replaceable cells, and a flag
    // block is solid - flames can never take its cell or ignite it.)

    /**
     * Slows block breaking for opposing-team players inside a flag's territory.
     * Applied on BOTH logical sides with identical values: the server computes the authoritative
     * progress (which also defeats insta-mine — a 1.0 slowdown zeroes the speed), and the client
     * applies the same slowdown to its crack prediction using the synced territory state
     * ({@link ClientTerritoryCache}). Without the client half, the client predicts the break
     * finishing early and moves on to the next block while the server is still tracking the
     * previous one ("Mismatch in destroy block pos" desync, block visibly breaking early and
     * only really dropping later). Creative insta-break bypasses speed entirely; it is handled
     * by {@link #onLeftClickBlock} on the client and the BreakEvent cancellation in
     * {@link #onBlockBreak} on the server.
     */
    @SubscribeEvent
    public static void onBreakSpeed(PlayerEvent.BreakSpeed event) {
        Player player = event.getEntity();
        if (player == null) {
            return;
        }
        var targetPos = event.getPosition();
        double x = targetPos.map(pos -> pos.getX() + 0.5D).orElse(player.getX());
        double z = targetPos.map(pos -> pos.getZ() + 0.5D).orElse(player.getZ());
        double slowdown;
        if (player.level().isClientSide()) {
            slowdown = TeamService.territorySlowdownForClient(player, x, z);
            if (slowdown <= 0.0D) {
                return;
            }
        } else {
            if (!(player instanceof ServerPlayer serverPlayer)
                    || !(serverPlayer.level() instanceof ServerLevel level)) {
                return;
            }
            TeamData data = TeamService.getData(level);
            slowdown = TeamService.territorySlowdownFor(serverPlayer, data, x, z);
            if (slowdown <= 0.0D) {
                return;
            }
        }
        event.setNewSpeed(Math.max(0.0F, event.getOriginalSpeed() * (float) (1.0D - slowdown)));
    }

    /**
     * At a 100% slowdown, also cancel the click itself on the client. Creative insta-break never
     * consults break speed, so without this the client would destroy the block locally and the
     * server would immediately restore it (visible flicker). Cancelling LeftClickBlock client-side
     * stops both the local destruction and the START_DESTROY_BLOCK packet. The server has its own
     * protection via the BreakEvent cancellation in {@link #onBlockBreak}.
     */
    @SubscribeEvent
    public static void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        Player player = event.getEntity();
        if (player == null || !player.level().isClientSide()) {
            return;
        }
        BlockPos pos = event.getPos();
        if (TeamService.territorySlowdownForClient(player, pos.getX() + 0.5D, pos.getZ() + 0.5D) >= 1.0D) {
            event.setCanceled(true);
        }
    }

    /**
     * Opposing-team players cannot open storage blocks (anything exposing an item handler)
     * inside a flag's territory, and cannot pour filled buckets there either (pouring
     * bypasses EntityPlaceEvent, so it is stopped here before the item is used).
     */
    @SubscribeEvent
    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        // Client prediction guard for the territory build block: with a block item in hand,
        // cancel before the placement packet is even sent (the server enforces the same rule
        // in onEntityPlace). Without this the client would show a ghost block until the
        // server correction arrives. Like the LeftClickBlock guard, this stays silent.
        if (event.getEntity() != null && event.getEntity().level().isClientSide()) {
            var heldItem = event.getItemStack().getItem();
            // Fluid buckets place their content without BlockItem placement, so the
            // EntityPlaceEvent rule never sees them; guard them here too (filled buckets
            // only - an empty bucket picks fluid up, which stays allowed).
            boolean filledBucket = heldItem instanceof BucketItem && heldItem != Items.BUCKET
                    && heldItem != Items.MILK_BUCKET; // milk is drunk, never poured
            boolean blockedBlockItem = heldItem instanceof BlockItem
                    && !TeamService.isPlaceWhitelistedClient(heldItem);
            if (filledBucket || blockedBlockItem) {
                var face = event.getFace();
                BlockPos target = face == null ? event.getPos() : event.getPos().relative(face);
                if (TeamService.isInEnemyFlagTerritoryClient(event.getEntity(),
                        target.getX() + 0.5D, target.getZ() + 0.5D)) {
                    event.setCanceled(true);
                    // FAIL, not the default PASS cancellation result: PASS would let the
                    // client fall through to Item.use(), and BucketItem.use() raycasts and
                    // pours by itself - the cancel must stop the whole interaction chain.
                    event.setCancellationResult(InteractionResult.FAIL);
                }
            }
            return;
        }
        if (!(event.getEntity() instanceof ServerPlayer player)
                || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        TeamData data = TeamService.getData(level);

        // Filled-bucket guard: pouring fluid (BucketItem.useOn) does not go through
        // BlockItem placement, so EntityPlaceEvent never enforces the territory build
        // block for it. Cancel before the item is used when the cell the fluid would
        // enter is enemy territory. Checked before the storage lookup below, which
        // would otherwise return early for plain (non-storage) blocks. Empty buckets
        // (picking fluid up) are unaffected.
        if (event.getItemStack().getItem() instanceof BucketItem
                && event.getItemStack().getItem() != Items.BUCKET
                && event.getItemStack().getItem() != Items.MILK_BUCKET) {
            var face = event.getFace();
            BlockPos target = face == null ? event.getPos() : event.getPos().relative(face);
            if (TeamService.isInEnemyFlagTerritory(player, data,
                    target.getX() + 0.5D, target.getZ() + 0.5D)) {
                event.setCanceled(true);
                // FAIL, not the default PASS cancellation result: with PASS the server
                // falls through to Item.use(), and BucketItem.use() raycasts and pours
                // by itself - the cancel must stop the whole interaction chain.
                event.setCancellationResult(InteractionResult.FAIL);
                player.sendSystemMessage(Component.translatable("message.castleflag.territory_no_build")
                        .withStyle(ChatFormatting.RED));
                return;
            }
        }

        BlockEntity blockEntity = level.getBlockEntity(event.getPos());
        if (blockEntity == null
                || blockEntity.getCapability(ForgeCapabilities.ITEM_HANDLER).isPresent() == false) {
            return;
        }
        if (TeamService.isInEnemyFlagTerritory(player, data,
                event.getPos().getX() + 0.5D, event.getPos().getZ() + 0.5D)) {
            event.setCanceled(true);
            player.sendSystemMessage(Component.translatable("message.castleflag.storage_interact_blocked")
                    .withStyle(ChatFormatting.RED));
        }
    }

    /**
     * Flushes pending territory syncs at the end of a server tick. Territory changes are
     * detected in places that must not send packets synchronously (block entity loading
     * during chunk load, capture completion, login), so they only mark the state dirty via
     * {@link ModNetwork#requestSync()}; this handler performs the actual broadcast from a
     * safe point where the player list is settled and no chunk is mid-load on this thread.
     */
    private static int serverTickCounter;

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            // Once a second: end martial laws whose declaring player left the outer distance
            // (or logged out), then flush any resulting territory sync in the same tick.
            if (++serverTickCounter % 20 == 0 && TeamService.tickMartialLaw(event.getServer())) {
                ModNetwork.requestSync();
            }
            ModNetwork.flushIfDirty(event.getServer());
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        TeamService.clearFlagAnchors();
    }
}
