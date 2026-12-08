package net.montoyo.wd.entity;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.montoyo.wd.WebDisplays;
import net.montoyo.wd.client.mcef.MCEFHelper;
import net.montoyo.wd.registry.WDRegistries;
import net.montoyo.wd.utilities.Log;
import net.montoyo.wd.utilities.data.BlockSide;
import net.montoyo.wd.utilities.data.Rotation;
import net.montoyo.wd.utilities.math.Vector2i;
import org.joml.Vector3d;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public class ScreenBlockEntity extends BlockEntity {

    private static final List<ScreenBlockEntity> clientScreens = new ArrayList<>();
    private static volatile boolean clientScreensDirty = true;
    private static List<ScreenBlockEntity> clientScreensSnapshot = List.of();

    public static List<ScreenBlockEntity> getClientScreens() {
        if (clientScreensDirty) {
            synchronized (clientScreens) {
                // Drop anything already torn down while rebuilding. A screen that lingers here
                // after its block is gone still gets raycast, and an invisible hit at the old
                // location steals the cursor from every screen placed afterwards.
                clientScreens.removeIf(screen -> screen.isRemoved() || screen.getLevel() == null);
                clientScreensSnapshot = new ArrayList<>(clientScreens);
                clientScreensDirty = false;
            }
        }
        return clientScreensSnapshot;
    }

    /** Forgets a screen the client has determined is no longer live at its position. */
    public static void forgetClientScreen(ScreenBlockEntity screen) {
        synchronized (clientScreens) {
            if (clientScreens.remove(screen)) {
                clientScreensDirty = true;
            }
        }
    }

    /**
     * Registers a screen for cursor raycasting, if it is not already.
     *
     * <p>Registration used to happen only in {@link #setLevel}, which is one call on one code
     * path: any client that ended up with a block entity by some other route - a chunk arriving
     * while the block entity already existed, a re-sync replacing it, placement predicted
     * locally and then confirmed - had a perfectly good screen that the raycast never
     * considered. The symptom is per-client and looks arbitrary: no cursor, clicks passing
     * through to the block behind, and block breaking not cancelled, for one player while
     * everyone else is fine. The renderer calls this every frame with the live block entity, so
     * anything actually being drawn is now guaranteed to be raycastable.
     */
    public static void rememberClientScreen(ScreenBlockEntity screen) {
        synchronized (clientScreens) {
            if (!clientScreens.contains(screen)) {
                clientScreens.add(screen);
                clientScreensDirty = true;
            }
        }
    }
    private final ArrayList<ScreenData> screens = new ArrayList<>();
    private boolean loaded = false;
    private AABB renderBB;
    private float ytVolume = 1.0f;

    public ScreenBlockEntity(BlockPos pos, BlockState state) {
        super(WDRegistries.SCREEN_BLOCK_ENTITY, pos, state);
    }

    // === Network Sync ===

    @Override
    public void setLevel(net.minecraft.world.level.Level level) {
        super.setLevel(level);
        if (level.isClientSide()) {
            rememberClientScreen(this);
            load();
        }
    }

    @Override
    public void setRemoved() {
        if (level != null && level.isClientSide()) {
            for (ScreenData screen : screens) {
                if (screen.browser != null) {
                    releaseTexture(screen.side);
                    screen.unload();
                }
            }
            synchronized (clientScreens) {
                clientScreens.remove(this);
                clientScreensDirty = true;
            }
        }
        super.setRemoved();
    }

    // === Screen Management ===

    public int screenCount() { return screens.size(); }

    public ScreenData getScreen(int index) {
        return (index >= 0 && index < screens.size()) ? screens.get(index) : null;
    }

    public ScreenData getScreen(BlockSide side) {
        for (ScreenData sc : screens) if (sc.side == side) return sc;
        return null;
    }

    public boolean hasScreen(BlockSide side) { return getScreen(side) != null; }

    public void addScreen(BlockSide side, Vector2i resolution, Vector2i size, String owner) {
        if (getScreen(side) != null) return;
        // This resolution arrives from a packet and never passes through setResolution, so it
        // is the one path by which an unbounded surface could otherwise be created.
        clampSurface(resolution);
        screens.add(new ScreenData(side, resolution, size, owner));
        updateAABB();
        setChanged();
        if (level != null && level.isClientSide()) {
            load();
        }
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    public void removeScreen(BlockSide side) {
        ScreenData screen = getScreen(side);
        if (screen == null) return;
        if (level != null && level.isClientSide()) {
            releaseTexture(side);
        }
        screen.unload();
        screens.remove(screen);
        updateAABB();
        setChanged();
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    // === Screen Configuration ===

    public void setScreenURL(BlockSide side, String url) {
        ScreenData screen = getScreen(side);
        if (screen == null) return;
        String resolved = WebDisplays.applyBlacklist(url);
        boolean changed = !resolved.equals(screen.url);
        screen.url = resolved;
        // Still reload locally even when unchanged: re-entering the same address in the
        // configurator is how you refresh a page.
        if (level != null && level.isClientSide() && screen.browser != null) {
            MCEFHelper.loadBrowserUrl(screen.browser, screen.url);
        }
        setChanged();
        // Every client reports where its own page has drifted to, so several of them can name
        // the same address within the same second. Broadcasting each report would turn one
        // navigation into a block entity update per player watching; only a real change is
        // worth telling anyone about.
        if (level != null && !level.isClientSide() && changed) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    /**
     * Largest browser surface a screen may be given, in pixels.
     *
     * <p>MCEF copies and re-uploads the whole surface on every repaint - the entire buffer, not
     * the dirty region - and the upload happens on the client's main thread. Cost is therefore
     * pixel count times repaint rate, and a busy page repaints constantly. A 1080p-sized budget
     * is roughly 8 MB a frame per screen, which weaker machines survive; the old limit allowed
     * a screen a thousand times larger than that and simply froze the game.
     */
    private static final int MAX_SCREEN_PIXELS = 1920 * 1080;

    /** Per-axis ceiling, so a long thin screen cannot spend the whole budget on one dimension. */
    private static final int MAX_SCREEN_AXIS = 4096;

    /**
     * Brings a requested browser surface within the limits above, in place, keeping its aspect
     * ratio so the page is not distorted against the screen it is drawn on.
     */
    private static void clampSurface(Vector2i res) {
        // One scale for both axes. Capping each axis on its own changed the shape of the
        // surface for any screen longer than the axis limit (a 16x9 screen came out 1.42:1
        // instead of 1.78:1), and a surface of a different shape than the screen is drawn
        // cropped at the sides.
        double scale = 1.0;
        int longest = Math.max(res.x, res.y);
        if (longest > MAX_SCREEN_AXIS) {
            scale = (double) MAX_SCREEN_AXIS / longest;
        }
        double pixels = (double) res.x * res.y * scale * scale;
        if (pixels > MAX_SCREEN_PIXELS) {
            scale *= Math.sqrt(MAX_SCREEN_PIXELS / pixels);
        }

        // Floor each axis only after scaling, so it can only bend the shape for a screen
        // thinner than 64:1.
        res.x = Math.max(64, (int) Math.round(res.x * scale));
        res.y = Math.max(64, (int) Math.round(res.y * scale));
    }

    /** Browser pixels per block of screen, as the configuration screen and the server request it. */
    private static final int PIXELS_PER_BLOCK = 320;

    /**
     * Puts the browser surface back in proportion with its screen when it is not. Screens made
     * by the earlier per-axis clamp were saved with a surface of the wrong shape, which keeps
     * showing the page cropped at the sides, so they are corrected as they load.
     */
    private static void fitSurfaceToScreen(Vector2i res, Vector2i size) {
        if (size.x < 1 || size.y < 1 || res.x < 1 || res.y < 1) return;
        double surfaceAspect = (double) res.x / res.y;
        double screenAspect = (double) size.x / size.y;
        if (Math.abs(surfaceAspect / screenAspect - 1.0) <= 0.02) return;

        res.x = size.x * PIXELS_PER_BLOCK;
        res.y = size.y * PIXELS_PER_BLOCK;
        clampSurface(res);
    }

    public void setResolution(BlockSide side, Vector2i res) {
        ScreenData screen = getScreen(side);
        if (screen == null) return;
        // How many blocks the screen occupies follows what was asked for. Only the browser
        // surface is capped, so a big screen stays big and is merely rendered less finely
        // rather than shrinking on the wall.
        int blocksX = Math.max(1, (int) Math.ceil(res.x / 320.0f));
        int blocksY = Math.max(1, (int) Math.ceil(res.y / 320.0f));
        clampSurface(res);

        screen.resolution.set(res.x, res.y);
        screen.size.x = blocksX;
        screen.size.y = blocksY;
        if (level != null && level.isClientSide() && screen.browser != null) {
            MCEFHelper.resizeBrowser(screen.browser, res.x, res.y);
        }
        setChanged();
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
        updateAABB();
    }

    public void setRotation(BlockSide side, Rotation rot) {
        ScreenData screen = getScreen(side);
        if (screen == null) return;
        screen.rotation = rot;
        setChanged();
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    public void setVolume(BlockSide side, float volume) {
        ScreenData screen = getScreen(side);
        if (screen == null) return;
        screen.volume = Math.max(0.0f, Math.min(1.0f, volume));
        if (level != null && level.isClientSide() && screen.browser != null) {
            MCEFHelper.setBrowserVolume(screen.browser, screen.volume);
        }
        setChanged();
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    public void setBrightness(BlockSide side, float brightness) {
        ScreenData screen = getScreen(side);
        if (screen == null) return;
        screen.brightness = Math.max(0.0f, Math.min(1.0f, brightness));
        setChanged();
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    public void setAutoVolume(BlockSide side, boolean av) {
        ScreenData screen = getScreen(side);
        if (screen == null) return;
        screen.autoVolume = av;
        setChanged();
    }

    public void setOwner(BlockSide side, String owner) {
        ScreenData screen = getScreen(side);
        if (screen == null) return;
        screen.owner = owner;
        setChanged();
    }

    // === Mouse Interaction ===

    public void click(Player player, BlockHitResult hit) {
        BlockSide side = BlockSide.fromDirection(hit.getDirection());
        clickAt(player, side, hit);
    }

    public void hitToScreenCoords(ScreenData screen, double localX, double localY, double localZ, Vector2i out) {
        float w = screen.size.x;
        float h = screen.size.y;
        double u, v;
        switch (screen.side) {
            case NORTH -> {
                // Grows toward -x, so the screen spans localX in [1 - w, 1].
                u = (1.0 - localX) / w;
                v = 1.0 - localY / h;
            }
            case SOUTH -> {
                u = localX / w;
                v = 1.0 - localY / h;
            }
            case WEST -> {
                u = localZ / w;
                v = 1.0 - localY / h;
            }
            case EAST -> {
                // Grows toward -z, so the screen spans localZ in [1 - w, 1].
                u = (1.0 - localZ) / w;
                v = 1.0 - localY / h;
            }
            case BOTTOM -> {
                u = localX / w;
                v = 1.0 - localZ / h;
            }
            case TOP -> {
                u = localX / w;
                v = 1.0 - localZ / h;
            }
            default -> {
                u = 0; v = 0;
            }
        }
        switch (screen.rotation) {
            case ROT_90 -> { double tu = u; u = v; v = 1.0 - tu; }
            case ROT_180 -> { u = 1.0 - u; v = 1.0 - v; }
            case ROT_270 -> { double tu = u; u = 1.0 - v; v = tu; }
        }
        out.x = Math.max(0, Math.min((int) (u * screen.resolution.x), screen.resolution.x - 1));
        out.y = Math.max(0, Math.min((int) (v * screen.resolution.y), screen.resolution.y - 1));
    }

    public void clickAt(Player player, BlockSide side, BlockHitResult hit) {
        ScreenData screen = getScreen(side);
        if (screen == null || screen.browser == null) return;

        Vec3 hitLoc = hit.getLocation();
        double localX = hitLoc.x - worldPosition.getX();
        double localY = hitLoc.y - worldPosition.getY();
        double localZ = hitLoc.z - worldPosition.getZ();

        Vector2i clickPos = new Vector2i();
        hitToScreenCoords(screen, localX, localY, localZ, clickPos);

        long now = System.currentTimeMillis();
        int clickCount = (now - screen.lastClickTime < 500) ? 2 : 1;
        screen.lastClickTime = now;

        MCEFHelper.sendMouseClick(screen.browser, clickPos.x, clickPos.y, InputConstants.MOUSE_BUTTON_LEFT, false, clickCount);
        MCEFHelper.sendMouseClick(screen.browser, clickPos.x, clickPos.y, InputConstants.MOUSE_BUTTON_LEFT, true, clickCount);
    }

    public boolean handleMouseEvent(BlockSide side, double hitX, double hitY, double hitZ) {
        ScreenData screen = getScreen(side);
        if (screen == null || screen.browser == null) return false;

        double localX = hitX - worldPosition.getX();
        double localY = hitY - worldPosition.getY();
        double localZ = hitZ - worldPosition.getZ();

        Vector2i mousePos = new Vector2i();
        hitToScreenCoords(screen, localX, localY, localZ, mousePos);

        MCEFHelper.sendMouseMove(screen.browser, mousePos.x, mousePos.y, false);
        return true;
    }

    // === Keyboard Input ===

    public void type(String text) {
        for (ScreenData screen : screens) {
            if (screen.browser != null) {
                for (char c : text.toCharArray()) MCEFHelper.sendKeyEvent(screen.browser, c);
            }
        }
    }

    // === URL Processing ===

    public static String url(String input) throws IOException {
        if (input.startsWith("mod://") || input.startsWith("webdisplays://")) return input;
        if (!input.startsWith("http://") && !input.startsWith("https://")) return "https://" + input;
        return input;
    }

    // === Lifecycle ===

    public boolean isLoaded() { return loaded; }

    public void load() {
        if (level != null && level.isClientSide() && MCEFHelper.isMCEFAvailable()) {
            if (!MCEFHelper.isMCEFInitialized()) {
                return;
            }
            for (ScreenData screen : screens) {
                if (screen.browser == null) {
                    String loadUrl = "about:blank";
                    if (screen.url != null && !screen.url.isEmpty()) {
                        try { loadUrl = url(screen.url); } catch (IOException e) { Log.warning("Invalid URL: {}", screen.url); }
                    }
                    screen.browser = MCEFHelper.createBrowser(startingPage(loadUrl), false, screen.resolution.x, screen.resolution.y);
                    if (screen.browser != null) {
                        Log.info("Created browser for screen at {} side {}", worldPosition, screen.side);
                        markStandalone(screen);
                        injectScripts(screen.browser);
                        MCEFHelper.setBrowserVolume(screen.browser, screen.volume);
                        // Focused once, for good: CEF drops key events aimed at an unfocused
                        // browser, and toggling focus per click swallowed the click itself.
                        MCEFHelper.setFocus(screen.browser, true);
                    }
                }
            }
        }
        loaded = true;
    }

    /**
     * The page a new browser opens on. With a shared page every browser starts blank: whichever
     * client turns out to be the host loads the real page once it is told so, and everyone else
     * keeps a blank browser purely as the canvas the host's pictures are drawn into.
     */
    private static String startingPage(String requested) {
        return net.montoyo.wd.client.SharedScreenStream.ENABLED ? "about:blank" : requested;
    }

    /** With sharing off every client runs its own page, as before, and there is no one to ask. */
    private static void markStandalone(ScreenData screen) {
        net.montoyo.wd.client.SharedScreenStream.track(screen.browser);
        if (!net.montoyo.wd.client.SharedScreenStream.ENABLED) {
            screen.role = ScreenRole.HOST;
        }
    }

    /**
     * Applies the server's decision on who runs this face's page.
     *
     * <p>Becoming the host loads the real page into this client's browser and starts sending its
     * picture; becoming a viewer drops any page of its own, so the browser is only a canvas.
     */
    public void setStreamRole(BlockSide side, ScreenRole role) {
        ScreenData data = getScreen(side);
        if (data == null || data.browser == null || data.role == role) return;

        ScreenRole previous = data.role;
        data.role = role;

        switch (role) {
            case HOST -> {
                String target = "about:blank";
                if (data.url != null && !data.url.isEmpty()) {
                    try {
                        target = url(data.url);
                    } catch (IOException e) {
                        Log.warning("Invalid URL: {}", data.url);
                    }
                }
                MCEFHelper.loadBrowserUrl(data.browser, target);
                // Where the browser is about to be, so the navigation check does not mistake the
                // blank page it still reports for a few moments for the page having changed.
                data.lastUrl = target;
                net.montoyo.wd.client.SharedScreenStream.startHosting(worldPosition, side.id, data.browser);
            }
            case VIEWER -> {
                net.montoyo.wd.client.SharedScreenStream.stopHosting(data.browser);
                if (previous == ScreenRole.HOST) {
                    // It was running the real page; that now belongs to somebody else.
                    MCEFHelper.loadBrowserUrl(data.browser, "about:blank");
                }
            }
            case UNDECIDED -> net.montoyo.wd.client.SharedScreenStream.stopHosting(data.browser);
        }
    }

    public boolean needsBrowserRetry() {
        if (level == null || !level.isClientSide() || !MCEFHelper.isMCEFAvailable()) return false;
        if (!MCEFHelper.isMCEFInitialized()) return true;
        for (ScreenData screen : screens) {
            if (screen.browser == null) return true;
        }
        return false;
    }

    public boolean retryCreateBrowsers() {
        if (level == null || !level.isClientSide() || !MCEFHelper.isMCEFAvailable()) return false;
        if (!MCEFHelper.isMCEFInitialized()) return false;
        boolean created = false;
        for (ScreenData screen : screens) {
            if (screen.browser == null) {
                String loadUrl = "about:blank";
                if (screen.url != null && !screen.url.isEmpty()) {
                    try { loadUrl = url(screen.url); } catch (IOException e) { Log.warning("Invalid URL: {}", screen.url); }
                }
                screen.browser = MCEFHelper.createBrowser(startingPage(loadUrl), false, screen.resolution.x, screen.resolution.y);
                if (screen.browser != null) {
                    Log.info("Created browser for screen at {} side {}", worldPosition, screen.side);
                    markStandalone(screen);
                    injectScripts(screen.browser);
                    MCEFHelper.setBrowserVolume(screen.browser, screen.volume);
                    MCEFHelper.setFocus(screen.browser, true);
                    created = true;
                }
            }
        }
        return created;
    }

    public void activate() { load(); }
    public void deactivate() {
        for (ScreenData screen : screens) {
            if (screen.browser != null) {
                MCEFHelper.injectJavascript(screen.browser, MUTE_AUDIO_JS);
            }
            screen.unload();
        }
        loaded = false;
    }
    public void unload() { deactivate(); }

    public void disableScreen(BlockSide side) {
        ScreenData screen = getScreen(side);
        if (screen != null) screen.unload();
    }

    public void onDestroy() {
        if (level != null && level.isClientSide()) {
            for (ScreenData screen : screens) {
                if (screen.browser != null) {
                    releaseTexture(screen.side);
                    screen.unload();
                }
            }
            synchronized (clientScreens) {
                clientScreens.remove(this);
                clientScreensDirty = true;
            }
        }
        screens.clear();
        loaded = false;
    }

    public static final String WINDOW_OPEN_OVERRIDE_JS = "if(typeof window.__wdPatched==='undefined'){window.__wdPatched=true;window.open=function(u){if(u&&typeof u==='string'&&u.startsWith('http')){window.location.href=u;return window}return null};document.addEventListener('click',function(e){var a=e.target.closest('a');if(a&&a.href&&a.target==='_blank'){e.preventDefault();window.location.href=a.href}},true)}";

    public static final String MUTE_AUDIO_JS = "(function(){try{document.querySelectorAll('video,audio').forEach(function(el){el.pause();el.muted=true;el.src=''});if(window.__wdAudioMuted)return;window.__wdAudioMuted=true;var OrigAC=window.AudioContext||window.webkitAudioContext;if(OrigAC){window.AudioContext=function(){var ctx=new OrigAC();ctx.suspend();return ctx};window.webkitAudioContext=window.AudioContext;try{OrigAC.prototype.resume=function(){return Promise.resolve()}}catch(e){}}}catch(e){}})()";

    private void injectScripts(Object browser) {
        if (browser == null) return;
        MCEFHelper.injectJavascript(browser, WINDOW_OPEN_OVERRIDE_JS);
        MCEFHelper.injectJavascript(browser, MUTE_AUDIO_JS);
    }

    public static void ensureWindowOpenOverride(Object browser) {
        if (browser == null) return;
        MCEFHelper.injectJavascript(browser, WINDOW_OPEN_OVERRIDE_JS);
    }

    /** Client-only: drops the TextureManager registration backing this face's browser. */
    private void releaseTexture(BlockSide side) {
        net.montoyo.wd.client.BrowserTextureBridge.release(
                net.montoyo.wd.client.BrowserTextureBridge.keyFor(worldPosition, side));
    }

    // === Sound ===

    public void playSound(float volume) {
        if (level != null) {
            level.playLocalSound(worldPosition.getX() + 0.5, worldPosition.getY() + 0.5,
                    worldPosition.getZ() + 0.5, WDRegistries.KEYBOARD_TYPE, SoundSource.BLOCKS,
                    volume, 1.0f, false);
        }
    }

    // === Render Bounding Box ===

    public AABB getRenderBoundingBox() {
        if (renderBB == null) updateAABB();
        return renderBB != null ? renderBB : singleBlockBB();
    }

    private AABB singleBlockBB() {
        return new AABB(worldPosition.getX(), worldPosition.getY(), worldPosition.getZ(),
                worldPosition.getX() + 1.0, worldPosition.getY() + 1.0, worldPosition.getZ() + 1.0);
    }

    private void updateAABB() {
        if (screens.isEmpty()) {
            renderBB = singleBlockBB();
            return;
        }
        double minX = worldPosition.getX(), minY = worldPosition.getY(), minZ = worldPosition.getZ();
        double maxX = minX + 1, maxY = minY + 1, maxZ = minZ + 1;
        for (ScreenData screen : screens) {
            double endX = worldPosition.getX() + (screen.side.right.x * screen.size.x) + (screen.side.up.x * screen.size.y);
            double endY = worldPosition.getY() + (screen.side.right.y * screen.size.x) + (screen.side.up.y * screen.size.y);
            double endZ = worldPosition.getZ() + (screen.side.right.z * screen.size.x) + (screen.side.up.z * screen.size.y);
            minX = Math.min(minX, endX); minY = Math.min(minY, endY); minZ = Math.min(minZ, endZ);
            maxX = Math.max(maxX, endX); maxY = Math.max(maxY, endY); maxZ = Math.max(maxZ, endZ);
        }
        renderBB = new AABB(minX, minY, minZ, maxX + 1, maxY + 1, maxZ + 1);
    }

    // === NBT Serialization ===

    @Override
    public void saveAdditional(ValueOutput output) {
        super.saveAdditional(output);

        ValueOutput.ValueOutputList screenList = output.childrenList("screens");
        for (ScreenData screen : screens) {
            ValueOutput screenOut = screenList.addChild();
            screenOut.putInt("side", screen.side.id);
            screenOut.putInt("resX", screen.resolution.x);
            screenOut.putInt("resY", screen.resolution.y);
            screenOut.putInt("sizeX", screen.size.x);
            screenOut.putInt("sizeY", screen.size.y);
            screenOut.putInt("rotation", screen.rotation.id);
            screenOut.putBoolean("autoVolume", screen.autoVolume);
            screenOut.putFloat("volume", screen.volume);
            screenOut.putFloat("brightness", screen.brightness);
            if (screen.owner != null) screenOut.putString("owner", screen.owner);
            if (screen.url != null) screenOut.putString("url", screen.url);
        }
        output.putFloat("ytVolume", ytVolume);
    }

    @Override
    public void loadAdditional(ValueInput input) {
        super.loadAdditional(input);

        // A block update re-runs this on the client for a screen that may already be showing a
        // live browser. Carry those browsers across the rebuild rather than dropping the
        // ScreenData that owns them: an orphaned browser is never closed, keeps rendering, and
        // leaves the screen showing a texture nothing updates any more.
        List<ScreenData> previous = new ArrayList<>(screens);
        screens.clear();

        for (ValueInput screenIn : input.childrenListOrEmpty("screens")) {
            BlockSide side = BlockSide.fromInt(screenIn.getIntOr("side", 0));
            Vector2i res = new Vector2i(screenIn.getIntOr("resX", 640), screenIn.getIntOr("resY", 640));
            Vector2i size = new Vector2i(screenIn.getIntOr("sizeX", 2), screenIn.getIntOr("sizeY", 2));
            fitSurfaceToScreen(res, size);
            Rotation rot = Rotation.fromInt(screenIn.getIntOr("rotation", 0));
            boolean autoVol = screenIn.getBooleanOr("autoVolume", false);
            float volume = screenIn.getFloatOr("volume", ScreenData.DEFAULT_VOLUME);
            float brightness = screenIn.getFloatOr("brightness", ScreenData.DEFAULT_BRIGHTNESS);
            String owner = screenIn.getString("owner").orElse(null);
            String url = screenIn.getString("url").orElse(null);

            ScreenData screen = new ScreenData(side, res, size, owner);
            screen.rotation = rot;
            screen.autoVolume = autoVol;
            screen.volume = volume;
            screen.brightness = brightness;
            screen.url = url;

            ScreenData old = null;
            for (ScreenData candidate : previous) {
                if (candidate.side == side) { old = candidate; break; }
            }

            if (old != null && old.browser != null) {
                screen.browser = old.browser;
                screen.lastUrl = old.lastUrl;
                screen.zoomLevel = old.zoomLevel;
                screen.role = old.role;
                previous.remove(old);

                // A viewer's browser is a canvas whose size comes from the pictures it is sent;
                // resizing it would only make it paint a blank page over them.
                if (old.role != ScreenRole.VIEWER
                        && (old.resolution.x != res.x || old.resolution.y != res.y)) {
                    MCEFHelper.resizeBrowser(screen.browser, res.x, res.y);
                }
                if (old.volume != volume) {
                    MCEFHelper.setBrowserVolume(screen.browser, volume);
                }
                // lastUrl is where this browser actually is, which is not always what the
                // screen was last told. The client whose page moved is the one that reported
                // the new address, so the update it gets back names the page it is already on;
                // reloading there would throw away the page it just navigated to.
                if (old.role == ScreenRole.HOST && url != null && !url.equals(old.url)
                        && !url.equals(old.lastUrl)) {
                    try {
                        MCEFHelper.loadBrowserUrl(screen.browser, url(url));
                    } catch (IOException e) {
                        Log.warning("Invalid URL: {}", url);
                    }
                }
            }

            screens.add(screen);
        }

        // Anything left over is a face that no longer exists; close its browser for real.
        for (ScreenData stale : previous) {
            if (stale.browser != null) {
                if (level != null && level.isClientSide()) {
                    releaseTexture(stale.side);
                }
                stale.unload();
            }
        }
        ytVolume = input.getFloatOr("ytVolume", 1.0f);

        updateAABB();
        if (level != null && level.isClientSide()) {
            load();
        }
    }

    // === Distance Calculation ===

    public double distanceTo(Vec3 position) {
        double dist = Double.POSITIVE_INFINITY;
        for (ScreenData scrn : screens) {
            Vector3d p = new Vector3d(
                (scrn.side.right.x * scrn.size.x) / 2.0 + (scrn.size.y * scrn.side.up.x) / 2.0,
                (scrn.side.right.y * scrn.size.x) / 2.0 + (scrn.size.y * scrn.side.up.y) / 2.0,
                (scrn.side.right.z * scrn.size.x) / 2.0 + (scrn.size.y * scrn.side.up.z) / 2.0
            ).add(worldPosition.getX(), worldPosition.getY(), worldPosition.getZ());
            dist = Math.min(dist, position.distanceTo(new Vec3(p.x, p.y, p.z)));
        }
        return dist;
    }

    // === Getters ===

    public List<ScreenData> getScreens() { return screens; }
    public float getYtVolume() { return ytVolume; }
    public void setYtVolume(float vol) { this.ytVolume = vol; setChanged(); }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        return saveCustomOnly(registries);
    }

    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
