package com.player2.playerengine.telemetry;

import com.player2.playerengine.telemetry.bundle.BundleWriterSelfTest;
import com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFilesSelfTest;
import com.player2.playerengine.telemetry.consent.TelemetryConsentStoreSelfTest;
import com.player2.playerengine.telemetry.deletion.DeletionCoordinatorSelfTest;
import com.player2.playerengine.telemetry.deletion.LocalTelemetryWiperSelfTest;
import com.player2.playerengine.telemetry.outbox.OutboxSelfTest;
import com.player2.playerengine.telemetry.upload.UploaderSelfTest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lane D entry point (core runtime: consent, account file, deletion, outbox, uploads): runs every lane-D self-test,
 * prints one line per part, keeps going after an independent failure and fails at the end with every failure
 * listed. Proves P3, P10, P15-P18 and the client half of P4 (with the local stub receiver), plus the ID vectors.
 */
public final class TelemetryCoreSelfTest {
    private TelemetryCoreSelfTest() {
    }

    public static void run() {
        Map<String, Runnable> parts = new LinkedHashMap<>();
        parts.put("ids vs contract/id-vectors.json", TelemetryIdsSelfTest::run);
        parts.put("account file (P18 file part)", TelemetryAccountFilesSelfTest::run);
        parts.put("instance settings, versions, iids", TelemetryConsentStoreSelfTest::run);
        parts.put("outbox bounds and drop order (8.5)", OutboxSelfTest::run);
        parts.put("bundle format, caps, events (7, 10.2)", BundleWriterSelfTest::run);
        parts.put("uploader answers via local receiver (8.3, 8.4)", UploaderSelfTest::run);
        parts.put("telemetry-only wipe (P16)", LocalTelemetryWiperSelfTest::run);
        parts.put("deletion button + crash points (P10, P15)", DeletionCoordinatorSelfTest::run);
        parts.put("runtime: all Off, sessions, recovery (P3, P17, P18)", TelemetryRuntimeSelfTest::run);
        List<String> failures = new ArrayList<>();
        for (Map.Entry<String, Runnable> p : parts.entrySet()) {
            long start = System.nanoTime();
            String result = "PASS";
            try {
                p.getValue().run();
            } catch (Throwable t) {
                result = "FAIL";
                failures.add(p.getKey() + ": " + t);
                t.printStackTrace(System.out);
            }
            TelemetrySelfTestSupport.metric(String.format("core %-50s %s %d ms", p.getKey(), result,
                    (System.nanoTime() - start) / 1_000_000L));
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("lane D self-tests failed (" + failures.size() + "): " + String.join(" | ", failures));
        }
    }
}
