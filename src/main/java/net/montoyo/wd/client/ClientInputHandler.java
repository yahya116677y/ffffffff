package net.montoyo.wd.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.montoyo.wd.client.mcef.MCEFHelper;
import net.montoyo.wd.entity.ScreenBlockEntity;
import net.montoyo.wd.entity.ScreenData;
import net.montoyo.wd.entity.ScreenRole;
import net.montoyo.wd.network.ScreenInputPayload;
import net.montoyo.wd.utilities.Log;
import net.montoyo.wd.utilities.data.BlockSide;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Applies screen input relayed by the server to this client's browser.
 *
 * <p>Every client, including whoever performed the action, drives its browser from here rather than
 * from its own input handlers. Going through the server costs a round trip but means all copies of
 * a page receive identical events in identical order, which is what makes a screen look like one
 * shared session instead of several private ones.
 */
public final class ClientInputHandler {

    /**
     * Browsers already told they have focus. CEF discards key events aimed at an unfocused
     * browser, and focus set once at creation does not always survive the page finishing its
     * load. Focus is therefore (re)asserted the first time a key is actually delivered, which
     * is late enough to stick and, unlike doing it per click, never lands immediately before a
     * mouse press where it would swallow the press.
     */
    private static final Set<Object> FOCUSED = Collections.newSetFromMap(new WeakHashMap<>());

    /** A mouse press that has been applied to a browser and not yet released. */
    private record Held(int button, int x, int y, int clickCount) {
    }

    /**
     * Presses still waiting for their release, per browser. Chromium tracks the button itself: a
     * press whose release never arrives leaves it believing the button is held, and it then
     * ignores the next press as part of a drag that never ends. That was the click that worked
     * for a while and then stopped.
     */
    private static final Map<Object, Map<Integer, Held>> HELD = new WeakHashMap<>();

    private static long lastHealWarning = 0;

