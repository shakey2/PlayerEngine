package com.player2.playerengine.retrieval;

/** Closed authority/source tags emitted by the composed retriever. */
public enum RetrievalEvidenceKind {
    CANONICAL_EXACT,
    CURATED_EXACT,
    CANONICAL_SPARSE,
    CURATED_ALIAS,
    CURATED_GLOSS,
    CURATED_SLOT,
    LEARNED
}
