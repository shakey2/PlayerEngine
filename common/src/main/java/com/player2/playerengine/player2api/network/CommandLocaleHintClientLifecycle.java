package com.player2.playerengine.player2api.network;

import java.util.UUID;

/** Client-side watcher seam: emits at most one hint packet per effective language change. */
public final class CommandLocaleHintClientLifecycle {
    private CommandLocaleHintClientLifecycle() {}

    public static CommandLocaleHintPacket onMinecraftLanguageChanged(UUID playerId, String languageCode) {
        return CommandLocaleHintStore.observeClientLanguage(playerId, languageCode);
    }

    public static void onHintSent(UUID playerId, CommandLocaleHintPacket packet) {
        CommandLocaleHintStore.recordClientHintSent(playerId, packet);
    }

    public static void onDisconnect(UUID playerId) { CommandLocaleHintStore.clear(playerId); }
}
