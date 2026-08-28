package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.YieldContract;
import java.util.Objects;
import java.util.Set;

/** Registry/tag-backed live drop pickup with bounded attempts and mutation count. */
public final class ItemPickupRecoveryProtocol implements RecoveryProtocol {
    public static final String ID = "playerengine:item_pickup";

    @Override public String id() { return ID; }
    @Override public int version() { return RecoverySchema.INITIAL_CODEC_VERSION; }
    @Override public Set<Capability> capabilities() { return Set.of(Capability.RESOURCE_EFFECT, Capability.LIVE_VERIFIER); }
    @Override public ProtocolSemantics semantics() {
        return new ProtocolSemantics(true, true, false, true, "item_pickup_v1");
    }

    public record Descriptor(ResourceSelector selector, YieldContract.BoundedLiveTarget liveTarget) {
        public Descriptor {
            Objects.requireNonNull(selector, "selector").requireBounded();
            Objects.requireNonNull(liveTarget, "liveTarget");
        }
    }
}
