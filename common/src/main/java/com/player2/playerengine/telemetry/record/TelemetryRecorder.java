package com.player2.playerengine.telemetry.record;

import com.player2.playerengine.telemetry.consent.TelemetryCategory;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Process-wide, client-owned gate for collection hooks. It contains no persistence or transport. */
public final class TelemetryRecorder {
    private static final AtomicReference<ArmedSession> ARMED = new AtomicReference<>();

    private TelemetryRecorder() {
    }

    /** Arm collection for one local account and its current session sink. */
    public static void armHost(UUID hostUuid, TelemetrySessionSink sink) {
        if (hostUuid == null || sink == null) {
            disarm();
            return;
        }
        ARMED.set(new ArmedSession(hostUuid, sink));
    }

    /** Stop collection immediately; subsequent hooks see the disarmed state. */
    public static void disarm() {
        ARMED.set(null);
    }

    public static boolean isArmed() {
        return ARMED.get() != null;
    }

    /**
     * Offer one record only when the recorder is armed, the observed subject is the armed host, and the
     * corresponding category is currently Local or Send. Hook failures are intentionally isolated.
     */
    public static void record(UUID subjectPlayerUuid, TelemetryRecord record) {
        final ArmedSession session;
        try {
            session = ARMED.get();
        } catch (Throwable ignored) {
            return;
        }
        if (session == null || subjectPlayerUuid == null || record == null
                || !session.hostUuid.equals(subjectPlayerUuid)) {
            return;
        }
        try {
            TelemetryCategory category = record.category();
            if (category != null && session.sink.accepts(category)) {
                session.sink.offer(record);
            }
        } catch (Throwable ignored) {
            // Telemetry is best-effort and must never alter gameplay/API behavior.
        }
    }

    private record ArmedSession(UUID hostUuid, TelemetrySessionSink sink) {
    }
}
