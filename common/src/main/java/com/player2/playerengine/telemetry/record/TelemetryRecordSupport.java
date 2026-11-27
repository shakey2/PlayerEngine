package com.player2.playerengine.telemetry.record;

import com.google.gson.JsonObject;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicLong;

public final class TelemetryRecordSupport {
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final DateTimeFormatter UTC_MILLIS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    private TelemetryRecordSupport() { }

    public static long nextSequence() {
        return SEQUENCE.getAndIncrement() & Long.MAX_VALUE;
    }

    public static String instant(Instant instant) {
        return UTC_MILLIS.format(instant == null ? Instant.now() : instant);
    }

    public static void addNullable(JsonObject json, String key, Number value) {
        if (value == null) json.add(key, null);
        else json.addProperty(key, value);
    }

    public static void addNullable(JsonObject json, String key, String value) {
        if (value == null) json.add(key, null);
        else json.addProperty(key, value);
    }

    public static String safeToken(String value, int max) {
        if (value == null || value.isEmpty() || value.length() > max) return null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9'
                    || c == '_' || c == '-' || c == '.' || c == ':')) return null;
        }
        return value;
    }
}
