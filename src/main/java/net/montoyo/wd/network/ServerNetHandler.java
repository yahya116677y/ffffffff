package net.montoyo.wd.network;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.montoyo.wd.entity.ScreenBlockEntity;
import net.montoyo.wd.entity.ScreenData;
import net.montoyo.wd.utilities.Log;
import net.montoyo.wd.utilities.data.BlockSide;
import net.montoyo.wd.utilities.data.Rotation;
import net.montoyo.wd.utilities.math.Vector2i;

public class ServerNetHandler {

    /** How far a player may be from a screen and still drive it. */
    private static final double MAX_INTERACT_DISTANCE_SQ = 64.0 * 64.0;

    /** One shared page: which screen, in which dimension. */
    private record HostKey(ResourceKey<Level> dimension, BlockPos pos, int side) {
    }

    /** Who runs the page of each screen. Touched only on the server thread. */
    private static final Map<HostKey, UUID> HOSTS = new HashMap<>();

    /** When each host last sent a picture, or was made host. */
    private static final Map<HostKey, Long> HOST_ACTIVITY = new HashMap<>();
    /**
     * A host that sends nothing for this long, though it is still here, is replaced if anyone
     * else can take over. Longer than the host's resend interval, so a page that is standing
     * still never counts as silent; a host whose game window is minimized does.
     */
    private static final long HOST_SILENCE_MS = 10_000;