    private ClientInputHandler() {
    }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(ScreenInputPayload.TYPE,
                (payload, context) -> context.client().execute(() -> apply(payload)));
    }

    private static void apply(ScreenInputPayload payload) {
        // Only the host runs the page. Everyone else's browser is a blank canvas showing the
        // host's picture, so input has no business reaching it: the host applies it, and the
        // result comes back to everyone as the next picture.
        ScreenData target = dataAt(payload.pos(), payload.side());
        if (target != null && target.role != ScreenRole.HOST) return;

        Object browser = browserAt(payload.pos(), payload.side());
        if (browser == null) {
            noteUndeliverable(payload);
            return;
        }

        // The page is being used: let it answer faster, and send its pictures sooner.
        SharedScreenStream.noteInput(browser);

        switch (payload.kind()) {
            case ScreenInputPayload.KIND_MOUSE_DOWN -> {
                if (!loggedFirstClick) {
                    loggedFirstClick = true;
                    Log.info("First screen click reached the browser at pixel ({}, {}), button {}",
                            payload.a(), payload.b(), payload.button());
                }
                // A press that was never released: end it first, or Chromium ignores this one.
                Map<Integer, Held> pressedHere = HELD.computeIfAbsent(browser, b -> new HashMap<>());
                Held stuck = pressedHere.remove(payload.button());
                if (stuck != null) {
                    noteHealed();
                    MCEFHelper.sendMouseClick(browser, stuck.x(), stuck.y(), stuck.button(), true,
                            stuck.clickCount());
                }
                // Hovering is local, so other clients are not pointing here. Move first so the
                // press lands where the sender actually clicked.
                MCEFHelper.sendMouseMove(browser, payload.a(), payload.b(), false);
                MCEFHelper.sendMouseClick(browser, payload.a(), payload.b(),
                        payload.button(), false, payload.clickCount());
                pressedHere.put(payload.button(),
                        new Held(payload.button(), payload.a(), payload.b(), payload.clickCount()));
            }
            case ScreenInputPayload.KIND_MOUSE_UP -> {
                // Release with the click count the press had, so the pair matches.
                Map<Integer, Held> pressedHere = HELD.get(browser);
                Held held = pressedHere != null ? pressedHere.remove(payload.button()) : null;
                MCEFHelper.sendMouseClick(browser, payload.a(), payload.b(), payload.button(), true,
                        held != null ? held.clickCount() : 1);
            }
            case ScreenInputPayload.KIND_MOVE -> {
                // Pointer travel during a drag; plain hovering never comes through here.
                MCEFHelper.sendMouseMove(browser, payload.a(), payload.b(), false);
            }
            case ScreenInputPayload.KIND_ZOOM -> {
                ScreenData data = dataAt(payload.pos(), payload.side());
                if (data != null) {
                    double step = payload.a() > 0 ? 0.1 : -0.1;
                    data.zoomLevel = Math.max(0.2, Math.min(5.0, data.zoomLevel + step));
                    MCEFHelper.injectJavascript(browser, "document.body.style.zoom='"
                            + (int) Math.round(data.zoomLevel * 100) + "%'");
                }
            }
            case ScreenInputPayload.KIND_SCROLL -> {
                MCEFHelper.sendMouseMove(browser, payload.a(), payload.b(), false);
                MCEFHelper.sendMouseWheel(browser, payload.a(), payload.b(), payload.scrollAmount(), 0);
            }
            case ScreenInputPayload.KIND_KEY_DOWN -> {
                ensureFocused(browser);
                MCEFHelper.sendKeyPress(browser, payload.a(), payload.keycode(), payload.b());

                // Backspace, enter and tab do nothing on a key-down alone. Windows follows
                // WM_KEYDOWN with a WM_CHAR carrying the control character for these, and CEF's
                // off-screen input path expects that pair; Minecraft never reports a typed
                // character for them, so the character has to be synthesised here or the key
                // is silently ignored. Printable keys already arrive with their own char event
                // and must not be doubled up.
                char control = controlCharFor(payload.a());
                if (control != 0) {
                    MCEFHelper.sendKeyEvent(browser, control);
                }
            }
            case ScreenInputPayload.KIND_KEY_UP ->
                    MCEFHelper.sendKeyRelease(browser, payload.a(), payload.keycode(), payload.b());
            case ScreenInputPayload.KIND_CHAR -> {
                ensureFocused(browser);
                MCEFHelper.sendKeyEvent(browser, (char) payload.a());
            }
            default -> { }
        }
    }

    /**
     * Reports relayed input this client had nowhere to put.
     *
     * <p>Silence here is indistinguishable from the packet never arriving, which is the hard
     * part of diagnosing a screen that works for one player and not another. Throttled, because
     * held keys and drags would otherwise fill the log.
     */
    private static void noteUndeliverable(ScreenInputPayload payload) {
        long now = System.currentTimeMillis();
        if (now - lastUndeliverableWarning < UNDELIVERABLE_WARNING_INTERVAL_MS) return;
        lastUndeliverableWarning = now;
        Log.warning("Screen input for {} side {} arrived with no browser to apply it to",
                payload.pos(), payload.side());
    }

    /** Logged when a lost release had to be made up, so the cause of a stuck click is visible. */
    private static void noteHealed() {
        long now = System.currentTimeMillis();
        if (now - lastHealWarning < UNDELIVERABLE_WARNING_INTERVAL_MS) return;
        lastHealWarning = now;
        Log.warning("A mouse button was still held when a new click arrived; released it first "
                + "(its release never reached this browser)");
    }

    private static long lastUndeliverableWarning = 0;
    private static boolean loggedFirstClick = false;
    private static final long UNDELIVERABLE_WARNING_INTERVAL_MS = 5000;

    /** The character CEF expects alongside an editing key, or 0 for keys that need none. */
    private static char controlCharFor(int glfwKey) {
        return switch (glfwKey) {
            case InputConstants.KEY_BACKSPACE -> '\b';
            case InputConstants.KEY_RETURN, InputConstants.KEY_NUMPADENTER -> '\r';
            case InputConstants.KEY_TAB -> '\t';
            default -> 0;
        };
    }

    private static void ensureFocused(Object browser) {
        if (FOCUSED.add(browser)) {
            MCEFHelper.setFocus(browser, true);
        }
    }

    /** The screen data a payload targets, with the same single-screen fallback as {@link #browserAt}. */
    static ScreenData dataAt(BlockPos pos, int sideId) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return null;
        if (!(mc.level.getBlockEntity(pos) instanceof ScreenBlockEntity screen)) return null;

        ScreenData data = screen.getScreen(BlockSide.fromInt(sideId));
        if (data == null && screen.screenCount() == 1) {
            data = screen.getScreen(0);
        }
        return data;
    }

    /**
     * Resolves the browser a payload targets, falling back to the block's only screen when the
     * named face has none. A keyboard is linked by right-clicking whichever face of the screen
     * block the player happened to hit, which is easily a different face from the one carrying
     * the screen; without the fallback that mistake silently swallows every keystroke.
     */
    public static Object browserAt(BlockPos pos, int sideId) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return null;
        if (!(mc.level.getBlockEntity(pos) instanceof ScreenBlockEntity screen)) return null;

        ScreenData data = screen.getScreen(BlockSide.fromInt(sideId));
        if (data == null && screen.screenCount() == 1) {
            data = screen.getScreen(0);
        }
        return data != null ? data.browser : null;
    }

    /** Sends one interaction to the server; it comes back through {@link #apply} to be applied. */
    public static void send(ScreenInputPayload payload) {
        // The host runs the page, so its own input has no need to go to the server and back: that
        // trip was most of what made a click on a heavy page feel late. Everyone else's input
        // still goes to the host through the server.
        if (SharedScreenStream.ENABLED) {
            ScreenData target = dataAt(payload.pos(), payload.side());
            if (target != null && target.role == ScreenRole.HOST) {
                apply(payload);
                return;
            }
        }
        if (ClientPlayNetworking.canSend(ScreenInputPayload.TYPE)) {
            ClientPlayNetworking.send(payload);
        }
    }
}
