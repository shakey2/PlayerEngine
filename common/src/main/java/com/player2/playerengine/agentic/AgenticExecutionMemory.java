package com.player2.playerengine.agentic;

import com.player2.playerengine.agentic.elliegps.WaypointOriginEvidence;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Per-run agentic execution memory shared across steps in one plan. */
public final class AgenticExecutionMemory {

    // -------------------------------------------------------------------------
    // Storage target (set by ResolveStorageChestTask)
    // -------------------------------------------------------------------------

    private AgenticStorageTarget storageTarget;

    public Optional<AgenticStorageTarget> storageTarget() {
        return Optional.ofNullable(storageTarget);
    }

    public void setStorageTarget(AgenticStorageTarget target) {
        this.storageTarget = target;
    }

    public void clearStorageTarget() {
        this.storageTarget = null;
    }

    // -------------------------------------------------------------------------
    // Waypoint origin evidence (set by WS3 / ResolveStorageChestTask)
    //
    // Captured at target-confirm time, BEFORE any deposit opens the container,
    // so the Tier 2 loot-table marker is never destroyed before evaluation.
    // WS6 reads this in WaypointAutoRegistrar.afterDeposit to decide whether
    // to attempt auto-registration. Stored separately from AgenticStorageTarget
    // so that record's shape is untouched (plan invariant).
    // -------------------------------------------------------------------------

    private WaypointOriginEvidence waypointOriginEvidence;

    /**
     * Returns the captured waypoint origin evidence for the current run, or
     * {@link Optional#empty()} when no evidence has been captured yet.
     */
    public Optional<WaypointOriginEvidence> waypointOriginEvidence() {
        return Optional.ofNullable(waypointOriginEvidence);
    }

    /**
     * Stores the waypoint origin evidence captured at resolve time.
     * Must be called on the server thread before any deposit contact with the container.
     */
    public void setWaypointOriginEvidence(WaypointOriginEvidence evidence) {
        this.waypointOriginEvidence = evidence;
    }

    /**
     * Clears the waypoint origin evidence (called when starting a new run or on cleanup).
     */
    public void clearWaypointOriginEvidence() {
        this.waypointOriginEvidence = null;
    }

    // -------------------------------------------------------------------------
    // Material reservation ledger (cross-step reservation; WS1)
    //
    // Chain-scoped, item-keyed conservative floor every material-consuming step
    // consults so an earlier-or-pending step cannot cannibalize a later step's
    // reserved input. Lazily created on first use; server-thread only;
    // non-persisted. Cleared at every run terminal (call sites wired in WS5).
    // -------------------------------------------------------------------------

    private MaterialReservationService materialReservations;
    private UUID materialReservationOperationId;
    private ClaimBackedReservationService.TerminalReleaseResult lastMaterialTerminalRelease;

    /**
     * Returns the per-run material reservation ledger, creating it on first access.
     * Never null; the service itself is null-safe at its consumers' call sites (callers
     * that may run outside a run thread a {@code @Nullable} reference instead).
     */
    public MaterialReservationService materialReservations() {
        if (this.materialReservations == null) {
            this.materialReservations = new MaterialReservationService();
        }
        return this.materialReservations;
    }

    /**
     * Selects the already-open durable claim authority for this run.
     *
     * <p>The existing facade is promoted in place, which makes previously handed-out references switch
     * atomically and prevents a parallel legacy aggregate from surviving selection.
     */
    public void installDurableMaterialReservations(
            UUID operationId,
            ClaimBackedReservationService authority
    ) {
        if (materialReservationOperationId != null
                && (!materialReservationOperationId.equals(operationId)
                || materialReservations().mode() != MaterialReservationService.Mode.DURABLE_CLAIMS)) {
            throw new IllegalStateException("a different material reservation operation is already active");
        }
        materialReservations().installDurableAuthority(operationId, authority);
        materialReservationOperationId = operationId;
        lastMaterialTerminalRelease = null;
    }

    /** Makes one step/attempt the explicit current consumer for fresh claim-backed reads. */
    public void enterDurableMaterialStep(UUID operationId, String stepId, UUID attemptId) {
        requireMaterialOperation(operationId);
        materialReservations.enterDurableStep(operationId, stepId, attemptId);
    }

