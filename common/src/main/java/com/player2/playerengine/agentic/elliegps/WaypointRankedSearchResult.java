package com.player2.playerengine.agentic.elliegps;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Immutable ranked waypoint rows and the bounded search provenance. */
public record WaypointRankedSearchResult(
        List<WaypointRankedHit> hits,
        WaypointSearchStatus status) {
    public WaypointRankedSearchResult {
        Objects.requireNonNull(hits, "hits");
        if (hits.size() > 2) throw new IllegalArgumentException("ranked waypoint result is limited to two hits");
        hits = List.copyOf(new ArrayList<>(hits));
        status = Objects.requireNonNull(status, "status");
    }

    /** Record-only projection used by existing locate/search callers. */
    public List<WaypointRecord> records() {
        return hits.stream().map(WaypointRankedHit::record).toList();
    }
}
