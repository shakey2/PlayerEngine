package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ChainResumeRuntimePort;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.tasks.base.Task;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Regression for gesture overlays racing durable active-tick accounting. */
public final class MinecraftChainResumeRuntimePortActiveTickSelfTest {
    private MinecraftChainResumeRuntimePortActiveTickSelfTest() {}

    public static void runAll() {
        gestureOverlayDoesNotSpendOrJournalTheSuspendedRoot();
    }

    private static void gestureOverlayDoesNotSpendOrJournalTheSuspendedRoot() {
        UUID attemptId = UUID.randomUUID();
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(
                UUID.randomUUID(), 0, "schematic_build",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId,
                1_900_000_000_000L, 400L, "playerengine:test_checkpoint", 1,
                Map.of(), List.of());
        ChainResumeRuntimePort.PreparedTask prepared = new ChainResumeRuntimePort.PreparedTask(
                UUID.randomUUID(), UUID.randomUUID(), "schematic_build", attemptId,
                UUID.randomUUID(), ChainResumeRuntimePort.TaskKind.ORIGINAL, checkpoint);
        FakeTask durableRoot = new FakeTask("durable_root");
        FakeTask gesture = new FakeTask("gesture_overlay");

        long unjournaledTicks = 0L;
        for (int poll = 0; poll < 20; poll++) {
            MinecraftChainResumeRuntimePort.ActiveTickAccounting accounting =
                    MinecraftChainResumeRuntimePort.accountActiveTick(
                            prepared, durableRoot, gesture, unjournaledTicks);
            require(accounting.result().status() == ChainResumeRuntimePort.TickStatus.PAUSED
                            && accounting.result().activeTicksConsumed() == 0L
                            && accounting.result().reasonToken().equals("physical_root_suspended")
                            && accounting.unjournaledTicks() == 0L,
                    "gesture poll spent or journaled the suspended durable root");
            unjournaledTicks = accounting.unjournaledTicks();
        }

        for (int poll = 1; poll < 20; poll++) {
            MinecraftChainResumeRuntimePort.ActiveTickAccounting accounting =
                    MinecraftChainResumeRuntimePort.accountActiveTick(
                            prepared, durableRoot, durableRoot, unjournaledTicks);
            require(accounting.result().status() == ChainResumeRuntimePort.TickStatus.RUNNING
                            && accounting.result().activeTicksConsumed() == 0L
                            && accounting.unjournaledTicks() == poll,
                    "reattached durable root did not resume bounded active-tick accounting");
            unjournaledTicks = accounting.unjournaledTicks();
        }
        MinecraftChainResumeRuntimePort.ActiveTickAccounting journal =
                MinecraftChainResumeRuntimePort.accountActiveTick(
                        prepared, durableRoot, durableRoot, unjournaledTicks);
        require(journal.result().status() == ChainResumeRuntimePort.TickStatus.RUNNING
                        && journal.result().activeTicksConsumed() == 20L
                        && journal.unjournaledTicks() == 0L,
                "reattached durable root did not emit exactly one full active-tick interval");
    }

    private static final class FakeTask extends Task {
        private final String identity;

        private FakeTask(String identity) {
            this.identity = identity;
        }

        @Override protected void onStart() {}
        @Override protected Task onTick() { return null; }
        @Override protected void onStop(Task interruptTask) {}
        @Override protected boolean isEqual(Task other) {
            return other instanceof FakeTask task && identity.equals(task.identity);
        }
        @Override protected String toDebugString() { return identity; }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
