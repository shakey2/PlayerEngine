package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.ClaimAllocation;
import com.player2.playerengine.agentic.resume.ClaimDeficit;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.ReconciliationReport;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.SetupFarmRecoveryAdapter;
import com.player2.playerengine.agentic.resume.StepBoundaryRecord;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.commands.ChainTicketCommandService.TicketState;
import com.player2.playerengine.commands.RecoveryPilotFixtures;
import com.player2.playerengine.commands.RecoveryPilotRuntime;
import com.player2.playerengine.commands.RecoveryPilotRuntime.GatherCashInOutcome;
import com.player2.playerengine.commands.RecoveryPilotRuntime.GatherCashInReconciliation;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/** Redacts a durable ticket into the bounded fields consumed by {@link RecoveryPilotRuntime}. */
final class RecoveryPilotTicketObservation {
    private RecoveryPilotTicketObservation() {}

    static RecoveryPilotRuntime.Observation from(ChainTicket ticket) {
        return from(ticket, null);
    }

    static RecoveryPilotRuntime.Observation from(
            ChainTicket ticket, PlayerEngineController controller) {
        RecoveryCheckpoint current = ticket.checkpoint().current();
        if (current == null) throw new IllegalArgumentException("pilot ticket has no current checkpoint");
        int completedPrefix = 0;
        boolean mineBoundary = false;
        Set<String> completedSteps = new HashSet<>();
        for (StepBoundaryRecord boundary : ticket.checkpoint().boundaryRecords()) {
            if (boundary.kind() != StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE) continue;
            completedSteps.add(boundary.stepId());
            if (RecoveryPilotFixtures.MINE_STEP_ID.equals(boundary.stepId())) mineBoundary = true;
        }
        while (completedSteps.contains(stepAt(ticket, completedPrefix))) completedPrefix++;

        ClaimProjection material = materialProjection(ticket);
        RecoveryProjection recovery = recoveryProjection(ticket);
        ReceiptProjection receipts = receiptProjection(ticket);
        StepRecoveryContract gather = contract(ticket, RecoveryPilotFixtures.GATHER_STEP_ID);
        Map<String, TypedValue> state = current.state();
        boolean gatherFilters = gather != null && gather.canonicalArgs().get("filters")
                instanceof TypedValue.ResourceListValue values
                && values.values().size() == 1
                && RecoveryPilotFixtures.OAK_LOG_ITEM_ID.equals(values.values().get(0).resourceId())
                && state.get("identity") instanceof TypedValue.DigestValue;
        boolean gatherBounds = gather != null
                && count(gather.canonicalArgs(), "max_items") == 4L
                && token(gather.canonicalArgs(), "radius").equals("8.0")
                && token(gather.canonicalArgs(), "timeout_seconds").equals("120.0")
                && count(state, "maximum_items") == 4L
                && count(state, "maximum_stacks") == 4L
                && count(state, "radius_milli") == 8_000L
                && count(state, "timeout_millis") == 120_000L;
        boolean gatherTransientAbsent = state.keySet().stream().noneMatch(
                key -> Set.of("entity_id", "active_child", "blacklist", "origin_baseline", "path")
                        .contains(key));
        TypedValue farmCenterValue = state.containsKey("frozen_center")
                ? state.get("frozen_center") : state.get("center");
        boolean farmCenterPresent = farmCenterValue instanceof TypedValue.CoordinateValue;
        long farmCenter = coordinate(farmCenterValue);
        FarmProjection farm = farmProjection(ticket, current, controller);
        boolean terminal = ticket.state().isTerminal() && ticket.completion().isDurablyComplete();
        boolean succeeded = terminal && ticket.completion().terminalOutcome().terminalState()
                == ChainTicketState.SUCCEEDED;
        String resumeStep = ticket.checkpoint().originalResumeStepId();
        return new RecoveryPilotRuntime.Observation(
                ticket.operationId(), ticket.identity().executionId(),
                ticket.identity().completionReceiptId(), ticket.budget().absoluteHardDeadlineEpochMs(),
                current.attemptId(), TicketState.valueOf(ticket.state().name()),
                current.activeStepId(), current.cursor(), resumeStep,
                ticket.checkpoint().originalResumeCursor(), completedPrefix, mineBoundary,
                false, material.demandUnits, material.reconciliationPresent,
                material.liveUnits, material.deficitUnits, recovery.actionCount,
                recovery.stepId, recovery.targetUnits, receipts.oakDebits,
                receipts.charcoalCredits, recipeFingerprintPresent(ticket),
                gatherFilters, gatherBounds, gatherTransientAbsent,
                farmCenterPresent, farmCenter, farm.settledMutationUnits,
                farm.settledEffectIds, farm.liveVerifiedEffectIds,
                terminal, succeeded);
    }

