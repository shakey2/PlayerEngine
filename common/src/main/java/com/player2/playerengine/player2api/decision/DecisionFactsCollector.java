package com.player2.playerengine.player2api.decision;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Selects existing, explicitly scoped snapshots only. Does not read history, scan the world or load chunks. */
public final class DecisionFactsCollector {
    public static final int MAX_EXCHANGE_TEXT = 1000;
    private final BooleanSupplier onServerThread;

    public DecisionFactsCollector(BooleanSupplier onServerThread) {
        this.onServerThread = Objects.requireNonNull(onServerThread);
    }

    /** Equality invalidates context across any relevant player/payer/world/session/task/target change. */
    public record Scope(UUID player, UUID companion, UUID payer, String dimension,
                        long session, long taskRevision, long targetRevision) {
        public Scope {
            Objects.requireNonNull(player);
            Objects.requireNonNull(companion);
            Objects.requireNonNull(payer);
            Objects.requireNonNull(dimension);
        }
    }

    public record PriorExchange(Scope scope, DecisionFacts.Exchange exchange, boolean relevant, boolean required) { }
    public record FinishedAction(Scope scope, DecisionFacts.RecentAction action, boolean relevant) { }
    public record VisibleTarget(Scope scope, DecisionFacts.Target target, boolean relevant, boolean required) { }
    public record Snapshot(Scope scope, DecisionFacts.Companion companion, List<PriorExchange> exchanges,
                           List<FinishedAction> actions, VisibleTarget target) {
        public Snapshot {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(companion);
            exchanges = List.copyOf(exchanges);
            actions = List.copyOf(actions);
            if (exchanges.size() > 128 || actions.size() > 128) throw new IllegalArgumentException("invalid_local");
        }
    }

    /** Optionality is explicit: absent provenance/required-reference knowledge never licenses truncation. */
    public record Collected(DecisionFacts facts, Set<Integer> optionalExchanges, boolean optionalTarget,
                            List<DecisionWaypoint> waypoints) {
        public Collected(DecisionFacts facts, Set<Integer> optionalExchanges, boolean optionalTarget) {
            this(facts, optionalExchanges, optionalTarget, List.of());
        }

        /** Supply only scoped matches, strongest first. The builder may omit lower-priority hints to fit. */
        public Collected withWaypoints(List<DecisionWaypoint> waypoints) {
            return new Collected(facts, optionalExchanges, optionalTarget, waypoints);
        }

        public Collected {
            Objects.requireNonNull(facts);
            optionalExchanges = Set.copyOf(optionalExchanges);
            waypoints = List.copyOf(waypoints);
            if (waypoints.size() > DecisionWaypoint.MAX_ROWS) {
                throw new DecisionRequestBuilder.Refused(DecisionOutcome.INVALID_LOCAL);
            }
            if (optionalExchanges.stream().anyMatch(i -> i < 0 || i >= facts.exchanges().size())) {
                throw new IllegalArgumentException("invalid_local");
            }
        }
    }

    /** Caller checks eligibility and both preferences before obtaining any Snapshot. Lists are chronological. */
    public Collected collect(String instruction, String language, Scope current, Snapshot source, Set<String> liveIds) {
        if (!onServerThread.getAsBoolean()) throw new IllegalStateException("invalid_local");
        Objects.requireNonNull(current);
        String message = stripDisallowedControls(Objects.requireNonNull(instruction));
        DecisionFacts.Companion companion = new DecisionFacts.Companion(false, null, null, null, null, null);
        List<PriorExchange> selected = new ArrayList<>();
        List<DecisionFacts.RecentAction> actions = new ArrayList<>();
        DecisionFacts.Target target = null;
        boolean optionalTarget = false;
        if (source != null && current.equals(source.scope())) {
            companion = source.companion();
            // Last two complete relevant pairs, plus at most two earlier relevant reference/correction pairs.
            Set<DecisionFacts.Exchange> seen = new HashSet<>();
            List<PriorExchange> eligible = new ArrayList<>();
            for (int i = 0; i < source.exchanges().size(); i++) {
                PriorExchange prior = source.exchanges().get(i);
                DecisionFacts.Exchange pair = prior.exchange();
                if (!current.equals(prior.scope()) || !prior.relevant()) continue;
                if (pair == null || !DecisionEgressGuard.safeText(pair.player(), MAX_EXCHANGE_TEXT)
                        || !DecisionEgressGuard.safeText(pair.companion(), MAX_EXCHANGE_TEXT)) {
                    if (prior.required()) throw new DecisionRequestBuilder.Refused(DecisionOutcome.INVALID_LOCAL);
                    continue;
                }
                if (!pair.player().equals(message) && seen.add(pair)) eligible.add(prior);
            }
            Set<Integer> indices = new java.util.TreeSet<>();
            for (int i = Math.max(0, eligible.size() - 2); i < eligible.size(); i++) indices.add(i);
            for (int i = 0; i < eligible.size(); i++) if (eligible.get(i).required()) indices.add(i);
            if (indices.size() > 4) throw new DecisionRequestBuilder.Refused(DecisionOutcome.TOO_LARGE);
            for (int i = eligible.size() - 1; i >= 0 && indices.size() < 4; i--) indices.add(i);
            indices.forEach(i -> selected.add(eligible.get(i)));
            for (int i = source.actions().size() - 1; i >= Math.max(0, source.actions().size() - 128)
                    && actions.size() < 3; i--) {
                FinishedAction action = source.actions().get(i);
                if (current.equals(action.scope()) && action.relevant() && action.action() != null
                        && liveIds.contains(action.action().commandId())) actions.add(0, action.action());
            }
            VisibleTarget visible = source.target();
            if (visible != null && current.equals(visible.scope()) && visible.relevant()) {
                target = visible.target();
                optionalTarget = !visible.required();
            }
        }
        Set<Integer> optional = new HashSet<>();
        for (int i = 0; i < selected.size(); i++) {
            if (!selected.get(i).required()) optional.add(i);
        }
        return new Collected(new DecisionFacts(message, language, companion,
                selected.stream().map(PriorExchange::exchange).toList(), actions, target), optional, optionalTarget);
    }

    static String stripDisallowedControls(String value) {
        StringBuilder result = new StringBuilder();
        value.codePoints().filter(c -> !Character.isISOControl(c) || c == '\n' || c == '\t')
                .forEach(result::appendCodePoint);
        return result.toString();
    }
}
