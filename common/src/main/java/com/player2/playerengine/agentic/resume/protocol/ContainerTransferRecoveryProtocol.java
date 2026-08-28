package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.util.Objects;
import java.util.Set;

/** Vanilla-compatible bounded inventory/container transfer protocol. */
public final class ContainerTransferRecoveryProtocol implements RecoveryProtocol {
    public static final String ID = "playerengine:container_transfer";

    @Override public String id() { return ID; }
    @Override public int version() { return RecoverySchema.INITIAL_CODEC_VERSION; }
    @Override public Set<Capability> capabilities() {
        return Set.of(Capability.CUSTODY, Capability.TRANSFORM, Capability.LIVE_VERIFIER);
    }
    @Override public ProtocolSemantics semantics() {
        return new ProtocolSemantics(true, true, true, true, "container_transfer_v1");
    }

    public record Descriptor(ResourceSelector selector, long maxUnits, Direction direction) {
        public Descriptor {
            Objects.requireNonNull(selector, "selector").requireBounded();
            RecoverySchema.requireUnits(maxUnits, "transfer maxUnits");
            if (maxUnits == 0L) throw new IllegalArgumentException("transfer bound must be positive");
            Objects.requireNonNull(direction, "direction");
        }
    }

    public enum Direction { OWNER_TO_CONTAINER, CONTAINER_TO_OWNER }
}
