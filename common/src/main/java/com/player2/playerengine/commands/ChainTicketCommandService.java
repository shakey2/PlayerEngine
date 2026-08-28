package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.commands.RecoveryCommandNonceStore.IssuedNonce;
import com.player2.playerengine.commands.RecoveryCommandNonceStore.NoncePurpose;
import com.player2.playerengine.commands.RecoveryCommandNonceStore.PreparedAction;
import com.player2.playerengine.commands.RecoveryCommandNonceStore.PreparedAdoption;
import com.player2.playerengine.commands.RecoveryCommandNonceStore.PreparedPilot;
import com.player2.playerengine.commands.RecoveryPilotFixtures.PilotFixture;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Pure authorization, redaction, nonce, and delegation layer for recovery commands. */
public final class ChainTicketCommandService {
    private static final int ELEVATED_PERMISSION_LEVEL = 4;
    private static final int MAX_INSPECT_VECTOR = 8;
    private static final int MAX_PILOT_VECTOR = 32;
    private static final int MAX_LIST_ROWS = 60;
    private static final long MAX_REMAINING_DEADLINE_MILLIS = 31L * 24L * 60L * 60L * 1000L;
    private static final UUID CONSOLE_ACTOR_ID = RecoveryIds.semanticId(
            "playerengine:recovery_command_actor", "server_console");

    private final RuntimeAccess runtime;
    private final RecoveryCommandNonceStore nonces;
    private final LongSupplier clock;
    private final boolean testHooksEnabled;

