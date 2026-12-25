package com.catdark.castleflag.item;

import com.catdark.castleflag.block.CastleFlagBlock;
import com.catdark.castleflag.team.TeamData;
import com.catdark.castleflag.team.TeamService;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Item used to place a {@link CastleFlagBlock}. This is where the placement rules are enforced:
 * <ul>
 *   <li>too far from the configured centre &rarr; placement denied (see config / command);</li>
 *   <li>a neutral player joining the first free team, or denied when both teams already have a member;</li>
 *   <li>a player who already has a team simply places a flag of their own team's colour.</li>
 * </ul>
 * The team is persisted only after the block was really placed, so a failed placement
 * (invalid support block, protection by another mod firing {@code EntityPlaceEvent}, ...)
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

        TeamService.BlockReason blocked = TeamService.checkPlacement(level, player, context.getClickedPos(), data);
        if (blocked != TeamService.BlockReason.NONE) {
            TeamService.sendBlockedMessage(player, blocked, context.getClickedPos(), data);
            return false;
        }

        TeamService.PlacementDecision decision = TeamService.resolvePlacement(data, player.getUUID());
        BlockState corrected = state.setValue(CastleFlagBlock.TEAM, decision.team());

        boolean placed = super.placeBlock(context, corrected);
        if (placed && decision.newlyAssigned()) {
            TeamService.assignFromFlagPlacement(player, decision.team());
        }
        return placed;
    }
}
