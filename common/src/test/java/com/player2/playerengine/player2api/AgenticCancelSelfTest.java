package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.AutonomyCommandsSelfTest.*;
import static com.player2.playerengine.player2api.AutonomyFixture.EMPTY;
import static com.player2.playerengine.player2api.AutonomyFixture.require;

import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.state.CompanionDefaultState;
import java.util.List;
import java.util.Set;

/**
 * An {@code agentic} plan that something else ends while a step runs is a cancelled plan (owner decision 2026-12-24,
 * round 5): once in the action log, at most one line for the player, and no line about a failure. The plans come from
 * real replies through the real planner, plan executor, durable recovery and task chain.
 */
public final class AgenticCancelSelfTest {
    /** Without a ticket and with one. */
    private static final List<String> PLANS = List.of("resolve_storage_chest", "gather_loose_items");
    private static final Set<String> FAILURES = Set.of(
            "message.playerengine.executor.stopped_without_reason",
            "message.playerengine.executor.step_stopped_unexpectedly",
            "message.playerengine.recovery.terminal_failure");
    private static final String CANCELLED = "message.playerengine.recovery.cancelled";

    private AgenticCancelSelfTest() {}

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        AssertionError failures = new AssertionError("Agentic cancel checks failed");
        try {
            for (String kind : PLANS) {
                run(failures, "order cuts off own " + kind, () -> anOrderCutsOffHerOwnPlan(kind));
                run(failures, "stop ends " + kind, () -> aStopEndsAPlan(kind));
                run(failures, "another job replaces " + kind, () -> anotherJobReplacesAPlan(kind));
            }
        } finally {
            com.player2.playerengine.PlayerEngine.shutdownBackgroundExecutors();
        }
        if (failures.getSuppressed().length != 0) throw failures;
        System.out.println("AgenticCancelSelfTest passed");
    }

    private static void anOrderCutsOffHerOwnPlan(String kind) throws Exception {
        try (var f = running(true, kind)) {
            int told = keys(f).size();
            var run = planRun(f);
            say(f, "guard here", command("hero"), EMPTY);
            settle(f);
            require(order(f) == CompanionDefaultState.HERO, "the order holds " + log(f));
            requireCancelledOnce(f, run, told, 1);
        }
    }

    private static void aStopEndsAPlan(String kind) throws Exception {
        try (var f = running(false, kind)) {
            int told = keys(f).size();
            var run = planRun(f);
            ownerStop(f);
            settle(f);
            requireCancelledOnce(f, run, told, 0);
        }
    }

    private static void anotherJobReplacesAPlan(String kind) throws Exception {
        try (var f = running(false, kind)) {
            int told = keys(f).size();
            var run = planRun(f);
            say(f, "go there instead", command("goto 500 64 500"));
            settle(f);
            require(f.controller.getUserTaskChain().hasActiveForegroundTask(), "the new job runs " + log(f));
            // What the ended plan does while the new job runs: a cleanup of the controls would release the key.
            var controls = f.controller.getBaritone().getInputOverrideHandler();
            int kept = 0;
            for (int i = 0; i < 40; i++) {
                controls.setInputForceState(Input.MOVE_LEFT, true);
                f.ticks(1);
                Thread.sleep(1);
                if (controls.isInputForcedDown(Input.MOVE_LEFT)) kept++;
            }
            require(kept == 40, "the ended plan leaves the controls to the new job: " + kept + " of 40 ticks");
            requireOneEnd(f, run, "REPLACED", told, 1);
        }
    }

    private static AgenticRunRegistry.AgenticRunState planRun(AutonomyFixture f) {
        return AgenticRunRegistry.get(f.controller.getEntity().getUUID()).orElseThrow();
    }

    private static void requireCancelledOnce(AutonomyFixture f, AgenticRunRegistry.AgenticRunState run, int told,
            int mostLines) throws Exception {
        requireOneEnd(f, run, "CANCELLED", told, mostLines);
    }

    private static void requireOneEnd(AutonomyFixture f, AgenticRunRegistry.AgenticRunState run, String end, int told,
            int mostLines) throws Exception {
        for (int i = 0; i < 2_000 && !run.isTerminal(); i++) {
            f.ticks(1);
            Thread.sleep(2); // the end of a ticket is saved by another thread
        }
        // The plan's own end, which the action log can hide: it calls every end after a stop a cancel.
        require(run.toSnapshot().state().equals("cancelled"), "the plan ended as " + run.toSnapshot());
        List<String> ends = log(f).stream().filter(line -> line.startsWith("agentic")).toList();
        require(ends.size() == 1 && ends.get(0).startsWith("agentic do it " + end), "one end, " + end + ": " + ends);
        List<String> lines = keys(f).subList(told, keys(f).size());
        require(lines.stream().noneMatch(line -> FAILURES.contains(line) || line.contains("failed")
                || line.contains("FATAL") || line.contains("stopped unexpectedly")), "no failure line " + lines);
        require(lines.stream().filter(CANCELLED::equals).count() <= mostLines, "one line at most " + lines);
    }

    /** A plan whose first step runs. */
    private static AutonomyFixture running(boolean own, String kind) throws Exception {
        var f = new AutonomyFixture();
        try {
            meet(f);
            var plan = plan(f, own, plan(kind));
            release(f, plan);
            for (int i = 0; i < 400 && !f.controller.getUserTaskChain().hasActiveForegroundTask(); i++) {
                f.ticks(1);
                Thread.sleep(2); // a ticket is saved by another thread
            }
            require(f.controller.getUserTaskChain().hasActiveForegroundTask(), "the step runs " + log(f));
            return f;
        } catch (Exception | AssertionError failure) {
            f.close();
            throw failure;
        }
    }

    private static void settle(AutonomyFixture f) throws Exception {
        for (int i = 0; i < 6; i++) f.transport.script(EMPTY, false);
        for (int i = 0; i < 150; i++) {
            f.conversation.clearTtsCooldown();
            f.ticks(1);
            if (f.conversation.isProcessingForSelfTest()) f.settle();
            if (i < 60) Thread.sleep(2);
        }
        require(log(f).stream().noneMatch(line -> line.equals("agentic do it RUNNING")), "the plan has ended " + log(f));
    }
}
