package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Thread-safe, unpredictable, 60-second, one-use prepare/confirm nonce store. */
public final class RecoveryCommandNonceStore {
    public static final long NONCE_TTL_MILLIS = 60_000L;
    private static final int NONCE_BYTES = 32;
    private static final int MAX_PENDING_NONCES = 256;

    private final SecureRandom random;
    private final Map<NonceKey, PendingNonce> pending = new HashMap<>();

    public RecoveryCommandNonceStore() {
        this(new SecureRandom());
    }

    RecoveryCommandNonceStore(SecureRandom random) {
        this.random = Objects.requireNonNull(random, "random");
    }

    public synchronized IssuedNonce issue(
            NoncePurpose purpose,
            UUID actorId,
            UUID targetId,
            String contextToken,
            long nowEpochMs,
            PreparedAction preparedAction
    ) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(targetId, "targetId");
        contextToken = RecoverySchema.requireToken(contextToken, "nonce context");
        Objects.requireNonNull(preparedAction, "preparedAction");
        purgeExpired(nowEpochMs);
        if (pending.size() >= MAX_PENDING_NONCES) {
            throw new IllegalStateException("recovery command nonce capacity reached");
        }
        byte[] bytes = new byte[NONCE_BYTES];
        random.nextBytes(bytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        NonceKey key = new NonceKey(purpose, actorId, targetId, contextToken);
        pending.put(key, new PendingNonce(sha256(nonce), Math.addExact(nowEpochMs, NONCE_TTL_MILLIS), preparedAction));
        return new IssuedNonce(nonce, NONCE_TTL_MILLIS / 1000L);
    }

    /** Removes the matching entry before returning it, including expired/mismatched attempts. */
    public synchronized Optional<PreparedAction> consume(
            NoncePurpose purpose,
            UUID actorId,
            UUID targetId,
            String contextToken,
            String nonce,
            long nowEpochMs
    ) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(targetId, "targetId");
        contextToken = RecoverySchema.requireToken(contextToken, "nonce context");
        if (nonce == null || nonce.length() != 43) return Optional.empty();
        NonceKey key = new NonceKey(purpose, actorId, targetId, contextToken);
        PendingNonce value = pending.remove(key);
        if (value == null || nowEpochMs >= value.expiresAtEpochMs()) return Optional.empty();
        byte[] actual;
        try {
            actual = sha256(nonce);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(value.nonceDigest(), actual)) return Optional.empty();
        return Optional.of(value.preparedAction());
    }

    public synchronized int pendingCount(long nowEpochMs) {
        purgeExpired(nowEpochMs);
        return pending.size();
    }

    private void purgeExpired(long nowEpochMs) {
        Iterator<Map.Entry<NonceKey, PendingNonce>> iterator = pending.entrySet().iterator();
        while (iterator.hasNext()) {
            if (nowEpochMs >= iterator.next().getValue().expiresAtEpochMs()) iterator.remove();
        }
    }

    private static byte[] sha256(String value) {
        RecoverySchema.requireAscii(value, 43, 43, "nonce");
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public enum NoncePurpose { ADOPTION, PILOT }

    public sealed interface PreparedAction permits PreparedAdoption, PreparedPilot {}

    public record PreparedAdoption(
            UUID originalOperationId,
            UUID ownerUuid,
            long preparedRevision,
            long authorizedDeadlineEpochMs
    ) implements PreparedAction {
        public PreparedAdoption {
            Objects.requireNonNull(originalOperationId, "originalOperationId");
            Objects.requireNonNull(ownerUuid, "ownerUuid");
            if (preparedRevision < 0L || authorizedDeadlineEpochMs <= 0L) {
                throw new IllegalArgumentException("invalid prepared adoption bounds");
            }
        }
    }

    public record PreparedPilot(
            RecoveryPilotFixtures.PilotFixture fixture,
            long preparedRevision
    ) implements PreparedAction {
        public PreparedPilot {
            Objects.requireNonNull(fixture, "fixture");
            if (preparedRevision < 0L) throw new IllegalArgumentException("invalid pilot revision");
        }
    }

    public record IssuedNonce(String value, long expiresInSeconds) {
        public IssuedNonce {
            value = RecoverySchema.requireAscii(value, 43, 43, "nonce");
            if (expiresInSeconds != 60L) throw new IllegalArgumentException("nonce TTL must remain 60 seconds");
        }
    }

    private record NonceKey(NoncePurpose purpose, UUID actorId, UUID targetId, String contextToken) {}
    private record PendingNonce(byte[] nonceDigest, long expiresAtEpochMs, PreparedAction preparedAction) {
        private PendingNonce {
            nonceDigest = nonceDigest.clone();
        }
        @Override public byte[] nonceDigest() { return nonceDigest.clone(); }
    }
}