    /** Ends the current step/attempt without releasing operation-scoped desired claims. */
    public void leaveDurableMaterialStep(UUID operationId, String stepId, UUID attemptId) {
        requireMaterialOperation(operationId);
        materialReservations.leaveDurableStep(operationId, stepId, attemptId);
    }

    public Optional<UUID> materialReservationOperationId() {
        return Optional.ofNullable(materialReservationOperationId);
    }

    public Optional<MaterialReservationService.CurrentStep> currentDurableMaterialStep() {
        return materialReservations == null ? Optional.empty() : materialReservations.currentDurableStep();
    }

    /**
     * Atomically persists terminal claim release before returning the facade to legacy mode.
     * A rejected release retains durable authority so a caller cannot silently discard desired claims.
     */
    public ClaimBackedReservationService.TerminalReleaseResult releaseDurableMaterialReservations(
            UUID operationId
    ) {
        requireMaterialOperation(operationId);
        ClaimBackedReservationService.TerminalReleaseResult released =
                materialReservations.releaseDurableTerminal(operationId);
        lastMaterialTerminalRelease = released;
        if (released.status() == ClaimBackedReservationService.TerminalReleaseStatus.RELEASED) {
            materialReservations.detachReleasedDurableAuthority(operationId);
            materialReservationOperationId = null;
        }
        return released;
    }

    public Optional<ClaimBackedReservationService.TerminalReleaseResult> lastMaterialTerminalRelease() {
        return Optional.ofNullable(lastMaterialTerminalRelease);
    }

    /**
     * Drops all material reservations for this run. Reachable teardown for the run-terminal
     * clear performed at the {@code AgenticPlanExecutor} terminal call sites (WS5). No-op when
     * the ledger was never created.
     */
    public MaterialCleanupResult clearMaterialReservations() {
        return pollMaterialReservationCleanup();
    }

    /** Pollable terminal cleanup; durable completion is reported only after RELEASED is persisted. */
    public MaterialCleanupResult pollMaterialReservationCleanup() {
        if (this.materialReservations == null) {
            return new MaterialCleanupResult(MaterialCleanupStatus.NOT_INSTALLED, null,
                    "material_reservations_not_installed");
        }
        if (this.materialReservations.mode() == MaterialReservationService.Mode.LEGACY_AGGREGATE) {
            this.materialReservations.clear();
            return new MaterialCleanupResult(MaterialCleanupStatus.LEGACY_CLEARED, null,
                    "legacy_material_reservations_cleared");
        }
        ClaimBackedReservationService.TerminalReleaseResult release =
                releaseDurableMaterialReservations(materialReservationOperationId);
        MaterialCleanupStatus status = switch (release.status()) {
            case RELEASED -> MaterialCleanupStatus.RELEASED;
            case PERSIST_PENDING, PENDING_INTENT -> MaterialCleanupStatus.PENDING;
            case PERSIST_REJECTED, AUTHORITY_LOST -> MaterialCleanupStatus.REJECTED;
        };
        return new MaterialCleanupResult(status, release, release.reasonToken());
    }

    public enum MaterialCleanupStatus {
        NOT_INSTALLED,
        LEGACY_CLEARED,
        PENDING,
        RELEASED,
        REJECTED
    }

    public record MaterialCleanupResult(
            MaterialCleanupStatus status,
            ClaimBackedReservationService.TerminalReleaseResult durableRelease,
            String reasonToken
    ) {
        public MaterialCleanupResult {
            Objects.requireNonNull(status, "status");
            reasonToken = Objects.requireNonNull(reasonToken, "reasonToken");
        }

        public boolean complete() {
            return status == MaterialCleanupStatus.NOT_INSTALLED
                    || status == MaterialCleanupStatus.LEGACY_CLEARED
                    || status == MaterialCleanupStatus.RELEASED;
        }
    }

    private void requireMaterialOperation(UUID operationId) {
        if (operationId == null || !operationId.equals(materialReservationOperationId)
                || materialReservations == null
                || materialReservations.mode() != MaterialReservationService.Mode.DURABLE_CLAIMS) {
            throw new IllegalStateException("durable material reservation operation is not active");
        }
    }
}
