package com.player2.playerengine.player2api.network;

import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Session-only server/client hint store with monotonic packet fencing. */
public final class CommandLocaleHintStore {
    private static final Map<UUID, Hint> HINTS = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> CLIENT_SEQUENCE = new ConcurrentHashMap<>();
    private static final Map<UUID, Hint> CLIENT_SENT_HINTS = new ConcurrentHashMap<>();

    private CommandLocaleHintStore() {}

    public static boolean accept(UUID playerId, CommandLocaleHintPacket packet) {
        if (playerId == null || packet == null || !packet.isSupportedRetrievalLocale()) return false;
        final boolean[] accepted = {false};
        HINTS.compute(playerId, (ignored, previous) -> {
            if (previous != null && packet.sequence() <= previous.sequence()) return previous;
            accepted[0] = true;
            return new Hint(packet.locale(), packet.sequence());
        });
        return accepted[0];
    }

    public static String get(UUID playerId) {
        Hint hint = playerId == null ? null : HINTS.get(playerId);
        return hint == null ? null : hint.locale();
    }

    public static long nextClientSequence(UUID playerId) {
        if (playerId == null) return 0;
        return CLIENT_SEQUENCE.merge(playerId, 1L, Long::sum);
    }

    /** Prepares a packet only when the effective language differs from the last successful send. */
    public static CommandLocaleHintPacket observeClientLanguage(UUID playerId, String locale) {
        if (playerId == null) return null;
        String normalized;
        try {
            String clientToken = SupportedCommandLocales.normalizeClientHintBoundary(locale);
            normalized = SupportedCommandLocales.isSupported(clientToken)
                    ? SupportedCommandLocales.requireLocale(clientToken)
                    : SupportedCommandLocales.EN_US;
        }
        catch (RuntimeException invalid) {
            return null;
        }
        Hint previous = CLIENT_SENT_HINTS.get(playerId);
        if (previous != null && normalized.equals(previous.locale())) return null;
        return new CommandLocaleHintPacket(normalized, nextClientSequence(playerId));
    }

    /** Records a packet only after the client connection accepted it for transmission. */
    public static void recordClientHintSent(UUID playerId, CommandLocaleHintPacket packet) {
        if (playerId == null || packet == null || !packet.isSupportedRetrievalLocale()) return;
        CLIENT_SENT_HINTS.compute(playerId, (ignored, previous) -> previous != null
                && previous.sequence() > packet.sequence() ? previous : new Hint(packet.locale(), packet.sequence()));
    }

    public static void clear(UUID playerId) {
        if (playerId == null) return;
        HINTS.remove(playerId);
        CLIENT_SEQUENCE.remove(playerId);
        CLIENT_SENT_HINTS.remove(playerId);
    }

    public static int size() { return HINTS.size(); }

    private record Hint(String locale, long sequence) {}
}
