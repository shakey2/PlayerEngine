package com.player2.playerengine.enchanting;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Field;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.MinecraftServer;
import sun.misc.Unsafe;

/** Deterministic contract checks for the active-server reload authority. */
public final class EnchantingReloadGenerationSelfTest {
    private EnchantingReloadGenerationSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        EnchantingReloadGeneration.resetForTests();
        Method decorate = EnchantingReloadGeneration.class.getDeclaredMethod(
                "decorateReloadFuture", MinecraftServer.class, CompletableFuture.class);
        assert !Modifier.isPublic(decorate.getModifiers()) : "test seam must remain package-private";
        assert EnchantingReloadGeneration.current(null) == 0L;
        assert !EnchantingReloadGeneration.isActive(null, 1L);

        AtomicInteger invalidations = new AtomicInteger();
        EnchantingReloadGeneration.registerReloadInvalidator(server -> invalidations.incrementAndGet());
        EnchantingReloadGeneration.onReloadSucceeded(null);
        assert invalidations.get() == 0 : "wrong/stopped server cannot invalidate offers";

        MinecraftServer server = detached(MinecraftServer.class);
        EnchantingReloadGeneration.onServerStarted(server);
        long started = EnchantingReloadGeneration.current(server);
        CompletableFuture<Void> normal = CompletableFuture.completedFuture(null);
        CompletableFuture<Void> decoratedNormal = EnchantingReloadGeneration.decorateReloadFuture(server, normal);
        assert decoratedNormal.join() == null;
        assert EnchantingReloadGeneration.current(server) == started + 1L;
        assert invalidations.get() == 1 : "normal decorated reload must invalidate exactly once";

        CompletableFuture<Void> exceptional = new CompletableFuture<>();
        exceptional.completeExceptionally(new IllegalStateException("fixture"));
        CompletableFuture<Void> decoratedExceptional =
                EnchantingReloadGeneration.decorateReloadFuture(server, exceptional);
        assert decoratedExceptional.isCompletedExceptionally();
        assert EnchantingReloadGeneration.current(server) == started + 1L
                : "exceptional reload must not advance the epoch";

        EnchantingReloadGeneration.onServerStopped(server);
        EnchantingReloadGeneration.onReloadSucceeded(server);
        assert EnchantingReloadGeneration.current(server) == 0L;
        CompletableFuture<Void> stopped = EnchantingReloadGeneration.decorateReloadFutureForMixin(
                server, CompletableFuture.completedFuture(null));
        assert stopped.join() == null;
        assert EnchantingReloadGeneration.current(server) == 0L
                : "stopped server must reject reload completion";

        CompletableFuture<Void> incomplete = new CompletableFuture<>();
        assert !incomplete.isDone();
        CompletableFuture<Void> rawExceptional = new CompletableFuture<>();
        rawExceptional.completeExceptionally(new IllegalStateException("fixture"));
        assert rawExceptional.isCompletedExceptionally();
        CompletableFuture<Void> dependent = incomplete.thenRun(() -> { });
        incomplete.complete(null);
        assert dependent.isDone() && !dependent.isCompletedExceptionally();
        EnchantingReloadGeneration.resetForTests();
    }

    private static <T> T detached(Class<T> type) {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            Class<?> allocationType = type == MinecraftServer.class
                    ? net.minecraft.server.dedicated.DedicatedServer.class
                    : type;
            return type.cast(((Unsafe) field.get(null)).allocateInstance(allocationType));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("test identity allocation unavailable", failure);
        }
    }
}
