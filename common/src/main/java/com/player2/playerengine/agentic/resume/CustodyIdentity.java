package com.player2.playerengine.agentic.resume;

import java.util.Objects;

/** Stable identity of one authorized custody instance. */
public record CustodyIdentity(
        String protocolId,
        CustodyContract.Scope scope,
        String identityToken
) implements Comparable<CustodyIdentity> {

    public CustodyIdentity {
        protocolId = RecoverySchema.requireNamespacedId(protocolId, "custodyIdentity.protocolId");
        Objects.requireNonNull(scope, "scope");
        identityToken = RecoverySchema.requireToken(identityToken, "custodyIdentity.identityToken");
    }

    public static CustodyIdentity of(CustodyContract contract, String identityToken) {
        Objects.requireNonNull(contract, "contract");
        return new CustodyIdentity(contract.protocolId(), contract.scope(), identityToken);
    }

    public boolean matches(CustodyContract contract) {
        return protocolId.equals(contract.protocolId()) && scope == contract.scope();
    }

    @Override
    public int compareTo(CustodyIdentity other) {
        int protocol = protocolId.compareTo(other.protocolId);
        if (protocol != 0) return protocol;
        int scopeOrder = scope.compareTo(other.scope);
        if (scopeOrder != 0) return scopeOrder;
        return identityToken.compareTo(other.identityToken);
    }
}
