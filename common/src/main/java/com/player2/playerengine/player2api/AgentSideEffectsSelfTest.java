package com.player2.playerengine.player2api;

import com.player2.playerengine.commands.SetDefaultStateCommandSelfTest;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Pure checks for atomic model-command preflight and bounded terminal ownership. */
public final class AgentSideEffectsSelfTest {
    private AgentSideEffectsSelfTest() {
    }

    public static void runAll() {
        blankAndCompatibilityIdleHaveNoRestrictedShape();
        persistentAndIndefiniteCommandsMustBeStandalone();
        exactCommandIdsOnlyAreRestricted();
        protectedRecoveryMineParsingAndProvenanceGate();
        rejectedMixedStateCommandResolvesExactlyOnceAsError();
        gestureSuppressionFeedbackIsOncePerTurn();
        SetDefaultStateCommandSelfTest.runAll();
    }

    private static void blankAndCompatibilityIdleHaveNoRestrictedShape() {
        require(AgentSideEffects.classifyStateCommandLine(null, "@")
                        == AgentSideEffects.StateCommandShape.NO_RESTRICTED_COMMAND,
                "null is canonical no-action");
        require(AgentSideEffects.classifyStateCommandLine("", "@")
                        == AgentSideEffects.StateCommandShape.NO_RESTRICTED_COMMAND,
                "blank is canonical no-action");
        require(AgentSideEffects.classifyStateCommandLine("@idle", "@")
                        == AgentSideEffects.StateCommandShape.NO_RESTRICTED_COMMAND,
                "idle is a compatibility no-op, not a persistent state transition");
        require(AgentSideEffects.classifyStateCommandLine("@idle; scan dirt", "@")
                        == AgentSideEffects.StateCommandShape.NO_RESTRICTED_COMMAND,
                "compatibility idle no longer makes an otherwise finite chain indefinite");
    }

    private static void persistentAndIndefiniteCommandsMustBeStandalone() {
        for (String command : new String[]{
                "@set_default_state HERO",
                "@hero",
                "@follow",
                "@follow Owner",
                "@follow OtherPlayer"
        }) {
            require(AgentSideEffects.classifyStateCommandLine(command, "@")
                            == AgentSideEffects.StateCommandShape.SOLE_RESTRICTED_COMMAND,
                    "standalone state command must be admitted: " + command);
            require(AgentSideEffects.classifyStateCommandLine(command + "; scan dirt", "@")
                            == AgentSideEffects.StateCommandShape.MIXED_RESTRICTED_COMMAND,
                    "state command before another segment must be rejected atomically: " + command);
            require(AgentSideEffects.classifyStateCommandLine("@scan dirt; " + command, "@")
                            == AgentSideEffects.StateCommandShape.MIXED_RESTRICTED_COMMAND,
                    "state command after another segment must be rejected atomically: " + command);
            require(AgentSideEffects.classifyStateCommandLine(command + ";", "@")
                            == AgentSideEffects.StateCommandShape.MIXED_RESTRICTED_COMMAND,
                    "any semicolon line containing a state command must be rejected: " + command);
        }
        require(AgentSideEffects.classifyStateCommandLine("@scan dirt; @hero", "@")
                        == AgentSideEffects.StateCommandShape.MIXED_RESTRICTED_COMMAND,
                "a repeated prefix cannot bypass state-command preflight");
    }

    private static void exactCommandIdsOnlyAreRestricted() {
        require(!AgentSideEffects.isStandaloneStateCommandId("superhero"),
                "an id containing hero is not the hero alias");
        require(!AgentSideEffects.isStandaloneStateCommandId("follow_mode"),
                "an id containing follow is not the follow command");
        require(!AgentSideEffects.isStandaloneStateCommandId(null),
                "missing command id is unrestricted");
        require(AgentSideEffects.classifyStateCommandLine("@superhero; scan dirt", "@")
                        == AgentSideEffects.StateCommandShape.NO_RESTRICTED_COMMAND,
                "preflight must compare exact resolved ids");
    }

