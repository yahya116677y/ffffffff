package net.montoyo.wd.client;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.montoyo.wd.client.mcef.MCEFHelper;
import net.montoyo.wd.entity.ScreenBlockEntity;
import net.montoyo.wd.entity.ScreenData;
import net.montoyo.wd.entity.ScreenRole;
import net.montoyo.wd.network.ScreenFramePayload;
import net.montoyo.wd.network.ScreenHostClaimPayload;
import net.montoyo.wd.network.ScreenHostPayload;
import net.montoyo.wd.utilities.Log;
import net.montoyo.wd.utilities.data.BlockSide;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Makes every player see the same page, by running it once and showing everyone its picture.
 *
 * <p>With a browser per player, a page only looks the same everywhere for as long as nothing on
 * it happens by itself. A video, an advert, a clock, a login or an animation differs from player
 * to player, however carefully their clicks are copied between them, and anyone who arrives late
 * starts from the beginning. So one player, the host, runs the real page. Their browser's
 * pictures are cut down, compressed and sent through the server to everyone else, whose browsers
 * are only canvases that the pictures are painted into; their clicks and keys go to the host.
 *
 * <p>Who hosts is the server's decision (see {@code ServerNetHandler}): the first client to ask
 * for a screen's page, for as long as it stays valid. A client that stops getting pictures asks
 * again, which is how a host that left is replaced.
 *
 * <p>The cost is paid in smoothness and bandwidth: pictures are scaled down, sent at a few a
 * second, and only the host hears the page's sound.
 */
public final class SharedScreenStream {

    /**
     * One page per screen, run by one player and shown to the rest. Set to false to go back to
     * every player running their own copy of the page.
     */
    public static final boolean ENABLED = true;

    /** Pictures are scaled to fit inside this, however large the page itself is. */
    private static final int MAX_WIDTH = 960;
    private static final int MAX_HEIGHT = 720;
    private static final float JPEG_QUALITY = 0.6f;

    /** At most this often a picture is sent, however often the page repaints. */
    private static final long FRAME_INTERVAL_MS = 125;
    /** A page that has not changed is still sent this often, so someone arriving late sees it. */
    private static final long RESEND_INTERVAL_MS = 3000;
    /** After this long without a picture, a viewer asks the server who hosts. Must exceed the resend interval. */
    private static final long HOST_SILENCE_MS = 6000;
    /** A host asks the server again this often, to learn if the job was given to someone else. */
    private static final long HOST_CONFIRM_MS = 5000;
    /** Pictures go out this often while someone is using the page, so what they did shows sooner. */
    private static final long FAST_FRAME_INTERVAL_MS = 50;
    /** How long after the last input a page still counts as being used. */
    private static final long INTERACTION_MS = 2000;
    /** CEF's own rate when none is set, which MCEF does not; raised while the page is being used. */
    private static final int NORMAL_FPS = 30;
    private static final int INTERACTIVE_FPS = 60;
    /** What browsers are slowed to while the game thread has stopped. */
    private static final int STALLED_FPS = 1;
    private static final long STALL_SLOW_MS = 500;
    private static final long STALL_SHRINK_MS = 15_000;
    /** A serverbound payload may not exceed 32 KiB; stay comfortably under it. */
    private static final int CHUNK_BYTES = 30000;
    private static final long WARNING_INTERVAL_MS = 10_000;

    private record Key(BlockPos pos, int side) {
    }

    // ------------------------------------------------------------------ host side

    /** The newest picture of one hosted browser, kept for the sender to take. */
    private static final class Capture {
        final Object lock = new Object();
        volatile boolean active;
        BlockPos pos;
        int side;
        byte[] latest = new byte[0];
        int width, height;
        boolean dirty, hasFrame;
        long lastSent;
        int nextFrameId;
        volatile long lastInput;
    }

