package com.player2.playerengine.agentic.resume.minecraft;

import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Exact, shared release gate for a durably authorized furnace output-lock cleanup. */
public final class MinecraftFurnaceOutputReleaseGuard {

    public enum Status {
        EXACT,
        FOREIGN_MARKER,
        NOT_EXACT
    }

    private MinecraftFurnaceOutputReleaseGuard() {}

    /** Immutable, injectable release observation used by each production adapter and its self-test. */
    public record Attempt<T>(
            boolean ownLockPresent,
            boolean anyMarkerPresent,
            T expectedOutput,
            Supplier<T> liveOutput,
            Consumer<T> restoreOutput,
            BiPredicate<T, T> exactMatcher
    ) {
        public Attempt {
            Objects.requireNonNull(expectedOutput, "expectedOutput");
            Objects.requireNonNull(liveOutput, "liveOutput");
            Objects.requireNonNull(restoreOutput, "restoreOutput");
            Objects.requireNonNull(exactMatcher, "exactMatcher");
        }

        public Status evaluate() {
            return restoreOrVerify(
                    ownLockPresent, anyMarkerPresent, expectedOutput,
                    liveOutput, restoreOutput, exactMatcher);
        }
    }

    /**
     * Restores {@code expectedOutput} only while this operation's lock is still physically present,
     * then requires an exact read-back. If the lock is already absent, only an already-exact prior
     * output may represent a crash after this operation's own restore; every other state fails closed.
     */
    public static <T> Status restoreOrVerify(
            boolean ownLockPresent,
            boolean anyMarkerPresent,
            T expectedOutput,
            Supplier<T> liveOutput,
            Consumer<T> restoreOutput,
            BiPredicate<T, T> exactMatcher
    ) {
        Objects.requireNonNull(expectedOutput, "expectedOutput");
        Objects.requireNonNull(liveOutput, "liveOutput");
        Objects.requireNonNull(restoreOutput, "restoreOutput");
        Objects.requireNonNull(exactMatcher, "exactMatcher");
        if (!ownLockPresent && anyMarkerPresent) return Status.FOREIGN_MARKER;
        if (ownLockPresent) restoreOutput.accept(expectedOutput);
        return exactMatcher.test(liveOutput.get(), expectedOutput)
                ? Status.EXACT : Status.NOT_EXACT;
    }
}
