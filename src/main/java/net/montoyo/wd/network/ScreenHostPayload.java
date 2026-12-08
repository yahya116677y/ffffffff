package net.montoyo.wd.network;

import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.UUID;

/**
 * Who runs the page of a screen. An empty {@code host} means nobody does.
 *
 * <p>The id travels as text, which is a little wasteful and entirely unimportant: this is sent a
 * handful of times per screen, not per frame.
 */
public record ScreenHostPayload(BlockPos pos, int side, String host) implements CustomPacketPayload {

    public static final CustomPacketPayload.Type<ScreenHostPayload> TYPE =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("webdisplays", "screen_host"));

    public static final StreamCodec<RegistryFriendlyByteBuf, ScreenHostPayload> CODEC =
            StreamCodec.composite(
                    BlockPos.STREAM_CODEC, ScreenHostPayload::pos,
                    ByteBufCodecs.VAR_INT, ScreenHostPayload::side,
                    ByteBufCodecs.STRING_UTF8, ScreenHostPayload::host,
                    ScreenHostPayload::new);

    /** The host, or null if there is none or the id is unreadable. */
    public UUID hostId() {
        if (host == null || host.isEmpty()) return null;
        try {
            return UUID.fromString(host);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