    private static boolean inReach(ServerPlayer player, ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)
                > MAX_INTERACT_DISTANCE_SQ) return false;
        return level.getBlockEntity(pos) instanceof ScreenBlockEntity;
    }

    private static boolean withinReach(ServerPlayer player, BlockPos pos) {
        return player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)
                <= MAX_INTERACT_DISTANCE_SQ;
    }

    /**
     * A host stays valid while it is online, in the same dimension, still watching the screen, and
     * close enough for the server to accept its pictures. The last condition matters: a host a little
     * too far away used to stay the host while every picture it sent was refused.
     */
    private static boolean isValidHost(MinecraftServer server, ServerLevel level, BlockPos pos, UUID id) {
        ServerPlayer host = server.getPlayerList().getPlayer(id);
        return host != null && host.level() == level && withinReach(host, pos)
                && PlayerLookup.tracking(level, pos).contains(host);
    }

    /** Tells everyone watching a screen who runs its page, and {@code alsoTell} even if it is not watching. */
    private static void announce(ServerLevel level, HostKey key, UUID host, ServerPlayer alsoTell) {
        ScreenHostPayload payload = new ScreenHostPayload(key.pos(), key.side(), host.toString());
        boolean toldAlso = false;
        for (ServerPlayer watcher : PlayerLookup.tracking(level, key.pos())) {
            ServerPlayNetworking.send(watcher, payload);
            if (watcher == alsoTell) toldAlso = true;
        }
        if (alsoTell != null && !toldAlso) {
            ServerPlayNetworking.send(alsoTell, payload);
        }
    }

    /** The closest player who can take over a screen's page, or null if there is none. */
    private static ServerPlayer nearestWatcher(ServerLevel level, BlockPos pos, UUID except) {
        ServerPlayer best = null;
        double bestDistance = Double.MAX_VALUE;
        for (ServerPlayer candidate : PlayerLookup.tracking(level, pos)) {
            if (candidate.getUUID().equals(except) || !withinReach(candidate, pos)) continue;
            double distance = candidate.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = candidate;
            }
        }
        return best;
    }

    private static int hostCheckTicks = 0;

    /**
     * Once a second, makes sure every screen's host is still able to host, and hands the page to the
     * nearest player the moment it is not. Waiting for the viewers to notice that the pictures had
     * stopped meant a screen froze for several seconds every time its host left.
     */
    private static void checkHosts(MinecraftServer server) {
        if (HOSTS.isEmpty()) return;
        Iterator<Map.Entry<HostKey, UUID>> it = HOSTS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<HostKey, UUID> entry = it.next();
            HostKey key = entry.getKey();
            ServerLevel level = server.getLevel(key.dimension());
            if (level == null || !level.isLoaded(key.pos())
                    || !(level.getBlockEntity(key.pos()) instanceof ScreenBlockEntity)) {
                it.remove(); // the screen is gone or unloaded; whoever asks next hosts it
                HOST_ACTIVITY.remove(key);
                continue;
            }
            long now = System.currentTimeMillis();
            boolean valid = isValidHost(server, level, key.pos(), entry.getValue());
            // Still here, but sending nothing: its game is stopped, as when the window is minimized.
            boolean silent = valid && now - HOST_ACTIVITY.getOrDefault(key, now) > HOST_SILENCE_MS;
            if (valid && !silent) continue;

            ServerPlayer next = nearestWatcher(level, key.pos(), entry.getValue());
            if (next == null) {
                if (!valid) {
                    it.remove(); // nobody is left to run it
                    HOST_ACTIVITY.remove(key);
                }
                continue; // silent but alone: there is nobody better to give it to
            }
            entry.setValue(next.getUUID());
            HOST_ACTIVITY.put(key, now);
            announce(level, key, next.getUUID(), null);
        }
    }

    private static void registerSharedScreen() {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++hostCheckTicks < 20) return;
            hostCheckTicks = 0;
            checkHosts(server);
        });

        // A client asks to run a page, or who does. The first valid asker becomes the host and
        // keeps the job until it leaves, so the page is not restarted as people come and go.
        ServerPlayNetworking.registerGlobalReceiver(ScreenHostClaimPayload.TYPE, (payload, context) -> {
            ServerPlayer sender = context.player();
            context.server().execute(() -> {
                ServerLevel level = sender.level();
                if (!inReach(sender, level, payload.pos())) return;

                HostKey key = new HostKey(level.dimension(), payload.pos(), payload.side());
                UUID current = HOSTS.get(key);
                if (current == null || !isValidHost(context.server(), level, payload.pos(), current)) {
                    HOSTS.put(key, sender.getUUID());
                    HOST_ACTIVITY.put(key, System.currentTimeMillis());
                    // Everyone watching has to hear about a new host, the asker included.
                    announce(level, key, sender.getUUID(), sender);
                } else {
                    ServerPlayNetworking.send(sender, new ScreenHostPayload(payload.pos(), payload.side(),
                            current.toString()));
                }
            });
        });

        // The host's pictures go to everyone else watching. Anyone but the host is ignored, so a
        // player cannot paint over somebody else's screen.
        ServerPlayNetworking.registerGlobalReceiver(ScreenFramePayload.TYPE, (payload, context) -> {
            ServerPlayer sender = context.player();
            context.server().execute(() -> {
                ServerLevel level = sender.level();
                if (!inReach(sender, level, payload.pos())) return;

                HostKey key = new HostKey(level.dimension(), payload.pos(), payload.side());
                UUID host = HOSTS.get(key);
                if (host == null || !host.equals(sender.getUUID())) return;
                HOST_ACTIVITY.put(key, System.currentTimeMillis());

                for (ServerPlayer viewer : PlayerLookup.tracking(level, payload.pos())) {
                    if (viewer != sender) {
                        ServerPlayNetworking.send(viewer, payload);
                    }
                }
            });
        });
    }

    public static void register() {
        registerSharedScreen();

        ServerPlayNetworking.registerGlobalReceiver(ScreenInputPayload.TYPE, (payload, context) -> {
            ServerPlayer sender = context.player();
            context.server().execute(() -> {
                ServerLevel level = sender.level();
                if (!level.isLoaded(payload.pos())) return;
                if (sender.distanceToSqr(payload.pos().getX() + 0.5, payload.pos().getY() + 0.5,
                        payload.pos().getZ() + 0.5) > MAX_INTERACT_DISTANCE_SQ) return;
                if (!(level.getBlockEntity(payload.pos()) instanceof ScreenBlockEntity)) return;

                // Relay to everyone watching, including the sender: clients apply input only on
                // receipt, so this is what keeps every copy of the page in step.
                for (ServerPlayer viewer : PlayerLookup.tracking(level, payload.pos())) {
                    ServerPlayNetworking.send(viewer, payload);
                }
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(ScreenActionPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            Level level = player.level();
            if (!level.isLoaded(payload.pos())) return;

            context.server().execute(() -> {
                BlockEntity be = level.getBlockEntity(payload.pos());
                if (!(be instanceof ScreenBlockEntity screen)) return;

                BlockSide side = BlockSide.fromInt(payload.sideOrdinal());
                String owner = player.getName().getString();

                switch (payload.action()) {
                    case ScreenActionPayload.ACTION_ADD_SCREEN -> {
                        if (!screen.hasScreen(side)) {
                            int bw = 2, bh = 2;
                            String[] parts = payload.extraData().split(",");
                            if (parts.length == 2) {
                                try {
                                    bw = Math.max(1, Math.min(100, Integer.parseInt(parts[0])));
                                    bh = Math.max(1, Math.min(100, Integer.parseInt(parts[1])));
                                } catch (NumberFormatException e) {}
                            }
                            Vector2i size = new Vector2i(bw, bh);
                            Vector2i res = new Vector2i(bw * 320, bh * 320);
                            screen.addScreen(side, res, size, owner);
                            screen.setChanged();
                            level.sendBlockUpdated(payload.pos(), level.getBlockState(payload.pos()),
                                    level.getBlockState(payload.pos()), 3);
                        }
                    }
                    case ScreenActionPayload.ACTION_REMOVE_SCREEN -> {
                        screen.removeScreen(side);
                    }
                    case ScreenActionPayload.ACTION_SET_URL -> {
                        screen.setScreenURL(side, payload.extraData());
                    }
                    case ScreenActionPayload.ACTION_SET_RESOLUTION -> {
                        String[] parts = payload.extraData().split(",");
                        if (parts.length == 2) {
                            try {
                                int w = Integer.parseInt(parts[0]);
                                int h = Integer.parseInt(parts[1]);
                                screen.setResolution(side, new Vector2i(w, h));
                            } catch (NumberFormatException e) {
                                Log.warning("Invalid resolution data: {}", payload.extraData());
                            }
                        }
                    }
                    case ScreenActionPayload.ACTION_SET_VOLUME -> {
                        try {
                            screen.setVolume(side, Float.parseFloat(payload.extraData()));
                        } catch (NumberFormatException e) {
                            Log.warning("Invalid volume data: {}", payload.extraData());
                        }
                    }
                    case ScreenActionPayload.ACTION_SET_BRIGHTNESS -> {
                        try {
                            screen.setBrightness(side, Float.parseFloat(payload.extraData()));
                        } catch (NumberFormatException e) {
                            Log.warning("Invalid brightness data: {}", payload.extraData());
                        }
                    }
                    case ScreenActionPayload.ACTION_SET_ROTATION -> {
                        try {
                            int rot = Integer.parseInt(payload.extraData());
                            screen.setRotation(side, Rotation.fromInt(rot));
                        } catch (NumberFormatException e) {
                            Log.warning("Invalid rotation data: {}", payload.extraData());
                        }
                    }
                }
            });
        });
    }
}
