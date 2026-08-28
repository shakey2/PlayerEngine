package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Quantitative server-derived edge from one source to one consumer demand. */
public record ResourceBinding(
        UUID bindingId,
        SupplySource source,
        String consumerStepId,
        UUID consumerDemandId,
        ResourceSelector compatibleSelector,
        long maxAssignableUnits,
        BindingKind kind
) {
    public ResourceBinding {
        bindingId = RecoveryIds.require(bindingId, "bindingId");
        Objects.requireNonNull(source, "source");
        consumerStepId = RecoverySchema.requireStepId(consumerStepId, "consumerStepId");
        consumerDemandId = RecoveryIds.require(consumerDemandId, "consumerDemandId");
        Objects.requireNonNull(compatibleSelector, "compatibleSelector").requireBounded();
        RecoverySchema.requireUnits(maxAssignableUnits, "maxAssignableUnits");
        Objects.requireNonNull(kind, "kind");
        if (kind == BindingKind.FIXED_CAPACITY && maxAssignableUnits == 0L) {
            throw new IllegalArgumentException("fixed-capacity binding must assign positive capacity");
        }
        if (kind == BindingKind.LIVE_OBSERVED && maxAssignableUnits != 0L) {
            throw new IllegalArgumentException("live-observed binding assigns zero fictional capacity");
        }
        if (kind == BindingKind.REUSABLE_PRESENCE && maxAssignableUnits != 1L) {
            throw new IllegalArgumentException("presence binding capacity must be one");
        }
    }

    public enum BindingKind {
        FIXED_CAPACITY,
        LIVE_OBSERVED,
        INITIAL_OR_EXTERNAL,
        REUSABLE_PRESENCE
    }
}
