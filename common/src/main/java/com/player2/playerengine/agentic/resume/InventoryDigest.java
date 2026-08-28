package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

/** Bounded summary of live custody; it contains no raw inventory dump. */
public record InventoryDigest(
        long observationEpoch,
        Freshness freshness,
        String sha256,
        int liveResourceKinds,
        long liveUnits,
        long liveDurabilityUnits
) {

    public InventoryDigest {
        if (observationEpoch < 0L) throw new IllegalArgumentException("digest epoch must be non-negative");
        Objects.requireNonNull(freshness, "freshness");
        sha256 = RecoverySchema.requireSha256(sha256, "inventory digest");
        if (liveResourceKinds < 0 || liveResourceKinds > RecoverySchema.MAX_BINDINGS) {
            throw new IllegalArgumentException("digest resource kind count out of bounds");
        }
        RecoverySchema.requireUnits(liveUnits, "digest live units");
        RecoverySchema.requireUnits(liveDurabilityUnits, "digest durability units");
    }

    public static InventoryDigest fresh(LiveClaimObservation observation) {
        Objects.requireNonNull(observation, "observation");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (LiveClaimObservation.CustodyContext context : observation.custodyContexts()) {
                update(digest, context.identity().protocolId());
                update(digest, context.identity().scope().name());
                update(digest, context.identity().identityToken());
                update(digest, context.state().name());
                update(digest, context.reasonToken());
            }
            int kinds = 0;
            long units = 0L;
            long durability = 0L;
            for (LiveClaimObservation.ObservedStock stock : observation.stock()) {
                if (stock.evidence() != LiveClaimObservation.Evidence.LIVE_OBSERVED) continue;
                kinds++;
                units = RecoverySchema.checkedAdd(units, stock.units(), "digest live units");
                durability = RecoverySchema.checkedAdd(
                        durability, stock.durabilityUnits(), "digest durability units");
                update(digest, stock.custody().protocolId());
                update(digest, stock.custody().scope().name());
                update(digest, stock.custody().identityToken());
                update(digest, stock.resource().registryId());
                update(digest, stock.resource().resourceId());
                for (ComponentFingerprint.Entry entry : stock.resource().componentFingerprint().entries()) {
                    update(digest, entry.componentId());
                    update(digest, entry.valueDigest());
                }
                update(digest, Long.toString(stock.units()));
                update(digest, Long.toString(stock.durabilityUnits()));
            }
            return new InventoryDigest(
                    observation.observationEpoch(), Freshness.FRESH, hex(digest.digest()), kinds, units, durability);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public InventoryDigest stale() {
        return freshness == Freshness.STALE ? this : new InventoryDigest(
                observationEpoch, Freshness.STALE, sha256, liveResourceKinds, liveUnits, liveDurabilityUnits);
    }

    /** Compares bounded custody/content evidence while deliberately ignoring observation epoch. */
    public boolean sameBoundedContent(InventoryDigest other) {
        return other != null
                && freshness == Freshness.FRESH
                && other.freshness == Freshness.FRESH
                && sha256.equals(other.sha256)
                && liveResourceKinds == other.liveResourceKinds
                && liveUnits == other.liveUnits
                && liveDurabilityUnits == other.liveDurabilityUnits;
    }

    public enum Freshness {
        FRESH,
        STALE
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value & 0xff));
        return result.toString();
    }
}
