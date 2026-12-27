package com.player2.playerengine.player2api.decision;

import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.executor.ChatSlotReservation;
import com.player2.playerengine.player2api.JoulesCache;
import com.player2.playerengine.player2api.Player2APIService;
import com.player2.playerengine.player2api.Player2PayerResolution.ApiBillingContext;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Prelude eligibility for one turn (plan §1.4 checks 1-11, server thread, first failing check wins). An eligible
 * turn leaves with everything admission took, owned by the caller's lease: the key's gate lease and one decision
 * window slot (check 9), one chat-slot reservation (check 10) and a fresh attempt id. Any skip after check 9
 * releases all of them before returning, so a skipped turn changes no counter, flag or message state.
 *
 * <p>Uses only the turn's captured {@link ApiBillingContext}; it never resolves a payer.
 */
public final class DecisionEligibility {
    /** 1-252 commands plus 3 controls stays within the spec's 255 options. */
    public static final int MAX_COMMAND_OPTIONS = 252;
    /** Hard request ceiling (the spec allows 1 MiB). */
    public static final int MAX_BODY_BYTES = 48 * 1024;
    /** Input-token estimate = ceil(UTF-8 bytes / 3), the same ratio the chat request builder uses. */
    public static final int BYTES_PER_TOKEN_ESTIMATE = 3;

    /**
     * Server and per-player controls the gate reads. Storage belongs to the config layer: {@code
     * enableCommandDecisions}, {@code commandDecisions} (per player, follow_server/off),
     * {@code decisionCallsPerWindow}, {@code decisionMaxInputTokens}.
     */
    public interface Settings {
        boolean enabled();

        /** {@code commandDecisions = off} in {@code owners/<uuid>/user-settings.json}. */
        boolean optedOut(UUID playerUuid);

        int callsPerWindow();

        int maxInputTokens();
    }

    /**
     * Facts the turn has already computed in the prelude.
     *
     * @param starterUuid player who typed or spoke the message (privacy opt-out); null if unknown
     * @param playerTurn  a real player {@code UserMessage} (not info-only, autonomous, greeting, parse-retry carry,
     *                    command-feedback or continuation), or the aim of an autonomy lookup (owner decision
     *                    2026-12-24, round 5: its instruction is the aim; {@code starterUuid} is the requester of a
     *                    request it continues, else null)
     * @param companionOwn a companion's own decision (an autonomy want or lookup): it may use only
     *                    {@link DecisionGate#ownShare} of the decision window (round 5)
     * @param payer       {@link DecisionPayerMatrix#inputFor} for {@code billing}
     * @param baseUrl     where the decision would be sent (unsupported marks and criteria format are per URL)
     */
    public record Turn(UUID botUuid, long turnTicket, ApiBillingContext billing, @Nullable UUID starterUuid,
                       boolean playerTurn, boolean substantiveGoal, boolean deepCheckAttempted,
                       DecisionPayerMatrix.Input payer, String baseUrl, boolean companionOwn) {
        public Turn {
            Objects.requireNonNull(botUuid, "botUuid");
            Objects.requireNonNull(billing, "billing");
            Objects.requireNonNull(payer, "payer");
            Objects.requireNonNull(baseUrl, "baseUrl");
        }

        /** A player's turn (not a companion's own decision). */
        public Turn(UUID botUuid, long turnTicket, ApiBillingContext billing, @Nullable UUID starterUuid,
                boolean playerTurn, boolean substantiveGoal, boolean deepCheckAttempted,
                DecisionPayerMatrix.Input payer, String baseUrl) {
            this(botUuid, turnTicket, billing, starterUuid, playerTurn, substantiveGoal, deepCheckAttempted, payer,
                    baseUrl, false);
        }
    }

    /** Check 11 on the admitted turn: null when the request fits, else its skip code. */
    @FunctionalInterface
    public interface RequestFit {
        @Nullable DecisionOutcome check(Admitted admitted);
    }

    /** Builds the caller's lease from the admission; a throw is a skip and admission releases everything. */
    @FunctionalInterface
    public interface LeaseFactory<L> {
        L open(Admitted admitted) throws Exception;
    }

    public sealed interface Result<L> permits Eligible, Skip {
    }

    public record Eligible<L>(Admitted admitted, L lease) implements Result<L> {
    }

    public record Skip<L>(DecisionOutcome reason) implements Result<L> {
    }

    private final Settings settings;
    private final DecisionGate gate;
    private final DecisionAttemptRegistry registry;
    private final Function<ApiBillingContext, BudgetThresholds> thresholds;
    private final Function<String, DecisionGate.JoulesReading> joules;
    private final Map<DecisionOutcome, AtomicLong> skipCounts = new ConcurrentHashMap<>();