    private static void protectedRecoveryMineParsingAndProvenanceGate() {
        require(AgentSideEffects.containsProtectedRecoveryMine("@mine bricks 64", "@"),
                "bricks must be recognized as a protected mine target");
        require(AgentSideEffects.containsProtectedRecoveryMine("@scan dirt; @mine minecraft:chest 1", "@"),
                "a protected target in a later semicolon segment must reject before execution");
        require(AgentSideEffects.containsProtectedRecoveryMine("$mine #minecraft:chests 1", "$"),
                "configurable command prefixes and chest tags must be parsed");
        require(!AgentSideEffects.containsProtectedRecoveryMine("@mine cobblestone 64; @scan dirt", "@"),
                "ordinary mine targets must remain allowed");
        require(!AgentSideEffects.shouldRejectProtectedRecoveryMine(true, false,
                        "@mine bricks 64", "@"),
                "a model command from a user-message turn must remain allowed");
        require(!AgentSideEffects.shouldRejectProtectedRecoveryMine(false, true,
                        "@mine bricks 64", "@"),
                "the non-model/direct route must remain allowed");
        require(AgentSideEffects.shouldRejectProtectedRecoveryMine(true, true,
                        "@mine bricks 64", "@"),
                "only model command-feedback follow-up may reject protected mining");

        AgentConversationData.DispatchSlice failedFeedback = AgentConversationData.selectDispatchSlice(
                List.of(new Event.InfoMessage(
                        "Command feedback: @get bricks 64 FAILED. The error was clay unavailable.")),
                "owner");
        require(failedFeedback.commandFeedback(),
                "failed Command feedback must classify as automatic-follow-up provenance");
        AgentConversationData.DispatchSlice successfulFeedback = AgentConversationData.selectDispatchSlice(
                List.of(Event.InfoMessage.originTagged(
                        "Command feedback: @get bricks 64 finished running. What shall we do next?", "owner")),
                "owner");
        require(successfulFeedback.commandFeedback(),
                "successful Command feedback must classify as automatic-follow-up provenance");

        AtomicReference<AgentSideEffects.CommandExecutionStopReason> terminal = new AtomicReference<>();
        AgentSideEffects.completeRejectedProtectedRecoveryMine(terminal::set);
        require(terminal.get() instanceof AgentSideEffects.CommandExecutionStopReason.Error error
                        && "mine".equals(error.commandName())
                        && error.errMsg().equals(AgentSideEffects.PROTECTED_RECOVERY_MINE_MODEL_ERROR)
                        && error.errMsg().length() <= 120
                        && !error.errMsg().contains(".log"),
                "protected automatic-follow-up rejection must produce bounded raw-English model error feedback");
    }

    private static void rejectedMixedStateCommandResolvesExactlyOnceAsError() {
        AtomicInteger callbacks = new AtomicInteger();
        AtomicReference<AgentSideEffects.CommandExecutionStopReason> terminal = new AtomicReference<>();
        AgentSideEffects.completeRejectedMixedStateCommand(reason -> {
            callbacks.incrementAndGet();
            terminal.set(reason);
        });
        require(callbacks.get() == 1
                        && terminal.get() instanceof AgentSideEffects.CommandExecutionStopReason.Error error
                        && "state_command".equals(error.commandName())
                        && error.errMsg().equals("persistent or indefinite state commands must be sent alone")
                        && error.errMsg().length() <= 80,
                "mixed state line must resolve once with fixed bounded model feedback");
    }

    private static void gestureSuppressionFeedbackIsOncePerTurn() {
        AgentConversationData.TurnOnceGate gate = new AgentConversationData.TurnOnceGate();
        require(gate.claim(), "the first actual-HERO suppression in a response must report");
        require(!gate.claim(), "later suppressions in the same response must deduplicate");
        gate.reset();
        require(gate.claim(), "a new response must receive its own suppression report");
        require(AgentSideEffects.HERO_GESTURE_MODEL_NOTE.length() <= 96
                        && !AgentSideEffects.HERO_GESTURE_MODEL_NOTE.contains("Exception")
                        && !AgentSideEffects.HERO_GESTURE_MODEL_NOTE.contains(".log"),
                "actual-HERO suppression feedback must be a fixed bounded template");
        require(AgentSideEffects.ACTIVE_TASK_GESTURE_MODEL_NOTE.length() <= 96
                        && !AgentSideEffects.ACTIVE_TASK_GESTURE_MODEL_NOTE.contains("Exception")
                        && !AgentSideEffects.ACTIVE_TASK_GESTURE_MODEL_NOTE.contains(".log"),
                "active-task suppression feedback must be a fixed bounded template");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
