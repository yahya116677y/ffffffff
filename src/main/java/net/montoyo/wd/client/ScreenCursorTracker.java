package net.montoyo.wd.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.montoyo.wd.item.ItemLinker;
import net.montoyo.wd.item.ItemScreenConfigurator;
import net.minecraft.world.phys.Vec3;
import net.montoyo.wd.client.mcef.MCEFHelper;
import net.montoyo.wd.network.ScreenInputPayload;
import net.montoyo.wd.entity.ScreenBlockEntity;
import net.montoyo.wd.entity.ScreenData;
import net.montoyo.wd.entity.ScreenRole;
import net.montoyo.wd.utilities.data.BlockSide;
import net.montoyo.wd.utilities.math.Vector2i;
import org.joml.Vector3d;

public class ScreenCursorTracker {

    public static class CursorInfo {
        public BlockPos pos;
        public BlockSide side;
        public double localX, localY, localZ;
        public int pixelX, pixelY;
        public ScreenBlockEntity blockEntity;
        public ScreenData screenData;
    }

    private static CursorInfo currentCursor = null;
    private static long lastMoveTime = 0;
    private static boolean cursorVisible = true;

    // The two buttons a page can be clicked with, as indexes into the arrays below.
    private static final int LEFT = 0;
    private static final int RIGHT = 1;
    private static final boolean[] buttonDown = new boolean[2];
    private static final long[] lastPressTime = new long[2];
    private static final int[] lastPressCount = new int[2];

    // Where the current press is, kept apart from currentCursor so the release can always be
    // sent. Tying it to the cursor meant that a release which found the cursor already gone was
    // dropped silently, leaving the browser believing the button was still held.
    private static BlockPos pressedPos = null;
    private static int pressedSide = 0;
    private static int pressedX = 0, pressedY = 0;

    private static final long DOUBLE_CLICK_MS = 500;
    /** While dragging, pointer movement goes to everyone, but no faster than this. */
    private static final long DRAG_MOVE_INTERVAL_MS = 33;

    public static boolean isCursorVisible() {
        return cursorVisible;
    }

    public static void toggleCursorVisible() {
        cursorVisible = !cursorVisible;
    }

    public static CursorInfo getCurrentCursor() {
        return currentCursor;
    }

    public static boolean isScreenFocused() {
        return currentCursor != null && cursorVisible;
    }

