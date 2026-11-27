package com.player2.playerengine.telemetry;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Game side of the ID and time schema (plan section 4): UUID normalisation {@code N(u)}, eligibility, local IDs and
 * times. The keyed IDs ({@code player_id}, {@code ikey}) are made only by the receiver and never here (plan 4.1);
 * {@code TelemetryIdsSelfTest} checks this class against {@code contract/id-vectors.json}.
 */
public final class TelemetryIds {
    private static final Pattern CANONICAL =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final Pattern HEX32 = Pattern.compile("^[0-9a-f]{32}$");
    private static final Pattern UUID4 =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
    private static final Pattern INSTANT =
            Pattern.compile("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z$");
    private static final DateTimeFormatter INSTANT_FORMAT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private TelemetryIds() {
    }

    /**
     * {@code N(u)}: trim ASCII whitespace (space, tab, CR, LF) at both ends, lowercase, insert hyphens into 32 hex
     * characters, then require the canonical form. Other Unicode whitespace is not trimmed (id-vectors note).
     */
    public static @Nullable String normalize(@Nullable String input) {
        if (input == null) {
            return null;
        }
        int start = 0;
        int end = input.length();
        while (start < end && isAsciiSpace(input.charAt(start))) {
            start++;
        }
        while (end > start && isAsciiSpace(input.charAt(end - 1))) {
            end--;
        }
        String s = lowerAscii(input.substring(start, end));
        if (HEX32.matcher(s).matches()) {
            s = s.substring(0, 8) + "-" + s.substring(8, 12) + "-" + s.substring(12, 16) + "-"
                    + s.substring(16, 20) + "-" + s.substring(20);
        }
        return CANONICAL.matcher(s).matches() ? s : null;
    }

    public static @Nullable String normalize(@Nullable UUID uuid) {
        return uuid == null ? null : normalize(uuid.toString());
    }

    /** Eligible: valid and version 4 (0-based index 14 is '4'); offline v3 UUIDs are not eligible (plan 4.4). */
    public static boolean isEligible(@Nullable String normalized) {
        return normalized != null && CANONICAL.matcher(normalized).matches() && normalized.charAt(14) == '4';
    }

    /** A UUIDv4 in the contract's strict form (variant 8-b), as the receiver requires for ids. */
    public static boolean isUuid4(@Nullable String s) {
        return s != null && UUID4.matcher(s).matches();
    }

    /** New random UUIDv4, lowercase ({@code session_id}, {@code bundle_id}, {@code event_id}, ...). */
    public static String newUuid4() {
        return UUID.randomUUID().toString();
    }

    /** First 8 hex of {@code N(u)}; names {@code local/} and {@code export/} entries (plan 8.1). */
    public static String acct8(String normalized) {
        return normalized.substring(0, 8);
    }

    /** UTC ISO-8601 with milliseconds and {@code Z} (plan 4.3). */
    public static String formatInstant(Instant instant) {
        return INSTANT_FORMAT.format(instant.truncatedTo(ChronoUnit.MILLIS));
    }

    /** Parses only the exact contract form; anything else is null. */
    public static @Nullable Instant parseInstant(@Nullable String s) {
        if (s == null || !INSTANT.matcher(s).matches()) {
            return null;
        }
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** {@code instance_check}: first 16 hex of SHA-256 of the canonical game-directory path; never sent. */
    public static String instanceCheck(Path gameDir) {
        Path canonical;
        try {
            canonical = gameDir.toRealPath();
        } catch (IOException | SecurityException e) {
            canonical = gameDir.toAbsolutePath().normalize();
        }
        return sha256Hex(canonical.toString().getBytes(StandardCharsets.UTF_8)).substring(0, 16);
    }

    public static String sha256Hex(byte[] bytes) {
        return HexFormat.of().formatHex(sha256(bytes));
    }

    public static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isAsciiSpace(char c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }

    private static String lowerAscii(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            b.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return b.toString();
    }
}
