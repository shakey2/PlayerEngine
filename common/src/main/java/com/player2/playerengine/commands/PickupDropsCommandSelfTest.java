package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.AgenticRunRegistry.DegradationLevel;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.player2api.AgentSideEffects.CommandExecutionStopReason;
import com.player2.playerengine.player2api.Event;
import java.lang.reflect.Field;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Offline checks for the facts the AI receives on every {@code pickup_drops} ending. */
public final class PickupDropsCommandSelfTest {
    private PickupDropsCommandSelfTest() {
    }

    public static void runAll() throws Exception {
        noDropsIsACleanEmptyResult();
        someDropsListCountsAndScope();
        partialPickupKeepsPartialNoteAndCounts();
        interruptedPickupSaysSoWithCountsSoFar();
        fatalFailureStillFailsButCarriesFacts();
        unverifiedCountsAreNeverStatedAsFinal();
        listIsBounded();
        partialNoteWithTrailingPeriodIsNotDoubled();
        feedbackPathRoutesEachEnding();
    }

    private static void partialNoteWithTrailingPeriodIsNotDoubled() {
        var fb = classify(StepState.SUCCEEDED, "", DegradationLevel.PARTIAL,
                "gather partial: inventory full.", drops("minecraft:iron_ingot", 7));
        require(fb.text().startsWith("gather partial: inventory full. Picked up 7 item(s)"),
                "one period between the partial note and the counts: " + fb.text());
        require(!fb.text().contains(".."), "no doubled period");
    }

    private record Outcome(boolean finished, String note, String error) {}

    private record Routed(Outcome outcome, String ai) {}

    private static void feedbackPathRoutesEachEnding() throws Exception {
        var clean = route(classify(
                StepState.SUCCEEDED, "", DegradationLevel.CLEAN, "", drops()));
        require(clean.outcome.finished && clean.outcome.note != null
                && clean.outcome.note.startsWith(AgentConversationData.INFO_RESULT_NOTE_PREFIX),
                "clean empty pickup goes the neutral info route, not a failure");
        require(clean.ai.startsWith("Command feedback: @pickup_drops finished running. Result: Picked up 0 items"),
                "AI sees a result: " + clean.ai);
        require(clean.ai.contains("container contents. What shall we do next?"),
                "single period before the cue (trailing period trimmed): " + clean.ai);
        require(!clean.ai.contains(".."), "no doubled period");

        var some = route(classify(StepState.SUCCEEDED, "", DegradationLevel.CLEAN, "",
                drops("minecraft:oak_log", 3)));
        require(some.ai.contains("Result: Picked up 3 item(s): 3x minecraft:oak_log."), "counts reach the AI");

        var partial = route(classify(StepState.SUCCEEDED, "", DegradationLevel.PARTIAL,
                "gather partial: inventory full.", drops("minecraft:iron_ingot", 7)));
        require(partial.outcome.finished
                        && !partial.outcome.note.startsWith(AgentConversationData.INFO_RESULT_NOTE_PREFIX),
                "partial is a degraded note");
        require(partial.ai.contains("finished running, but: gather partial: inventory full. Picked up 7 item(s)"),
                "partial wording: " + partial.ai);
        require(!partial.ai.contains(".."), "no doubled period");

        var interrupted = route(classify(StepState.FAILED, "CANCELLED_OPERATOR",
                DegradationLevel.CLEAN, "", drops("minecraft:cobblestone", 4)));
        require(interrupted.outcome.finished
                        && interrupted.ai.contains("finished running, but: pickup was interrupted (stopped on request)"),
                "interrupted is a degraded note: " + interrupted.ai);

        var fatal = route(PickupDropsCommand.classifyEnding(StepState.FAILED, "FATAL: x", DegradationLevel.CLEAN, "",
                "timeout with drops still nearby", drops(), true));
        require(!fatal.outcome.finished
                        && fatal.outcome.error.startsWith("gather failed: timeout with drops still nearby"),
                "fatal is the error route and names the task's own reason");
        require(fatal.ai.contains("Picked up 0 items") && !fatal.ai.contains(".."), "fatal carries facts: " + fatal.ai);
        System.out.println("PickupDropsCommandSelfTest feedback-path clean: " + clean.ai);
        System.out.println("PickupDropsCommandSelfTest feedback-path some: " + some.ai);
        System.out.println("PickupDropsCommandSelfTest feedback-path partial: " + partial.ai);
        System.out.println("PickupDropsCommandSelfTest feedback-path interrupted: " + interrupted.ai);
        System.out.println("PickupDropsCommandSelfTest feedback-path fatal: " + fatal.ai);
    }

