package com.player2.playerengine.enchanting;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;

/**
 * Exact active-server/reload epoch authority.  Lifecycle wiring is registered
 * by the serial PlayerEngine integration owner; this class remains usable in
 * deterministic tests without a loader callback.
 */
public final class EnchantingReloadGeneration {
    private static MinecraftServer activeServer;
    private static long generation;
    private static Consumer<MinecraftServer> reloadInvalidator = ignored -> { };

    private EnchantingReloadGeneration() {
    }

    public static synchronized void onServerStarted(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        if (activeServer != server) {
            activeServer = server;
            generation = 1L;
        } else if (generation == 0L) {
            generation = 1L;
        }
    }

    public static synchronized void onServerStopped(MinecraftServer server) {
        if (activeServer == server) {
            activeServer = null;
            generation = 0L;
        }
    }

    public static synchronized void registerReloadInvalidator(Consumer<MinecraftServer> invalidator) {
        reloadInvalidator = Objects.requireNonNull(invalidator, "invalidator");
    }

    public static synchronized long current(MinecraftServer server) {
        return activeServer == server ? generation : 0L;
    }

    public static synchronized boolean isActive(MinecraftServer server, long expectedGeneration) {
        return server != null && activeServer == server && generation > 0L && generation == expectedGeneration;
    }

    public static void onReloadSucceeded(MinecraftServer server) {
        Consumer<MinecraftServer> invalidator;
        synchronized (EnchantingReloadGeneration.class) {
            if (activeServer != server || generation <= 0L || generation == Long.MAX_VALUE) {
                return;
            }
            generation++;
            invalidator = reloadInvalidator;
        }
        try {
            invalidator.accept(server);
        } catch (RuntimeException ignored) {
            // The epoch increment remains authoritative even if a stale-offer cleanup hook fails.
        }
    }

    /**
     * Package-private by contract: tests and the mixin decorate the original
     * future, so a later listener failure leaves this dependent future failed
     * and never advances the epoch.
     */
    static CompletableFuture<Void> decorateReloadFuture(
            MinecraftServer server,
            CompletableFuture<Void> original) {
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(original, "original");
        return original.thenRun(() -> onReloadSucceeded(server));
    }

    /** Public only for the package-isolated Mixin injection seam. */
    public static CompletableFuture<Void> decorateReloadFutureForMixin(
            MinecraftServer server,
            CompletableFuture<Void> original) {
        return decorateReloadFuture(server, original);
    }

    static synchronized MinecraftServer activeServerForTests() {
        return activeServer;
    }

    static synchronized void resetForTests() {
        activeServer = null;
        generation = 0L;
        reloadInvalidator = ignored -> { };
    }
}
