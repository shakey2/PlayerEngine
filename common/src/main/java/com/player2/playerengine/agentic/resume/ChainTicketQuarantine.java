package com.player2.playerengine.agentic.resume;

import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;

/** Inspection-only result for one ticket file moved out of the executable store. */
public record ChainTicketQuarantine(
        UUID operationId,
        Path source,
        Path target,
        String reasonToken,
        long quarantinedEpochMs
) {
    public ChainTicketQuarantine {
        Objects.requireNonNull(operationId, "operationId");
        source = Objects.requireNonNull(source, "source").toAbsolutePath().normalize();
        target = Objects.requireNonNull(target, "target").toAbsolutePath().normalize();
        reasonToken = RecoverySchema.requireToken(reasonToken, "quarantine reasonToken");
        if (quarantinedEpochMs <= 0L) throw new IllegalArgumentException("invalid quarantine epoch");
    }
}
