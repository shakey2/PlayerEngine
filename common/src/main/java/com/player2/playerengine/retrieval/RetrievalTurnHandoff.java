package com.player2.playerengine.retrieval;

/**
 * Immutable handoff from a published conversation retrieval turn to one model-issued command.
 * The snapshot carries the locale/revision fence; followsMinecraft preserves the source of the
 * locale choice because that provenance is not encoded in the snapshot itself.
 */
public record RetrievalTurnHandoff(RetrievalTurnSnapshot snapshot, boolean followsMinecraft) {
    public RetrievalTurnHandoff {
        if (snapshot == null) throw new IllegalArgumentException("retrieval snapshot required");
    }
}
