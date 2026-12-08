package net.montoyo.wd.network;

import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * One piece of a picture of a screen's page.
 *
 * <p>The host cuts each JPEG into pieces because a serverbound payload may not exceed 32 KiB,
 * and sends them in order; the server relays them, in order, to everyone else watching.
 * {@code frameId} says which picture the piece belongs to, {@code index} where it goes, and
 * {@code count} how many make up the picture. The picture carries its own size, so none is sent.
 */
public record ScreenFramePayload(BlockPos pos, int side, int frameId, int index, int count, byte[] data)
        implements CustomPacketPayload {

    public static final CustomPacketPayload.Type<ScreenFramePayload> TYPE =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("webdisplays", "screen_frame"));

    public static final StreamCodec<RegistryFriendlyByteBuf, ScreenFramePayload> CODEC =
            StreamCodec.composite(
                    BlockPos.STREAM_CODEC, ScreenFramePayload::pos,
                    ByteBufCodecs.VAR_INT, ScreenFramePayload::side,
                    ByteBufCodecs.VAR_INT, ScreenFramePayload::frameId,
                    ByteBufCodecs.VAR_INT, ScreenFramePayload::index,
                    ByteBufCodecs.VAR_INT, ScreenFramePayload::count,
                    ByteBufCodecs.BYTE_ARRAY, ScreenFramePayload::data,
                    ScreenFramePayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