    public static void update(Minecraft mc) {
        if (mc.level == null || mc.player == null || !cursorVisible) {
            // A press must always end, whether or not there is still a cursor to end it on.
            if (anyButtonDown()) {
                releaseButtons();
            }
            if (currentCursor != null) {
                sendMouseLeave(mc);
            }
            currentCursor = null;
            return;
        }

        // Raycast every tick. This used to be skipped unless the player's rotation changed,
        // which meant walking around never updated the cursor, and a screen placed while
        // standing still was never picked up at all - leaving no cursor, clicks falling
        // through to the block behind, and block breaking un-cancelled. Sending the move to
        // the browser is still throttled below, so the cost here is a handful of ray-plane
        // intersections.

        Vec3 origin = mc.player.getEyePosition(1.0f);
        Vec3 look = mc.player.getViewVector(1.0f);

        CursorInfo best = null;
        double bestDist = Double.MAX_VALUE;

        for (ScreenBlockEntity screen : ScreenBlockEntity.getClientScreens()) {
            if (screen.getLevel() != mc.level) continue;

            // Only trust a screen that is still the live block entity at its own position.
            // setRemoved is the sole cleanup path, so if it ever fails to fire the stale entry
            // would keep winning the raycast from wherever the block used to be.
            if (screen.isRemoved() || mc.level.getBlockEntity(screen.getBlockPos()) != screen) {
                ScreenBlockEntity.forgetClientScreen(screen);
                continue;
            }

            for (int i = 0; i < screen.screenCount(); i++) {
                ScreenData data = screen.getScreen(i);
                if (data == null || data.browser == null) continue;

                BlockPos bp = screen.getBlockPos();
                double bx = bp.getX(), by = bp.getY(), bz = bp.getZ();
                float w = data.size.x, h = data.size.y;

                Vector3d N = data.side.normal;
                Vector3d R = data.side.right;
                Vector3d U = data.side.up;

                double cx, cy, cz;
                switch (data.side) {
                    case NORTH -> { cx = bx + 1 - w / 2; cy = by + h / 2; cz = bz; }
                    case SOUTH -> { cx = bx + w / 2; cy = by + h / 2; cz = bz + 1; }
                    case WEST ->  { cx = bx; cy = by + h / 2; cz = bz + w / 2; }
                    case EAST ->  { cx = bx + 1; cy = by + h / 2; cz = bz + 1 - w / 2; }
                    case BOTTOM ->{ cx = bx + w / 2; cy = by; cz = bz + h / 2; }
                    case TOP ->   { cx = bx + w / 2; cy = by + 1; cz = bz + h / 2; }
                    default -> { cx = bx; cy = by; cz = bz; }
                }

                double ox = origin.x, oy = origin.y, oz = origin.z;
                double dx = look.x, dy = look.y, dz = look.z;

                double nd = dx * N.x + dy * N.y + dz * N.z;
                if (nd >= 0) continue;

                double t = ((cx - ox) * N.x + (cy - oy) * N.y + (cz - oz) * N.z) / nd;
                if (t <= 0) continue;

                double px = ox + t * dx;
                double py = oy + t * dy;
                double pz = oz + t * dz;

                double lu = (px - cx) * R.x + (py - cy) * R.y + (pz - cz) * R.z;
                double lv = (px - cx) * U.x + (py - cy) * U.y + (pz - cz) * U.z;

                if (Math.abs(lu) > w / 2 || Math.abs(lv) > h / 2) continue;

                if (t < bestDist) {
                    bestDist = t;

                    double localX = px - bx;
                    double localY = py - by;
                    double localZ = pz - bz;

                    if (best == null) best = new CursorInfo();
                    best.pos = bp;
                    best.side = data.side;
                    best.localX = localX;
                    best.localY = localY;
                    best.localZ = localZ;
                    best.blockEntity = screen;
                    best.screenData = data;

                    Vector2i pixelPos = new Vector2i();
                    screen.hitToScreenCoords(data, localX, localY, localZ, pixelPos);
                    best.pixelX = pixelPos.x;
                    best.pixelY = pixelPos.y;
                }
            }
        }

        if (best != null) {
            long now = System.currentTimeMillis();
            boolean moved = currentCursor == null
                    || !currentCursor.pos.equals(best.pos)
                    || currentCursor.pixelX != best.pixelX
                    || currentCursor.pixelY != best.pixelY;
            if (moved) {
                if (anyButtonDown()) {
                    // Dragging: every browser has to see the pointer travel, or the drag only
                    // ever happens on this player's copy of the page.
                    if (best.pos.equals(pressedPos) && best.side.id == pressedSide) {
                        pressedX = best.pixelX;
                        pressedY = best.pixelY;
                        if (now - lastMoveTime > DRAG_MOVE_INTERVAL_MS) {
                            ClientInputHandler.send(ScreenInputPayload.move(
                                    best.pos, best.side.id, best.pixelX, best.pixelY));
                            lastMoveTime = now;
                        }
                    }
                } else if (now - lastMoveTime > 16) {
                    // Hovering is local, and only the host has a real page to hover over.
                    if (best.screenData.role == ScreenRole.HOST) {
                        MCEFHelper.sendMouseMove(best.screenData.browser, best.pixelX, best.pixelY, false);
                    }
                    lastMoveTime = now;
                }
            }
            currentCursor = best;
        } else {
            if (anyButtonDown()) {
                releaseButtons();
            }
            if (currentCursor != null) {
                sendMouseLeave(mc);
                currentCursor = null;
            }
        }
    }

