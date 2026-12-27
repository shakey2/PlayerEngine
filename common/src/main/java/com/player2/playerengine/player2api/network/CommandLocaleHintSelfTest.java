package com.player2.playerengine.player2api.network;

import com.player2.playerengine.retrieval.RetrievalTurnCoordinator;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;
import com.player2.playerengine.retrieval.locale.CommandLocalePolicy;
import com.player2.playerengine.retrieval.locale.ProductionLocaleCatalogLoader;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.UUID;

/** Environment-free hint lifecycle, next-turn, and reconnect checks. */
public final class CommandLocaleHintSelfTest {
    private CommandLocaleHintSelfTest() {}

    public static void runAll() {
        lastSentWatcherNextTurnOnly();
        disconnectClearsSessionOnly();
        unsupportedAndMalformedHintsAreBounded();
        dataStreamCodecRoundTrips();
    }

    public static void lastSentWatcherNextTurnOnly() {
        UUID player = UUID.randomUUID();
        ProductionLocaleCatalogLoader.LoadResult loaded = ProductionLocaleCatalogLoader.load(
                CommandLocaleHintSelfTest.class.getClassLoader());
        CommandLocaleHintPacket first = CommandLocaleHintStore.observeClientLanguage(player, "fr_fr");
        if (first == null || !CommandLocaleHintStore.accept(player, first)
                || !"fr_fr".equals(CommandLocaleHintStore.get(player))) {
            throw new AssertionError("initial client hint was not accepted");
        }
        CommandLocaleHintStore.recordClientHintSent(player, first);
        if (CommandLocaleHintStore.observeClientLanguage(player, "fr_fr") != null) {
            throw new AssertionError("unchanged hint emitted a packet");
        }
        RetrievalTurnCoordinator inFlight = RetrievalTurnCoordinator.begin(
                player, "follow_minecraft", CommandLocaleHintStore.get(player), true, loaded, 0);
        RetrievalTurnSnapshot frozen = inFlight.snapshot();

        CommandLocaleHintPacket unsent = CommandLocaleHintStore.observeClientLanguage(player, "de_de");
        CommandLocaleHintPacket retry = CommandLocaleHintStore.observeClientLanguage(player, "de_de");
        if (unsent == null || retry == null || retry.sequence() <= unsent.sequence()) {
            throw new AssertionError("unsent hint was not retried with a monotonic sequence");
        }
        if (!CommandLocaleHintStore.accept(player, retry)) {
            throw new AssertionError("changed hint was not accepted");
        }
        CommandLocaleHintStore.recordClientHintSent(player, retry);
        if (CommandLocaleHintStore.observeClientLanguage(player, "de_de") != null) {
            throw new AssertionError("successfully sent hint was emitted again");
        }
        CommandLocalePolicy.Resolution next = CommandLocalePolicy.resolve(
                player, "follow_minecraft", CommandLocaleHintStore.get(player), true, loaded, 0);
        if (!frozen.equals(inFlight.snapshot()) || !"fr_fr".equals(frozen.activeRetrievalLocale())
                || !"de_de".equals(next.activeLocale())) {
            throw new AssertionError("language watcher changed an active turn or missed the next turn");
        }
        CommandLocaleHintStore.clear(player);
    }

    public static void disconnectClearsSessionOnly() {
        UUID player = UUID.randomUUID();
        ProductionLocaleCatalogLoader.LoadResult loaded = ProductionLocaleCatalogLoader.load(
                CommandLocaleHintSelfTest.class.getClassLoader());
        CommandLocaleHintPacket packet = new CommandLocaleHintPacket("zh_cn", 9);
        if (!CommandLocaleHintStore.accept(player, packet)) throw new AssertionError("hint setup failed");
        CommandLocaleHintStore.clear(player);
        if (CommandLocaleHintStore.get(player) != null) {
            throw new AssertionError("disconnect did not clear session hint");
        }
        CommandLocalePolicy.Resolution follow = CommandLocalePolicy.resolve(
                player, "follow_minecraft", CommandLocaleHintStore.get(player), true, loaded, 0);
        CommandLocalePolicy.Resolution explicit = CommandLocalePolicy.resolve(
                player, "fr_fr", CommandLocaleHintStore.get(player), true, loaded, 0);
        if (!"en_us".equals(follow.activeLocale()) || !"fr_fr".equals(explicit.activeLocale())) {
            throw new AssertionError("disconnect cleared persisted preference or retained session hint");
        }
    }