    /** The message the AI receives for one ending, through the production routing, executor and conversation. */
    public static String aiFeedback(PickupDropsCommand.PickupFeedback fb) throws Exception {
        return route(fb).ai;
    }

    private static Routed route(PickupDropsCommand.PickupFeedback fb) throws Exception {
        PickupDropsCommand command = new PickupDropsCommand() {
            @Override
            protected void call(com.player2.playerengine.PlayerEngineController mod,
                                com.player2.playerengine.commands.base.ArgParser parser) {
                this.deliver(fb);
            }
        };
        CommandExecutor executor = new CommandExecutor(null) {
            @Override public String getCommandPrefix() { return "@"; }
        };
        executor.registerNewCommand(command);
        AtomicReference<Outcome> result = new AtomicReference<>();
        executor.execute("@pickup_drops", () -> { },
                () -> result.compareAndSet(null, new Outcome(true, null, null)),
                note -> result.compareAndSet(null, new Outcome(true, note, null)),
                error -> result.compareAndSet(null, new Outcome(false, null, error.getMessage())));
        require(result.get() != null, "command did not resolve synchronously");
        Outcome outcome = result.get();
        AgentConversationData data = new AgentConversationData(null) {
            @Override public UUID getUUID() { return new UUID(0, 1091); }
            @Override public String getName() { return "m10-fixture"; }
        };
        data.onCommandFinish(outcome.finished
                ? new CommandExecutionStopReason.Finished("@pickup_drops", outcome.note)
                : new CommandExecutionStopReason.Error("@pickup_drops", outcome.error));
        Field field = AgentConversationData.class.getDeclaredField("eventQueue");
        field.setAccessible(true);
        Deque<?> queue = (Deque<?>) field.get(data);
        require(queue.size() == 1 && queue.peekLast() instanceof Event.InfoMessage, "expected one feedback message");
        return new Routed(outcome, ((Event.InfoMessage) queue.peekLast()).message());
    }

