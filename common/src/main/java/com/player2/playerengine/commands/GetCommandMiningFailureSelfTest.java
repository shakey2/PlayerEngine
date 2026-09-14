package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.crafting.CraftMacroPlan;
import com.player2.playerengine.tasks.crafting.CraftMacroPhase;
import com.player2.playerengine.tasks.crafting.CraftMacroResourceTask;
import com.player2.playerengine.tasks.resources.MineAndCollectTask;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.MiningRequirement;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.item.Items;

/** Exercises the live resource-wrapper and command callback paths without a world or an AI service. */
public final class GetCommandMiningFailureSelfTest {
    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        macroRestartRetainsMiningAttemptBudget();
        MiningFixture leaf = new MiningFixture();
        leaf.failMining();
        require(leaf.isTerminal() && !leaf.isSuccessful()
                        && MineAndCollectTask.NO_PROGRESS_REASON.equals(leaf.controlledReason()),
                "a propagated mining failure must remain a typed failure without an inventory probe");
        ResourceFixture wrapper = new ResourceFixture();
        attach(wrapper, leaf);
        wrapper.reset();
        wrapper.tickResource();
        require(wrapper.stopped() && wrapper.resourceTicks == 0,
                "wrapper must stop before replacing a failed mining child");
        attach(wrapper, null);
        require(wrapper.getAggregatedFailureReason().orElseThrow().equals(MineAndCollectTask.NO_PROGRESS_REASON),
                "wrapper must retain the reason after its child detaches");

        MacroFixture macro = new MacroFixture();
        attach(macro, wrapper);
        macro.reset();
        macro.tickResource();
        attach(macro, null);
        require(macro.stopped() && MineAndCollectTask.NO_PROGRESS_REASON.equals(macro.getFailureReason()),
                "macro must expose the copied resource reason despite its shadowed field");

        assertCommandFailure(wrapper);
        assertCommandFailure(macro);
        System.out.println("GetCommandMiningFailureSelfTest passed");
    }

    private static void macroRestartRetainsMiningAttemptBudget() throws Exception {
        MacroFixture macro = new MacroFixture();
        MiningFixture gather = new MiningFixture();
        attach(macro, gather);
        Field phase = CraftMacroResourceTask.class.getDeclaredField("phase");
        phase.setAccessible(true);
        phase.set(macro, CraftMacroPhase.COLLECT_MISSING_MATERIALS);
        Field subtask = MineAndCollectTask.class.getDeclaredField("subtask");
        subtask.setAccessible(true);
        Object mining = subtask.get(gather);
        Field progressBudget = mining.getClass().getDeclaredField("progressBudget");
        progressBudget.setAccessible(true);
        Object budget = progressBudget.get(mining);
        Method pathFailed = budget.getClass().getDeclaredMethod("pathFailed", Object.class);
        pathFailed.setAccessible(true);
        net.minecraft.core.BlockPos target = new net.minecraft.core.BlockPos(0, 5, 0);
        require(!(boolean) pathFailed.invoke(budget, target) && !(boolean) pathFailed.invoke(budget, target),
                "the in-flight mining target has consumed two retry attempts");

        // Legacy stop/reset may leave a stopped child; interrupt/reset may retain an active child.
        // Both resume through the production onResourceStart and COLLECT child-retention seams.
        gather.reset();
        gather.stop();
        macro.reset();
        macro.restartResource();
        require(macro.getPhase() == CraftMacroPhase.COLLECT_MISSING_MATERIALS,
                "macro resume must not pass through PLAN and detach its gather");
        Method retain = CraftMacroResourceTask.class.getDeclaredMethod("retainGather", ResourceTask.class);
        retain.setAccessible(true);
        require(retain.invoke(macro, new MiningFixture()) == gather,
                "resumed dispatch must reuse the same equal gather even when stopped");
        require((boolean) pathFailed.invoke(progressBudget.get(subtask.get(gather)), target),
                "macro resume must not grant another full path-search budget");
    }

    private static void assertCommandFailure(Task task) throws CommandException {
        AtomicInteger finished = new AtomicInteger();
        AtomicInteger noted = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        AtomicReference<String> reason = new AtomicReference<>();
        GetCommand command = new GetCommand() {
            @Override protected void call(PlayerEngineController mod, ArgParser parser) { }
        };
        command.run(null, "get", finished::incrementAndGet, error -> {
            errors.incrementAndGet();
            reason.set(error.getMessage());
        }, note -> noted.incrementAndGet());
        // A null controller is intentional: the mining leaf already sent the keyed player line.
        // This fails if completion echoes the raw machine reason or relies on an adapter FATAL flag.
        command.completeGet(null, task, false);
        command.completeGet(null, task, false);
        require(errors.get() == 1 && finished.get() == 0 && noted.get() == 0,
                "mining inability must resolve once as failure, never success-with-note");
        require(MineAndCollectTask.NO_PROGRESS_REASON.equals(reason.get()),
                "the model receives the bounded controlled reason");
    }

    private static void attach(Task parent, Task child) throws Exception {
        Field sub = Task.class.getDeclaredField("sub");
        sub.setAccessible(true);
        sub.set(parent, child);
    }

    private static final class ResourceFixture extends ResourceTask {
        private int resourceTicks;
        private ResourceFixture() { super(Items.SPRUCE_LOG, 64); }
        private void tickResource() { super.onTick(); }
        @Override public boolean isFinished() { return false; }
        @Override protected boolean shouldAvoidPickingUp(PlayerEngineController mod) { return true; }
        @Override protected void onResourceStart(PlayerEngineController mod) { }
        @Override protected Task onResourceTick(PlayerEngineController mod) { resourceTicks++; return null; }
        @Override protected void onResourceStop(PlayerEngineController mod, Task other) { }
        @Override protected boolean isEqualResource(ResourceTask other) { return other == this; }
        @Override protected String toDebugStringName() { return "resource failure fixture"; }
    }

    private static final class MiningFixture extends MineAndCollectTask {
        private MiningFixture() {
            super(new ItemTarget(Items.SPRUCE_LOG, 64), new net.minecraft.world.level.block.Block[0], MiningRequirement.HAND);
        }
        private void failMining() { recordFailureReason(MineAndCollectTask.NO_PROGRESS_REASON); }
    }

    private static final class MacroFixture extends CraftMacroResourceTask {
        private MacroFixture() {
            super(new CraftMacroPlan(new ItemTarget(Items.SPRUCE_PLANKS, 4), Items.SPRUCE_PLANKS, 4,
                    List.of(), List.of(new ItemTarget(Items.SPRUCE_LOG, 1)), false, null, null));
        }
        private void tickResource() { super.onTick(); }
        private void restartResource() { super.onResourceStart(null); }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
