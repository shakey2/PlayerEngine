package com.player2.playerengine.trackers;

import net.minecraft.world.entity.Entity;

import java.util.Objects;
import java.util.Optional;

/** Closed result for a bounded live HERO loaded-area query. */
public record LiveEntityQueryResult(QueryStatus status, Optional<Entity> target) {
    public enum QueryStatus { OK, WRONG_THREAD, UNAVAILABLE }

    public LiveEntityQueryResult {
        status = Objects.requireNonNull(status, "status");
        target = target == null ? Optional.empty() : target;
        if (status != QueryStatus.OK && target.isPresent()) {
            throw new IllegalArgumentException("failed query cannot expose a target");
        }
    }

    public static LiveEntityQueryResult ok(Optional<Entity> target) {
        return new LiveEntityQueryResult(QueryStatus.OK, target);
    }

    public static LiveEntityQueryResult failure(QueryStatus status) {
        return new LiveEntityQueryResult(status, Optional.empty());
    }

    public boolean cannotTarget() {
        return this.target.isEmpty();
    }
}
