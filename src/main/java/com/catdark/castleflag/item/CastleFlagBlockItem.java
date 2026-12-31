package com.catdark.castleflag.item;

import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.block.CastleFlagBlockEntity;
import com.catdark.castleflag.team.TeamData;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Item used to place a {@link CastleFlagBlock}. This is where the placement rules are enforced:
 * <ul>
 *   <li>too far from the configured centre &rarr; placement denied (see config / command;
 *       the limit applies to every flag, founding tier 1 included);</li>
 *   <li>no free cell above the pole for the upper (crossbar) half &rarr; placement denied;</li>
 *   <li>a neutral player joining the first free team, or denied when both teams already have a member;</li>
 *   <li>a player who already has a team simply places a flag of their own team's colour.</li>
 * </ul>
 * The team is persisted only after the block was really placed, so a failed placement
 * (blocked upper half, protection by another mod firing {@code EntityPlaceEvent}, ...)
 * never assigns a team by accident. As a safety net for paths that bypass this item,
 * {@code ModEvents} re-checks the same rules on {@code EntityPlaceEvent}.
 */
public class CastleFlagBlockItem extends BlockItem {

    public CastleFlagBlockItem(Block block, Properties properties) {
        super(block, properties);
    }

    /**
     * Determines the colour of the flag being placed. This is a pure preview of the placement
     * decision: it does not persist anything. On the client (placement prediction) the flag
     * stays neutral and is corrected by the server's block update.
     */
    @Override
    public BlockState getPlacementState(BlockPlaceContext context) {
        BlockState state = super.getPlacementState(context);
        if (state == null || context.getLevel().isClientSide()) {
            return state;
        }
        if (context.getPlayer() instanceof ServerPlayer player) {
            TeamData data = TeamService.getData((ServerLevel) context.getLevel());
            TeamService.PlacementDecision decision = TeamService.resolvePlacement(data, player.getUUID());
            return state.setValue(CastleFlagBlock.TEAM, decision.team());
        }
        return state;
    }

    @Override
    protected boolean placeBlock(BlockPlaceContext context, BlockState state) {
        if (context.getLevel().isClientSide()) {
            return super.placeBlock(context, state);
        }
        if (!(context.getPlayer() instanceof ServerPlayer player)) {
            return super.placeBlock(context, state);
        }

        ServerLevel level = (ServerLevel) context.getLevel();
        TeamData data = TeamService.getData(level);

        // A relocated flag carries its identity in the item tag: placement then follows the
        // relocation rules instead of the normal tier resolution (see placeTransferred).
        // (BlockPlaceContext exposes no stack accessor in 1.20.1 - check both hands.)
        TeamService.TransferredFlag transferred = TeamService.parseTransferredFlag(player.getMainHandItem());
        if (transferred == null) {
            transferred = TeamService.parseTransferredFlag(player.getOffhandItem());
        }
        if (transferred != null) {
            return placeTransferred(context, state, level, data, player, transferred);
        }

        TeamService.PlacementDecision decision = TeamService.resolvePlacement(data, player.getUUID());
        if (decision.blocked()) {
            TeamService.sendBlockedMessage(player, decision.blockedReason(), context.getClickedPos(), data);
            return false;
        }

        // The flag is two blocks tall: the cell above the pole must be free (or replaceable)
        // for the upper half with the crossbar and cloth. Checked before anything is
        // persisted, so a denied placement never joins a team by accident.
        BlockPos above = context.getClickedPos().above();
        if (!level.getBlockState(above).canBeReplaced(context)) {
            player.sendSystemMessage(Component.translatable("message.castleflag.no_space_above")
                    .withStyle(ChatFormatting.RED));
            return false;
        }

        // Tier tree: the position decides the tier/parent (or rejects the placement).
        TeamService.TierPlacement tier = TeamService.resolveTierPlacement(
                data, level, context.getClickedPos(), decision.team());
        if (!tier.allowed()) {
            TeamService.sendTierBlockedMessage(player, tier, data);
            return false;
        }

        // Origin-distance limit: hard boundary for every flag, founding tier 1 included -
        // beyond the limit is the wild lands, where no flag may be placed at all.
        if (!TeamService.isWithinPlacementLimit(player, context.getClickedPos(), data)) {
            TeamService.sendBlockedMessage(player, TeamService.BlockReason.TOO_FAR, context.getClickedPos(), data);
            return false;
        }

        BlockState corrected = state.setValue(CastleFlagBlock.TEAM, decision.team());

        boolean placed = super.placeBlock(context, corrected);
        if (placed) {
            TeamService.registerPlacedFlag(level, context.getClickedPos(), decision.team(), tier);
        }
        if (placed && decision.newlyAssigned()) {
            TeamService.assignFromFlagPlacement(player, decision.team());
        }
        return placed;
    }

    /**
     * Places a relocated flag: only its own team may place it, and only inside the relocation
     * home circle it remembers - the normal tier-radius restrictions do not apply, the flag
     * keeps the tier/parent/seal stored in its tag. The place-event safety net is told to skip
     * its tier resolution for this placement via {@link TeamService#markTransferredPlacement}.
     */
    private boolean placeTransferred(BlockPlaceContext context, BlockState state, ServerLevel level, TeamData data,
                                     ServerPlayer player, TeamService.TransferredFlag transferred) {
        if (data.getTeam(player.getUUID()) != transferred.team()) {
            player.sendSystemMessage(Component.translatable("message.castleflag.transfer_wrong_team")
                    .withStyle(ChatFormatting.RED));
            return false;
        }
        // Same free-cell-above rule as a normal placement (the two-block flag needs its upper half).
        BlockPos above = context.getClickedPos().above();
        if (!level.getBlockState(above).canBeReplaced(context)) {
            player.sendSystemMessage(Component.translatable("message.castleflag.no_space_above")
                    .withStyle(ChatFormatting.RED));
            return false;
        }
        if (!TeamService.isWithinHomeArea(level, context.getClickedPos(), transferred)) {
            player.sendSystemMessage(Component.translatable("message.castleflag.transfer_outside_area")
                    .withStyle(ChatFormatting.RED));
            return false;
        }

        BlockState corrected = state.setValue(CastleFlagBlock.TEAM, transferred.team());
        String key = TeamService.flagKey(level, context.getClickedPos());
        TeamService.markTransferredPlacement(key);
        boolean placed = super.placeBlock(context, corrected);
        TeamService.consumeTransferredPlacement(key); // cleanup in case the safety net never fired
        if (placed) {
            TeamService.registerTransferredFlag(level, context.getClickedPos(), transferred);
            if (transferred.generation() != null
                    && level.getBlockEntity(context.getClickedPos()) instanceof CastleFlagBlockEntity flagBe) {
                flagBe.loadGenerationFrom(transferred.generation());
            }
        }
        return placed;
    }
}