    private static Map<String, Integer> drops(Object... kv) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (Integer) kv[i + 1]);
        return m;
    }

    private static void show(String label, PickupDropsCommand.PickupFeedback fb) {
        System.out.println("PickupDropsCommandSelfTest " + label + " [" + fb.kind() + "]: " + fb.text());
    }

    private static void noDropsIsACleanEmptyResult() {
        var fb = classify(
                StepState.SUCCEEDED, "", DegradationLevel.CLEAN, "", drops());
        show("no-drops", fb);
        require(fb.kind() == PickupDropsCommand.EndKind.CLEAN, "empty pickup is not a failure");
        require(fb.text().contains("Picked up 0 items"), "zero is stated");
        require(fb.text().contains(PickupDropsCommand.SCOPE_NOTE), "scope stated");
    }

    private static void someDropsListCountsAndScope() {
        var fb = classify(StepState.SUCCEEDED, "", DegradationLevel.CLEAN, "",
                drops("minecraft:oak_log", 3, "minecraft:stick", 2, "minecraft:coal", 0));
        show("some-drops", fb);
        require(fb.kind() == PickupDropsCommand.EndKind.CLEAN, "clean");
        require(fb.text().startsWith("Picked up 5 item(s): 3x minecraft:oak_log, 2x minecraft:stick."),
                "counts from task records, zero entries skipped");
        require(!fb.text().contains("coal"), "zero entry not listed");
        require(fb.text().contains(PickupDropsCommand.SCOPE_NOTE), "scope stated");
    }

    private static void partialPickupKeepsPartialNoteAndCounts() {
        var fb = classify(StepState.SUCCEEDED, "", DegradationLevel.PARTIAL,
                "gather partial: inventory full", drops("minecraft:iron_ingot", 7));
        show("partial", fb);
        require(fb.kind() == PickupDropsCommand.EndKind.PARTIAL, "partial kind");
        require(fb.text().startsWith("gather partial: inventory full. Picked up 7 item(s): 7x minecraft:iron_ingot."),
                "partial note first, then counts");
        require(fb.text().contains(PickupDropsCommand.SCOPE_NOTE), "scope stated");
    }

    private static void interruptedPickupSaysSoWithCountsSoFar() {
        var fb = classify(StepState.FAILED, "CANCELLED_OPERATOR:stop",
                DegradationLevel.CLEAN, "", drops("minecraft:cobblestone", 4));
        show("interrupted-operator", fb);
        require(fb.kind() == PickupDropsCommand.EndKind.INTERRUPTED, "interrupted kind");
        require(fb.text().contains("interrupted (stopped on request)"), "reason named");
        require(fb.text().contains("Picked up 4 item(s): 4x minecraft:cobblestone."), "counts so far");
        var eat = classify(StepState.FAILED, "CANCELLED_SUPERSEDED_BY_SURVIVAL",
                DegradationLevel.CLEAN, "", drops());
        show("interrupted-survival-zero", eat);
        require(eat.text().contains("paused to eat") && eat.text().contains("Picked up 0 items"),
                "survival pause with explicit zero");
        var sup = classify(StepState.FAILED, "CANCELLED_SUPERSEDED",
                DegradationLevel.CLEAN, "", drops());
        require(sup.text().contains("replaced by another task"), "superseded is not mistaken for survival");
    }

    private static void fatalFailureStillFailsButCarriesFacts() {
        var fb = PickupDropsCommand.classifyEnding(StepState.FAILED, "FATAL: x", DegradationLevel.CLEAN, "",
                "inventory full", drops(), true);
        show("fatal", fb);
        require(fb.kind() == PickupDropsCommand.EndKind.FATAL, "fatal kind");
        require(fb.text().startsWith("gather failed: inventory full."), "task's own failure reason");
        require(fb.text().contains("Picked up 0 items"), "facts included");
        var noReason = classify(StepState.FAILED, "FATAL: x", DegradationLevel.CLEAN, "", drops());
        require(noReason.text().startsWith("gather failed: stopped without finishing.")
                        && !noReason.text().contains("no reachable drops"),
                "no invented reason when the task froze none: " + noReason.text());
    }

    private static void unverifiedCountsAreNeverStatedAsFinal() {
        var zero = PickupDropsCommand.classifyEnding(StepState.FAILED, "FATAL: x", DegradationLevel.CLEAN, "",
                "timeout with drops still nearby", drops(), false);
        show("unverified-zero", zero);
        require(zero.text().contains("Picked up 0 confirmed items; the final pickup check could not run"),
                "zero is qualified: " + zero.text());
        require(!zero.text().contains("Picked up 0 items"), "no unqualified zero");
        var some = classify(StepState.SUCCEEDED, "", DegradationLevel.CLEAN, "", drops("minecraft:stick", 2));
        require(some.text().startsWith("Picked up 2 item(s)"), "verified counts are plain");
        var lowerBound = PickupDropsCommand.classifyEnding(StepState.SUCCEEDED, "", DegradationLevel.CLEAN, "",
                null, drops("minecraft:stick", 2), false);
        require(lowerBound.text().startsWith("Picked up at least 2 item(s): 2x minecraft:stick; the final pickup check"),
                "positive count is a lower bound: " + lowerBound.text());
    }

    /** Classifier call with no frozen failure reason and verified counts. */
    private static PickupDropsCommand.PickupFeedback classify(
            StepState state, String log, DegradationLevel degradation, String partialNote, Map<String, Integer> acquired) {
        return PickupDropsCommand.classifyEnding(state, log, degradation, partialNote, null, acquired, true);
    }

    private static void listIsBounded() {
        Map<String, Integer> many = new LinkedHashMap<>();
        for (int i = 0; i < 20; i++) many.put("minecraft:item_" + i, 1);
        String text = PickupDropsCommand.describeAcquired(many);
        require(text.startsWith("Picked up 20 item(s):") && text.contains("and 12 more item types"), "bounded list");
        require(text.length() < 400, "short");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("PickupDropsCommandSelfTest: " + message);
    }
}
