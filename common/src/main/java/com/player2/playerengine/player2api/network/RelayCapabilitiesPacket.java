package com.player2.playerengine.player2api.network;

import net.minecraft.network.FriendlyByteBuf;

/**
 * C2S {@code playerengine:relay_capabilities}: what this client's Player2 relay supports. Payload
 * {@code varInt version (= 1)}, {@code varLong bits}; at most {@link #MAX_PAYLOAD_BYTES} bytes. Unknown bits are
 * kept on the wire and ignored by the server. Works on {@link FriendlyByteBuf} only, so the file is identical on
 * 1.20.1 and 1.21.1.
 */
public record RelayCapabilitiesPacket(int version, long bits) {
    public static final int VERSION = 1;
    public static final int MAX_PAYLOAD_BYTES = 16;
    /** Bit 0: the client runs relayed command-decision requests with the bounded send and carried window. */
    public static final long DECISIONS_BOUNDED_SEND_V1 = 1L;

    public RelayCapabilitiesPacket {
        if (version < 1) {
            throw new IllegalArgumentException("relay capabilities version must be positive");
        }
    }

    /** What this build announces. */
    public static RelayCapabilitiesPacket current() {
        return new RelayCapabilitiesPacket(VERSION, DECISIONS_BOUNDED_SEND_V1);
    }

    public void write(FriendlyByteBuf output) {
        if (output == null) throw new IllegalArgumentException("packet output required");
        output.writeVarInt(version);
        output.writeVarLong(bits);
    }

    /** Bounded read; a later version is read the same way (append-only), the rest is ignored. */
    public static RelayCapabilitiesPacket read(FriendlyByteBuf input) {
        if (input == null) throw new IllegalArgumentException("packet input required");
        if (input.readableBytes() > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("relay capabilities payload exceeds bound");
        }
        int version = input.readVarInt();
        long bits = input.readVarLong();
        return new RelayCapabilitiesPacket(version, bits);
    }
}
