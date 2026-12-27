package com.player2.playerengine.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.PlayerEngineSettings;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import java.util.UUID;

public final class AgenticExecutionContext {

    private final PlayerEngineController controller;
    private final PlayerEngineSettings settings;
    private final AgenticRunState runState;
    private final AgenticExecutionMemory memory;

    public AgenticExecutionContext(PlayerEngineController controller, AgenticRunState runState) {
        this.controller = controller;
        this.settings = controller.getModSettings();
        this.runState = runState;
        this.memory = new AgenticExecutionMemory();
    }

    public PlayerEngineController controller() {
        return controller;
    }

    public PlayerEngineSettings settings() {
        return settings;
    }

    public AgenticRunState runState() {
        return runState;
    }

    public AgenticExecutionMemory memory() {
        return memory;
    }

    /** Convenience accessor for the per-run material reservation ledger (WS1). */
    public MaterialReservationService reservations() {
        return memory.materialReservations();
    }

    /** Installs the single durable reservation authority before the operation's first side effect. */
    public void installDurableReservations(
            UUID operationId,
            ClaimBackedReservationService authority
    ) {
        memory.installDurableMaterialReservations(operationId, authority);
    }

    /** Selects the current durable consumer step and attempt for all compatibility reads. */
    public void enterDurableReservationStep(UUID operationId, String stepId, UUID attemptId) {
        memory.enterDurableMaterialStep(operationId, stepId, attemptId);
    }

    public void leaveDurableReservationStep(UUID operationId, String stepId, UUID attemptId) {
        memory.leaveDurableMaterialStep(operationId, stepId, attemptId);
    }

    /** Persists terminal claim release; a rejected release keeps durable authority installed. */
    public ClaimBackedReservationService.TerminalReleaseResult releaseDurableReservations(UUID operationId) {
        return memory.releaseDurableMaterialReservations(operationId);
    }
}
