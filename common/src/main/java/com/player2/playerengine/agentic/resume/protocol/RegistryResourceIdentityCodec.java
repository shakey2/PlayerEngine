package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.util.Set;

/** Namespace-neutral identity codec for bounded registry keys and component fingerprints. */
public final class RegistryResourceIdentityCodec implements RecoveryProtocol {
    public static final String ID = "playerengine:registry_resource_identity";

    @Override public String id() { return ID; }
    @Override public int version() { return RecoverySchema.INITIAL_CODEC_VERSION; }
    @Override public Set<Capability> capabilities() { return Set.of(Capability.RESOURCE_IDENTITY_CODEC); }
    @Override public ProtocolSemantics semantics() {
        return new ProtocolSemantics(true, true, false, false, "registry_identity_v1");
    }

    public ResourceKey verify(ResourceKey key) {
        key.componentFingerprint();
        return key;
    }
}
