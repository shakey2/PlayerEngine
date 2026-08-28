package com.player2.playerengine.tasks.cooking;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/** Exact target-first credit transaction: partial or throwing insertion restores the target snapshot. */
final class ExactInventoryCreditTransfer {

    private ExactInventoryCreditTransfer() {}

    static <S> Result apply(
            int requestedUnits,
            Supplier<S> snapshotTarget,
            IntFunction<Integer> insertIntoTarget,
            Consumer<S> restoreTarget,
            Runnable commitSource
    ) {
        if (requestedUnits < 1) throw new IllegalArgumentException("requestedUnits must be positive");
        Objects.requireNonNull(snapshotTarget, "snapshotTarget");
        Objects.requireNonNull(insertIntoTarget, "insertIntoTarget");
        Objects.requireNonNull(restoreTarget, "restoreTarget");
        Objects.requireNonNull(commitSource, "commitSource");

        S snapshot = Objects.requireNonNull(snapshotTarget.get(), "target snapshot");
        int inserted;
        try {
            inserted = Objects.requireNonNull(
                    insertIntoTarget.apply(requestedUnits), "inserted units");
        } catch (RuntimeException rejected) {
            restoreTarget.accept(snapshot);
            return new Result(Status.INSERT_REJECTED_ROLLED_BACK, 0);
        }
        if (inserted < 0 || inserted > requestedUnits) {
            restoreTarget.accept(snapshot);
            return new Result(Status.INVALID_INSERT_ROLLED_BACK, inserted);
        }
        if (inserted != requestedUnits) {
            restoreTarget.accept(snapshot);
            return new Result(
                    inserted == 0 ? Status.TARGET_FULL : Status.PARTIAL_ROLLED_BACK,
                    inserted);
        }
        commitSource.run();
        return new Result(Status.APPLIED, inserted);
    }

    enum Status {
        APPLIED,
        TARGET_FULL,
        PARTIAL_ROLLED_BACK,
        INSERT_REJECTED_ROLLED_BACK,
        INVALID_INSERT_ROLLED_BACK
    }

    record Result(Status status, int insertedUnits) {
        Result {
            Objects.requireNonNull(status, "status");
        }

        boolean applied() {
            return status == Status.APPLIED;
        }
    }
}
