package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Registered deterministic source for accepted initial/external stock. */
public interface RecoveryProvider {

    String providerId();

    /** Pure bounded capacity query used before a synthetic acquisition is persisted. */
    long planningCapacity(ResourceSelector selector);

    /** Runtime execution returns only a closed typed outcome. */
    RecoveryOverlay.ActionOutcome reacquire(Request request);

    record Request(
            UUID operationId,
            UUID executionId,
            UUID actionId,
            UUID attemptId,
            UUID bindingId,
            ResourceSelector selector,
            long outstandingUnits,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) {
        public Request {
            operationId = RecoveryIds.require(operationId, "operationId");
            executionId = RecoveryIds.require(executionId, "executionId");
            actionId = RecoveryIds.require(actionId, "actionId");
            attemptId = RecoveryIds.require(attemptId, "attemptId");
            bindingId = RecoveryIds.require(bindingId, "bindingId");
            Objects.requireNonNull(selector, "selector").requireBounded();
            RecoverySchema.requireUnits(outstandingUnits, "outstandingUnits");
            if (outstandingUnits == 0L) throw new IllegalArgumentException("provider request is empty");
            if (hardDeadlineEpochMs <= 0L) throw new IllegalArgumentException("deadline must be positive");
            if (remainingActiveTickBudget < 0L
                    || remainingActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
                throw new IllegalArgumentException("remaining active-tick budget out of bounds");
            }
        }
    }

    /** Immutable registry; duplicate or malformed provider IDs fail before planning. */
    final class Registry {
        private final Map<String, RecoveryProvider> providers;

        private Registry(Map<String, RecoveryProvider> providers) {
            this.providers = providers;
        }

        public static Registry empty() {
            return new Registry(Map.of());
        }

        public static Registry of(Collection<? extends RecoveryProvider> values) {
            Objects.requireNonNull(values, "values");
            if (values.size() > RecoverySchema.MAX_BINDINGS) {
                throw new IllegalArgumentException("provider registry out of bounds");
            }
            Map<String, RecoveryProvider> sorted = new LinkedHashMap<>();
            ArrayList<RecoveryProvider> ordered = new ArrayList<>(values);
            ordered.forEach(value -> Objects.requireNonNull(value, "provider"));
            ordered.sort(java.util.Comparator.comparing(RecoveryProvider::providerId));
            for (RecoveryProvider provider : ordered) {
                String id = RecoverySchema.requireNamespacedId(provider.providerId(), "providerId");
                if (sorted.putIfAbsent(id, provider) != null) {
                    throw new IllegalArgumentException("duplicate recovery provider");
                }
            }
            return new Registry(Collections.unmodifiableMap(sorted));
        }

        public Optional<RecoveryProvider> find(String providerId) {
            return Optional.ofNullable(providers.get(
                    RecoverySchema.requireNamespacedId(providerId, "providerId")));
        }

        public int size() {
            return providers.size();
        }
    }
}
