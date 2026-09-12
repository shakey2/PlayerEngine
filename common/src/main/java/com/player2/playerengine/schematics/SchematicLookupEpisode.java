package com.player2.playerengine.schematics;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** Bounded, query-free state for one lookup episode with four material searches. */
public final class SchematicLookupEpisode {
    public static final int MAX_QUERY_CODE_POINTS = 512;
    public static final int MAX_QUERY_UTF8_BYTES = 2_048;
    public static final int MAX_TOKENS = 64;
    public static final int MAX_TOKEN_CODE_POINTS = 32;
    public static final int MAX_SEARCHES = 4;
    public static final int MAX_RETRIES = MAX_SEARCHES - 1;
    /** Invalid and non-material automatic turns are bounded separately from material searches. */
    public static final int MAX_TOTAL_ATTEMPTS = 8;

    private static final Set<String> FILLER_TOKENS = Set.of(
            "a", "an", "the", "please", "to", "for", "me", "my", "can", "could", "would",
            "you", "build", "make", "construct");

    public enum Decision {
        SEARCH,
        NON_MATERIAL_REWORD,
        EXHAUSTED,
        INVALID_REQUEST,
        TARGET_CHANGED
    }

    /** The model's exact placement choice; only bounded typed values enter retry feedback. */
    public record BuildTarget(int x, int y, int z, String facing) {
        public BuildTarget {
            facing = Objects.requireNonNull(facing, "facing").toLowerCase(Locale.ROOT);
            if (!Set.of("north", "east", "south", "west").contains(facing)) {
                throw new IllegalArgumentException("invalid cardinal facing");
            }
        }

        public String commandPrefix() {
            return "@build " + x + " " + y + " " + z + " " + facing;
        }
    }

    /** All fields are bounded metadata; no raw or normalized request text is retained. */
    public record Attempt(
            Decision decision,
            String signatureSha256,
            int uniqueTokenCount,
            int searchNumber,
            int retriesUsed,
            int retriesLeft,
            int totalAttemptsUsed,
            int totalAttemptsLeft,
            BuildTarget target) {

        public boolean searchAllowed() {
            return decision == Decision.SEARCH;
        }

        public boolean finalAllowedSearch() {
            return searchAllowed()
                    && (searchNumber == MAX_SEARCHES || totalAttemptsUsed >= MAX_TOTAL_ATTEMPTS);
        }

        public boolean totalAttemptCapReached() {
            return totalAttemptsUsed >= MAX_TOTAL_ATTEMPTS;
        }
    }

    private final Set<String> searchedSignatures = new HashSet<>();
    private int totalAttemptsUsed;
    /** Last bounded result used to privately separate active lookup failures. */
    private Attempt lastAttempt;
    private BuildTarget target;

    public synchronized Attempt begin(String query) {
        return begin(query, null);
    }

    public synchronized Attempt begin(String query, BuildTarget requestedTarget) {
        if (searchedSignatures.size() >= MAX_SEARCHES
                || totalAttemptsUsed >= MAX_TOTAL_ATTEMPTS) {
            return outcome(Decision.EXHAUSTED, null, 0, 0);
        }
        totalAttemptsUsed++;
        if (target == null) target = requestedTarget;
        if (target != null && !target.equals(requestedTarget)) {
            return outcome(totalAttemptsUsed >= MAX_TOTAL_ATTEMPTS
                    ? Decision.EXHAUSTED : Decision.TARGET_CHANGED, null, 0, 0);
        }
        Signature signature = signature(query);
        if (signature == null) {
            return totalAttemptsUsed >= MAX_TOTAL_ATTEMPTS
                    ? outcome(Decision.EXHAUSTED, null, 0, 0)
                    : outcome(Decision.INVALID_REQUEST, null, 0, 0);
        }
        if (signature.uniqueTokenCount == 0 || searchedSignatures.contains(signature.sha256)) {
            return totalAttemptsUsed >= MAX_TOTAL_ATTEMPTS
                    ? outcome(Decision.EXHAUSTED, signature.sha256,
                            signature.uniqueTokenCount, 0)
                    : outcome(Decision.NON_MATERIAL_REWORD,
                            signature.sha256, signature.uniqueTokenCount, 0);
        }
        searchedSignatures.add(signature.sha256);
        return outcome(Decision.SEARCH, signature.sha256, signature.uniqueTokenCount,
                searchedSignatures.size());
    }

    /**
     * Charges one bounded automatic-recovery turn where the model failed to issue {@code @build}.
     * The last material lookup identity and retry counters are preserved because no query was searched.
     */
    public synchronized Attempt recordAutomaticNoCommand() {
        if (!hasPendingEpisode()) {
            throw new IllegalStateException("no pending schematic lookup episode");
        }
        if (exhausted()) {
            return lastAttempt;
        }
        totalAttemptsUsed++;
        if (totalAttemptsUsed >= MAX_TOTAL_ATTEMPTS) {
            return outcome(Decision.EXHAUSTED, null, 0, 0);
        }
        return outcome(lastAttempt.decision(), lastAttempt.signatureSha256(),
                lastAttempt.uniqueTokenCount(), lastAttempt.searchNumber());
    }

