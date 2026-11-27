package com.player2.playerengine.telemetry.record;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;

/** One bounded, text-free telemetry observation. */
public interface TelemetryRecord {
    TelemetryCategory category();

    /** Member name: {@code ai_calls}, {@code failures}, or {@code summary}. */
    String member();

    /** A fresh JSON value conforming to the frozen member schema. */
    JsonObject toJson();
}
