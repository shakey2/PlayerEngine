package com.player2.playerengine.agentic.resume;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Collision-resistant UUID identities used by recovery records. */
public final class RecoveryIds {

    private RecoveryIds() {}

    public static UUID newOperationId() { return UUID.randomUUID(); }
    public static UUID newExecutionId() { return UUID.randomUUID(); }
    public static UUID newCompletionReceiptId() { return UUID.randomUUID(); }
    public static UUID newAttemptId() { return UUID.randomUUID(); }
    public static UUID newClaimId() { return UUID.randomUUID(); }
    public static UUID newReceiptId() { return UUID.randomUUID(); }
    public static UUID newLeaseId() { return UUID.randomUUID(); }

    /**
     * Returns a deterministic RFC-4122 variant UUID with version 8 bits from SHA-256.
     * It is used for stable claim/effect/binding identities inside a semantic contract.
     */
    public static UUID semanticId(String domain, String... components) {
        RecoverySchema.requireNamespacedId(domain, "semanticId.domain");
        Objects.requireNonNull(components, "components");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            putLengthPrefixed(digest, domain);
            for (String component : components) {
                putLengthPrefixed(digest, Objects.requireNonNull(component, "semanticId.component"));
            }
            byte[] bytes = digest.digest();
            bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x80);
            bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            return new UUID(buffer.getLong(), buffer.getLong());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public static UUID require(UUID id, String field) {
        return Objects.requireNonNull(id, field);
    }

    public static void requireDistinct(String field, UUID... ids) {
        Set<UUID> seen = new HashSet<>();
        for (UUID id : ids) {
            if (!seen.add(require(id, field))) {
                throw new IllegalArgumentException(field + " identities must be distinct");
            }
        }
    }

    private static void putLengthPrefixed(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }
}
