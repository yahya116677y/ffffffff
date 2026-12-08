package net.montoyo.wd.network;

import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * A client asking to run the page of a screen, or just asking who does.
 *
 * <p>The server answers with a {@link ScreenHostPayload}: the sender if nobody valid hosts the
 * screen yet, otherwise whoever already does.
 */
public record ScreenHostClaimPayload(BlockPos pos, int side) implements CustomPacketPayload {

    public static final CustomPacketPayload.Type<ScreenHostClaimPayload> TYPE =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("webdisplays", "screen_host_claim"));

    public static final StreamCodec<RegistryFriendlyByteBuf, ScreenHostClaimPayload> CODEC =
            StreamCodec.composite(
                    BlockPos.STREAM_CODEC, ScreenHostClaimPayload::pos,
                    ByteBufCodecs.VAR_INT, ScreenHostClaimPayload::side,
                    ScreenHostClaimPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
