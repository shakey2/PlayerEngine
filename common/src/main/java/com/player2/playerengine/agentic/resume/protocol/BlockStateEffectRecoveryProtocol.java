package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.TypedValue;
import java.util.Objects;
import java.util.Set;

/** Bounded block-state placement/mutation with live before/after verification. */
public final class BlockStateEffectRecoveryProtocol implements RecoveryProtocol {
    public static final String ID = "playerengine:block_state_effect";

    @Override public String id() { return ID; }
    @Override public int version() { return RecoverySchema.INITIAL_CODEC_VERSION; }
    @Override public Set<Capability> capabilities() { return Set.of(Capability.WORLD_EFFECT, Capability.LIVE_VERIFIER); }
    @Override public ProtocolSemantics semantics() {
        return new ProtocolSemantics(true, true, false, true, "block_state_effect_v1");
    }

    public record Descriptor(
            TypedValue.CoordinateValue target,
            String beforeFingerprint,
            String afterFingerprint,
            int maxMutations
    ) {
        public Descriptor {
            Objects.requireNonNull(target, "target");
            beforeFingerprint = RecoverySchema.requireSha256(beforeFingerprint, "beforeFingerprint");
            afterFingerprint = RecoverySchema.requireSha256(afterFingerprint, "afterFingerprint");
            if (maxMutations < 1 || maxMutations > RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION) {
                throw new IllegalArgumentException("maxMutations out of bounds");
            }
        }
    }
}
