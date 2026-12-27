package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryAdapter;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/**
 * Exercises every schematic before/after fault token against the production split-receipt
 * reconciler.  A fault can leave a pending effect, but it can never authorize an unclassified retry.
 */
public final class SchematicBuildFaultMatrixSelfTest {
    private SchematicBuildFaultMatrixSelfTest() {}

    public static void runAll() {
        require(!SchematicBuildTask.pendingTerminalAdmission(true, false),
                "a pending effect became terminal before checkpoint admission");
        require(SchematicBuildTask.pendingTerminalAdmission(true, true),
                "a durably admitted pending effect was not terminally releasable");
        require(SchematicBuildTask.pendingTerminalAdmission(false, false),
                "a child without an issued effect was incorrectly blocked");
        require(SchematicBuildTask.pendingTerminalRetryDelay(1) == 1
                        && SchematicBuildTask.pendingTerminalRetryDelay(4) == 8
                        && SchematicBuildTask.pendingTerminalRetryDelay(99) == 64,
                "pending checkpoint admission retry was not bounded backoff");
        require(SchematicBuildTask.descriptorTargetIsAuthoritative(
                        List.of(new BlockPos(0, 0, 0), new BlockPos(4, 0, 0)),
                        new BlockPos(4, 0, 0)),
                "process-loss recovery selected an earlier missing unit");
        require(SchematicBuildTask.recoveredWorldDisposition("before", "after", "before")
                        == SchematicBuildTask.RecoveredWorldDisposition.BEFORE,
                "before descriptor did not settle as NOT_APPLIED");
        require(SchematicBuildTask.recoveredWorldDisposition("before", "after", "after")
                        == SchematicBuildTask.RecoveredWorldDisposition.APPLIED,
                "applied descriptor did not remain exact");
        require(SchematicBuildTask.recoveredWorldDisposition("before", "after", "foreign")
                        == SchematicBuildTask.RecoveredWorldDisposition.FOREIGN,
                "foreign descriptor was silently treated as applied");
        require(!SchematicBuildTask.keyedTerminalDrainMayFinish(
                        SchematicBuildTask.MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS, false)
                        && SchematicBuildTask.keyedTerminalSettlementRequired(
                        SchematicBuildTask.MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS, false),
                "foreign terminal drain skipped its typed unresolved settlement");
        for (SchematicFaultPoint point : SchematicFaultPoint.values()) {
            UUID attempt = UUID.nameUUIDFromBytes(point.token().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            final boolean[] fired = {false};
            SchematicFaultPoint.Injector injector = (candidate, id) -> {
                if (candidate == point && !fired[0]) {
                    fired[0] = true;
                    throw new SchematicFaultPoint.InjectedFault(candidate, id);
                }
            };
            try {
                injector.at(point, attempt);
            } catch (SchematicFaultPoint.InjectedFault expected) {
                require(expected.point() == point, point + " changed fault identity");
            }
            require(fired[0], point + " was not reached by the production injector seam");

            SchematicBuildRecoveryAdapter.PendingMutation pending = new SchematicBuildRecoveryAdapter.PendingMutation(
                    0, attempt, "unit", new BlockPos(0, 0, 0), "after", 3, 1, false, false);
            SchematicBuildRecoveryAdapter.Reconciliation pendingResult =
                    SchematicBuildRecoveryAdapter.reconcile(pending,
                            new SchematicBuildRecoveryAdapter.LiveObservation(true, true, "before", 3, false));
            require(pendingResult.state() == SchematicBuildRecoveryAdapter.ReceiptState.PENDING,
                    point + " turned an unobserved effect into success");
            SchematicBuildRecoveryAdapter.Reconciliation settled =
                    SchematicBuildRecoveryAdapter.reconcile(pending,
                            new SchematicBuildRecoveryAdapter.LiveObservation(true, true, "after", 2, false));
            require(settled.state() == SchematicBuildRecoveryAdapter.ReceiptState.SETTLED,
                    point + " did not settle an exact world-plus-item receipt");
            SchematicBuildRecoveryAdapter.Reconciliation partial =
                    SchematicBuildRecoveryAdapter.reconcile(pending,
                            new SchematicBuildRecoveryAdapter.LiveObservation(true, true,
                                    "partial", 2, false));
            require(partial.state() == SchematicBuildRecoveryAdapter.ReceiptState.DEBIT_WITHOUT_WORLD,
                    point + " allowed a paid partial world transition to retry");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
