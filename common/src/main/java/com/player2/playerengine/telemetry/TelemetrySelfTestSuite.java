package com.player2.playerengine.telemetry;

import com.player2.playerengine.telemetry.collect.TelemetryCollectSelfTest;
import com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport;
import com.player2.playerengine.telemetry.record.TelemetryRecordSelfTest;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs every telemetry self-test and prints one pass/fail table (plan sections 1.2 and 20). The entries are independent
 * (each cleans up its own state), so a failing entry does not stop the later ones: every failure is reported, and the
 * suite then fails. The {@code telemetrySelfTest} Gradle task of {@code common} runs {@link #main}, and {@code check}
 * depends on it.
 *
 * <p>To add a self-test: write a class with a public static {@code run()} that throws on failure, and add ONE line to
 * {@link #registerAll}. Keep the order cheap-first. The tests find their fixtures through the class loader (the task
 * puts {@code src/test/resources} on the classpath).
 */
public final class TelemetrySelfTestSuite {

    private record Entry(String name, Runnable run) {
    }

    private static final List<Entry> ENTRIES = new ArrayList<>();

    private TelemetrySelfTestSuite() {
    }

    private static void register(String name, Runnable run) {
        ENTRIES.add(new Entry(name, run));
    }

    /** One line per self-test; later workstreams append theirs here. */
    private static void registerAll() {
        register("record: recording API + hooks (P1)", TelemetryRecordSelfTest::run);
        // Lane F (log and crash extraction, scrubbing, the diagnostics facade): one entry point, prints one line per part.
        register("collect: log + crash extraction, scrubbing, facade (F)", TelemetryCollectSelfTest::run);
        // Lane D (core runtime: consent, account file, deletion, outbox, uploads): one entry point, one line per part.
        register("core: consent, account file, deletion, outbox, uploads (D)", TelemetryCoreSelfTest::run);
        // ZAR-651: the ZAR-641 runtime review findings T01-T16 and the ZAR-643 transport/probe/LAN items.
        register("revision: ZAR-641 T01-T16 + ZAR-643 fixes", TelemetryRevisionSelfTest::run);
        // ZAR-666: the ZAR-656 re-review findings R1-R8 and R11 (fault injection on the production paths); ZAR-671: the
        // ZAR-669 round-2 findings S1-S5 in the same parts and their own; ZAR-674: the ZAR-673 findings T1-T2; ZAR-682:
        // the ZAR-676 finding R4-T1.
        register("revision 2: R1-R8+R11, S1-S5, T1-T2, R4-T1", TelemetryRevision2SelfTest::run);
    }

    public static void main(String[] args) {
        registerAll();
        List<String[]> rows = new ArrayList<>();
        List<Throwable> failures = new ArrayList<>();
        for (Entry e : ENTRIES) {
            long start = System.nanoTime();
            String result = "PASS";
            try {
                e.run().run();
            } catch (Throwable t) {
                result = "FAIL";
                failures.add(t);
            }
            rows.add(new String[] {e.name(), result, (System.nanoTime() - start) / 1_000_000 + " ms"});
        }
        System.out.println();
        System.out.println("TelemetrySelfTestSuite");
        System.out.println("----------------------------------------------------------------------------");
        for (String[] r : rows) {
            System.out.printf("%-58s %-5s %10s%n", r[0], r[1], r[2]);
        }
        System.out.println("----------------------------------------------------------------------------");
        List<String> metrics = TelemetrySelfTestSupport.metrics();
        if (!metrics.isEmpty()) {
            System.out.println("Measurements:");
            for (String m : metrics) {
                System.out.println("  " + m);
            }
        }
        if (!failures.isEmpty()) {
            System.out.println("TelemetrySelfTestSuite: FAIL (" + failures.size() + " of " + ENTRIES.size() + ")");
            for (Throwable failure : failures) {
                failure.printStackTrace(System.out);
            }
            System.exit(1);
        }
        System.out.println("TelemetrySelfTestSuite: PASS (" + rows.size() + " of " + ENTRIES.size() + ")");
    }
}