    /** Browser to its capture. The capture does not point back at the browser, so entries can be collected. */
    private static final Map<Object, Capture> CAPTURES = new WeakHashMap<>();

    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "WebDisplays-stream");
        thread.setDaemon(true);
        return thread;
    });

    private static long lastWarning = 0;

    static {
        // The default spools to a temporary file; this is a few dozen kilobytes in memory.
        ImageIO.setUseCache(false);
        WORKER.scheduleWithFixedDelay(SharedScreenStream::pump, FAST_FRAME_INTERVAL_MS, FAST_FRAME_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
    }

    private SharedScreenStream() {
    }

    /** This client now runs the real page of a screen face: start keeping its pictures. */
    public static void startHosting(BlockPos pos, int side, Object browser) {
        if (!ENABLED) return;
        Capture capture;
        synchronized (CAPTURES) {
            capture = CAPTURES.get(browser);
            if (capture == null) {
                capture = new Capture();
                CAPTURES.put(browser, capture);
                final Capture hooked = capture;
                if (!MCEFHelper.addPaintListener(browser, event -> onPaint(hooked, event))) {
                    Log.warning("Screen at {} cannot be shared: its browser cannot be listened to", pos);
                }
            }
        }
        synchronized (capture.lock) {
            capture.pos = pos;
            capture.side = side;
            capture.active = true;
            capture.dirty = true;
            capture.lastSent = 0;
        }
    }

    /** This client no longer runs the page; its pictures stop being sent. */
    public static void stopHosting(Object browser) {
        Capture capture;
        synchronized (CAPTURES) {
            capture = CAPTURES.get(browser);
        }
        if (capture != null) {
            capture.active = false;
        }
    }

    /** The browser is going away. */
    public static void release(Object browser) {
        synchronized (BROWSERS) {
            BROWSERS.remove(browser);
        }
        LAST_INPUT.remove(browser);
        RATE.remove(browser);
        synchronized (CAPTURES) {
            Capture capture = CAPTURES.remove(browser);
            if (capture != null) {
                capture.active = false;
            }
        }
    }

    /**
     * Runs on CEF's thread for every paint of a hosted browser. The pixels are only valid for the
     * duration of the call, so they are copied out; everything slower happens on the worker.
     */
    private static void onPaint(Capture capture, Object event) {
        if (!capture.active) return;
        MCEFHelper.PaintFrame frame = MCEFHelper.readPaintEvent(event);
        if (frame == null || frame.popup()) return;

        int needed = frame.width() * frame.height() * 4;
        if (needed <= 0) return;

        synchronized (capture.lock) {
            if (!capture.active) return;
            ByteBuffer source = frame.buffer().duplicate();
            source.position(0);
            if (source.remaining() < needed) return;
            if (capture.latest.length != needed) {
                capture.latest = new byte[needed];
            }
            source.get(capture.latest, 0, needed);
            capture.width = frame.width();
            capture.height = frame.height();
            capture.dirty = true;
            capture.hasFrame = true;
        }
    }

    /** Alone in a single-player world there is nobody to send to. */
    private static boolean shouldStream() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return false;
        var integrated = mc.getSingleplayerServer();
        return integrated == null || integrated.getPlayerCount() > 1;
    }

    private static void pump() {
        // A scheduled task that throws is never run again, so nothing may escape from here.
        try {
            watchForStall();
            if (!shouldStream()) return;
            List<Capture> captures;
            synchronized (CAPTURES) {
                captures = new ArrayList<>(CAPTURES.values());
            }
            long now = System.currentTimeMillis();
            for (Capture capture : captures) {
                encodeAndSend(capture, now);
            }
        } catch (Throwable e) {
            warn("Sharing a screen failed: " + e);
        }
    }

    private static void encodeAndSend(Capture capture, long now) {
        BufferedImage full;
        BlockPos pos;
        int side;
        int frameId;

        synchronized (capture.lock) {
            if (!capture.active || !capture.hasFrame || capture.pos == null) return;
            long interval = now - capture.lastInput < INTERACTION_MS ? FAST_FRAME_INTERVAL_MS : FRAME_INTERVAL_MS;
            boolean due = (capture.dirty && now - capture.lastSent >= interval)
                    || now - capture.lastSent >= RESEND_INTERVAL_MS;
            if (!due) return;

            // The pixels cannot change under us while the lock is held, so convert them here:
            // BGRA bytes to the RGB ints a BufferedImage wants.
            full = new BufferedImage(capture.width, capture.height, BufferedImage.TYPE_INT_RGB);
            int[] rgb = ((DataBufferInt) full.getRaster().getDataBuffer()).getData();
            byte[] source = capture.latest;
            for (int i = 0, j = 0; i < rgb.length; i++, j += 4) {
                rgb[i] = ((source[j + 2] & 0xFF) << 16) | ((source[j + 1] & 0xFF) << 8) | (source[j] & 0xFF);
            }

            pos = capture.pos;
            side = capture.side;
            frameId = capture.nextFrameId++;
            capture.dirty = false;
            capture.lastSent = now;
        }

        BufferedImage picture = fitWithinLimits(full);
        byte[] jpeg = encodeJpeg(picture);
        if (jpeg == null || jpeg.length == 0) return;

        int count = (jpeg.length + CHUNK_BYTES - 1) / CHUNK_BYTES;
        List<ScreenFramePayload> chunks = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int from = i * CHUNK_BYTES;
            int to = Math.min(jpeg.length, from + CHUNK_BYTES);
            chunks.add(new ScreenFramePayload(pos, side, frameId, i, count, Arrays.copyOfRange(jpeg, from, to)));
        }

        // Networking belongs to the game thread.
        Minecraft.getInstance().execute(() -> {
            if (!capture.active) return;
            if (!ClientPlayNetworking.canSend(ScreenFramePayload.TYPE)) return;
            for (ScreenFramePayload chunk : chunks) {
                ClientPlayNetworking.send(chunk);
            }
        });
    }

    private static BufferedImage fitWithinLimits(BufferedImage full) {
        int w = full.getWidth();
        int h = full.getHeight();
        double scale = Math.min(1.0, Math.min((double) MAX_WIDTH / w, (double) MAX_HEIGHT / h));
        int tw = Math.max(1, (int) Math.round(w * scale));
        int th = Math.max(1, (int) Math.round(h * scale));
        if (tw == w && th == h) return full;

        BufferedImage scaled = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(full, 0, 0, tw, th, null);
        } finally {
            g.dispose();
        }
        return scaled;
    }

    private static byte[] encodeJpeg(BufferedImage image) {
        ImageWriter writer = null;
        try {
            Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
            if (!writers.hasNext()) {
                warn("This Java has no JPEG writer; screens cannot be shared");
                return null;
            }
            writer = writers.next();
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);

            ByteArrayOutputStream bytes = new ByteArrayOutputStream(64 * 1024);
            try (ImageOutputStream out = ImageIO.createImageOutputStream(bytes)) {
                writer.setOutput(out);
                writer.write(null, new IIOImage(image, null, null), param);
            }
            return bytes.toByteArray();
        } catch (Throwable e) {
            warn("Could not compress a screen picture: " + e);
            return null;
        } finally {
            if (writer != null) {
                writer.dispose();
            }
        }
    }

    // ------------------------------------------------------------------ keeping the game responsive

    /** Every browser this client has created, so they can all be slowed when the game stops. */
    private static final java.util.Set<Object> BROWSERS =
            java.util.Collections.newSetFromMap(new WeakHashMap<>());
    private static final Map<Object, Long> LAST_INPUT = java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Integer> RATE = java.util.Collections.synchronizedMap(new WeakHashMap<>());

    /** The last time the game thread ticked. */
    private static volatile long lastMainTick = System.currentTimeMillis();
    /** 0 normal, 1 browsers slowed, 2 browsers shrunk. Raised by the worker, cleared by the game thread. */
    private static volatile int stallStage = 0;

    /** Remembers a browser this client created. */
    public static void track(Object browser) {
        if (browser == null) return;
        synchronized (BROWSERS) {
            BROWSERS.add(browser);
        }
    }

    private static List<Object> browsersSnapshot() {
        synchronized (BROWSERS) {
            return new ArrayList<>(BROWSERS);
        }
    }

    /** The page is being used: let it answer faster, and send its pictures out sooner. */
    public static void noteInput(Object browser) {
        long now = System.currentTimeMillis();
        LAST_INPUT.put(browser, now);
        Capture capture;
        synchronized (CAPTURES) {
            capture = CAPTURES.get(browser);
        }
        if (capture != null) {
            capture.lastInput = now;
        }
        if (stallStage == 0 && !Integer.valueOf(INTERACTIVE_FPS).equals(RATE.get(browser))) {
            MCEFHelper.setFrameRate(browser, INTERACTIVE_FPS);
            RATE.put(browser, INTERACTIVE_FPS);
        }
    }

    /**
     * While the game window is minimized the game thread stops, but CEF carries on painting, and
     * every painted frame is a full-size copy queued for that stopped thread. A few minutes of
     * that is gigabytes, all uploaded in one go when the window comes back: the long freeze on
     * return. So when the game thread has stopped, browsers are slowed to a crawl, and if it stays
     * stopped, made so small that their frames cost nothing. The game thread undoes both as soon
     * as it ticks again. Runs on the worker, because the game thread is the one that is stuck.
     */
    private static void watchForStall() {
        long stalledFor = System.currentTimeMillis() - lastMainTick;
        if (stalledFor > STALL_SLOW_MS && stallStage < 1) {
            stallStage = 1;
            for (Object browser : browsersSnapshot()) {
                MCEFHelper.setFrameRate(browser, STALLED_FPS);
            }
        }
        if (stalledFor > STALL_SHRINK_MS && stallStage < 2) {
            stallStage = 2;
            for (Object browser : browsersSnapshot()) {
                MCEFHelper.resizeBrowser(browser, 16, 16);
            }
        }
    }

    private static void restoreAfterStall() {
        int stage = stallStage;
        stallStage = 0;
        for (ScreenBlockEntity screen : ScreenBlockEntity.getClientScreens()) {
            for (int i = 0; i < screen.screenCount(); i++) {
                ScreenData data = screen.getScreen(i);
                if (data == null || data.browser == null) continue;
                // A viewer's browser is only a canvas, so it can stay small; resizing it back would
                // make it paint a blank page over the picture.
                if (stage >= 2 && data.role != ScreenRole.VIEWER) {
                    MCEFHelper.resizeBrowser(data.browser, data.resolution.x, data.resolution.y);
                }
                MCEFHelper.setFrameRate(data.browser, NORMAL_FPS);
                RATE.put(data.browser, NORMAL_FPS);
            }
        }
    }

    /** Raises a host's frame rate while its page is being used and lowers it again afterwards. */
    private static void manageFrameRates(long now) {
        if (stallStage != 0) return;
        for (ScreenBlockEntity screen : ScreenBlockEntity.getClientScreens()) {
            for (int i = 0; i < screen.screenCount(); i++) {
                ScreenData data = screen.getScreen(i);
                if (data == null || data.browser == null || data.role != ScreenRole.HOST) continue;

                Long last = LAST_INPUT.get(data.browser);
                int wanted = last != null && now - last < INTERACTION_MS ? INTERACTIVE_FPS : NORMAL_FPS;
                Integer current = RATE.get(data.browser);
                if (current == null) {
                    if (wanted == NORMAL_FPS) continue; // already at CEF's default
                } else if (current == wanted) {
                    continue;
                }
                MCEFHelper.setFrameRate(data.browser, wanted);
                RATE.put(data.browser, wanted);
            }
        }
    }

    // ------------------------------------------------------------------ viewer side

    /** A picture being put back together from its pieces. */
    private static final class Assembly {
        int frameId = -1;
        int count;
        int received;
        byte[][] parts;
    }

    // Game thread only.
    private static final Map<Key, Assembly> ASSEMBLIES = new HashMap<>();
    private static final Map<Key, Long> LAST_FRAME = new HashMap<>();
    private static final Map<Key, Long> CLAIMED = new HashMap<>();

    public static void register() {
        if (!ENABLED) return;
        ClientPlayNetworking.registerGlobalReceiver(ScreenHostPayload.TYPE,
                (payload, context) -> context.client().execute(() -> onHost(payload)));
        ClientPlayNetworking.registerGlobalReceiver(ScreenFramePayload.TYPE,
                (payload, context) -> context.client().execute(() -> onFrameChunk(payload)));
        ClientTickEvents.END_CLIENT_TICK.register(SharedScreenStream::tick);
    }

    /** The server says who runs a screen's page. */
    private static void onHost(ScreenHostPayload payload) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return;
        if (!(mc.level.getBlockEntity(payload.pos()) instanceof ScreenBlockEntity screen)) return;

        BlockSide side = BlockSide.fromInt(payload.side());
        Key key = new Key(payload.pos(), payload.side());
        UUID host = payload.hostId();

        if (host == null) {
            screen.setStreamRole(side, ScreenRole.UNDECIDED);
            CLAIMED.remove(key); // ask again on the next tick
            return;
        }
        screen.setStreamRole(side, host.equals(mc.player.getUUID()) ? ScreenRole.HOST : ScreenRole.VIEWER);
        // Whoever hosts has just been named, so give them time to send a picture before asking again.
        LAST_FRAME.put(key, System.currentTimeMillis());
    }

    /** One piece of the host's picture arrives; paint the picture once it is complete. */
    private static void onFrameChunk(ScreenFramePayload chunk) {
        ScreenData data = ClientInputHandler.dataAt(chunk.pos(), chunk.side());
        // The host draws its own page; a picture of it coming back would paint over the real thing.
        if (data == null || data.browser == null || data.role == ScreenRole.HOST) return;
        if (chunk.count() <= 0 || chunk.count() > 64 || chunk.index() < 0 || chunk.index() >= chunk.count()) return;

        Key key = new Key(chunk.pos(), chunk.side());
        LAST_FRAME.put(key, System.currentTimeMillis());

        Assembly assembly = ASSEMBLIES.computeIfAbsent(key, k -> new Assembly());
        if (assembly.frameId != chunk.frameId()) {
            // The pieces arrive in order, so a new picture means the old one is abandoned.
            assembly.frameId = chunk.frameId();
            assembly.count = chunk.count();
            assembly.received = 0;
            assembly.parts = new byte[chunk.count()][];
        }
        if (assembly.parts == null || assembly.count != chunk.count() || assembly.parts[chunk.index()] != null) {
            return;
        }
        assembly.parts[chunk.index()] = chunk.data();
        assembly.received++;

        if (assembly.received == assembly.count) {
            byte[][] parts = assembly.parts;
            assembly.parts = null;
            assembly.frameId = -1;
            decodeAndPaint(data.browser, parts);
        }
    }

    private static void decodeAndPaint(Object browser, byte[][] parts) {
        WORKER.execute(() -> {
            try {
                // MCEF queues every picture it is given for the game thread. While that has
                // stopped (a minimized window), painting would only pile them up.
                if (stallStage > 0 || System.currentTimeMillis() - lastMainTick > STALL_SLOW_MS) return;

                int total = 0;
                for (byte[] part : parts) {
                    total += part.length;
                }
                byte[] jpeg = new byte[total];
                int offset = 0;
                for (byte[] part : parts) {
                    System.arraycopy(part, 0, jpeg, offset, part.length);
                    offset += part.length;
                }

                BufferedImage image = ImageIO.read(new ByteArrayInputStream(jpeg));
                if (image == null) return;
                int w = image.getWidth();
                int h = image.getHeight();
                int[] argb = image.getRGB(0, 0, w, h, null, 0, w);

                // BGRA, which is what a browser paints.
                ByteBuffer bgra = ByteBuffer.allocateDirect(w * h * 4);
                for (int pixel : argb) {
                    bgra.put((byte) pixel).put((byte) (pixel >> 8)).put((byte) (pixel >> 16)).put((byte) 0xFF);
                }
                bgra.flip();
                MCEFHelper.paintFrame(browser, bgra, w, h);
            } catch (Throwable e) {
                warn("Could not show a screen picture: " + e);
            }
        });
    }

    /**
     * Asks the server who hosts every screen this client has no role for, and again whenever the
     * pictures stop coming: that is how a host who left, or went out of range, is replaced.
     */
    private static void tick(Minecraft client) {
        lastMainTick = System.currentTimeMillis();
        if (client.level == null || client.player == null) {
            CLAIMED.clear();
            LAST_FRAME.clear();
            ASSEMBLIES.clear();
            return;
        }

        long now = System.currentTimeMillis();
        if (stallStage != 0) {
            restoreAfterStall();
        }
        manageFrameRates(now);

        for (ScreenBlockEntity screen : ScreenBlockEntity.getClientScreens()) {
            for (int i = 0; i < screen.screenCount(); i++) {
                ScreenData data = screen.getScreen(i);
                if (data == null || data.browser == null) continue;

                Key key = new Key(screen.getBlockPos(), data.side.id);
                boolean neverAsked = !CLAIMED.containsKey(key);
                long asked = CLAIMED.getOrDefault(key, 0L);
                boolean due;
                if (data.role == ScreenRole.HOST) {
                    // If the server gave the job to someone else while this client was out of range,
                    // and so could not be told, this is how it finds out. Without it, it would carry
                    // on running a second copy of the page for itself, different from everyone else's.
                    due = neverAsked || now - asked > HOST_CONFIRM_MS;
                } else {
                    long lastSign = Math.max(LAST_FRAME.getOrDefault(key, 0L), asked);
                    due = neverAsked || now - lastSign > HOST_SILENCE_MS;
                }
                if (due) {
                    CLAIMED.put(key, now);
                    if (ClientPlayNetworking.canSend(ScreenHostClaimPayload.TYPE)) {
                        ClientPlayNetworking.send(new ScreenHostClaimPayload(key.pos(), key.side()));
                    }
                }
            }
        }
    }

    private static void warn(String message) {
        long now = System.currentTimeMillis();
        if (now - lastWarning < WARNING_INTERVAL_MS) return;
        lastWarning = now;
        Log.warning("{}", message);
    }
}
