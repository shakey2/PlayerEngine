package com.player2.playerengine.telemetry.consent;

import org.jetbrains.annotations.Nullable;

/**
 * The telemetry categories a player chooses separately (plan sections 3 and 5.1). Frozen with
 * {@code TelemetryClientApi} (plan section 19 WS1). {@link #JEV_ROUTING} stays hidden in the UI until it can collect
 * anything. Each category is Off or Send ({@link TelemetryMode}); there is no "Keep on this computer" choice
 * (telemetry-qa-plan D1).
 */
public enum TelemetryCategory {
    DIAGNOSTICS("diagnostics"),
    AI_USAGE("ai_usage"),
    LANGUAGE("language"),
    FEATURE_OUTCOMES("feature_outcomes"),
    JEV_ROUTING("jev_routing");

    private final String key;

    TelemetryCategory(String key) {
        this.key = key;
    }

    /** The key used in {@code telemetry_consent.json} and the envelope's {@code categories} object. */
    public String key() {
        return key;
    }

    public static @Nullable TelemetryCategory fromKey(@Nullable String key) {
        if (key == null) {
            return null;
        }
        for (TelemetryCategory c : values()) {
            if (c.key.equals(key)) {
                return c;
            }
        }
        return null;
    }
}
