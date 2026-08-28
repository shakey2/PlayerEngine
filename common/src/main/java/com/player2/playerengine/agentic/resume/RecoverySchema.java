package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Pattern;

/** Frozen schema versions and encoded bounds for durable recovery. */
public final class RecoverySchema {

    public static final int STORE_LAYOUT_VERSION = 1;
    public static final int LEGACY_TICKET_SCHEMA_VERSION = 1;
    public static final int TICKET_SCHEMA_VERSION = 2;
    public static final int SEMANTIC_CONTRACT_VERSION = 1;
    public static final int INITIAL_CODEC_VERSION = 1;

    public static final int MAX_STEPS = 64;
    public static final int MAX_STEP_ID_CHARS = 64;
    public static final int MAX_NAMESPACED_ID_CHARS = 128;
    public static final int MAX_REASON_TOKEN_CHARS = 64;
    public static final int MAX_TYPED_ARGS_PER_STEP = 16;
    public static final int MAX_CANONICAL_ARGS_BYTES_PER_STEP = 2 * 1024;
    public static final int MAX_CLAIMS = 256;
    public static final int MAX_BINDINGS = 512;
    public static final int MAX_RECEIPTS = 256;
    public static final int MAX_BOUNDARY_RECORDS = 64;
    public static final int MAX_RECOVERY_ACTIONS = 64;
    public static final int MAX_PROGRESS_FINGERPRINTS = 8;
    public static final int MAX_SELECTOR_SPECIES = 8;
    public static final int MAX_SELECTOR_NESTING = 2;
    public static final int MAX_SELECTOR_BYTES = 1024;
    public static final int MAX_COMPONENT_ENTRIES = 16;
    public static final int MAX_COMPONENT_BYTES = 512;
    public static final int MAX_CURRENT_CHECKPOINT_BYTES = 8 * 1024;
    public static final int MAX_BOUNDARY_CHECKPOINT_BYTES = 64 * 1024;
    public static final int MAX_RECEIPT_PAYLOAD_BYTES = 384;
    public static final int MAX_FINGERPRINT_BYTES = 2 * 1024;
    public static final int MAX_FEEDBACK_ARGUMENTS = 4;
    public static final int MAX_FEEDBACK_ARGUMENT_CHARS = 128;
    public static final int MAX_ENCODED_TICKET_BYTES = 256 * 1024;

    /** Additional arithmetic caps freeze every quantity used by the pure solver. */
    public static final long MAX_RESOURCE_UNITS = 1_000_000_000L;
    public static final long MAX_ACTIVE_TICK_BUDGET = 20L * 60L * 60L * 24L * 30L;
    public static final int MAX_RETRY_ATTEMPTS = 64;
    public static final int MAX_WORLD_MUTATIONS_PER_ACTION = 65_536;
    public static final long MAX_BACKOFF_TICKS = 20L * 60L * 60L;

    private static final Pattern STEP_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern NAMESPACED_ID =
            Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final Pattern SHA_256 = Pattern.compile("[0-9a-f]{64}");

    private RecoverySchema() {}

    public static String requireStepId(String value, String field) {
        return requirePattern(value, STEP_ID, MAX_STEP_ID_CHARS, field);
    }

    public static String requireToken(String value, String field) {
        return requirePattern(value, TOKEN, MAX_REASON_TOKEN_CHARS, field);
    }

    public static String requireNamespacedId(String value, String field) {
        String checked = requireAscii(value, 1, MAX_NAMESPACED_ID_CHARS, field);
        if (!NAMESPACED_ID.matcher(checked).matches()) {
            throw new IllegalArgumentException(field + " must be a lowercase namespaced key");
        }
        return checked;
    }

    public static String requireSha256(String value, String field) {
        Objects.requireNonNull(value, field);
        if (!SHA_256.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be a lowercase SHA-256 digest");
        }
        return value;
    }

    public static String requireAscii(String value, int minChars, int maxChars, String field) {
        Objects.requireNonNull(value, field);
        if (value.length() < minChars || value.length() > maxChars) {
            throw new IllegalArgumentException(field + " length out of bounds");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                throw new IllegalArgumentException(field + " contains a non-ASCII or control character");
            }
        }
        return value;
    }

    public static void requireUtf8Bytes(String value, int maxBytes, String field) {
        Objects.requireNonNull(value, field);
        if (value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException(field + " encoded size out of bounds");
        }
    }

    public static long requireUnits(long value, String field) {
        if (value < 0L || value > MAX_RESOURCE_UNITS) {
            throw new IllegalArgumentException(field + " units out of bounds");
        }
        return value;
    }

    public static long checkedAdd(long left, long right, String field) {
        long value = Math.addExact(left, right);
        if (value < 0L || value > MAX_RESOURCE_UNITS) {
            throw new ArithmeticException(field + " exceeds the frozen unit bound");
        }
        return value;
    }

    public static long checkedMultiply(long left, long right, String field) {
        long value = Math.multiplyExact(left, right);
        if (value < 0L || value > MAX_RESOURCE_UNITS) {
            throw new ArithmeticException(field + " exceeds the frozen unit bound");
        }
        return value;
    }

    private static String requirePattern(String value, Pattern pattern, int maxChars, String field) {
        String checked = requireAscii(value, 1, maxChars, field);
        if (!pattern.matcher(checked).matches()) {
            throw new IllegalArgumentException(field + " has invalid characters");
        }
        return checked;
    }
}
