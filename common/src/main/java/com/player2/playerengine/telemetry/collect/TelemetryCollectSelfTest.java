package com.player2.playerengine.telemetry.collect;

/**
 * Lane F's single self-test entry point (frozen interface 10): runs every collect self-test in order, cheap first. The
 * parts are independent, so a failing part does not stop the later ones; at the end it throws {@link AssertionError}
 * listing every failed part (each failure's stack trace is printed when it happens). {@code TelemetrySelfTestSuite}
 * calls {@link #run()} once.
 */
public final class TelemetryCollectSelfTest {

    private TelemetryCollectSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("TelemetryCollectSelfTest: PASS");
    }

    public static void run() {
        java.util.List<String> failures = new java.util.ArrayList<>();
        part("scrubber + redactor + P11 fixture", TelemetryRedactionSelfTest::run, failures);
        part("log selection K1-K4", LogSelectorSelfTest::run, failures);
        part("log spool (head + ring)", LogSpoolSelfTest::run, failures);
        part("log appender (log4j-core spike)", TelemetryLogTapSelfTest::run, failures);
        part("crash reports + reducer + window", CrashReportSelfTest::run, failures);
        part("diagnostics facade", DiagnosticsCollectorSelfTest::run, failures);
        part("huge logs, budgets, interruption (P2)", GameLogLocatorSelfTest::run, failures);
        if (!failures.isEmpty()) {
            throw new AssertionError("collect self-tests failed (" + failures.size() + "): "
                    + String.join(" | ", failures));
        }
    }

    private static void part(String name, Runnable test, java.util.List<String> failures) {
        long start = System.nanoTime();
        try {
            test.run();
            System.out.printf("  [collect] %-44s PASS %7d ms%n", name, (System.nanoTime() - start) / 1_000_000);
        } catch (Throwable t) {
            System.out.printf("  [collect] %-44s FAIL %7d ms%n", name, (System.nanoTime() - start) / 1_000_000);
            t.printStackTrace(System.out);
            String message = String.valueOf(t);
            failures.add(name + ": " + (message.length() > 600 ? message.substring(0, 600) + "..." : message));
        }
    }
}
