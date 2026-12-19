package com.player2.playerengine.player2api.decision;

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Immutable server-thread snapshot. Only these fields may be considered by the request builder;
 * eligibility, provenance, text safety and request fitting must still pass before serialization.
 * No world, inventory, history, arbitrary JSON or live player object crosses this seam.
 */
public record DecisionFacts(String playerMessage, String language, Companion companion,
                            List<Exchange> exchanges, List<RecentAction> recentActions,
                            @Nullable Target target) {
    public static final String SCHEMA_VERSION = "pe-decisions/2";
    public static final String ADAPTER_VERSION = SCHEMA_VERSION;

    public DecisionFacts {
        Objects.requireNonNull(playerMessage, "playerMessage");
        Objects.requireNonNull(language, "language");
        Objects.requireNonNull(companion, "companion");
        exchanges = List.copyOf(exchanges);
        recentActions = List.copyOf(recentActions);
    }

    public String schema() {
        return SCHEMA_VERSION;
    }

    /** Registry IDs and already-known task facts only; null means unknown, never inferred. */
    public record Companion(boolean busy, @Nullable String commandId, @Nullable String heldItemId,
                            @Nullable String taskItemId, @Nullable Integer taskCount,
                            @Nullable String targetType) { }

    /** One complete pair from this player's conversation, in chronological order. */
    public record Exchange(String player, String companion) {
        public Exchange {
            Objects.requireNonNull(player, "player");
            Objects.requireNonNull(companion, "companion");
        }
    }

    public record RecentAction(String commandId, @Nullable String itemId, @Nullable Integer count,
                               ActionResult result) {
        public RecentAction {
            Objects.requireNonNull(commandId, "commandId");
            Objects.requireNonNull(result, "result");
        }
    }

    public enum ActionResult { SUCCESS, PARTIAL, FAILED, CANCELLED }

    /** At most four relevant local facts are selected by the collector; no absolute coordinates. */
    public record Target(@Nullable String type, List<String> itemIds, List<String> blockIds,
                         @Nullable String containerKind, @Nullable String waypointKind,
                         @Nullable RelativePosition relativePosition) {
        public Target {
            itemIds = List.copyOf(itemIds);
            blockIds = List.copyOf(blockIds);
        }
    }

    public enum RelativePosition { HERE, NEAR, ABOVE, BELOW, AHEAD, BEHIND, LEFT, RIGHT }
}
