package com.player2.playerengine.telemetry.consent;

import org.jetbrains.annotations.Nullable;

/**
 * One category's choice (plan section 5.1): {@link #OFF} records nothing, {@link #LOCAL} records into files the
 * player can view and export but never uploads, {@link #SEND} records and includes the category in uploads. The
 * default for every category is {@link #OFF}. Frozen with {@code TelemetryClientApi} (plan section 19 WS1).
 */
public enum TelemetryMode {
    OFF("off"),
    LOCAL("local"),
    SEND("send");

    private final String key;

    TelemetryMode(String key) {
        this.key = key;
    }

    /** The value used in {@code telemetry_consent.json} and the envelope's {@code categories} object. */
    public String key() {
        return key;
    }

    /** True when this choice records (Local or Send). */
    public boolean records() {
        return this != OFF;
    }

    /** True when this choice is at least {@code required} (Off < Local < Send). */
    public boolean atLeast(TelemetryMode required) {
        return ordinal() >= required.ordinal();
    }

    public static @Nullable TelemetryMode fromKey(@Nullable String key) {
        if (key == null) {
            return null;
        }
        for (TelemetryMode m : values()) {
            if (m.key.equals(key)) {
                return m;
            }
        }
        return null;
    }
}
