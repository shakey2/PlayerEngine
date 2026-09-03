package com.player2.playerengine.agentic.elliegps;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Immutable, authoritative-corpus-bounded ranked waypoint rows and search provenance. */
public record WaypointRankedSearchResult(
        List<WaypointRankedHit> hits,
        WaypointSearchStatus status) {
    public WaypointRankedSearchResult {
        Objects.requireNonNull(hits, "hits");
        if (hits.size() > WaypointSearchService.MAX_AUTHORITATIVE_RECORDS) {
            throw new IllegalArgumentException("ranked waypoint result exceeds the authoritative bound");
        }
        hits = List.copyOf(new ArrayList<>(hits));
        status = Objects.requireNonNull(status, "status");
    }

    /** Record-only projection used by existing locate/search callers. */
    public List<WaypointRecord> records() {
        return hits.stream().map(WaypointRankedHit::record).toList();
    }
}
