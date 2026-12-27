package com.player2.playerengine.player2api.decision;

import com.player2.playerengine.retrieval.RagPromptBuilder;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;

/** Rank order is advisory. The chat model retains every live command through the name index. */
public record DecisionRanking(List<String> top3, DecisionOutcome.ControlSignal controlSignal,
                              boolean informative, DecisionOutcome.HintKind hintKind, Map<String, Double> shares) {
    public static final double MIN_COMMAND_MASS = 0.50;
    public static final double CLARIFY_THRESHOLD = 0.40;
    public static final double CHAT_THRESHOLD = 0.60;
    public static final double CLOSE_CALL_GAP = 0.15;

    public DecisionRanking {
        top3 = List.copyOf(top3);
        shares = shares == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(shares));
    }

    /** Without the shares (tests and callers that only need the top three). */
    public DecisionRanking(List<String> top3, DecisionOutcome.ControlSignal controlSignal, boolean informative,
            DecisionOutcome.HintKind hintKind) {
        this(top3, controlSignal, informative, hintKind, Map.of());
    }

    public static DecisionRanking from(DecisionReplyValidator.ValidReply reply) {
        var probabilities = reply.probabilities();
        List<String> order = probabilities.keySet().stream().sorted(
                Comparator.<String>comparingDouble(probabilities::get).reversed().thenComparing(Comparator.naturalOrder())).toList();
        String first = order.get(0);
        List<String> top = order.stream().filter(id -> !DecisionRequestBuilder.CONTROLS.contains(id)
                && !RagPromptBuilder.ALWAYS_INCLUDE_IDS.contains(id)).limit(3).toList();
        DecisionOutcome.ControlSignal signal = DecisionOutcome.ControlSignal.NONE;
        DecisionOutcome.HintKind hint = DecisionOutcome.HintKind.RANKED;
        boolean coreFirst = RagPromptBuilder.ALWAYS_INCLUDE_IDS.contains(first);
        if ("__fallback__".equals(first)) signal = DecisionOutcome.ControlSignal.FALLBACK;
        else if ("__clarify__".equals(first) && probabilities.get(first) >= CLARIFY_THRESHOLD) {
            signal = DecisionOutcome.ControlSignal.CLARIFY;
            hint = DecisionOutcome.HintKind.MAYBE_AMBIGUOUS;
        } else if ("__no_action__".equals(first) && probabilities.get(first) >= CHAT_THRESHOLD) {
            signal = DecisionOutcome.ControlSignal.NO_ACTION;
            hint = DecisionOutcome.HintKind.LOOKS_LIKE_CHAT;
        } else if (coreFirst) hint = DecisionOutcome.HintKind.CORE_FIRST;
        else if (top.size() >= 2 && probabilities.get(top.get(0)) - probabilities.get(top.get(1)) < CLOSE_CALL_GAP) {
            hint = DecisionOutcome.HintKind.CLOSE_CALL;
        }
        double mass = top.stream().mapToDouble(probabilities::get).sum();
        // A core winner is itself an actionable, already-detailed answer (F11), not missing command mass.
        boolean informative = signal != DecisionOutcome.ControlSignal.FALLBACK
                && (signal != DecisionOutcome.ControlSignal.NONE || coreFirst || mass >= MIN_COMMAND_MASS);
        // Every command's share, highest first, the core controls included (an autonomy want details a core command
        // that ranked high, owner decision 2026-12-24, round 5); the control options are left out.
        Map<String, Double> shares = new LinkedHashMap<>();
        for (String id : order) {
            if (!DecisionRequestBuilder.CONTROLS.contains(id)) shares.put(id, probabilities.get(id));
        }
        return new DecisionRanking(top, signal, informative, hint, shares);
    }

    public DecisionOutcome source() {
        if (!informative) return DecisionOutcome.DECISION_FALLBACK;
        return switch (hintKind) {
            case MAYBE_AMBIGUOUS -> DecisionOutcome.DECISION_CLARIFY;
            case LOOKS_LIKE_CHAT -> DecisionOutcome.DECISION_CHAT;
            case CORE_FIRST -> DecisionOutcome.DECISION_CORE_FIRST;
            default -> DecisionOutcome.DECISION_TOP3;
        };
    }

    /**
     * Owner decision 2026-12-24 (heartbeat round 1): with autonomous mode on, a request that may be ambiguous can be
     * the player leaving the choice to the companion. Only that hint changes; the request and its controls don't.
     */
    public static final String MAYBE_AMBIGUOUS_AUTONOMY_HINT = "The request may be ambiguous. If the player leaves the "
            + "choice of what to do to you, set the reply field autonomy to \"resume\" and leave command empty; "
            + "otherwise ask one short question.";

    public String hint(boolean autonomyOn) {
        return autonomyOn && hintKind == DecisionOutcome.HintKind.MAYBE_AMBIGUOUS ? MAYBE_AMBIGUOUS_AUTONOMY_HINT : hint();
    }

    public String hint() {
        return switch (hintKind) {
            case MAYBE_AMBIGUOUS -> "The request may be ambiguous; ask one short question unless the conversation already makes it clear.";
            case LOOKS_LIKE_CHAT -> "This looks like conversation; no command is needed unless the player asked for one.";
            case CORE_FIRST -> "A core control may be what the player wants. You choose; any command may be used.";
            case CLOSE_CALL -> "The first two ranked commands are close. You choose; any command may be used.";
            case RANKED -> rankedHint();
        };
    }

    private String rankedHint() {
        String text = "Ranked by a decision model: " + String.join(", ", top3) + ". You choose; any command may be used.";
        return text.length() <= 200 ? text : "The three detailed commands are in decision-model rank order. You choose; any command may be used.";
    }

    /** S4 uses these IDs with the ordinary renderer; no command syntax or execution is duplicated here. */
    public record Reachability(List<String> detailed, List<String> nameIndex, boolean fallback) {
        public Reachability { detailed = List.copyOf(detailed); nameIndex = List.copyOf(nameIndex); }
    }

    public Reachability reachability(Set<String> liveIds) {
        if (!informative || top3.stream().noneMatch(liveIds::contains)) {
            return new Reachability(liveIds.stream().sorted().toList(), List.of(), true);
        }
        Set<String> detailed = new LinkedHashSet<>();
        RagPromptBuilder.ALWAYS_INCLUDE_IDS.stream().filter(liveIds::contains).forEach(detailed::add);
        for (String id : top3) {
            if (!liveIds.contains(id)) continue;
            detailed.add(id);
            String partner = RagPromptBuilder.FOLLOW_UP_COMPANION_IDS.get(id);
            if (partner != null && liveIds.contains(partner)) detailed.add(partner);
        }
        return new Reachability(new ArrayList<>(detailed), liveIds.stream().filter(id -> !detailed.contains(id)).sorted().toList(), false);
    }
}
