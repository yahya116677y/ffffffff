package net.montoyo.wd.client;

import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.montoyo.wd.client.mcef.MCEFHelper;
import net.montoyo.wd.entity.ScreenBlockEntity;

/**
 * Draws every screen the client knows about, once per frame, without going through the block
 * entity renderer.
 *
 * <p>Vanilla runs a block entity renderer only while the chunk section holding the block is
 * visible, and a screen hangs off one block while covering many. Drawn from that renderer, a
 * screen disappeared the moment its anchor block left the view: stand close to a tall screen,
 * look up, and the whole thing vanished until you backed away or looked down again. 26.1 also
 * removed the hook that let a renderer widen its culling box, so the fix is to not depend on
 * the block entity renderer for drawing at all.
 *
 * <p>The geometry is submitted from {@link LevelRenderEvents#COLLECT_SUBMITS}, which runs after
 * entities and block entities have submitted theirs and before anything is drawn, so screens
 * are batched and depth-sorted with the rest of the frame exactly as before.
 */
public final class ScreenWorldRenderer {

    private static final double MAX_DISTANCE_SQ =
            (double) ScreenRenderer.VIEW_DISTANCE * ScreenRenderer.VIEW_DISTANCE;

    private ScreenWorldRenderer() {
    }

    public static void register() {
        LevelRenderEvents.COLLECT_SUBMITS.register(context -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null || !MCEFHelper.isMCEFAvailable() || !ClientInit.isMCEFRenderingEnabled()) {
                return;
            }

            Vec3 camera = context.levelState().cameraRenderState.pos;
            PoseStack poseStack = context.poseStack();
            SubmitNodeCollector collector = context.submitNodeCollector();

            for (ScreenBlockEntity screen : ScreenBlockEntity.getClientScreens()) {
                if (screen.isRemoved() || screen.getLevel() != mc.level) continue;

                // Distance to the nearest point of the whole screen, not just its anchor block,
                // so a large screen stays visible while any part of it is within range.
                if (screen.getRenderBoundingBox().distanceToSqr(camera) > MAX_DISTANCE_SQ) continue;

                // A fresh state each time: the geometry callbacks run later, at draw time.
                ScreenRenderState state = new ScreenRenderState();
                ScreenRenderer.fillState(screen, state);
                if (state.faces.isEmpty() && !state.hasCursor) continue;

                BlockPos pos = screen.getBlockPos();
                poseStack.pushPose();
                // The level's pose is camera-relative: move to the block's corner from there.
                poseStack.translate(pos.getX() - camera.x, pos.getY() - camera.y, pos.getZ() - camera.z);
                ScreenRenderer.submitState(state, poseStack, collector);
                poseStack.popPose();
            }
        });
    }
}
