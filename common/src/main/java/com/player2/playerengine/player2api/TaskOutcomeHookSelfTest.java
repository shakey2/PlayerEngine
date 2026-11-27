package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.AgenticRunRegistry.DegradationLevel;
import com.player2.playerengine.player2api.AgentSideEffects.CommandExecutionStopReason;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.record.TaskOutcomeTelemetry;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.record.TelemetrySessionSink;
import com.player2.playerengine.telemetry.record.records.TaskOutcomeRecord;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * ZAR-656 R11 and ZAR-669 S5: row F2 driven through the conversation's real command-completion hook (the one-shot
 * callback that {@code captureCommandExecutionCallback} hands to command execution, and the untagged
 * {@code onCommandFinish}), with the real recorder armed for the host account and the real run registry. A run is
 * started inside its command's dispatch scope exactly as {@code AgentSideEffects} runs a captured command
 * ({@code TaskOutcomeTelemetry.inDispatch(commandOf(callback), ...)}), and the planner's asynchronous continuation
 * re-enters it as {@code AgenticPlannerService} does. A degraded success, a durable task-chain failure, duplicate and
 * stale completions, a cancellation, an untagged gesture and overlapping stale/newer commands with distinct typed codes
 * (both completion orders, a run ending after a newer capture, a run registered after the planner's thread hop) are
 * each checked against the recorder's actual output: exactly one row per command, each command's typed degradation
 * codes only, no free-form text.
 */
public final class TaskOutcomeHookSelfTest {
    private static final UUID OWNER = TelemetryCoreSelfTestSupport.ACCOUNT_A;
    private static final UUID BOT = UUID.fromString("6a1d2c3e-4b5f-4a7b-8c9d-0e1f2a3b4c5d");
    private static final UUID CONVERSATION = UUID.fromString("7b2e3d4f-5c6a-4b8c-9dae-1f2a3b4c5d6e");

    private TaskOutcomeHookSelfTest() {
    }

    public static void run() {
        List<TelemetryRecord> got = new CopyOnWriteArrayList<>();
        TelemetryRecorder.armHost(OWNER, new TelemetrySessionSink() {
            @Override
            public boolean accepts(TelemetryCategory category) {
                return true;
            }

            @Override
            public void offer(TelemetryRecord record) {
                got.add(record);
            }
        });
        try {
            AgentConversationData data = fixture();

            // a degraded success: the command starts its run, the run's typed levels are handed over where it ends
            Consumer<CommandExecutionStopReason> deposit = data.captureCommandExecutionCallback();
            AgenticRunState run = new AgenticRunState("run-r11", "store iron", "selftest");
            run.setDepositDegraded(DegradationLevel.PARTIAL, "container_full");
            run.setLabelDegraded(DegradationLevel.SKIPPED, "no_sign_item");
            dispatchAs(deposit, () -> AgenticRunRegistry.register(BOT, run));
            AgenticRunRegistry.clear(BOT); // the production terminal of every run
            deposit.accept(new CommandExecutionStopReason.Finished("deposit_items",
                    "deposited 3 item(s) into NOTE_TEXT_MARKER"));
            deposit.accept(new CommandExecutionStopReason.Finished("deposit_items", "duplicate NOTE_TEXT_MARKER"));
            List<TaskOutcomeRecord> rows = rows(got);
            require(rows.size() == 1, "one row for the command, the duplicate completion adds none: " + rows.size());
            JsonObject ok = rows.get(0).toJson();
            require("finished".equals(rows.get(0).outcome())
                    && "[\"DEPOSIT_PARTIAL\",\"LABEL_SKIPPED\"]".equals(ok.getAsJsonArray("degradation_codes").toString()),
                    "degraded success with its typed codes: " + ok);

            // a durable task-chain failure (DurablyReported), completed twice
            Consumer<CommandExecutionStopReason> farm = data.captureCommandExecutionCallback();
            farm.accept(new CommandExecutionStopReason.DurablyReported("setup_farm", false));
            farm.accept(new CommandExecutionStopReason.DurablyReported("setup_farm", true));
            rows = rows(got);
            require(rows.size() == 2 && "error".equals(rows.get(1).outcome()) && rows.get(1).candidateEvent() != null
                    && "task_failed".equals(rows.get(1).candidateEvent().event()),
                    "the durable failure is recorded once, as task_failed");

            // stale completions (captured before an operator stop): the conversation drops their feedback, but each
            // command still owns its one row
            Consumer<CommandExecutionStopReason> build = data.captureCommandExecutionCallback();
            Consumer<CommandExecutionStopReason> follow = data.captureCommandExecutionCallback();
            data.cancelPendingModelActionsForOperatorStop();
            build.accept(new CommandExecutionStopReason.Error("@build", "late failure ERRTEXT_MARKER"));
            build.accept(new CommandExecutionStopReason.Error("@build", "again ERRTEXT_MARKER"));
            follow.accept(new CommandExecutionStopReason.Cancelled("follow"));
            rows = rows(got);
            require(rows.size() == 4 && "error".equals(rows.get(2).outcome()) && "cancelled".equals(rows.get(3).outcome()),
                    "one row each for the stale error and the cancellation: " + rows.size());

            // an untagged completion (a gesture) between a run's end and its command's terminal takes no codes
            Consumer<CommandExecutionStopReason> mine = data.captureCommandExecutionCallback();
            AgenticRunState mineRun = new AgenticRunState("run-r11-b", "mine", "selftest");
            mineRun.setMineDegraded(DegradationLevel.PARTIAL, "timeout");
            dispatchAs(mine, () -> AgenticRunRegistry.register(BOT, mineRun));
            AgenticRunRegistry.clear(BOT);
            data.onCommandFinish(new CommandExecutionStopReason.Finished("bodylang nod_head", null));
            mine.accept(new CommandExecutionStopReason.Finished("mine", null));
            rows = rows(got);
            require(rows.size() == 6, "a row for the gesture and one for the command: " + rows.size());
            require(rows.get(4).toJson().getAsJsonArray("degradation_codes").isEmpty()
                    && "[\"MINE_PARTIAL\"]".equals(rows.get(5).toJson().getAsJsonArray("degradation_codes").toString()),
                    "the run's codes stay with the command that owns the run: " + rows.get(4).toJson() + " / "
                            + rows.get(5).toJson());

            // ZAR-669 S5: overlapping stale A and newer B, each with its own run and distinct typed codes
            overlapping(data, got, true, false);  // A's run ends before B is captured; stale A completes first
            overlapping(data, got, false, false); // A's run ends after B is captured; newer B completes first
            overlapping(data, got, false, true);  // A's run starts after the planner's thread hop, B completes first
            overlapping(data, got, true, true);   // the same with stale A completing first

            // a run registered outside any captured command (a durable run recovered after a restart) owns no codes
            Consumer<CommandExecutionStopReason> later = data.captureCommandExecutionCallback();
            AgenticRunState recovered = new AgenticRunState("run-s5-recovered", "farm", "recovery_adoption");
            recovered.setFarmDegraded(DegradationLevel.PARTIAL, "no_seeds");
            AgenticRunRegistry.register(BOT, recovered);
            AgenticRunRegistry.clear(BOT);
            later.accept(new CommandExecutionStopReason.Finished("follow", null));
            rows = rows(got);
            require(rows.get(rows.size() - 1).toJson().getAsJsonArray("degradation_codes").isEmpty(),
                    "a later command never takes the codes of a run it did not start");

            // nothing free-form ever reaches a row; every row is a valid tel-failure line
            for (TaskOutcomeRecord r : rows) {
                String j = r.toJson().toString();
                require(!j.contains("NOTE_TEXT_MARKER") && !j.contains("ERRTEXT_MARKER") && !j.contains("container_full")
                        && !j.contains("no_sign_item") && !j.contains("timeout\"") && !j.contains("no_fuel")
                        && !j.contains("no_seeds"), "no note, error or reason text: " + j);
                List<String> errors = TelemetryCoreSelfTestSupport.validate(
                        TelemetryCoreSelfTestSupport.contractJson("tel-failure.schema.json"), r.toJson());
                require(errors.isEmpty(), "row valid against tel-failure: " + errors);
            }
        } finally {
            TelemetryRecorder.disarm();
            AgenticRunRegistry.clear(BOT);
        }
    }

    /**
     * Command A starts its run, an operator stop makes A stale, command B is captured and starts its own run. A's run
     * ends before or after B's capture; with {@code plannerHop} A's run is registered only after the planner's thread
     * hop, once B's run has ended. The terminals arrive stale-first or newer-first: each row carries its own codes.
     */
    private static void overlapping(AgentConversationData data, List<TelemetryRecord> got, boolean staleFirst,
                                    boolean plannerHop) {
        int before = rows(got).size();
        AgenticRunState runA = new AgenticRunState("run-s5-a", "deposit", "selftest");
        runA.setDepositDegraded(DegradationLevel.PARTIAL, "container_full");
        AgenticRunState runB = new AgenticRunState("run-s5-b", "smelt", "selftest");
        runB.setSmeltDegraded(DegradationLevel.SKIPPED, "no_fuel");

        Consumer<CommandExecutionStopReason> a = data.captureCommandExecutionCallback();
        Runnable[] planned = new Runnable[1];
        dispatchAs(a, () -> {
            if (plannerHop) {
                // as AgenticPlannerService: the outcome is delivered later, on another thread, in A's dispatch
                planned[0] = TaskOutcomeTelemetry.inDispatch(TaskOutcomeTelemetry.currentDispatch(),
                        () -> AgenticRunRegistry.register(BOT, runA));
            } else {
                AgenticRunRegistry.register(BOT, runA);
            }
        });
        boolean endedEarly = staleFirst && !plannerHop;
        if (endedEarly) {
            AgenticRunRegistry.clear(BOT); // A's codes are handed over before B exists
        }
        data.cancelPendingModelActionsForOperatorStop(); // A is stale from here on
        Consumer<CommandExecutionStopReason> b = data.captureCommandExecutionCallback(); // clears nothing of A's
        if (!endedEarly && !plannerHop) {
            AgenticRunRegistry.clear(BOT); // A's run ends after B was captured: its codes stay A's
        }
        dispatchAs(b, () -> AgenticRunRegistry.register(BOT, runB));
        AgenticRunRegistry.clear(BOT);
        if (plannerHop) {
            ExecutorService hop = Executors.newSingleThreadExecutor();
            try {
                hop.submit(planned[0]).get(30, TimeUnit.SECONDS); // registered after B: still A's run
            } catch (Exception e) {
                throw new AssertionError(e);
            } finally {
                hop.shutdownNow();
            }
            AgenticRunRegistry.clear(BOT);
        }
        CommandExecutionStopReason endA = new CommandExecutionStopReason.Error("deposit_items",
                "late failure ERRTEXT_MARKER");
        CommandExecutionStopReason endB = new CommandExecutionStopReason.Finished("smelt_items", "NOTE_TEXT_MARKER");
        if (staleFirst) {
            a.accept(endA);
            b.accept(endB);
        } else {
            b.accept(endB);
            a.accept(endA);
        }
        List<TaskOutcomeRecord> rows = rows(got);
        require(rows.size() == before + 2, "one row per command: " + (rows.size() - before));
        JsonObject rowA = null;
        JsonObject rowB = null;
        for (TaskOutcomeRecord r : rows.subList(before, rows.size())) {
            JsonObject j = r.toJson();
            if ("deposit_items".equals(j.get("task_type").getAsString())) {
                rowA = j;
            } else if ("smelt_items".equals(j.get("task_type").getAsString())) {
                rowB = j;
            }
        }
        String order = (staleFirst ? "stale first" : "newer first") + (plannerHop ? ", planner hop" : "");
        require(rowA != null && "[\"DEPOSIT_PARTIAL\"]".equals(rowA.getAsJsonArray("degradation_codes").toString()),
                "stale A keeps exactly its own run's codes (" + order + "): " + rowA);
        require(rowB != null && "[\"SMELT_SKIPPED\"]".equals(rowB.getAsJsonArray("degradation_codes").toString()),
                "newer B keeps exactly its own run's codes (" + order + "): " + rowB);
    }

    /** Runs {@code body} as {@code AgentSideEffects} runs a captured command's execution: in its dispatch scope. */
    private static void dispatchAs(Consumer<CommandExecutionStopReason> callback, Runnable body) {
        Runnable scoped = TaskOutcomeTelemetry.inDispatch(TaskOutcomeTelemetry.commandOf(callback), body);
        require(scoped != body, "the captured callback carries its command's identity");
        scoped.run();
        require(TaskOutcomeTelemetry.currentDispatch() == null, "the dispatch scope never leaks");
    }

    /** A conversation without a live game: the owner and bot ids the hook records with are those of the fixture. */
    private static AgentConversationData fixture() {
        return new AgentConversationData(null) {
            @Override
            public UUID getUUID() {
                return CONVERSATION;
            }

            @Override
            public String getName() {
                return "r11-fixture";
            }

            @Override
            UUID telemetryOwnerUuid() {
                return OWNER;
            }

            @Override
            UUID telemetryBotUuid() {
                return BOT;
            }
        };
    }

    private static List<TaskOutcomeRecord> rows(List<TelemetryRecord> got) {
        List<TaskOutcomeRecord> out = new ArrayList<>();
        for (TelemetryRecord r : got) {
            if (r instanceof TaskOutcomeRecord t) {
                out.add(t);
            }
        }
        return out;
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
