package com.catdark.castleflag.item;

import com.catdark.castleflag.block.CastleFlagBlock;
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
 *       founding a team's tier 1 flag is exempt from this limit);</li>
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

        // Origin-distance limit: applies to expanding a kingdom (tier 2/3 flags), but founding
        // a team's main (tier 1) flag is always allowed - a team must be able to start out
        // wherever its players happen to be, however far from the placement center that is.
        if (tier.tier() > 1 && !TeamService.isWithinPlacementLimit(player, context.getClickedPos(), data)) {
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
}