    /** Evidence from the ticket returned by the actual committed cash-in transition. */
    static GatherCashInReconciliation gatherCashInReconciliation(ChainTicket ticket) {
        ReconciliationReport report = ticket.claims().lastReconciliation();
        if (report == null || report.freshness() != ReconciliationReport.Freshness.FRESH
                || !report.authorizes(report.observationEpoch())) {
            throw new IllegalArgumentException("gather cash-in reconciliation is not fresh");
        }
        RecoveryOverlay overlay = ticket.recovery().overlay();
        GatherCashInOutcome outcome;
        String replayStep = "none";
        long replayUnits = 0L;
        if (ticket.state() == ChainTicketState.RECOVERY_PLANNED && overlay != null) {
            List<RecoveryOverlay.ReplayAction> gatherActions = overlay.actions().stream()
                    .filter(RecoveryOverlay.ReplayAction.class::isInstance)
                    .map(RecoveryOverlay.ReplayAction.class::cast)
                    .filter(action -> RecoveryPilotFixtures.GATHER_STEP_ID.equals(action.stepId()))
                    .toList();
            if (gatherActions.size() != 1) {
                throw new IllegalArgumentException("gather cash-in replay action is not exact");
            }
            RecoveryOverlay.ReplayAction replay = gatherActions.get(0);
            outcome = GatherCashInOutcome.REPLAY_PLANNED;
            replayStep = replay.stepId();
            replayUnits = replay.outstandingUnits();
        } else if (ticket.state() == ChainTicketState.RUNNING && overlay == null) {
            outcome = GatherCashInOutcome.RESUME_ORIGINAL;
        } else if (ticket.state() == ChainTicketState.WAITING_CONTEXT) {
            outcome = GatherCashInOutcome.WAITING_CONTEXT;
        } else if (ticket.state().isTerminal()) {
            outcome = GatherCashInOutcome.TERMINAL_FAILURE;
        } else {
            throw new IllegalArgumentException("gather cash-in outcome is not committed");
        }
        return new GatherCashInReconciliation(outcome, report.digest().sha256(),
                report.observationEpoch(), replayStep, replayUnits);
    }

    private static ClaimProjection materialProjection(ChainTicket ticket) {
        DesiredClaim oakClaim = ticket.claims().desiredClaims().stream()
                .filter(claim -> RecoveryPilotFixtures.SMELT_STEP_ID.equals(claim.consumerStepId())
                        && claim.claim().selector().species().stream().anyMatch(resource ->
                        RecoveryPilotFixtures.OAK_LOG_ITEM_ID.equals(resource.resourceId())))
                .findFirst().orElse(null);
        if (oakClaim == null) return new ClaimProjection(0L, false, 0L, 0L);
        ReconciliationReport report = ticket.claims().lastReconciliation();
        if (report == null) {
            return new ClaimProjection(oakClaim.claim().requiredUnits(), false, 0L, 0L);
        }
        long live = 0L;
        for (ClaimAllocation allocation : report.allocations()) {
            if (allocation.claimId().equals(oakClaim.claimId())) live = allocation.allocatedUnits();
        }
        long deficit = 0L;
        for (ClaimDeficit missing : report.deficits()) {
            if (missing.claimId().equals(oakClaim.claimId())) deficit = missing.missingUnits();
        }
        return new ClaimProjection(oakClaim.claim().requiredUnits(), true, live, deficit);
    }

    private static RecoveryProjection recoveryProjection(ChainTicket ticket) {
        RecoveryOverlay overlay = ticket.recovery().overlay();
        if (overlay == null || overlay.actions().isEmpty()) {
            return new RecoveryProjection(0, "none", 0L);
        }
        int matches = 0;
        long target = 0L;
        String step = "none";
        for (RecoveryOverlay.Action action : overlay.actions()) {
            if (action instanceof RecoveryOverlay.ReplayAction replay) {
                matches++;
                step = replay.stepId();
                target = replay.outstandingUnits();
            } else if (action instanceof RecoveryOverlay.ReacquireAction reacquire) {
                matches++;
                step = reacquire.consumerStepId();
                target = reacquire.outstandingUnits();
            }
        }
        return new RecoveryProjection(matches, step, target);
    }

    private static ReceiptProjection receiptProjection(ChainTicket ticket) {
        long oakDebits = 0L;
        long charcoalCredits = 0L;
        for (ResourceReceipt receipt : ticket.checkpoint().receiptLedger()) {
            if (!(receipt.payload() instanceof ResourceReceipt.ResourceDelta delta)) continue;
            if (delta.kind() == ResourceReceipt.DeltaKind.DEBIT
                    && RecoveryPilotFixtures.OAK_LOG_ITEM_ID.equals(delta.resource().resourceId())) {
                oakDebits = Math.addExact(oakDebits, delta.units());
            } else if (delta.kind() == ResourceReceipt.DeltaKind.CREDIT
                    && RecoveryPilotFixtures.CHARCOAL_ITEM_ID.equals(delta.resource().resourceId())) {
                charcoalCredits = Math.addExact(charcoalCredits, delta.units());
            }
        }
        return new ReceiptProjection(oakDebits, charcoalCredits);
    }