    /**
     * Turns presses of the attack and use keys into clicks on the page under the cursor: the
     * attack key is a left click and the use key a right click. (The name dates from when only
     * the left button was handled.)
     */
    public static void handleLeftClick(Minecraft mc) {
        if (mc.level == null || mc.player == null) return;

        boolean onScreen = cursorVisible && currentCursor != null && currentCursor.screenData != null;
        if (!onScreen) {
            releaseButtons();
            return;
        }

        // consumeClick counts every press, including one that was released again before this
        // tick looked. Polling isDown() once a tick cannot see a click shorter than a tick, so
        // quick clicks used to vanish at random. Consuming it also stops the same click going on
        // to hit or break whatever is behind the screen. This runs at the start of the tick,
        // ahead of the game's own handling of the key, so the click is still there to take.
        var attack = mc.options.keyAttack;
        boolean attackPressed = false;
        while (attack.consumeClick()) {
            attackPressed = true;
        }
        step(LEFT, attackPressed, attack.isDown());

        var use = mc.options.keyUse;
        if (holdingTool(mc.player)) {
            // The linker and the configurator are used with a right click on the screen, so it
            // stays theirs.
            if (buttonDown[RIGHT]) {
                release(RIGHT);
            }
        } else {
            boolean usePressed = false;
            while (use.consumeClick()) {
                usePressed = true;
            }
            step(RIGHT, usePressed, use.isDown());
        }
    }

    private static boolean holdingTool(Player player) {
        return isTool(player.getMainHandItem().getItem()) || isTool(player.getOffhandItem().getItem());
    }

    private static boolean isTool(Item item) {
        return item instanceof ItemLinker || item instanceof ItemScreenConfigurator;
    }

    private static void step(int which, boolean pressed, boolean down) {
        if (pressed) {
            if (buttonDown[which]) {
                release(which);
            }
            press(which);
            if (!down) {
                // A tap shorter than a tick: it is already over.
                release(which);
            }
        } else if (!down && buttonDown[which]) {
            release(which);
        }
    }

    private static int buttonId(int which) {
        return which == LEFT ? InputConstants.MOUSE_BUTTON_LEFT : InputConstants.MOUSE_BUTTON_RIGHT;
    }

    private static boolean anyButtonDown() {
        return buttonDown[LEFT] || buttonDown[RIGHT];
    }

    private static void press(int which) {
        CursorInfo cursor = currentCursor;
        long now = System.currentTimeMillis();
        // One quick left click after another is a double click; a third starts counting again,
        // rather than every click in a rapid run being reported as a double.
        int clickCount = 1;
        if (which == LEFT && lastPressCount[which] == 1 && now - lastPressTime[which] < DOUBLE_CLICK_MS) {
            clickCount = 2;
        }
        lastPressTime[which] = now;
        lastPressCount[which] = clickCount;

        pressedPos = cursor.pos;
        pressedSide = cursor.side.id;
        pressedX = cursor.pixelX;
        pressedY = cursor.pixelY;
        buttonDown[which] = true;

        ClientInputHandler.send(ScreenInputPayload.mouseDown(pressedPos, pressedSide,
                pressedX, pressedY, buttonId(which), clickCount));
    }

    private static void release(int which) {
        if (buttonDown[which] && pressedPos != null) {
            ClientInputHandler.send(ScreenInputPayload.mouseUp(pressedPos, pressedSide,
                    pressedX, pressedY, buttonId(which)));
        }
        buttonDown[which] = false;
    }

    private static void releaseButtons() {
        release(LEFT);
        release(RIGHT);
    }

    public static void handleScroll(double delta) {
        if (!cursorVisible) return;
        if (currentCursor == null || currentCursor.screenData == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;

        if (mc.player.isShiftKeyDown()) {
            ClientInputHandler.send(ScreenInputPayload.scroll(currentCursor.pos,
                    currentCursor.side.id, currentCursor.pixelX, currentCursor.pixelY, -delta * 4));
        } else if (mc.hasControlDown()) {
            // Ctrl + scroll: zoom the page. Sent to everyone, steps and all, rather than applied
            // here, so every copy of the page ends up at the same zoom.
            ClientInputHandler.send(ScreenInputPayload.zoom(currentCursor.pos,
                    currentCursor.side.id, delta > 0 ? 1 : -1));
        }
    }

    public static void clear() {
        if (anyButtonDown()) {
            releaseButtons();
        }
        currentCursor = null;
    }

    private static void sendMouseLeave(Minecraft mc) {
        if (currentCursor == null || currentCursor.screenData == null) return;
        MCEFHelper.sendMouseMove(currentCursor.screenData.browser, -1, -1, true);
    }
}