package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.RecoveryBudgetPolicy;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * Command-facing frozen input for {@code acceptDirectSchematic}.  It carries no path or payload;
 * the catalog/task integrator supplies the already-authenticated step and exact task factory.
 */
public record SchematicBuildAdmissionRequest(
        PlayerEngineController controller,
        AgenticPlan plan,
        AgenticExecutionContext context,
        DurableChainSnapshot snapshot,
        RecoveryBudgetPolicy.FrozenBudget budget,
        SchematicBuildRecoveryContract.FrozenSpec frozenSpec,
        SchematicBuildRecoveryTask.TaskFactory taskFactory,
        UUID completionReceiptId,
        UUID initialAttemptId,
        BiConsumer<Boolean, String> onTerminal
) {
    public SchematicBuildAdmissionRequest {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(frozenSpec, "frozenSpec");
        Objects.requireNonNull(taskFactory, "taskFactory");
        completionReceiptId = RecoveryIds.require(completionReceiptId, "completionReceiptId");
        initialAttemptId = RecoveryIds.require(initialAttemptId, "initialAttemptId");
        Objects.requireNonNull(onTerminal, "onTerminal");
        if (context.controller() != controller) {
            throw new IllegalArgumentException("schematic context/controller mismatch");
        }
        if (!completionReceiptId.equals(snapshot.completionReceiptId())) {
            throw new IllegalArgumentException("schematic completion receipt drift");
        }
        if (snapshot.steps().size() != 1) {
            throw new IllegalArgumentException("direct schematic admission requires one step");
        }
        StepRecoveryContract contract = snapshot.steps().get(0);
        if (!SchematicBuildRecoveryContract.STEP_KIND.equals(contract.kind())
                || !frozenSpec.matches(contract)
                || contract.order() != 0) {
            throw new IllegalArgumentException("schematic contract is not authenticated");
        }
        if (plan.steps() == null || plan.steps().size() != 1) {
            throw new IllegalArgumentException("schematic plan must contain one step");
        }
        AgenticStepSpec step = plan.steps().get(0);
        if (!contract.stepId().equals(step.id()) || !contract.kind().equals(step.kind())) {
            throw new IllegalArgumentException("schematic plan/frozen step drift");
        }
        if (!frozenSpec.matchesWireArgs(step.args())) {
            throw new IllegalArgumentException("schematic plan/frozen argument drift");
        }
        if (budget.hardDeadlineEpochMs() != snapshot.hardDeadlineEpochMs()
                || budget.originalActiveTickBudget() != snapshot.originalActiveTickBudget()) {
            throw new IllegalArgumentException("schematic budget/snapshot drift");
        }
        RecoverySchema.requireNamespacedId(frozenSpec.dimensionId(), "schematic dimension");
    }

    public StepRecoveryContract contract() {
        return snapshot.steps().get(0);
    }

    public AgenticStepSpec step() {
        return plan.steps().get(0);
    }
}