    private static FarmProjection farmProjection(
            ChainTicket ticket,
            RecoveryCheckpoint current,
            PlayerEngineController controller
    ) {
        if (!RecoveryPilotFixtures.FARM_STEP_ID.equals(current.activeStepId())) {
            return FarmProjection.EMPTY;
        }
        long settledMutationUnits = Math.max(0L, count(current.state(), "settled_mutations"));
        Map<UUID, ResourceReceipt.WorldMutation> settledByEffect = new LinkedHashMap<>();
        for (ResourceReceipt receipt : current.settledReceipts()) {
            if (!RecoveryPilotFixtures.FARM_STEP_ID.equals(receipt.stepId())
                    || receipt.sequence() >= SetupFarmRecoveryAdapter.MAX_FARM_EVIDENCE_SEQUENCE
                    || !(receipt.payload() instanceof ResourceReceipt.WorldMutation mutation)) {
                continue;
            }
            ResourceReceipt.WorldMutation prior = settledByEffect.putIfAbsent(
                    mutation.worldEffectId(), mutation);
            if (prior != null && !prior.equals(mutation)) {
                throw new IllegalArgumentException("farm settled effect identity is ambiguous");
            }
        }
        List<UUID> settledIds = settledByEffect.keySet().stream()
                .sorted(Comparator.naturalOrder()).toList();
        if (controller == null || controller.getWorld() == null || settledIds.isEmpty()) {
            return new FarmProjection(settledMutationUnits, settledIds, List.of());
        }
        SetupFarmRecoveryAdapter.LiveObservation live =
                new SetupFarmLiveTaskRecoveryBridge().observeLive(
                        ticket.operationId(), current, controller);
        List<UUID> verified = new ArrayList<>();
        for (SetupFarmRecoveryAdapter.LiveMutationObservation observation : live.mutations()) {
            ResourceReceipt.WorldMutation settled = settledByEffect.get(observation.effectId());
            if (settled == null || !observation.loaded()
                    || !ticket.operationId().equals(observation.operationId())
                    || !settled.target().equals(observation.target())
                    || !settled.afterFingerprint().equals(observation.stateFingerprint())) {
                continue;
            }
            verified.add(observation.effectId());
        }
        verified = verified.stream().distinct().sorted().toList();
        return new FarmProjection(settledMutationUnits, settledIds, verified);
    }

    private static boolean recipeFingerprintPresent(ChainTicket ticket) {
        StepRecoveryContract smelt = contract(ticket, RecoveryPilotFixtures.SMELT_STEP_ID);
        return smelt != null && smelt.canonicalArgs().get("recipe_fingerprint")
                instanceof TypedValue.DigestValue digest
                && "sha256".equals(digest.algorithm()) && digest.digest().length() == 64;
    }

    private static StepRecoveryContract contract(ChainTicket ticket, String stepId) {
        return ticket.plan().snapshot().steps().stream()
                .filter(step -> step.stepId().equals(stepId)).findFirst().orElse(null);
    }

    private static String stepAt(ChainTicket ticket, int order) {
        if (order < 0 || order >= ticket.plan().snapshot().steps().size()) return "none";
        return ticket.plan().snapshot().steps().get(order).stepId();
    }

    private static long count(Map<String, TypedValue> state, String key) {
        TypedValue value = state.get(key);
        return value instanceof TypedValue.CountValue count ? count.value() : -1L;
    }

    private static String token(Map<String, TypedValue> state, String key) {
        TypedValue value = state.get(key);
        return value instanceof TypedValue.TokenValue token ? token.value() : "";
    }

    private static long coordinate(TypedValue value) {
        if (!(value instanceof TypedValue.CoordinateValue coordinate)) return 0L;
        return BlockPos.asLong(coordinate.x(), coordinate.y(), coordinate.z());
    }

    private record ClaimProjection(long demandUnits, boolean reconciliationPresent,
                                   long liveUnits, long deficitUnits) {}
    private record RecoveryProjection(int actionCount, String stepId, long targetUnits) {}
    private record ReceiptProjection(long oakDebits, long charcoalCredits) {}
    private record FarmProjection(
            long settledMutationUnits,
            List<UUID> settledEffectIds,
            List<UUID> liveVerifiedEffectIds
    ) {
        private static final FarmProjection EMPTY = new FarmProjection(0L, List.of(), List.of());
    }
}
