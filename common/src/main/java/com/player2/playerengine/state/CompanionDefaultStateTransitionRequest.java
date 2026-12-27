package com.player2.playerengine.state;

import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;

/** Serialized transition request. Empty expectedRevision is an explicit unconditional operation. */
public record CompanionDefaultStateTransitionRequest(
        UUID ownerUuid,
        CompanionCharacterId characterId,
        CompanionDefaultState desiredState,
        OptionalLong expectedRevision,
        String sourceToken,
        UUID actionId) {

    public CompanionDefaultStateTransitionRequest {
        ownerUuid = Objects.requireNonNull(ownerUuid, "ownerUuid");
        characterId = Objects.requireNonNull(characterId, "characterId");
        desiredState = Objects.requireNonNull(desiredState, "desiredState");
        expectedRevision = expectedRevision == null ? OptionalLong.empty() : expectedRevision;
        if (expectedRevision.isPresent() && expectedRevision.getAsLong() < 0L) {
            throw new IllegalArgumentException("negative expectedRevision");
        }
        sourceToken = requireToken(sourceToken);
        actionId = Objects.requireNonNull(actionId, "actionId");
    }

    private static String requireToken(String token) {
        Objects.requireNonNull(token, "sourceToken");
        if (token.isBlank() || token.length() > 48 || !token.matches("[A-Za-z0-9_.-]+")) {
            throw new IllegalArgumentException("invalid sourceToken");
        }
        return token;
    }
}
