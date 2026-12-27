package com.player2.playerengine.agentic.elliegps;

import java.util.Objects;

/** Immutable ranked evidence row backed by an authoritative waypoint copy. */
public final class WaypointRankedHit {
    private final WaypointRecord record;
    private final double score;
    private final int bm25Rank;
    private final int minHashRank;

    public WaypointRankedHit(WaypointRecord record, double score, int bm25Rank, int minHashRank) {
        this.record = Objects.requireNonNull(record, "record").copy();
        if (!Double.isFinite(score) || score < 0.0) {
            throw new IllegalArgumentException("ranked score must be finite and non-negative");
        }
        if (bm25Rank < 1 && bm25Rank != Integer.MAX_VALUE) {
            throw new IllegalArgumentException("BM25 rank must be one-indexed or absent");
        }
        if (minHashRank < 1 && minHashRank != Integer.MAX_VALUE) {
            throw new IllegalArgumentException("MinHash rank must be one-indexed or absent");
        }
        this.score = score;
        this.bm25Rank = bm25Rank;
        this.minHashRank = minHashRank;
    }

    public WaypointRecord record() { return record.copy(); }
    public double score() { return score; }
    public int bm25Rank() { return bm25Rank; }
    public int minHashRank() { return minHashRank; }
}
