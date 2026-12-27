package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.util.Objects;
import java.util.Set;

/** Vanilla-compatible owner inventory presence/debit/credit semantics. */
public final class InventoryCustodyRecoveryProtocol implements RecoveryProtocol {
    public static final String ID = "playerengine:inventory_custody";

    @Override public String id() { return ID; }
    @Override public int version() { return RecoverySchema.INITIAL_CODEC_VERSION; }
    @Override public Set<Capability> capabilities() { return Set.of(Capability.CUSTODY, Capability.LIVE_VERIFIER); }
    @Override public ProtocolSemantics semantics() {
        return new ProtocolSemantics(true, true, false, true, "inventory_custody_v1");
    }

    public record Descriptor(ResourceSelector selector, CustodyContract.Ownership ownership) {
        public Descriptor {
            Objects.requireNonNull(selector, "selector").requireBounded();
            Objects.requireNonNull(ownership, "ownership");
        }
    }
}
