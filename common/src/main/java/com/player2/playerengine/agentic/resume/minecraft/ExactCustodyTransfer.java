package com.player2.playerengine.agentic.resume.minecraft;

import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Generic rollback envelope shared by exact owner-to-container debit transfers. */
final class ExactCustodyTransfer {

    private ExactCustodyTransfer() {}

    static <S, T> Result apply(
            List<T> steps,
            Supplier<S> snapshotSource,
            Function<T, StepStatus> removeStep,
            BooleanSupplier destinationStillEmpty,
            Consumer<S> restoreSource,
            Runnable commitDestination
    ) {
        Objects.requireNonNull(steps, "steps");
        Objects.requireNonNull(snapshotSource, "snapshotSource");
        Objects.requireNonNull(removeStep, "removeStep");
        Objects.requireNonNull(destinationStillEmpty, "destinationStillEmpty");
        Objects.requireNonNull(restoreSource, "restoreSource");
        Objects.requireNonNull(commitDestination, "commitDestination");
        if (steps.isEmpty()) throw new IllegalArgumentException("transfer steps must not be empty");

        S snapshot = Objects.requireNonNull(snapshotSource.get(), "source snapshot");
        for (T step : steps) {
            StepStatus status;
            try {
                status = Objects.requireNonNull(removeStep.apply(step), "step status");
            } catch (RuntimeException rejected) {
                restoreSource.accept(snapshot);
                return new Result(Status.STEP_REJECTED_ROLLED_BACK, "transfer_step_rejected");
            }
            if (status != StepStatus.APPLIED) {
                restoreSource.accept(snapshot);
                return status == StepStatus.SOURCE_DRIFT
                        ? new Result(Status.SOURCE_DRIFT_ROLLED_BACK, "transfer_source_drift")
                        : new Result(Status.STEP_REJECTED_ROLLED_BACK, "transfer_step_rejected");
            }
        }
        if (!destinationStillEmpty.getAsBoolean()) {
            restoreSource.accept(snapshot);
            return new Result(Status.DESTINATION_DRIFT_ROLLED_BACK, "transfer_destination_drift");
        }
        commitDestination.run();
        return new Result(Status.APPLIED, "exact_custody_transfer");
    }

    enum StepStatus {
        APPLIED,
        SOURCE_DRIFT,
        MUTATION_REJECTED
    }

    enum Status {
        APPLIED,
        SOURCE_DRIFT_ROLLED_BACK,
        STEP_REJECTED_ROLLED_BACK,
        DESTINATION_DRIFT_ROLLED_BACK
    }

    record Result(Status status, String reasonToken) {
        Result {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(reasonToken, "reasonToken");
        }

        boolean applied() {
            return status == Status.APPLIED;
        }
    }
}
