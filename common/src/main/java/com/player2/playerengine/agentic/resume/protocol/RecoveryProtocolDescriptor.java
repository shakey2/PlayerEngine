package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.util.Objects;
import java.util.Set;

/** Small immutable descriptor used for checkpoint, reconciler, provider, and test protocols. */
public record RecoveryProtocolDescriptor(
        String id,
        int version,
        Set<Capability> capabilities,
        ProtocolSemantics semantics
) implements RecoveryProtocol {
    public RecoveryProtocolDescriptor {
        id = RecoverySchema.requireNamespacedId(id, "protocol.id");
        if (version < 1) throw new IllegalArgumentException("protocol version invalid");
        capabilities = Set.copyOf(Objects.requireNonNull(capabilities, "capabilities"));
        if (capabilities.isEmpty()) throw new IllegalArgumentException("protocol has no capabilities");
        Objects.requireNonNull(semantics, "semantics");
        RecoverySchema.requireToken(semantics.semanticToken(), "protocol semantic token");
    }

    public static RecoveryProtocolDescriptor simple(String id, Capability capability, String semanticToken) {
        return new RecoveryProtocolDescriptor(
                id,
                RecoverySchema.INITIAL_CODEC_VERSION,
                Set.of(capability),
                new ProtocolSemantics(true, true, false, true, semanticToken));
    }
}