    private static void unsupportedAndMalformedHintsAreBounded() {
        UUID player = UUID.randomUUID();
        ProductionLocaleCatalogLoader.LoadResult loaded = ProductionLocaleCatalogLoader.load(
                CommandLocaleHintSelfTest.class.getClassLoader());
        CommandLocaleHintPacket first = CommandLocaleHintStore.observeClientLanguage(player, "fr_fr");
        CommandLocaleHintStore.accept(player, first);
        CommandLocaleHintStore.recordClientHintSent(player, first);
        RetrievalTurnSnapshot frozen = RetrievalTurnCoordinator.begin(
                player, "follow_minecraft", CommandLocaleHintStore.get(player), true, loaded, 0).snapshot();
        CommandLocaleHintPacket unsupported = CommandLocaleHintStore.observeClientLanguage(player, "ja_jp");
        if (unsupported == null || !"en_us".equals(unsupported.locale())
                || !CommandLocaleHintStore.accept(player, unsupported)) {
            throw new AssertionError("unsupported local language was not projected to English");
        }
        CommandLocaleHintStore.recordClientHintSent(player, unsupported);
        CommandLocalePolicy.Resolution next = CommandLocalePolicy.resolve(
                player, "follow_minecraft", CommandLocaleHintStore.get(player), true, loaded, 0);
        if (!"fr_fr".equals(frozen.activeRetrievalLocale()) || !"en_us".equals(next.activeLocale())) {
            throw new AssertionError("unsupported local language mutated an active turn or leaked the prior hint");
        }
        if (CommandLocaleHintStore.accept(player, new CommandLocaleHintPacket("de_de", 1))) {
            throw new AssertionError("stale hint replaced current state");
        }
        try {
            new CommandLocaleHintPacket("ja_jp", unsupported.sequence() + 1);
            throw new AssertionError("unsupported wire hint was accepted");
        } catch (IllegalArgumentException expected) {
            // Hostile or modded wire values remain fail-closed; only trusted local observation projects.
        }
        UUID malformedPlayer = UUID.randomUUID();
        CommandLocaleHintPacket prior = CommandLocaleHintStore.observeClientLanguage(malformedPlayer, "fr_fr");
        CommandLocaleHintStore.accept(malformedPlayer, prior);
        CommandLocaleHintStore.recordClientHintSent(malformedPlayer, prior);
        CommandLocaleHintPacket projected = CommandLocaleHintStore.observeClientLanguage(
                malformedPlayer, "../an-overlong-modded-language-id");
        if (projected != null || !"fr_fr".equals(CommandLocaleHintStore.get(malformedPlayer))) {
            throw new AssertionError("malformed client language changed the last valid session state");
        }
        try {
            new CommandLocaleHintPacket("../fr_fr", 3);
            throw new AssertionError("malformed hint was accepted");
        } catch (IllegalArgumentException expected) {
            // Bounded wire token rejected before policy resolution.
        }
        CommandLocaleHintStore.clear(player);
        CommandLocaleHintStore.clear(malformedPlayer);
    }

    private static void dataStreamCodecRoundTrips() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            new CommandLocaleHintPacket("zh_cn", 9).write(new DataOutputStream(bytes));
            CommandLocaleHintPacket decoded = CommandLocaleHintPacket.read(
                    new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
            if (!decoded.equals(new CommandLocaleHintPacket("zh_cn", 9))) {
                throw new AssertionError("hint codec mismatch");
            }
        } catch (java.io.IOException failure) {
            throw new AssertionError("hint codec failed", failure);
        }
    }
}
