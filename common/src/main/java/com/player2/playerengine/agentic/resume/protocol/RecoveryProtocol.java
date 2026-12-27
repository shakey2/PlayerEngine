package com.player2.playerengine.agentic.resume.protocol;

import java.util.Set;

/** A typed semantic capability. Registries are frozen before compilation. */
public interface RecoveryProtocol {
    String id();
    int version();
    Set<Capability> capabilities();
    ProtocolSemantics semantics();

    enum Capability {
        RESOURCE_IDENTITY_CODEC,
        CUSTODY,
        TRANSFORM,
        RESOURCE_EFFECT,
        WORLD_EFFECT,
        LIVE_VERIFIER,
        CHECKPOINT_CODEC,
        RECONCILER,
        RECOVERY_PROVIDER
    }

    record ProtocolSemantics(
            boolean namespaceNeutral,
            boolean liveAuthoritative,
            boolean fixedOutputCapable,
            boolean boundedMutation,
            String semanticToken
    ) {}
}
