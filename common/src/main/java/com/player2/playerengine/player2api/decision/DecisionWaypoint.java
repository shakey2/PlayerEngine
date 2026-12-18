package com.player2.playerengine.player2api.decision;

import java.util.List;
import java.util.Objects;

/** A relevant saved-place hint from the current scope. It cannot attest to live contents or crop maturity. */
public record DecisionWaypoint(Kind kind, List<String> items, boolean keywordOnly) {
    public enum Kind { SUGAR_CANE_FARM, FARM, STORAGE, IN_PROGRESS_BUILD, COMPLETED_BUILD }

    public static final int MAX_ROWS = 8;
    public static final int MAX_ITEMS = 8;
    public static final int MAX_ITEM_LENGTH = 96;

    /** Wire safety only. The source must also establish membership in the item registry. */
    public static boolean validItem(String id) {
        return id != null && DecisionEgressGuard.waypointItem(id);
    }

    public DecisionWaypoint {
        Objects.requireNonNull(kind);
        items = List.copyOf(items);
        if (items.size() > MAX_ITEMS || keywordOnly && (kind != Kind.STORAGE || !items.isEmpty())
                || items.stream().anyMatch(id -> !validItem(id))) {
            throw new DecisionRequestBuilder.Refused(DecisionOutcome.INVALID_LOCAL);
        }
    }
}
