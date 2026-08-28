package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/** Stable historical evidence. Receipts never override live observation. */
public record ResourceReceipt(
        UUID receiptId,
        UUID attemptId,
        String stepId,
        long sequence,
        ReceiptPayload payload
) {
    public ResourceReceipt {
        receiptId = RecoveryIds.require(receiptId, "receiptId");
        attemptId = RecoveryIds.require(attemptId, "attemptId");
        stepId = RecoverySchema.requireStepId(stepId, "stepId");
        if (sequence < 0L) throw new IllegalArgumentException("receipt sequence must be non-negative");
        Objects.requireNonNull(payload, "payload");
        if (payload.encodedSizeBytes() > RecoverySchema.MAX_RECEIPT_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("receipt payload encoded size out of bounds");
        }
    }

    public sealed interface ReceiptPayload permits ResourceDelta, Transfer, WorldMutation, PresenceObserved {
        int encodedSizeBytes();
    }

    public record ResourceDelta(
            UUID contractMemberId,
            ResourceKey resource,
            long units,
            DeltaKind kind,
            CustodyContract custody
    ) implements ReceiptPayload {
        public ResourceDelta {
            contractMemberId = RecoveryIds.require(contractMemberId, "contractMemberId");
            Objects.requireNonNull(resource, "resource");
            RecoverySchema.requireUnits(units, "receipt units");
            if (units == 0L) throw new IllegalArgumentException("receipt units must be positive");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(custody, "custody");
        }
        @Override public int encodedSizeBytes() { return 96 + resourceSize(resource) + custody.protocolId().length(); }
    }

    public record Transfer(
            UUID demandId,
            ResourceKey resource,
            long units,
            String fromCustodyProtocolId,
            String toCustodyProtocolId
    ) implements ReceiptPayload {
        public Transfer {
            demandId = RecoveryIds.require(demandId, "demandId");
            Objects.requireNonNull(resource, "resource");
            RecoverySchema.requireUnits(units, "transfer units");
            if (units == 0L) throw new IllegalArgumentException("transfer units must be positive");
            fromCustodyProtocolId = RecoverySchema.requireNamespacedId(
                    fromCustodyProtocolId, "fromCustodyProtocolId");
            toCustodyProtocolId = RecoverySchema.requireNamespacedId(
                    toCustodyProtocolId, "toCustodyProtocolId");
        }
        @Override public int encodedSizeBytes() {
            return 80 + resourceSize(resource) + fromCustodyProtocolId.length() + toCustodyProtocolId.length();
        }
    }

    public record WorldMutation(
            UUID worldEffectId,
            TypedValue.CoordinateValue target,
            String beforeFingerprint,
            String afterFingerprint
    ) implements ReceiptPayload {
        public WorldMutation {
            worldEffectId = RecoveryIds.require(worldEffectId, "worldEffectId");
            Objects.requireNonNull(target, "target");
            beforeFingerprint = RecoverySchema.requireSha256(beforeFingerprint, "beforeFingerprint");
            afterFingerprint = RecoverySchema.requireSha256(afterFingerprint, "afterFingerprint");
        }
        @Override public int encodedSizeBytes() { return 176 + target.dimensionId().length(); }
    }

    public record PresenceObserved(
            UUID demandId,
            ResourceKey resource,
            CustodyContract custody
    ) implements ReceiptPayload {
        public PresenceObserved {
            demandId = RecoveryIds.require(demandId, "demandId");
            Objects.requireNonNull(resource, "resource");
            Objects.requireNonNull(custody, "custody");
        }
        @Override public int encodedSizeBytes() { return 72 + resourceSize(resource) + custody.protocolId().length(); }
    }

    public enum DeltaKind { DEBIT, CREDIT }

    private static int resourceSize(ResourceKey key) {
        int size = key.registryId().getBytes(StandardCharsets.UTF_8).length
                + key.resourceId().getBytes(StandardCharsets.UTF_8).length;
        for (ComponentFingerprint.Entry entry : key.componentFingerprint().entries()) {
            size += entry.componentId().length() + entry.valueDigest().length();
        }
        return size;
    }
}
