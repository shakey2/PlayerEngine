package com.player2.playerengine.telemetry.record;

import com.player2.playerengine.telemetry.consent.TelemetryCategory;

/** Non-blocking session destination. Implementations must keep {@link #offer} bounded and drop on saturation. */
public interface TelemetrySessionSink {
    /** True only while this category is Local or Send. */
    boolean accepts(TelemetryCategory category);

    /** Enqueue a record in O(1); never serialize, write files, or wait here. */
    void offer(TelemetryRecord record);
}
