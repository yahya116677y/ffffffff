package net.montoyo.wd.block;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.montoyo.wd.entity.KeyboardBlockEntity;
import net.montoyo.wd.item.ItemLinker;
import net.montoyo.wd.registry.WDRegistries;
import net.montoyo.wd.utilities.data.BlockSide;

public class KeyboardBlockRight extends HorizontalDirectionalBlock implements EntityBlock {
    private static final VoxelShape SHAPE = Shapes.box(0.0, 0.0, 3.0 / 16.0, 16.0 / 16.0, 2.0 / 16.0, 16.0 / 16.0);

    public KeyboardBlockRight(Properties properties) {
        super(properties);
    }

    @Override
    public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        return SHAPE;
    }

    @Override
    public VoxelShape getOcclusionShape(BlockState state) {
        return Shapes.empty();
    }

    @Override
    public BlockState getStateForPlacement(BlockPlaceContext ctx) {
        // The model's front is authored toward the placing player, so the block takes the
        // player's own facing rather than the usual opposite. Using getOpposite() here turned
        // the keyboard away from the player, which also mirrored the left and right halves.
        return this.defaultBlockState().setValue(FACING, ctx.getHorizontalDirection());
    }

    @Override
    public void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING);
    }

    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new KeyboardBlockEntity(pos, state);
    }

    @Override
    public InteractionResult useItemOn(ItemStack stack, BlockState state, Level level, BlockPos pos, Player player, InteractionHand hand, BlockHitResult hitResult) {
        if (stack.getItem() == WDRegistries.LINKER) {
            if (level.getBlockEntity(pos) instanceof KeyboardBlockEntity kb) {
                // Only the server links. This runs on the client too, and in a single-player world
                // the client and the integrated server share the linker's selection: the client
                // linked its own copy of the block and cleared the selection first, so the server
                // found nothing to link and the saved block never had the link. It then vanished
                // the moment the block was reloaded, which is what leaving and rejoining does.
                // The server's link is sent to every client by setLinked.
                if (!level.isClientSide()) {
                    BlockPos screenPos = ItemLinker.getLinkedScreen(player);
                    BlockSide screenSide = ItemLinker.getLinkedSide(player);
                    if (screenPos != null && screenSide != null) {
                        kb.setLinked(screenPos, screenSide);
                        ItemLinker.clearLink(player);
                        player.sendOverlayMessage(Component.literal("Keyboard linked to screen at " + screenPos.toShortString()));
                    }
                }
                return InteractionResult.SUCCESS;
            }
        }
        return InteractionResult.TRY_WITH_EMPTY_HAND;
    }

    @Override
    public InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hitResult) {
        // Client-side keyboard GUI opening is handled in ClientInit
        return InteractionResult.SUCCESS;
    }
}