    public synchronized void reset() {
        searchedSignatures.clear();
        totalAttemptsUsed = 0;
        lastAttempt = null;
        target = null;
    }

    public synchronized int searchesUsed() {
        return searchedSignatures.size();
    }

    /** True while a material lookup/retry episode has not been explicitly closed. */
    public synchronized boolean hasPendingEpisode() {
        return totalAttemptsUsed > 0;
    }

    public synchronized boolean exhausted() {
        return searchedSignatures.size() >= MAX_SEARCHES
                || totalAttemptsUsed >= MAX_TOTAL_ATTEMPTS;
    }

    public synchronized int totalAttemptsUsed() {
        return totalAttemptsUsed;
    }

    /**
     * Returns a bounded, query-free discriminator for the generic command-failure guard.
     *
     * <p>Material searches use their private normalized signature, so distinct descriptions do not
     * look like the same {@code @build} failure after the public feedback label redacts the
     * request. Non-material repeats retain that same signature and therefore still reach the
     * unchanged two-strike guard. Invalid and exhausted outcomes use fixed decision tokens.
     */
    public synchronized String failureDiscriminator() {
        if (lastAttempt == null || !hasPendingEpisode()) {
            return "";
        }
        return switch (lastAttempt.decision()) {
            case SEARCH, NON_MATERIAL_REWORD -> "query:" + lastAttempt.signatureSha256();
            case INVALID_REQUEST -> "invalid_request";
            case TARGET_CHANGED -> "target_changed";
            case EXHAUSTED -> "exhausted";
        };
    }

    private Attempt outcome(
            Decision decision, String hash, int tokenCount, int searchNumber) {
        int searches = decision == Decision.SEARCH ? searchNumber : searchedSignatures.size();
        int retriesUsed = Math.max(0, searches - 1);
        int retriesLeft = Math.max(0, MAX_RETRIES - retriesUsed);
        int totalAttemptsLeft = Math.max(0, MAX_TOTAL_ATTEMPTS - totalAttemptsUsed);
        Attempt result = new Attempt(decision, hash, tokenCount, searchNumber, retriesUsed,
                retriesLeft, totalAttemptsUsed, totalAttemptsLeft, target);
        lastAttempt = result;
        return result;
    }

    private static Signature signature(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        int codePoints = query.codePointCount(0, query.length());
        byte[] rawBytes = query.getBytes(StandardCharsets.UTF_8);
        if (codePoints > MAX_QUERY_CODE_POINTS || rawBytes.length > MAX_QUERY_UTF8_BYTES) {
            return null;
        }

        String normalized = Normalizer.normalize(query, Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT);
        ArrayList<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int offset = 0; offset < normalized.length();) {
            int codePoint = normalized.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.isLetterOrDigit(codePoint)) {
                current.appendCodePoint(codePoint);
            } else if (!current.isEmpty()) {
                if (!finishToken(tokens, current)) {
                    return null;
                }
            }
        }
        if (!current.isEmpty() && !finishToken(tokens, current)) {
            return null;
        }

        Set<String> unique = new HashSet<>();
        for (String token : tokens) {
            if (!FILLER_TOKENS.contains(token)) {
                unique.add(token);
            }
        }
        List<String> sorted = new ArrayList<>(unique);
        sorted.sort(UNSIGNED_UTF8_ORDER);
        return new Signature(sha256(encode(sorted)), sorted.size());
    }

    private static boolean finishToken(List<String> tokens, StringBuilder current) {
        String token = current.toString();
        current.setLength(0);
        if (token.codePointCount(0, token.length()) > MAX_TOKEN_CODE_POINTS
                || tokens.size() >= MAX_TOKENS) {
            return false;
        }
        tokens.add(token);
        return true;
    }

    private static byte[] encode(List<String> tokens) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(tokens.size()).array());
        for (String token : tokens) {
            byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
            output.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            output.writeBytes(bytes);
        }
        return output.toByteArray();
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(value & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static final Comparator<String> UNSIGNED_UTF8_ORDER = (left, right) -> {
        byte[] leftBytes = left.getBytes(StandardCharsets.UTF_8);
        byte[] rightBytes = right.getBytes(StandardCharsets.UTF_8);
        int shared = Math.min(leftBytes.length, rightBytes.length);
        for (int index = 0; index < shared; index++) {
            int comparison = Integer.compare(Byte.toUnsignedInt(leftBytes[index]),
                    Byte.toUnsignedInt(rightBytes[index]));
            if (comparison != 0) {
                return comparison;
            }
        }
        return Integer.compare(leftBytes.length, rightBytes.length);
    };

    private record Signature(String sha256, int uniqueTokenCount) {
    }
}
