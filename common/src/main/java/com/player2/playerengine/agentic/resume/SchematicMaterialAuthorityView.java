package com.player2.playerengine.agentic.resume;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Typed material-authority projection handed to a schematic task factory.
 *
 * <p>This is intentionally a projection, not a second ledger.  The durable claim service remains
 * the authority; the projection only proves which persisted claims and live-custody epoch were
 * rehydrated before a resumed task may perform a post-claim effect.
 */
public record SchematicMaterialAuthorityView(
        UUID operationId,
        List<DesiredClaim> persistedClaims,
        ReconciliationReport liveReconciliation,
        long allocationEpoch,
        RestorePhase phase,
        String reasonToken
) {
    private static final Set<String> POST_CLAIM_PHASE_TOKENS = Set.of(
            "BUILD_LAYER", "VERIFY", "CLEAN", "FINALIZE", "BUILD", "REPAIR",
            "PLACEMENT", "MUTATING", "DEBITING", "VERIFYING", "COMPLETE");

    public SchematicMaterialAuthorityView {
        operationId = RecoveryIds.require(operationId, "material operationId");
        persistedClaims = List.copyOf(Objects.requireNonNull(persistedClaims, "persistedClaims"));
        if (persistedClaims.size() > RecoverySchema.MAX_CLAIMS) {
            throw new IllegalArgumentException("material claim projection cap exceeded");
        }
        if (allocationEpoch < 0L) throw new IllegalArgumentException("negative material epoch");
        Objects.requireNonNull(phase, "material restore phase");
        reasonToken = RecoverySchema.requireToken(reasonToken, "material restore reason");
        if (phase == RestorePhase.POST_CLAIM_READY) {
            if (liveReconciliation == null || !liveReconciliation.authorizes(allocationEpoch)) {
                throw new IllegalArgumentException("post-claim material view is not fresh");
            }
        }
        if (phase == RestorePhase.CLAIMS_REHYDRATED && liveReconciliation == null) {
            throw new IllegalArgumentException("rehydrated material view requires live evidence");
        }
    }

    public boolean readyForPostClaimEffect() {
        return phase == RestorePhase.POST_CLAIM_READY
                && liveReconciliation != null
                && liveReconciliation.authorizes(allocationEpoch);
    }

    public boolean claimsMatch(List<DesiredClaim> expected) {
        return persistedClaims.equals(List.copyOf(Objects.requireNonNull(expected, "expected")));
    }

    /**
     * Common execution fence for a checkpoint whose next action may consume or reconcile claims.
     * The caller must pass the claims held by the sole durable authority; an empty or stale
     * projection therefore cannot accidentally authorize a post-claim effect.
     */
    public static boolean permitsPostClaimEffect(
            RecoveryCheckpoint checkpoint,
            List<DesiredClaim> expectedClaims,
            SchematicMaterialAuthorityView view
    ) {
        return view != null
                && view.claimsMatch(expectedClaims)
                && (!requiresPostClaimAuthority(checkpoint) || view.readyForPostClaimEffect());
    }

    /**
     * Retained reattachment is stricter than initial admission: if claims already exist, the
     * durable authority must have been rehydrated even when the cursor is still pre-effect.
     */
    public static boolean permitsRetainedTask(
            RecoveryCheckpoint checkpoint,
            List<DesiredClaim> expectedClaims,
            SchematicMaterialAuthorityView view
    ) {
        if (!permitsPostClaimEffect(checkpoint, expectedClaims, view)) return false;
        return view.readyForPostClaimEffect() || expectedClaims.isEmpty();
    }

    /**
     * Returns whether the persisted cursor is beyond the pre-claim admission boundary.
     * Schematic tasks may encode their finer phase in typed checkpoint state; those phases must
     * also prove material custody before a retained task can be reconstructed.
     */
    public static boolean requiresPostClaimAuthority(RecoveryCheckpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        if (checkpoint.phase() != RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS) return true;
        for (String key : List.of("phase", "step_phase", "build_phase", "restore_phase")) {
            TypedValue value = checkpoint.state().get(key);
            if (value instanceof TypedValue.TokenValue token
                    && POST_CLAIM_PHASE_TOKENS.contains(token.value().toUpperCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        TypedValue claimsRequired = checkpoint.state().get("claims_required");
        return claimsRequired instanceof TypedValue.BooleanValue bool && bool.value();
    }

    /** The restore phase is explicit so a task cannot treat a stale/empty projection as authority. */
    public enum RestorePhase {
        BEFORE_CLAIMS,
        CLAIMS_REHYDRATED,
        POST_CLAIM_READY,
        BLOCKED
    }

    public enum RehydrateStatus { READY, PENDING, REJECTED }

    public record RehydrateResult(
            RehydrateStatus status,
            SchematicMaterialAuthorityView view,
            String reasonToken
    ) {
        public RehydrateResult {
            Objects.requireNonNull(status, "rehydrate status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "rehydrate reason");
            if ((status == RehydrateStatus.READY) != (view != null)) {
                throw new IllegalArgumentException("rehydrate status/view mismatch");
            }
        }

        public boolean ready() { return status == RehydrateStatus.READY; }

        public static RehydrateResult ready(SchematicMaterialAuthorityView view) {
            return new RehydrateResult(RehydrateStatus.READY, view, "material_authority_ready");
        }

        public static RehydrateResult pending(String reason) {
            return new RehydrateResult(RehydrateStatus.PENDING, null, reason);
        }

        public static RehydrateResult rejected(String reason) {
            return new RehydrateResult(RehydrateStatus.REJECTED, null, reason);
        }
    }

    /** Initial preparation may carry claims but must not claim that custody was observed. */
    public static SchematicMaterialAuthorityView beforeClaims(
            UUID operationId,
            List<DesiredClaim> claims,
            long allocationEpoch
    ) {
        return new SchematicMaterialAuthorityView(operationId, claims, null, allocationEpoch,
                RestorePhase.BEFORE_CLAIMS, "material_authority_not_yet_observed");
    }

    /**
     * Rehydrates the single durable authority from persisted ticket claims and the live custody
     * observer owned by {@link ClaimBackedReservationService}.  No aggregate material service is
     * created here.
     */
    public static RehydrateResult rehydrate(
            UUID operationId,
            ClaimBackedReservationService authority,
            ChainTicket.ClaimGroup persistedClaims,
            RecoveryCheckpoint checkpoint
    ) {
        return rehydrate(operationId, authority, persistedClaims, checkpoint, false, false);
    }

    /** Both terminal outcomes may retry report writes; only success forces post-claim evidence. */
    public static RehydrateResult rehydrateForTerminalCapture(
            UUID operationId, ClaimBackedReservationService authority,
            ChainTicket.ClaimGroup persistedClaims, RecoveryCheckpoint checkpoint, boolean successful
    ) {
        return rehydrate(operationId, authority, persistedClaims, checkpoint, successful, true);
    }

    private static RehydrateResult rehydrate(
            UUID operationId, ClaimBackedReservationService authority,
            ChainTicket.ClaimGroup persistedClaims, RecoveryCheckpoint checkpoint,
            boolean completed, boolean terminalCapture
    ) {
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(persistedClaims, "persistedClaims");
        Objects.requireNonNull(checkpoint, "checkpoint");
        operationId = RecoveryIds.require(operationId, "material operationId");
        if (!authority.operationId().equals(operationId)) {
            return RehydrateResult.rejected("material_authority_identity_invalid");
        }
        if (!authority.desiredClaims().equals(persistedClaims.desiredClaims())) {
            return RehydrateResult.rejected("material_claim_projection_drift");
        }
        boolean postClaim = completed || requiresPostClaimAuthority(checkpoint)
                || !persistedClaims.effectIntents().isEmpty()
                || !persistedClaims.creditIntents().isEmpty()
                || persistedClaims.desiredClaims().stream().anyMatch(claim -> claim.reconciledUnits() > 0L);
        if (!postClaim && persistedClaims.desiredClaims().isEmpty()) {
            return RehydrateResult.ready(beforeClaims(
                    authority.operationId(), persistedClaims.desiredClaims(), authority.allocationEpoch()));
        }
        ClaimBackedReservationService.RecountResult recount = terminalCapture
                ? authority.recountForTerminalCapture() : authority.recount();
        return switch (recount.status()) {
            case FRESH -> {
                ReconciliationReport report = recount.report();
                if (report == null || !report.authorizes(authority.allocationEpoch())) {
                    yield RehydrateResult.rejected("material_reconciliation_epoch_invalid");
                }
                yield RehydrateResult.ready(new SchematicMaterialAuthorityView(
                        authority.operationId(), persistedClaims.desiredClaims(), report,
                        authority.allocationEpoch(), RestorePhase.POST_CLAIM_READY,
                        "material_authority_rehydrated"));
            }
            case PERSIST_PENDING -> RehydrateResult.pending("schematic_material_authority_pending");
            case AUTHORITY_LOST -> RehydrateResult.rejected("material_authority_lost");
            default -> RehydrateResult.rejected("material_reconciliation_unavailable");
        };
    }
}
