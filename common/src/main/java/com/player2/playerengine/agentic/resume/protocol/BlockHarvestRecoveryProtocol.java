package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.YieldContract;
import java.util.Objects;
import java.util.Set;

/** Registry/tag-backed harvest using bounded live-target observation, never predicted loot. */
public final class BlockHarvestRecoveryProtocol implements RecoveryProtocol {
    public static final String ID = "playerengine:block_harvest";

    @Override public String id() { return ID; }
    @Override public int version() { return RecoverySchema.INITIAL_CODEC_VERSION; }
    @Override public Set<Capability> capabilities() { return Set.of(Capability.RESOURCE_EFFECT, Capability.LIVE_VERIFIER); }
    @Override public ProtocolSemantics semantics() {
        return new ProtocolSemantics(true, true, false, true, "block_harvest_v1");
    }

    public record Descriptor(
            ResourceSelector blockSelector,
            ResourceSelector observedItemSelector,
            YieldContract.BoundedLiveTarget liveTarget
    ) {
        public Descriptor {
            Objects.requireNonNull(blockSelector, "blockSelector").requireBounded();
            Objects.requireNonNull(observedItemSelector, "observedItemSelector").requireBounded();
            Objects.requireNonNull(liveTarget, "liveTarget");
        }
    }
}
