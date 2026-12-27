package com.player2.playerengine.agentic.resume.minecraft;

import java.util.ArrayList;
import java.util.List;

/** Framework-free fault checks for the exact owner-to-furnace transfer rollback envelope. */
public final class ExactCustodyTransferSelfTest {

    private ExactCustodyTransferSelfTest() {}

    public static void runAll() {
        partialRemovalRestoresEverySourceSlot();
        destinationDriftRestoresEverySourceSlot();
        exactRemovalCommitsDestinationOnce();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("ExactCustodyTransferSelfTest: all checks passed");
    }

    private static void partialRemovalRestoresEverySourceSlot() {
        List<Integer> source = new ArrayList<>(List.of(2, 2));
        int[] destination = {0};
        ExactCustodyTransfer.Result result = ExactCustodyTransfer.apply(
                List.of(new Step(0, 2, true), new Step(1, 2, false)),
                () -> List.copyOf(source),
                step -> {
                    int removed = step.fullRemoval ? step.units : step.units - 1;
                    source.set(step.slot, source.get(step.slot) - removed);
                    return removed == step.units
                            ? ExactCustodyTransfer.StepStatus.APPLIED
                            : ExactCustodyTransfer.StepStatus.MUTATION_REJECTED;
                },
                () -> destination[0] == 0,
                snapshot -> restore(source, snapshot),
                () -> destination[0] = 4);
        equal(ExactCustodyTransfer.Status.STEP_REJECTED_ROLLED_BACK, result.status(),
                "partial debit is rejected");
        equal(List.of(2, 2), source, "all source slots roll back after partial debit");
        equal(0, destination[0], "furnace remains empty after partial debit rollback");
    }

    private static void destinationDriftRestoresEverySourceSlot() {
        List<Integer> source = new ArrayList<>(List.of(3));
        int[] destination = {1};
        ExactCustodyTransfer.Result result = ExactCustodyTransfer.apply(
                List.of(new Step(0, 3, true)),
                () -> List.copyOf(source),
                step -> {
                    source.set(step.slot, source.get(step.slot) - step.units);
                    return ExactCustodyTransfer.StepStatus.APPLIED;
                },
                () -> destination[0] == 0,
                snapshot -> restore(source, snapshot),
                () -> destination[0] = 3);
        equal(ExactCustodyTransfer.Status.DESTINATION_DRIFT_ROLLED_BACK, result.status(),
                "destination drift fails closed");
        equal(List.of(3), source, "destination drift restores source custody");
        equal(1, destination[0], "drifted destination is never overwritten");
    }

    private static void exactRemovalCommitsDestinationOnce() {
        List<Integer> source = new ArrayList<>(List.of(1, 3));
        int[] destination = {0};
        int[] commits = {0};
        ExactCustodyTransfer.Result result = ExactCustodyTransfer.apply(
                List.of(new Step(0, 1, true), new Step(1, 3, true)),
                () -> List.copyOf(source),
                step -> {
                    source.set(step.slot, source.get(step.slot) - step.units);
                    return ExactCustodyTransfer.StepStatus.APPLIED;
                },
                () -> destination[0] == 0,
                snapshot -> restore(source, snapshot),
                () -> {
                    destination[0] = 4;
                    commits[0]++;
                });
        equal(ExactCustodyTransfer.Status.APPLIED, result.status(),
                "exact source removal commits destination");
        equal(List.of(0, 0), source, "exact transfer consumes the planned source slots");
        equal(4, destination[0], "exact transfer places the whole debit in destination custody");
        equal(1, commits[0], "destination commits once");
    }

    private static void restore(List<Integer> source, List<Integer> snapshot) {
        source.clear();
        source.addAll(snapshot);
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private record Step(int slot, int units, boolean fullRemoval) {}
}
