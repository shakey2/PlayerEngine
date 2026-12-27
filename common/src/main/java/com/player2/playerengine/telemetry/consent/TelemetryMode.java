package com.player2.playerengine.telemetry.consent;

import org.jetbrains.annotations.Nullable;

/**
 * One category's choice (plan section 5.1, revised by telemetry-qa-plan D1): {@link #OFF} records nothing,
 * {@link #SEND} records and includes the category in uploads. The default for every category is {@link #OFF}. The
 * former "Keep on this computer" choice ({@code local}) no longer exists: {@link #fromKey} returns null for it, so
 * a saved {@code local} reads as Off. Frozen with {@code TelemetryClientApi} (API version 3).
 */
public enum TelemetryMode {
    OFF("off"),
    SEND("send");

    private final String key;

    TelemetryMode(String key) {
        this.key = key;
    }

    /** The value used in {@code telemetry_consent.json} and the envelope's {@code categories} object. */
    public String key() {
        return key;
    }

    /** True when this choice records (Send). */
    public boolean records() {
        return this != OFF;
    }

    /** True when this choice is at least {@code required} (Off < Send). */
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
