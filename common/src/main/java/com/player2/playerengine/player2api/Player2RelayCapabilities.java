package com.player2.playerengine.player2api;

import com.player2.playerengine.player2api.network.RelayCapabilitiesPacket;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side store of the relay capabilities each connected client announced ({@link RelayCapabilitiesPacket}),
 * keyed by the sending player's UUID. No packet means unknown, which is treated as a legacy client: no decision
 * request is ever relayed to it (fail closed). Cleared on {@code PLAYER_QUIT} and on server stop.
 */
public final class Player2RelayCapabilities {
    private static final long KNOWN_BITS = RelayCapabilitiesPacket.DECISIONS_BOUNDED_SEND_V1;
    private static final Map<UUID, Long> CAPABILITIES = new ConcurrentHashMap<>();

    private Player2RelayCapabilities() {
    }

    /** Records the announcement of {@code playerId}; unknown bits are dropped. A later packet replaces it. */
    public static void accept(@Nullable UUID playerId, RelayCapabilitiesPacket packet) {
        if (playerId == null || packet == null) {
            return;
        }
        CAPABILITIES.put(playerId, packet.bits() & KNOWN_BITS);
    }

    /** True only when this player's client announced {@code DECISIONS_BOUNDED_SEND_V1} in this session. */
    public static boolean supportsBoundedDecisions(@Nullable UUID playerId) {
        if (playerId == null) {
            return false;
        }
        Long bits = CAPABILITIES.get(playerId);
        return bits != null && (bits & RelayCapabilitiesPacket.DECISIONS_BOUNDED_SEND_V1) != 0;
    }

    public static void onPlayerQuit(@Nullable UUID playerId) {
        if (playerId != null) {
            CAPABILITIES.remove(playerId);
        }
    }

    public static void onServerStopped() {
        CAPABILITIES.clear();
    }
}
