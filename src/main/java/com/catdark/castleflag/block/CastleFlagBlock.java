package com.catdark.castleflag.block;

import com.catdark.castleflag.registry.ModBlockEntities;
import com.catdark.castleflag.team.FlagTeam;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import javax.annotation.Nullable;

/**
 * The placeable castle flag: a two-block-tall wooden holder shaped like the letter
 * "Г" — a vertical pole (lower half) topped by a horizontal crossbar with a hanging
 * cloth (upper half) that takes the colour of the team stored in the {@link #TEAM}
 * block-state property (grey = neutral, red = team 1, blue = team 2).
 * <p>
 * The flag has no collision (you can walk straight through it) and needs no support:
 * it floats wherever it was placed and does not break when the block underneath is
 * removed. Only the lower half owns the capture block entity and territory anchor.
 * <p>
 * Which team a freshly placed flag shows is decided by the item
 * ({@code CastleFlagBlockItem}) together with {@code TeamService} at placement time.
 * Flags placed by other means (e.g. {@code /setblock}) stay neutral and single-half.
 */
public class CastleFlagBlock extends BaseEntityBlock {
    public static final DirectionProperty FACING = BlockStateProperties.HORIZONTAL_FACING;
    public static final EnumProperty<FlagTeam> TEAM = EnumProperty.create("team", FlagTeam.class);
    public static final EnumProperty<DoubleBlockHalf> HALF = BlockStateProperties.DOUBLE_BLOCK_HALF;

    /** Lower half clickable outline: pole + stand foot. Selection only — collision is empty (see {@link #getCollisionShape}). */
    private static final VoxelShape LOWER_SHAPE = Shapes.or(
            Block.box(7.0D, 0.0D, 7.0D, 9.0D, 16.0D, 9.0D),
            Block.box(5.0D, 0.0D, 5.0D, 11.0D, 2.0D, 11.0D));

    private static final VoxelShape POLE_COLUMN = Block.box(7.0D, 0.0D, 7.0D, 9.0D, 16.0D, 9.0D);

    // Upper-half clickable outlines per facing: pole + crossbar arm + hanging cloth.
    // The boxes abut each other and the pole (no overlaps), matching the model geometry.
    private static final VoxelShape UPPER_EAST = Shapes.or(POLE_COLUMN,
            Block.box(9.0D, 13.0D, 7.0D, 14.0D, 15.0D, 9.0D),
            Block.box(9.0D, 3.0D, 7.5D, 14.0D, 13.0D, 8.5D));
    private static final VoxelShape UPPER_SOUTH = Shapes.or(POLE_COLUMN,
            Block.box(7.0D, 13.0D, 9.0D, 9.0D, 15.0D, 14.0D),
            Block.box(7.5D, 3.0D, 9.0D, 8.5D, 13.0D, 14.0D));
    private static final VoxelShape UPPER_WEST = Shapes.or(POLE_COLUMN,
            Block.box(2.0D, 13.0D, 7.0D, 7.0D, 15.0D, 9.0D),
            Block.box(2.0D, 3.0D, 7.5D, 7.0D, 13.0D, 8.5D));
    private static final VoxelShape UPPER_NORTH = Shapes.or(POLE_COLUMN,
            Block.box(7.0D, 13.0D, 2.0D, 9.0D, 15.0D, 7.0D),
            Block.box(7.5D, 3.0D, 2.0D, 8.5D, 13.0D, 7.0D));

    public CastleFlagBlock() {
        super(Properties.of()
                .mapColor(MapColor.WOOD)
                .strength(0.5F)
                .sound(SoundType.WOOD)
                .noOcclusion()
                // Indestructible outside Creative also means pistons cannot shove/pull it away.
                .pushReaction(PushReaction.BLOCK));
        this.registerDefaultState(this.stateDefinition.any()
                .setValue(FACING, Direction.NORTH)
                .setValue(TEAM, FlagTeam.NEUTRAL)
                .setValue(HALF, DoubleBlockHalf.LOWER));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING, TEAM, HALF);
    }

    @Nullable
    @Override
    public BlockState getStateForPlacement(BlockPlaceContext context) {
        // The team value is overwritten by CastleFlagBlockItem during real player placement.
        return this.defaultBlockState().setValue(FACING, context.getHorizontalDirection());
    }

    // No canSurvive override on purpose: a flag floats wherever it was placed and never
    // breaks just because the block under it was removed (flags are territory markers,
    // not plants).

    @Override
    public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        // Clickable outline only (so the flag can be targeted, e.g. broken in Creative);
        // actual collision is empty, see getCollisionShape.
        if (state.getValue(HALF) == DoubleBlockHalf.LOWER) {
            return LOWER_SHAPE;
        }
        return switch (state.getValue(FACING)) {
            case EAST -> UPPER_EAST;
            case SOUTH -> UPPER_SOUTH;
            case WEST -> UPPER_WEST;
            default -> UPPER_NORTH;
        };
    }

    @Override
    public VoxelShape getCollisionShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        // The whole two-block flag is walk-through decoration: players and mobs pass through it.
        return Shapes.empty();
    }

    @Override
    public boolean propagatesSkylightDown(BlockState state, BlockGetter level, BlockPos pos) {
        // The flag never shadows skylight. (1.20.1 Block declares this hook; the
        // default already returns true for our non-full shape, kept explicit here.)
        return true;
    }

    @Override
    public void setPlacedBy(Level level, BlockPos pos, BlockState state, @Nullable LivingEntity placer, ItemStack stack) {
        super.setPlacedBy(level, pos, state, placer, stack);
        // Raise the upper half (pole top, crossbar and hanging cloth) above the lower pole.
        // The item checks beforehand that the cell above is free/replaceable.
        level.setBlock(pos.above(), state.setValue(HALF, DoubleBlockHalf.UPPER), Block.UPDATE_ALL);
    }

    @Override
    public void playerWillDestroy(Level level, BlockPos pos, BlockState state, Player player) {
        super.playerWillDestroy(level, pos, state, player);
        if (!level.isClientSide()) {
            // Breaking one half (Creative only — survival breaking is cancelled in ModEvents)
            // removes the other half too, so no orphan half is left floating.
            BlockPos otherPos = state.getValue(HALF) == DoubleBlockHalf.LOWER ? pos.above() : pos.below();
            BlockState otherState = level.getBlockState(otherPos);
            if (otherState.getBlock() == this && otherState.getValue(HALF) != state.getValue(HALF)) {
                level.destroyBlock(otherPos, false);
            }
        }
    }

    @Override
    public BlockState rotate(BlockState state, Rotation rotation) {
        return state.setValue(FACING, rotation.rotate(state.getValue(FACING)));
    }

    @Override
    public BlockState mirror(BlockState state, Mirror mirror) {
        return state.rotate(mirror.getRotation(state.getValue(FACING)));
    }

    @Override
    public RenderShape getRenderShape(BlockState state) {
        // BaseEntityBlock defaults to INVISIBLE (rendered only via a BlockEntityRenderer);
        // this flag has no BER class and is rendered from its block model instead.
        return RenderShape.MODEL;
    }

    // ------------------------------------------------------------------ block entity (capture progress)

    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new CastleFlagBlockEntity(pos, state);
    }

    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level level, BlockState state, BlockEntityType<T> type) {
        // Only the lower half owns the capture logic (and the territory anchor).
        if (level.isClientSide() || state.getValue(HALF) != DoubleBlockHalf.LOWER) {
            return null;
        }
        return createTickerHelper(type, ModBlockEntities.CASTLE_FLAG.get(), CastleFlagBlockEntity::serverTick);
    }
}