    public ChainTicketCommandService(
            RuntimeAccess runtime,
            RecoveryCommandNonceStore nonces,
            LongSupplier clock,
            boolean testHooksEnabled
    ) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.nonces = Objects.requireNonNull(nonces, "nonces");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.testHooksEnabled = testHooksEnabled;
    }

    public CommandReply list(ActorContext actor) {
        Objects.requireNonNull(actor, "actor");
        String readinessFailure = runtimeReadinessFailure();
        if (readinessFailure != null) return failure(readinessFailure);
        try {
            boolean elevated = actor.isElevated();
            if (elevated && !audit(actor, OverrideAction.LIST_ALL, null)) {
                return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
            }
            List<BoundedTicketView> visible = new ArrayList<>();
            for (BoundedTicketView ticket : runtime.listBoundedTickets()) {
                if (elevated || ticket.ownerUuid().equals(actor.actorId())) visible.add(ticket);
            }
            visible.sort(Comparator.comparing(ticket -> ticket.operationId().toString()));
            if (visible.isEmpty()) return success(message("message.playerengine.recovery.tickets.list.empty"));
            List<PlayerMessage> lines = new ArrayList<>();
            lines.add(message("message.playerengine.recovery.tickets.list.header", number(visible.size())));
            int shown = Math.min(visible.size(), MAX_LIST_ROWS);
            for (BoundedTicketView ticket : visible.subList(0, shown)) {
                lines.add(message("message.playerengine.recovery.tickets.list.row",
                        text(ticket.operationId()), text(ticket.ownerUuid()),
                        text(ticket.state().token()), text(ticket.currentStepId())));
            }
            if (shown < visible.size()) {
                lines.add(message("message.playerengine.recovery.tickets.list.truncated",
                        number(shown), number(visible.size())));
            }
            return success(lines);
        } catch (RuntimeException unavailable) {
            return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
        }
    }

    public CommandReply inspect(ActorContext actor, UUID operationId) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(operationId, "operationId");
        String readinessFailure = runtimeReadinessFailure();
        if (readinessFailure != null) return failure(readinessFailure);
        try {
            Optional<BoundedTicketView> found = runtime.findBoundedTicket(operationId);
            if (found.isEmpty()) return failure(OutcomeCode.NOT_FOUND.playerKey());
            BoundedTicketView ticket = found.get();
            boolean owner = ticket.ownerUuid().equals(actor.actorId()) && actor.kind() == ActorKind.PLAYER;
            if (!owner && !actor.isElevated()) return failure(OutcomeCode.UNAUTHORIZED.playerKey());
            if (!owner && !audit(actor, OverrideAction.INSPECT_ALL, operationId)) {
                return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
            }
            List<PlayerMessage> lines = new ArrayList<>();
            lines.add(message("message.playerengine.recovery.tickets.inspect.identity",
                    text(ticket.operationId()), text(ticket.ownerUuid()), text(ticket.botUuid())));
            lines.add(message("message.playerengine.recovery.tickets.inspect.steps",
                    text(ticket.state().token()), text(ticket.currentStepId()), text(ticket.originalResumeStepId())));
            lines.add(message("message.playerengine.recovery.tickets.inspect.interruption",
                    text(ticket.interruptionReasonToken())));
            lines.add(message("message.playerengine.recovery.tickets.inspect.claims",
                    number(ticket.claimCount()), number(ticket.claimedUnits()), number(ticket.totalDeficitUnits())));
            for (DeficitEntry deficit : ticket.deficits()) {
                lines.add(message("message.playerengine.recovery.tickets.inspect.deficit",
                        text(deficit.resourceToken()), number(deficit.units())));
            }
            lines.add(message("message.playerengine.recovery.tickets.inspect.recovery",
                    text(ticket.rewindFrontierStepId()),
                    number(ticket.replayStepIds().size()), number(ticket.reacquisitionSlice().size())));
            for (String stepId : ticket.replayStepIds()) {
                lines.add(message("message.playerengine.recovery.tickets.inspect.replay_step", text(stepId)));
            }
            for (String action : ticket.reacquisitionSlice()) {
                lines.add(message("message.playerengine.recovery.tickets.inspect.reacquire", text(action)));
            }
            lines.add(message("message.playerengine.recovery.tickets.inspect.progress",
                    number(ticket.recoveryRound()), number(ticket.attempts()),
                    number(ticket.nextEligibleTick()), number(ticket.remainingDeadlineMillis())));
            lines.add(message("message.playerengine.recovery.tickets.inspect.terminal",
                    nested(ticket.terminalOrAmbiguityReason().playerKey())));
            lines.add(message("message.playerengine.recovery.tickets.inspect.outbox",
                    nested(ticket.outboxAcknowledgement().playerKey())));
            runtime.findPilotResult(operationId).ifPresent(result -> lines.addAll(renderPilotResult(result)));
            return success(lines);
        } catch (RuntimeException unavailable) {
            return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
        }
    }

    public CommandReply cancel(ActorContext actor, UUID operationId) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(operationId, "operationId");
        String readinessFailure = runtimeReadinessFailure();
        if (readinessFailure != null) return failure(readinessFailure);
        try {
            Optional<BoundedTicketView> found = runtime.findBoundedTicket(operationId);
            if (found.isEmpty()) return failure(OutcomeCode.NOT_FOUND.playerKey());
            boolean owner = actor.kind() == ActorKind.PLAYER
                    && found.get().ownerUuid().equals(actor.actorId());
            if (!owner && !actor.isElevated()) return failure(OutcomeCode.UNAUTHORIZED.playerKey());
            if (!owner && !audit(actor, OverrideAction.CANCEL_ALL, operationId)) {
                return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
            }
            CancelOutcome outcome = runtime.cancelTerminalAfterGateClose(
                    new CancelRequest(operationId, actor, !owner));
            return switch (outcome.status()) {
                case REQUESTED -> success(message(
                        "message.playerengine.recovery.tickets.cancel.requested", text(operationId)));
                case CANCELLED -> success(message("message.playerengine.recovery.tickets.cancel.cancelled",
                        text(operationId)));
                case ALREADY_TERMINAL -> success(message(
                        "message.playerengine.recovery.tickets.cancel.already_terminal",
                        text(operationId), text(outcome.terminalState().token())));
                case NOT_FOUND -> failure(OutcomeCode.NOT_FOUND.playerKey());
                case REJECTED -> failure(outcome.reason().playerKey());
            };
        } catch (RuntimeException unavailable) {
            return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
        }
    }

    public CommandReply prepareAdoption(ActorContext actor, UUID operationId) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(operationId, "operationId");
        String readinessFailure = runtimeReadinessFailure();
        if (readinessFailure != null) return failure(readinessFailure);
        if (actor.kind() != ActorKind.PLAYER) return adoptionDenied(AdoptionBlocker.NOT_ORIGINAL_OWNER);
        try {
            Optional<BoundedTicketView> found = runtime.findBoundedTicket(operationId);
            if (found.isEmpty()) return failure(OutcomeCode.NOT_FOUND.playerKey());
            BoundedTicketView ticket = found.get();
            if (!ticket.ownerUuid().equals(actor.actorId())) {
                return adoptionDenied(AdoptionBlocker.NOT_ORIGINAL_OWNER);
            }
            AdoptionBlocker staticBlocker = ticket.adoptionBlocker();
            if (staticBlocker != AdoptionBlocker.NONE) return adoptionDenied(staticBlocker);
            if (ticket.state() != TicketState.ORPHANED) return adoptionDenied(AdoptionBlocker.NOT_ORPHANED);
            AdoptionAssessment assessment = runtime.prepareAdoptionReadOnly(operationId, actor);
            AdoptionBlocker blocker = validateAssessment(ticket, actor, assessment);
            if (blocker != AdoptionBlocker.NONE) return adoptionDenied(blocker);
            IssuedNonce issued = nonces.issue(
                    NoncePurpose.ADOPTION, actor.actorId(), operationId, "adopt", clock.getAsLong(),
                    new PreparedAdoption(operationId, ticket.ownerUuid(),
                            assessment.preparedRevision(), assessment.authorizedDeadlineEpochMs()));
            return success(message("message.playerengine.recovery.tickets.adopt.prepared",
                    text(operationId), text(issued.value()), number(issued.expiresInSeconds())));
        } catch (IllegalStateException capacity) {
            return failure(OutcomeCode.NONCE_CAPACITY.playerKey());
        } catch (RuntimeException unavailable) {
            return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
        }
    }

    public CommandReply confirmAdoption(ActorContext actor, UUID operationId, String nonce) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(operationId, "operationId");
        if (actor.kind() != ActorKind.PLAYER) return adoptionDenied(AdoptionBlocker.NOT_ORIGINAL_OWNER);
        Optional<PreparedAction> consumed = nonces.consume(
                NoncePurpose.ADOPTION, actor.actorId(), operationId, "adopt", nonce, clock.getAsLong());
        if (consumed.isEmpty() || !(consumed.get() instanceof PreparedAdoption prepared)) {
            return failure(OutcomeCode.NONCE_INVALID.playerKey());
        }
        if (!prepared.originalOperationId().equals(operationId)
                || !prepared.ownerUuid().equals(actor.actorId())) {
            return adoptionDenied(AdoptionBlocker.NOT_ORIGINAL_OWNER);
        }
        String readinessFailure = runtimeReadinessFailure();
        if (readinessFailure != null) return failure(readinessFailure);
        try {
            AdoptionOutcome outcome = runtime.confirmAdoptionNewLineage(
                    new AdoptionConfirmation(operationId, actor, prepared.preparedRevision(),
                            prepared.authorizedDeadlineEpochMs()));
            if (!outcome.created()) return failure(outcome.reason().playerKey());
            NewLineage lineage = Objects.requireNonNull(outcome.newLineage(), "newLineage");
            if (lineage.operationId().equals(operationId)) {
                return failure(OutcomeCode.INCOMPATIBLE.playerKey());
            }
            return success(message("message.playerengine.recovery.tickets.adopt.confirmed",
                    text(operationId), text(lineage.operationId()), text(lineage.executionId()),
                    text(lineage.attemptId()), text(lineage.completionReceiptId()),
                    number(lineage.deadlineEpochMs())));
        } catch (RuntimeException unavailable) {
            return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
        }
    }

    public CommandReply preparePilot(ActorContext actor, PilotFixture fixture) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(fixture, "fixture");
        if (!testHooksEnabled) return failure(OutcomeCode.TEST_HOOKS_DISABLED.playerKey());
        if (!actor.isElevated()) return failure(OutcomeCode.UNAUTHORIZED.playerKey());
        String readinessFailure = runtimeReadinessFailure();
        if (readinessFailure != null) return failure(readinessFailure);
        try {
            PilotAssessment assessment = runtime.preparePilotReadOnly(fixture, actor);
            List<PlayerMessage> lines = new ArrayList<>();
            for (PilotPrecondition precondition : assessment.preconditions()) {
                lines.add(message("message.playerengine.recovery.pilot.precondition",
                        nested(precondition.code().playerKey()),
                        nested(precondition.passed()
                                ? "message.playerengine.recovery.pilot.precondition.pass"
                                : "message.playerengine.recovery.pilot.precondition.fail")));
            }
            if (!assessment.allowed()) {
                lines.add(message(assessment.reason().playerKey()));
                return new CommandReply(false, lines);
            }
            IssuedNonce issued = nonces.issue(
                    NoncePurpose.PILOT, actor.actorId(), fixture.stableFixtureUuid(),
                    fixture.commandToken(), clock.getAsLong(),
                    new PreparedPilot(fixture, assessment.preparedRevision()));
            lines.add(message("message.playerengine.recovery.pilot.prepared",
                    text(fixture.fixtureId()), text(issued.value()), number(issued.expiresInSeconds())));
            return success(lines);
        } catch (IllegalStateException capacity) {
            return failure(OutcomeCode.NONCE_CAPACITY.playerKey());
        } catch (RuntimeException unavailable) {
            return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
        }
    }

    public CommandReply confirmPilot(ActorContext actor, PilotFixture fixture, String nonce) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(fixture, "fixture");
        if (!testHooksEnabled) return failure(OutcomeCode.TEST_HOOKS_DISABLED.playerKey());
        if (!actor.isElevated()) return failure(OutcomeCode.UNAUTHORIZED.playerKey());
        Optional<PreparedAction> consumed = nonces.consume(
                NoncePurpose.PILOT, actor.actorId(), fixture.stableFixtureUuid(),
                fixture.commandToken(), nonce, clock.getAsLong());
        if (consumed.isEmpty() || !(consumed.get() instanceof PreparedPilot prepared)
                || prepared.fixture() != fixture) {
            return failure(OutcomeCode.NONCE_INVALID.playerKey());
        }
        String readinessFailure = runtimeReadinessFailure();
        if (readinessFailure != null) return failure(readinessFailure);
        try {
            PilotOutcome outcome = runtime.confirmPilot(
                    new PilotConfirmation(fixture, actor, prepared.preparedRevision()));
            if (!outcome.started()) return failure(outcome.reason().playerKey());
            List<PlayerMessage> lines = new ArrayList<>();
            lines.add(message("message.playerengine.recovery.pilot.confirmed",
                    text(fixture.fixtureId()), text(outcome.operationId()), text(outcome.result().state().token())));
            lines.addAll(renderPilotResult(outcome.result()));
            return success(lines);
        } catch (RuntimeException unavailable) {
            return failure(OutcomeCode.RUNTIME_UNAVAILABLE.playerKey());
        }
    }

    private AdoptionBlocker validateAssessment(
            BoundedTicketView ticket,
            ActorContext actor,
            AdoptionAssessment assessment
    ) {
        if (!assessment.operationId().equals(ticket.operationId())
                || !assessment.ownerUuid().equals(ticket.ownerUuid())) return AdoptionBlocker.INCOMPATIBLE;
        if (!assessment.ownerOnline()) return AdoptionBlocker.OWNER_OFFLINE;
        if (!assessment.controlsSameBot()) return AdoptionBlocker.NOT_CONTROLLING_SAME_BOT;
        if (!assessment.sameWorld() || !assessment.worldId().equals(actor.worldId())) {
            return AdoptionBlocker.DIFFERENT_WORLD;
        }
        if (!assessment.closedCapabilitySet()) return AdoptionBlocker.INCOMPATIBLE;
        if (!assessment.storeCapacityAvailable()) return AdoptionBlocker.STORE_CAPACITY;
        if (assessment.authorizedDeadlineEpochMs() <= clock.getAsLong()) return AdoptionBlocker.DEADLINE_INVALID;
        return assessment.blocker();
    }

    private String runtimeReadinessFailure() {
        return switch (runtime.startupState()) {
            case READY -> null;
            case STARTUP_PENDING -> OutcomeCode.STARTUP_PENDING.playerKey();
            case UNAVAILABLE -> OutcomeCode.RUNTIME_UNAVAILABLE.playerKey();
        };
    }

    private boolean audit(ActorContext actor, OverrideAction action, UUID operationId) {
        runtime.recordOverride(new OverrideAuditToken(actor.kind(), actor.actorId(), action, operationId));
        return true;
    }

    private static CommandReply adoptionDenied(AdoptionBlocker blocker) {
        return failure("message.playerengine.recovery.tickets.adopt.denied", nested(blocker.playerKey()));
    }

    private static CommandReply success(PlayerMessage message) { return success(List.of(message)); }
    private static CommandReply success(List<PlayerMessage> messages) { return new CommandReply(true, messages); }
    private static CommandReply failure(String key, MessageArgument... args) {
        return new CommandReply(false, List.of(message(key, args)));
    }
    private static PlayerMessage message(String key, MessageArgument... args) {
        return new PlayerMessage(key, List.of(args));
    }
    private static MessageArgument.Text text(UUID value) { return new MessageArgument.Text(value.toString()); }
    private static MessageArgument.Text text(String value) { return new MessageArgument.Text(value); }
    private static MessageArgument.Number number(long value) { return new MessageArgument.Number(value); }
    private static MessageArgument.Nested nested(String key) { return new MessageArgument.Nested(key); }

    private static List<PlayerMessage> renderPilotResult(PilotResult result) {
        Objects.requireNonNull(result, "result");
        List<PlayerMessage> lines = new ArrayList<>();
        lines.add(message("message.playerengine.recovery.pilot.result.header",
                text(result.fixture().fixtureId()), text(result.state().token()),
                number(result.passedCount()), number(result.assertions().size()),
                text(result.failure().token())));
        for (PilotAssertion assertion : result.assertions()) {
            lines.add(message("message.playerengine.recovery.pilot.result.assertion",
                    text(assertion.code().token()), nested(assertion.status().playerKey()),
                    number(assertion.expected()), number(assertion.observed())));
        }
        return List.copyOf(lines);
    }

    public interface RuntimeAccess {
        boolean available();
        default RuntimeStartupState startupState() {
            return available() ? RuntimeStartupState.READY : RuntimeStartupState.UNAVAILABLE;
        }
        List<BoundedTicketView> listBoundedTickets();
        Optional<BoundedTicketView> findBoundedTicket(UUID operationId);
        void recordOverride(OverrideAuditToken auditToken);

        /** Must synchronously close the mutation gate before making cancellation terminal/idempotent. */
        CancelOutcome cancelTerminalAfterGateClose(CancelRequest request);

        /** Read-only: no ticket, gate, callback, lease, lineage, or world mutation is permitted here. */
        AdoptionAssessment prepareAdoptionReadOnly(UUID operationId, ActorContext actor);

        /** Atomically revalidates and creates entirely new operation/execution/attempt/completion/deadline lineage. */
        AdoptionOutcome confirmAdoptionNewLineage(AdoptionConfirmation confirmation);

        /** Read-only bounded precondition validation for one frozen fixture. */
        PilotAssessment preparePilotReadOnly(PilotFixture fixture, ActorContext actor);

        /** Arms only the selected frozen fixture and returns a bounded typed result. */
        PilotOutcome confirmPilot(PilotConfirmation confirmation);

        /** In-memory bounded pilot assertion registry; ordinary operations return empty. */
        default Optional<PilotResult> findPilotResult(UUID operationId) { return Optional.empty(); }

        static RuntimeAccess unavailable() {
            return new RuntimeAccess() {
                @Override public boolean available() { return false; }
                @Override public List<BoundedTicketView> listBoundedTickets() { return List.of(); }
                @Override public Optional<BoundedTicketView> findBoundedTicket(UUID operationId) {
                    return Optional.empty();
                }
                @Override public void recordOverride(OverrideAuditToken auditToken) {}
                @Override public CancelOutcome cancelTerminalAfterGateClose(CancelRequest request) {
                    throw new IllegalStateException("runtime unavailable");
                }
                @Override public AdoptionAssessment prepareAdoptionReadOnly(UUID operationId, ActorContext actor) {
                    throw new IllegalStateException("runtime unavailable");
                }
                @Override public AdoptionOutcome confirmAdoptionNewLineage(AdoptionConfirmation confirmation) {
                    throw new IllegalStateException("runtime unavailable");
                }
                @Override public PilotAssessment preparePilotReadOnly(PilotFixture fixture, ActorContext actor) {
                    throw new IllegalStateException("runtime unavailable");
                }
                @Override public PilotOutcome confirmPilot(PilotConfirmation confirmation) {
                    throw new IllegalStateException("runtime unavailable");
                }
            };
        }
    }

    public enum RuntimeStartupState { STARTUP_PENDING, READY, UNAVAILABLE }

    public record ActorContext(ActorKind kind, UUID actorId, int permissionLevel, String worldId) {
        public ActorContext {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(actorId, "actorId");
            if (permissionLevel < 0 || permissionLevel > ELEVATED_PERMISSION_LEVEL) {
                throw new IllegalArgumentException("permission level out of bounds");
            }
            worldId = RecoverySchema.requireNamespacedId(worldId, "actor worldId");
            if (kind == ActorKind.CONSOLE && !actorId.equals(CONSOLE_ACTOR_ID)) {
                throw new IllegalArgumentException("console actor identity mismatch");
            }
        }
        public static ActorContext player(UUID playerId, int permissionLevel, String worldId) {
            return new ActorContext(ActorKind.PLAYER, playerId, permissionLevel, worldId);
        }
        public static ActorContext console() {
            return new ActorContext(ActorKind.CONSOLE, CONSOLE_ACTOR_ID,
                    ELEVATED_PERMISSION_LEVEL, "playerengine:server_console");
        }
        public boolean isElevated() { return kind == ActorKind.CONSOLE || permissionLevel >= ELEVATED_PERMISSION_LEVEL; }
    }

    public enum ActorKind { PLAYER, CONSOLE }
    public enum OverrideAction { LIST_ALL, INSPECT_ALL, CANCEL_ALL }

    public record OverrideAuditToken(
            ActorKind actorKind,
            UUID actorId,
            OverrideAction action,
            UUID operationId
    ) {
        public OverrideAuditToken {
            Objects.requireNonNull(actorKind, "actorKind");
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(action, "action");
            if (action != OverrideAction.LIST_ALL && operationId == null) {
                throw new IllegalArgumentException("operation override requires operationId");
            }
        }
    }

    public record BoundedTicketView(
            UUID operationId,
            UUID ownerUuid,
            UUID botUuid,
            TicketState state,
            String currentStepId,
            String originalResumeStepId,
            String interruptionReasonToken,
            int claimCount,
            long claimedUnits,
            long totalDeficitUnits,
            List<DeficitEntry> deficits,
            String rewindFrontierStepId,
            List<String> replayStepIds,
            List<String> reacquisitionSlice,
            int recoveryRound,
            int attempts,
            long nextEligibleTick,
            long remainingDeadlineMillis,
            TerminalReason terminalOrAmbiguityReason,
            OutboxAcknowledgement outboxAcknowledgement,
            AdoptionBlocker adoptionBlocker
    ) {
        public BoundedTicketView {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(ownerUuid, "ownerUuid");
            Objects.requireNonNull(botUuid, "botUuid");
            Objects.requireNonNull(state, "state");
            currentStepId = requireOptionalStep(currentStepId, "currentStepId");
            originalResumeStepId = requireOptionalStep(originalResumeStepId, "originalResumeStepId");
            interruptionReasonToken = RecoverySchema.requireToken(
                    interruptionReasonToken, "interruptionReasonToken");
            if (claimCount < 0 || claimCount > RecoverySchema.MAX_CLAIMS) {
                throw new IllegalArgumentException("claimCount out of bounds");
            }
            RecoverySchema.requireUnits(claimedUnits, "claimedUnits");
            RecoverySchema.requireUnits(totalDeficitUnits, "totalDeficitUnits");
            deficits = boundedList(deficits, "deficits");
            rewindFrontierStepId = requireOptionalStep(rewindFrontierStepId, "rewindFrontierStepId");
            replayStepIds = boundedTokens(replayStepIds, true, "replayStepIds");
            reacquisitionSlice = boundedTokens(reacquisitionSlice, false, "reacquisitionSlice");
            if (recoveryRound < 0 || recoveryRound > RecoverySchema.MAX_RETRY_ATTEMPTS
                    || attempts < 0 || attempts > RecoverySchema.MAX_RETRY_ATTEMPTS) {
                throw new IllegalArgumentException("recovery counters out of bounds");
            }
            if (nextEligibleTick < 0L || remainingDeadlineMillis < 0L
                    || remainingDeadlineMillis > MAX_REMAINING_DEADLINE_MILLIS) {
                throw new IllegalArgumentException("ticket timing out of bounds");
            }
            Objects.requireNonNull(terminalOrAmbiguityReason, "terminalOrAmbiguityReason");
            Objects.requireNonNull(outboxAcknowledgement, "outboxAcknowledgement");
            Objects.requireNonNull(adoptionBlocker, "adoptionBlocker");
        }
    }

    public record DeficitEntry(String resourceToken, long units) {
        public DeficitEntry {
            resourceToken = RecoverySchema.requireNamespacedId(resourceToken, "deficit resourceToken");
            RecoverySchema.requireUnits(units, "deficit units");
            if (units == 0L) throw new IllegalArgumentException("deficit units must be positive");
        }
    }

    public enum TicketState {
        PLAN_ACCEPTING, RUNNING, QUIESCING, HANDOFF_PREPARED, HANDOFF_OWNED,
        INTERRUPTION_ACTIVE, PENDING_CASH_IN, VALIDATING, WAITING_CONTEXT,
        RESUME_READY, RECOVERY_PLANNED, REACQUIRING, REPLAYING, COMPLETING,
        SUCCEEDED, FAILED, CANCELLED, ORPHANED, QUARANTINED;
        public String token() { return name().toLowerCase(); }
    }

    public enum AdoptionBlocker {
        NONE("none"),
        NOT_ORIGINAL_OWNER("not_original_owner"),
        OWNER_OFFLINE("owner_offline"),
        NOT_CONTROLLING_SAME_BOT("not_controlling_same_bot"),
        DIFFERENT_WORLD("different_world"),
        OWNER_CANCELLED("owner_cancelled"),
        OWNER_DISCONNECTED("owner_disconnected"),
        OWNER_DESPAWNED("owner_despawned"),
        ORDERLY_SHUTDOWN("orderly_shutdown"),
        INCOMPATIBLE("incompatible"),
        AMBIGUOUS("ambiguous"),
        NON_REPLAYABLE("non_replayable"),
        NOT_ORPHANED("not_orphaned"),
        STORE_CAPACITY("store_capacity"),
        DEADLINE_INVALID("deadline_invalid");

        private final String token;
        AdoptionBlocker(String token) { this.token = RecoverySchema.requireToken(token, "adoption blocker"); }
        public String token() { return token; }
        public String playerKey() { return "message.playerengine.recovery.reason." + token; }
    }

    /** Controlled terminal/ambiguity outcomes exposed by inspect; never accepts a raw runtime reason. */
    public enum TerminalReason {
        NONE("none"),
        SUCCEEDED("succeeded"),
        CANCELLED("cancelled"),
        RETRY_EXHAUSTED("retry_exhausted"),
        UNSUPPORTED_REPLAY("unsupported_replay"),
        DEADLINE_EXPIRED("deadline_expired"),
        INCOMPATIBLE("incompatible"),
        AMBIGUITY("ambiguity"),
        TERMINAL_FAILURE("terminal_failure");

        private final String token;
        TerminalReason(String token) { this.token = RecoverySchema.requireToken(token, "terminal reason"); }
        public String token() { return token; }
        public String playerKey() {
            return "message.playerengine.recovery.tickets.inspect.terminal_reason." + token;
        }
    }

    public enum OutboxAcknowledgement {
        NOT_REQUIRED("not_required"),
        PENDING("pending"),
        ACKNOWLEDGED("acknowledged"),
        UNDELIVERABLE("undeliverable");
        private final String token;
        OutboxAcknowledgement(String token) {
            this.token = RecoverySchema.requireToken(token, "outbox acknowledgement");
        }
        public String token() { return token; }
        public String playerKey() {
            return "message.playerengine.recovery.tickets.inspect.outbox_state." + token;
        }
    }

    public record CancelRequest(UUID operationId, ActorContext actor, boolean override) {
        public CancelRequest {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(actor, "actor");
            if (override && !actor.isElevated()) throw new IllegalArgumentException("unauthorized cancel override");
        }
    }

    public record CancelOutcome(
            CancelStatus status,
            TicketState terminalState,
            OutcomeCode reason
    ) {
        public CancelOutcome {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(terminalState, "terminalState");
            Objects.requireNonNull(reason, "reason");
        }
    }
    public enum CancelStatus { REQUESTED, CANCELLED, ALREADY_TERMINAL, NOT_FOUND, REJECTED }

    public record AdoptionAssessment(
            UUID operationId,
            UUID ownerUuid,
            boolean ownerOnline,
            boolean controlsSameBot,
            boolean sameWorld,
            String worldId,
            boolean closedCapabilitySet,
            boolean storeCapacityAvailable,
            AdoptionBlocker blocker,
            long preparedRevision,
            long authorizedDeadlineEpochMs
    ) {
        public AdoptionAssessment {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(ownerUuid, "ownerUuid");
            worldId = RecoverySchema.requireNamespacedId(worldId, "assessment worldId");
            Objects.requireNonNull(blocker, "blocker");
            if (preparedRevision < 0L || authorizedDeadlineEpochMs <= 0L) {
                throw new IllegalArgumentException("adoption assessment bounds invalid");
            }
        }
    }

    public record AdoptionConfirmation(
            UUID originalOperationId,
            ActorContext actor,
            long preparedRevision,
            long authorizedDeadlineEpochMs
    ) {}

    public record AdoptionOutcome(boolean created, NewLineage newLineage, OutcomeCode reason) {
        public AdoptionOutcome {
            Objects.requireNonNull(reason, "reason");
            if (created != (newLineage != null)) throw new IllegalArgumentException("adoption outcome inconsistent");
        }
    }

    public record NewLineage(
            UUID operationId,
            UUID executionId,
            UUID attemptId,
            UUID completionReceiptId,
            long deadlineEpochMs
    ) {
        public NewLineage {
            Set<UUID> identities = new HashSet<>(List.of(operationId, executionId, attemptId, completionReceiptId));
            if (identities.size() != 4 || identities.contains(null) || deadlineEpochMs <= 0L) {
                throw new IllegalArgumentException("new adoption lineage invalid");
            }
        }
    }

    public record PilotAssessment(
            boolean allowed,
            List<PilotPrecondition> preconditions,
            long preparedRevision,
            OutcomeCode reason
    ) {
        public PilotAssessment {
            preconditions = boundedPilotList(preconditions, "pilot preconditions");
            if (preparedRevision < 0L) throw new IllegalArgumentException("pilot revision invalid");
            Objects.requireNonNull(reason, "reason");
            if (allowed != preconditions.stream().allMatch(PilotPrecondition::passed)) {
                throw new IllegalArgumentException("pilot assessment/precondition mismatch");
            }
        }
    }

    public record PilotPrecondition(PilotPreconditionCode code, boolean passed) {
        public PilotPrecondition { Objects.requireNonNull(code, "code"); }
    }

    public enum PilotPreconditionCode {
        FIXTURE_SUPPORTED("fixture_supported"),
        TEST_HOOK_AVAILABLE("test_hook_available"),
        WORLD_READY("world_ready"),
        STORE_CAPACITY("store_capacity"),
        FROZEN_CONTRACT_ELIGIBLE("frozen_contract_eligible"),
        SIX_REACHABLE_OAK_LOG_BLOCKS("six_reachable_oak_log_blocks"),
        FURNACE_AVAILABLE("furnace_available"),
        COAL_AVAILABLE("coal_available"),
        STARTING_OAK_LOGS_EMPTY("starting_oak_logs_empty"),
        LOGS_EXCLUDED_AS_FUEL("logs_excluded_as_fuel"),
        GATHER_CONTEXT_READY("gather_context_ready"),
        FARM_CENTER_FROZEN("farm_center_frozen"),
        FARM_MUTATION_AVAILABLE("farm_mutation_available");
        private final String token;
        PilotPreconditionCode(String token) { this.token = token; }
        public String playerKey() { return "message.playerengine.recovery.pilot.precondition." + token; }
    }

    public record PilotConfirmation(PilotFixture fixture, ActorContext actor, long preparedRevision) {}

    public record PilotOutcome(boolean started, UUID operationId, PilotResult result, OutcomeCode reason) {
        public PilotOutcome {
            if (started != (operationId != null && result != null)) {
                throw new IllegalArgumentException("pilot outcome inconsistent");
            }
            if (result != null && !operationId.equals(result.operationId())) {
                throw new IllegalArgumentException("pilot outcome/result identity mismatch");
            }
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** Bounded in-memory result emitted by the executable runtime pilots. */
    public record PilotResult(
            PilotFixture fixture,
            UUID operationId,
            PilotResultState state,
            PilotFailure failure,
            List<PilotAssertion> assertions
    ) {
        public PilotResult {
            Objects.requireNonNull(fixture, "fixture");
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(failure, "failure");
            assertions = boundedPilotList(assertions, "pilot assertions");
            Set<PilotAssertionCode> codes = new HashSet<>();
            for (PilotAssertion assertion : assertions) {
                if (!codes.add(assertion.code())) {
                    throw new IllegalArgumentException("duplicate pilot assertion code");
                }
            }
            if ((state == PilotResultState.PASSED) != (failure == PilotFailure.NONE
                    && !assertions.isEmpty()
                    && assertions.stream().allMatch(value -> value.status() == PilotAssertionStatus.PASS))) {
                if (state == PilotResultState.PASSED) {
                    throw new IllegalArgumentException("passed pilot contains incomplete assertions");
                }
            }
            if (state == PilotResultState.FAILED && failure == PilotFailure.NONE) {
                throw new IllegalArgumentException("failed pilot requires a typed failure");
            }
        }

        public long passedCount() {
            return assertions.stream().filter(value -> value.status() == PilotAssertionStatus.PASS).count();
        }
    }

    public record PilotAssertion(
            PilotAssertionCode code,
            PilotAssertionStatus status,
            long expected,
            long observed
    ) {
        public PilotAssertion {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(status, "status");
            if (expected < 0L || observed < 0L
                    || expected > RecoverySchema.MAX_RESOURCE_UNITS
                    || observed > RecoverySchema.MAX_RESOURCE_UNITS) {
                throw new IllegalArgumentException("pilot assertion evidence out of bounds");
            }
        }
    }

    public enum PilotAssertionStatus {
        PENDING("pending"), PASS("pass"), FAIL("fail");
        private final String token;
        PilotAssertionStatus(String token) { this.token = token; }
        public String token() { return token; }
        public String playerKey() { return "message.playerengine.recovery.pilot.result.status." + token; }
    }

    public enum PilotResultState {
        PREPARED, ARMED, INTERRUPT_REQUESTED, INTERRUPTION_ACTIVE, MUTATION_APPLIED,
        CASHING_IN, VALIDATING, RECOVERY_PLANNED, RECOVERING, RESUMED, COMPLETED,
        PASSED, FAILED;
        public String token() { return name().toLowerCase(); }
    }

    public enum PilotFailure {
        NONE, PRECONDITION_DRIFT, START_REJECTED, HOOK_CONTROL_FAILED, HANDOFF_FAILED,
        MUTATION_FAILED, CASH_IN_FAILED, IDENTITY_DRIFT, ASSERTION_FAILED, TERMINAL_FAILED;
        public String token() { return name().toLowerCase(); }
    }

    public enum PilotAssertionCode {
        HOOK_ONE_SHOT,
        ATTESTED_INTERRUPT,
        NEXT_STEP_GATE_CLOSED,
        SMELT_ZERO_DEBIT_BEFORE_HANDOFF,
        SAME_TICKET_CASH_IN,
        OPERATION_ID_UNCHANGED,
        EXECUTION_ID_UNCHANGED,
        COMPLETION_ID_UNCHANGED,
        DEADLINE_UNCHANGED,
        CALLBACK_ONCE,
        NO_DEFICIT_ZERO,
        NO_DEFICIT_NO_RECOVERY_ACTION,
        ACTIVE_CURSOR_PRESERVED,
        COMPLETED_PREFIX_PRESERVED,
        MATERIAL_DEMAND_FOUR,
        MATERIAL_LIVE_TWO,
        MATERIAL_DEFICIT_TWO,
        MATERIAL_SINGLE_RECOVERY_ACTION,
        MATERIAL_RECOVERY_TARGET_TWO,
        MATERIAL_DEFICIT_CLEARED,
        ORIGINAL_RESUME_SMELT_LOGS,
        MATERIAL_LOSS_TWO,
        MATERIAL_DEBIT_FOUR,
        MATERIAL_CHARCOAL_FOUR,
        RECIPE_FINGERPRINT_ACCEPTED,
        LOGS_EXCLUDED_AS_FUEL,
        GATHER_FILTERS_PRESERVED,
        GATHER_BOUNDS_PRESERVED,
        GATHER_LIVE_RECONCILED,
        GATHER_CASH_IN_REPLAY_PLANNED,
        GATHER_RECONCILIATION_DIGEST_PRESENT,
        GATHER_TRANSIENT_IDENTITIES_ABSENT,
        FARM_CENTER_PRESERVED,
        FARM_SETTLED_EFFECT_PRESENT,
        FARM_SETTLED_EFFECT_IDENTITIES_STABLE,
        FARM_LIVE_SKIP_VERIFIED;

        public String token() { return name().toLowerCase(); }
    }

    public enum OutcomeCode {
        OK("message.playerengine.recovery.reason.none"),
        STARTUP_PENDING("message.playerengine.recovery.startup_pending"),
        RUNTIME_UNAVAILABLE("message.playerengine.recovery.runtime_unavailable"),
        NOT_FOUND("message.playerengine.recovery.tickets.not_found"),
        UNAUTHORIZED("message.playerengine.recovery.unauthorized"),
        NONCE_INVALID("message.playerengine.recovery.nonce_invalid"),
        NONCE_CAPACITY("message.playerengine.recovery.nonce_capacity"),
        TEST_HOOKS_DISABLED("message.playerengine.recovery.pilot.disabled"),
        INCOMPATIBLE("message.playerengine.recovery.reason.incompatible"),
        AMBIGUOUS("message.playerengine.recovery.reason.ambiguous"),
        NON_REPLAYABLE("message.playerengine.recovery.reason.non_replayable"),
        DEADLINE_EXPIRED("message.playerengine.recovery.reason.deadline_invalid"),
        STORE_CAPACITY("message.playerengine.recovery.reason.store_capacity"),
        CANCEL_REJECTED("message.playerengine.recovery.reason.cancel_rejected"),
        PRECONDITION_FAILED("message.playerengine.recovery.pilot.precondition_failed");
        private final String playerKey;
        OutcomeCode(String playerKey) { this.playerKey = playerKey; }
        public String playerKey() { return playerKey; }
    }

    public record PlayerMessage(String key, List<MessageArgument> arguments) {
        public PlayerMessage {
            key = RecoverySchema.requireAscii(key, 1, 128, "translation key");
            arguments = List.copyOf(Objects.requireNonNull(arguments, "arguments"));
            if (arguments.size() > 8) throw new IllegalArgumentException("message argument count out of bounds");
        }
    }

    public sealed interface MessageArgument permits MessageArgument.Text, MessageArgument.Number,
            MessageArgument.Nested {
        record Text(String value) implements MessageArgument {
            public Text { value = RecoverySchema.requireAscii(value, 1, 128, "message text argument"); }
        }
        record Number(long value) implements MessageArgument {}
        record Nested(String translationKey) implements MessageArgument {
            public Nested {
                translationKey = RecoverySchema.requireAscii(translationKey, 1, 128, "nested translation key");
            }
        }
    }

    public record CommandReply(boolean success, List<PlayerMessage> messages) {
        public CommandReply {
            messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
            if (messages.isEmpty() || messages.size() > 64) {
                throw new IllegalArgumentException("command reply line count out of bounds");
            }
        }
    }

    private static String requireOptionalStep(String value, String field) {
        if ("none".equals(value)) return value;
        return RecoverySchema.requireStepId(value, field);
    }

    private static <T> List<T> boundedList(List<T> values, String field) {
        Objects.requireNonNull(values, field);
        if (values.size() > MAX_INSPECT_VECTOR) throw new IllegalArgumentException(field + " too large");
        return List.copyOf(values);
    }

    private static <T> List<T> boundedPilotList(List<T> values, String field) {
        Objects.requireNonNull(values, field);
        if (values.isEmpty() || values.size() > MAX_PILOT_VECTOR) {
            throw new IllegalArgumentException(field + " size out of bounds");
        }
        List<T> result = List.copyOf(values);
        result.forEach(value -> Objects.requireNonNull(value, field + " member"));
        return result;
    }

    private static List<String> boundedTokens(List<String> values, boolean stepIds, String field) {
        List<String> result = boundedList(values, field);
        for (String value : result) {
            if (stepIds) RecoverySchema.requireStepId(value, field);
            else RecoverySchema.requireAscii(value, 1, RecoverySchema.MAX_NAMESPACED_ID_CHARS, field);
        }
        return result;
    }
}