    /**
     * @param thresholds the chat call's own threshold source for the captured billing,
     *                   {@code Player2APIService#thresholdsFor}; never {@code BudgetThresholdsResolver} directly
     * @param joules     cached snapshot only, see {@link #cachedJoules()}; never refreshes
     */
    public DecisionEligibility(Settings settings, DecisionGate gate, DecisionAttemptRegistry registry,
            Function<ApiBillingContext, BudgetThresholds> thresholds,
            Function<String, DecisionGate.JoulesReading> joules) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.thresholds = Objects.requireNonNull(thresholds, "thresholds");
        this.joules = Objects.requireNonNull(joules, "joules");
    }

    /** Production wiring: the session gate, the chat call's own threshold source and the cached joules view. */
    public static DecisionEligibility forService(Settings settings, Player2APIService service,
            DecisionAttemptRegistry registry) {
        return new DecisionEligibility(settings, DecisionGate.global(), registry, service::thresholdsFor,
                cachedJoules());
    }

    /** Read-only view of {@code JoulesCache} for admission (no {@code maybeRefresh}). */
    public static Function<String, DecisionGate.JoulesReading> cachedJoules() {
        return key -> JoulesCache.get(key)
                .map(s -> new DecisionGate.JoulesReading(s.joulesDisplay(), s.refreshedAtMs))
                .orElse(null);
    }

    /** Joules floor configured for the payer: the stricter positive joules threshold, 0 when none is set. */
    public static long joulesFloor(BudgetThresholds t) {
        return Math.max(0, Math.max(t.getSoftJoulesThreshold(), t.getHardJoulesThreshold()));
    }

    /** Check 11 limits for a serialized request: option count, 48 KiB ceiling and the token estimate. */
    public static @Nullable DecisionOutcome requestFits(int commandOptions, int bodyBytes, int maxInputTokens) {
        if (commandOptions < 1 || commandOptions > MAX_COMMAND_OPTIONS) {
            return DecisionOutcome.TOO_MANY_OPTIONS;
        }
        if (bodyBytes > MAX_BODY_BYTES) {
            return DecisionOutcome.TOO_LARGE;
        }
        long estimate = ((long) bodyBytes + BYTES_PER_TOKEN_ESTIMATE - 1) / BYTES_PER_TOKEN_ESTIMATE;
        return estimate > maxInputTokens ? DecisionOutcome.TOO_LARGE : null;
    }

    public <L> Result<L> evaluate(Turn turn, RequestFit fit, LeaseFactory<L> leaseFactory) {
        Result<L> result = evaluateChecks(turn, fit, leaseFactory);
        if (result instanceof Skip<L> skip) {
            skipCounts.computeIfAbsent(skip.reason(), k -> new AtomicLong()).incrementAndGet();
        }
        return result;
    }

    private <L> Result<L> evaluateChecks(Turn turn, RequestFit fit, LeaseFactory<L> leaseFactory) {
        if (!settings.enabled()) {
            return new Skip<>(DecisionOutcome.DISABLED_SERVER);
        }
        UUID payerUuid = turn.billing().payerUuid();
        if (payerUuid != null && settings.optedOut(payerUuid)
                || turn.starterUuid() != null && settings.optedOut(turn.starterUuid())) {
            return new Skip<>(DecisionOutcome.DISABLED_PLAYER);
        }
        if (!turn.playerTurn() || registry.attempted(turn.botUuid(), turn.turnTicket())) {
            return new Skip<>(DecisionOutcome.NOT_PLAYER_TURN);
        }
        if (!turn.substantiveGoal()) {
            return new Skip<>(DecisionOutcome.SHORT_GOAL);
        }
        if (turn.deepCheckAttempted()) {
            return new Skip<>(DecisionOutcome.DEEP_CHECK_RAN);
        }
        DecisionPayerMatrix.Verdict verdict = DecisionPayerMatrix.evaluate(turn.payer());
        if (!verdict.eligible()) {
            return new Skip<>(verdict.skip());
        }
        String billingKey = turn.billing().billingKey();
        if (billingKey == null) {
            return new Skip<>(DecisionOutcome.NO_PAYER);
        }
        return admit(turn, billingKey, verdict.route(), fit, leaseFactory);
    }

    /** Checks 9-11 plus attempt minting; everything taken is released in the finally unless handed to the lease. */
    private <L> Result<L> admit(Turn turn, String billingKey, DecisionPayerMatrix.Route route, RequestFit fit,
            LeaseFactory<L> leaseFactory) {
        BudgetThresholds budget;
        DecisionGate.JoulesReading reading;
        try {
            budget = Objects.requireNonNull(thresholds.apply(turn.billing()), "thresholds");
            reading = joules.apply(billingKey);
        } catch (RuntimeException e) {
            return new Skip<>(DecisionOutcome.INTERNAL_ERROR);
        }
        long floor = joulesFloor(budget);
        DecisionGate.Result gated = gate.tryAdmit(billingKey, turn.baseUrl(), settings.callsPerWindow(),
                budget.getBudgetWindowMinutes(), reading, floor, turn.companionOwn());
        if (!gated.admitted()) {
            return new Skip<>(gated.skip());
        }
        Admitted admitted = new Admitted(turn.billing(), billingKey, route, gated.admission(), budget);
        boolean handedOff = false;
        try {
            BudgetTracker.SlotReservation slot = BudgetTracker.reserveChatSlot(billingKey, budget);
            if (!slot.admitted()) {
                return new Skip<>(slot.refusal() == BudgetTracker.BudgetCheckResult.HARD_LIMIT
                        ? DecisionOutcome.BUDGET_HARD : DecisionOutcome.BUDGET_SOFT);
            }
            admitted.chatSlot = slot.reservation();
            if (floor > 0) {
                if (reading == null) {
                    return new Skip<>(DecisionOutcome.JOULES_UNKNOWN);
                }
                if (reading.balance() < floor + DecisionGate.MAX_CALL_ESTIMATE_J) {
                    return new Skip<>(DecisionOutcome.JOULES_FLOOR);
                }
            }
            DecisionOutcome misfit = fit.check(admitted);
            if (misfit != null) {
                return new Skip<>(misfit);
            }
            Optional<String> attemptId = registry.mint(turn.botUuid(), turn.turnTicket());
            if (attemptId.isEmpty()) {
                return new Skip<>(DecisionOutcome.NOT_PLAYER_TURN);
            }
            admitted.attemptId = attemptId.get();
            L lease = leaseFactory.open(admitted);
            handedOff = true;
            return new Eligible<>(admitted, lease);
        } catch (Exception e) {
            return new Skip<>(DecisionOutcome.INTERNAL_ERROR);
        } finally {
            if (!handedOff) {
                admitted.abandon();
            }
        }
    }

    /** Per-reason skip counts since start (in memory; for the budget status line and the retrieval trace). */
    public Map<DecisionOutcome, Long> skipCounts() {
        Map<DecisionOutcome, Long> out = new EnumMap<>(DecisionOutcome.class);
        skipCounts.forEach((k, v) -> out.put(k, v.get()));
        return Collections.unmodifiableMap(out);
    }

    /**
     * What admission took for one eligible turn. The caller's lease owns it: it closes the gate lease once, returns
     * the chat slot unless the slot was transferred to the accepted chat request, and keeps the decision window slot
     * once the send fence commits (returning it on NOT_SENT).
     */
    public static final class Admitted {
        private final ApiBillingContext billing;
        private final String billingKey;
        private final DecisionPayerMatrix.Route route;
        private final DecisionGate.Admission gate;
        private final BudgetThresholds thresholds;
        private volatile ChatSlotReservation chatSlot = ChatSlotReservation.NONE;
        private volatile String attemptId;
        private final AtomicBoolean abandoned = new AtomicBoolean(false);

        private Admitted(ApiBillingContext billing, String billingKey, DecisionPayerMatrix.Route route,
                DecisionGate.Admission gate, BudgetThresholds thresholds) {
            this.billing = billing;
            this.billingKey = billingKey;
            this.route = route;
            this.gate = gate;
            this.thresholds = thresholds;
        }

        /** The turn's captured billing object itself (identity, never a copy). */
        public ApiBillingContext billing() {
            return billing;
        }

        public String billingKey() {
            return billingKey;
        }

        public DecisionPayerMatrix.Route route() {
            return route;
        }

        public DecisionGate.Admission gate() {
            return gate;
        }

        public BudgetThresholds thresholds() {
            return thresholds;
        }

        public ChatSlotReservation chatSlot() {
            return chatSlot;
        }

        /** Set just before the lease factory runs; null while check 11 runs. */
        public @Nullable String attemptId() {
            return attemptId;
        }

        /** Admission failure path: returns the chat slot and window slot and closes the gate lease, once. */
        void abandon() {
            if (!abandoned.compareAndSet(false, true)) return;
            chatSlot.release();
            gate.releaseSlot();
            gate.closeLease();
        }
    }
}
