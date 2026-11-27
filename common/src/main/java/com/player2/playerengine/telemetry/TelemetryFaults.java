package com.player2.playerengine.telemetry;

import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/**
 * Fault-injection seam for the telemetry self-tests (plan 18, ZAR-641 acceptance): a self-test can make a write or a
 * delete of a chosen telemetry path fail, or slow a write down, to prove that every failed side effect leaves durable,
 * recoverable ownership. Production never installs a plan, so every check is a single volatile read returning false.
 * Only the telemetry file owners consult it ({@code Outbox}, {@code LocalTelemetryWiper}, {@code TelemetryConsentStore}),
 * and the two locators before each read of a game log or crash report ({@code GameLogLocator}, {@code
 * CrashReportLocator}, {@code CrashReportReducer}): a self-test can see which files were read, or fail a read part-way.
 */
public final class TelemetryFaults {
    /** What to break. Default methods break nothing. */
    public interface Plan {
        default boolean failWrite(Path target) {
            return false;
        }

        default boolean failDelete(Path target) {
            return false;
        }

        /** Called before each write (a self-test may sleep here to simulate slow IO). */
        default void beforeWrite(Path target) {
        }

        /** True when the next read of {@code source} must fail (an I/O error part-way through the file). */
        default boolean failRead(Path source) {
            return false;
        }

        /** Called before each read of a game log or crash report (a self-test may record which files were read). */
        default void beforeRead(Path source) {
        }
    }

    private static volatile @Nullable Plan plan;

    private TelemetryFaults() {
    }

    public static void installForSelfTest(Plan p) {
        plan = p;
    }

    public static void clearForSelfTest() {
        plan = null;
    }

    /** True when the write of {@code target} must fail now. */
    public static boolean writeFails(Path target) {
        Plan p = plan;
        if (p == null) {
            return false;
        }
        p.beforeWrite(target);
        return p.failWrite(target);
    }

    /** True when the delete of {@code target} must fail now (the file stays). */
    public static boolean deleteFails(Path target) {
        Plan p = plan;
        return p != null && p.failDelete(target);
    }

    /** True when this read of {@code source} (a game log or crash report) must fail now. */
    public static boolean readFails(Path source) {
        Plan p = plan;
        if (p == null) {
            return false;
        }
        p.beforeRead(source);
        return p.failRead(source);
    }
}
