package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.AgenticRunRegistry.DegradationLevel;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.BodyLanguageCommand;
import com.player2.playerengine.commands.DepositToStorageCommand;
import com.player2.playerengine.commands.PlantFarmCommand;
import com.player2.playerengine.commands.ScanStorageCommand;
import com.player2.playerengine.commands.SetupFarmCommand;
import com.player2.playerengine.commands.WithdrawFromStorageCommand;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.containeraccess.ScanReportFormatter;
import com.player2.playerengine.containeraccess.StorageAccessCode;
import com.player2.playerengine.containeraccess.StorageItemArgs;
import com.player2.playerengine.player2api.AgentSideEffects.CommandExecutionStopReason;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.record.TaskOutcomeTelemetry;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.record.TelemetrySessionSink;
import com.player2.playerengine.telemetry.record.records.TaskOutcomeRecord;
import com.player2.playerengine.tasks.farming.FarmTaskReason;
import com.player2.playerengine.tasks.farming.PlantFarmReason;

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
            TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(deposit), "deposit_items");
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
                    && "deposit_items".equals(rows.get(0).taskType())
                    && "[\"DEPOSIT_PARTIAL\",\"LABEL_SKIPPED\"]".equals(ok.getAsJsonArray("degradation_codes").toString()),
                    "degraded success with its typed codes: " + ok);

            // a durable task-chain failure (DurablyReported), completed twice
            Consumer<CommandExecutionStopReason> farm = data.captureCommandExecutionCallback();
            TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(farm), "setup_farm");
            farm.accept(new CommandExecutionStopReason.DurablyReported("setup_farm", false));
            farm.accept(new CommandExecutionStopReason.DurablyReported("setup_farm", true));
            rows = rows(got);
            require(rows.size() == 2 && "error".equals(rows.get(1).outcome()) && rows.get(1).candidateEvent() != null
                    && "task_failed".equals(rows.get(1).candidateEvent().event())
                    && "other".equals(rows.get(1).stopReason()),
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
            TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(mine), "mine_block");
            AgenticRunState mineRun = new AgenticRunState("run-r11-b", "mine", "selftest");
            mineRun.setMineDegraded(DegradationLevel.PARTIAL, "timeout");
            dispatchAs(mine, () -> AgenticRunRegistry.register(BOT, mineRun));
            AgenticRunRegistry.clear(BOT);
            data.onCommandFinish(new CommandExecutionStopReason.Finished("bodylang nod_head", null));
            mine.accept(new CommandExecutionStopReason.Finished("mine", null));
            rows = rows(got);
            require(rows.size() == 6, "a row for the gesture and one for the command: " + rows.size());
            require(rows.get(4).toJson().getAsJsonArray("degradation_codes").isEmpty()
                    && "unrecognized_command".equals(rows.get(4).taskType())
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

            taggedTerminalRows(data, got);
            productionTaggingRows(data, got);
            argumentValidationTerminalRows(data, got);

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
            // the rows recorded by the tagging sections too: no goal/error/note text, every row a valid tel-failure line
            for (TaskOutcomeRecord r : rows(got)) {
                String j = r.toJson().toString();
                require(!j.contains("NOTE_TEXT_MARKER") && !j.contains("ERRTEXT_MARKER")
                        && !j.contains("private goal marker") && !j.contains("private error marker")
                        && !j.contains("feedback text"), "no note, error or goal text: " + j);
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
        TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(a), "deposit_items");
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
        TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(b), "smelt_items");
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

    private static void taggedTerminalRows(AgentConversationData data, List<TelemetryRecord> got) {
        String[] wireCodes = {"invalid_argument", "unknown_command", "no_suitable_site", "timeout", "rejected", "other"};
        CommandFailureCode[] codes = CommandFailureCode.values();
        for (int i = 0; i < codes.length; i++) {
            Consumer<CommandExecutionStopReason> callback = data.captureCommandExecutionCallback();
            TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(callback),
                    i == 1 ? CommandExecutor.resolveName("drop") : "setup_farm");
            // The first valid ID wins, even if a later alias or invalid value is offered.
            TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(callback), "ignored_second_id");
            // each terminal is a distinct failure: identical consecutive errors would trip the conversation's
            // repeated-failure breaker (two strikes), which is not what this loop exercises
            callback.accept(new CommandExecutionStopReason.Error("@agentic private goal marker " + i,
                    "private error marker " + i, codes[i]));
            TaskOutcomeRecord row = rows(got).get(rows(got).size() - 1);
            String expectedId = i == 1 ? "give" : "setup_farm";
            require(expectedId.equals(row.taskType()) && "error".equals(row.outcome())
                            && wireCodes[i].equals(row.stopReason()),
                    "typed error code and canonical command id reached the row: " + row.toJson());
            require(!row.toJson().toString().contains("private goal marker")
                            && !row.toJson().toString().contains("private error marker"),
                    "goal and error text never reach telemetry");
        }

        Consumer<CommandExecutionStopReason> missing = data.captureCommandExecutionCallback();
        TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(missing), null);
        missing.accept(new CommandExecutionStopReason.Error("unknown-command feedback", "feedback text",
                CommandFailureCode.UNKNOWN_COMMAND));
        TaskOutcomeRecord unrecognized = rows(got).get(rows(got).size() - 1);
        require("unrecognized_command".equals(unrecognized.taskType())
                        && "unknown_command".equals(unrecognized.stopReason()),
                "unregistered command names use the fixed sentinel");

        try {
            CommandExecutor executor = new CommandExecutor(null) {
                @Override
                public String getCommandPrefix() {
                    return "@";
                }
            };
            executor.registerNewCommand(new Command("parse_failure", "self-test argument parsing",
                    new Arg<>(Integer.class, "count")) {
                @Override
                protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
                    parser.get(Integer.class);
                }
            });
            Consumer<CommandExecutionStopReason> parsed = data.captureCommandExecutionCallback();
            TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(parsed), "parse_failure");
            executor.execute("@parse_failure invalid", () -> { }, () -> { }, error ->
                    parsed.accept(new CommandExecutionStopReason.Error("@parse_failure", error.getMessage(),
                            error.failureCode())));
            require("invalid_argument".equals(rows(got).get(rows(got).size() - 1).stopReason()),
                    "argument parsing code survives CommandExecutor usage wrapping");
        } catch (CommandException e) {
            throw new AssertionError("could not initialize parsing self-test", e);
        }

        Consumer<CommandExecutionStopReason> cancelled = data.captureCommandExecutionCallback();
        TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(cancelled), "follow");
        cancelled.accept(new CommandExecutionStopReason.Cancelled("follow", com.player2.playerengine.executor.StopReason.CANCELLED_OPERATOR));
        TaskOutcomeRecord cancelledRow = rows(got).get(rows(got).size() - 1);
        require("CANCELLED_OPERATOR".equals(cancelledRow.stopReason()), "cancellation stop names remain uppercase");
    }

    /**
     * The production tagging path: {@code AgentSideEffects.tagTelemetryCommand} (the one method
     * {@code onCommandListGeneratedInternal} calls before its rejection gates) tags each captured command, then its
     * terminal is the real rejection seam or the real typed failure-code mapping of the planting/farm commands.
     */
    private static void productionTaggingRows(AgentConversationData data, List<TelemetryRecord> got) {
        CommandExecutor executor = new CommandExecutor(null) {
            @Override
            public String getCommandPrefix() {
                return "@";
            }
        };
        for (String name : new String[] {"mine", "give", "setup_farm", "plant_farm"}) {
            executor.registerNewCommand(new Command(name, "self-test " + name) {
                @Override
                protected void call(PlayerEngineController mod, ArgParser parser) {
                }
            });
        }
        // each terminal below is a distinct failure (the conversation's repeated-failure breaker halts on the second
        // identical consecutive error and the fixture has no controller to report that to)
        int failures = 0;

        String[][] cases = {
                {"@mine stone", "mine"},
                {"@drop dirt 1", "give"}, // alias resolves to the registered command
                {"@setup_farm bot", "setup_farm"},
                {"@plant_farm wheat=4;@mine stone", "plant_farm"}, // the first command of a list
                {"@no_such_command arg", "unrecognized_command"},
        };
        for (String[] c : cases) {
            Consumer<CommandExecutionStopReason> callback = data.captureCommandExecutionCallback();
            AgentSideEffects.tagTelemetryCommand(c[0], executor, callback);
            callback.accept(new CommandExecutionStopReason.Error("x" + failures, "private error marker " + failures++,
                    CommandFailureCode.UNKNOWN_COMMAND));
            TaskOutcomeRecord row = last(got);
            require(c[1].equals(row.taskType()) && "unknown_command".equals(row.stopReason()),
                    "production tagging of '" + c[0] + "' reached the row as " + c[1] + ": " + row.toJson());
        }

        // the tag is attached before the rejection gates: each real rejection seam's row carries the command ID
        Consumer<CommandExecutionStopReason> protectedMine = data.captureCommandExecutionCallback();
        AgentSideEffects.tagTelemetryCommand("@mine diamond_ore", executor, protectedMine);
        AgentSideEffects.completeRejectedProtectedRecoveryMine(protectedMine);
        TaskOutcomeRecord rejectedMine = last(got);
        require("mine".equals(rejectedMine.taskType()) && "error".equals(rejectedMine.outcome())
                        && "rejected".equals(rejectedMine.stopReason()),
                "the rejected protected recovery mine carries its command id and 'rejected': " + rejectedMine.toJson());
        Consumer<CommandExecutionStopReason> mixed = data.captureCommandExecutionCallback();
        AgentSideEffects.tagTelemetryCommand("@setup_farm bot;@follow", executor, mixed);
        AgentSideEffects.completeRejectedMixedStateCommand(mixed);
        TaskOutcomeRecord rejectedMixed = last(got);
        require("setup_farm".equals(rejectedMixed.taskType()) && "rejected".equals(rejectedMixed.stopReason()),
                "the rejected mixed-state command carries its command id and 'rejected': " + rejectedMixed.toJson());

        // best-effort: tagging never throws, whatever it is given
        AgentSideEffects.tagTelemetryCommand("@mine stone", null, data.captureCommandExecutionCallback());
        AgentSideEffects.tagTelemetryCommand(null, executor, data.captureCommandExecutionCallback());
        AgentSideEffects.tagTelemetryCommand("@mine stone", executor, null);

        // planting: the command's real failure-code mapping, then a failure terminal carrying it reaches a row
        require(PlantFarmCommand.plantFailureCode(PlantFarmReason.OPERATION_TIMEOUT) == CommandFailureCode.TIMEOUT
                        && PlantFarmCommand.plantFailureCode(PlantFarmReason.ACQUISITION_TIMEOUT)
                                == CommandFailureCode.TIMEOUT
                        && PlantFarmCommand.plantFailureCode(PlantFarmReason.NO_RECORDED_FARMS)
                                == CommandFailureCode.OTHER
                        && PlantFarmCommand.plantFailureCode(null) == CommandFailureCode.OTHER,
                "planting failure codes: timeouts are 'timeout', every other reason is 'other'");
        PlantFarmReason[] plantReasons = {PlantFarmReason.OPERATION_TIMEOUT, PlantFarmReason.NO_RECORDED_FARMS};
        String[] plantWire = {"timeout", "other"};
        for (int i = 0; i < plantReasons.length; i++) {
            Consumer<CommandExecutionStopReason> plant = data.captureCommandExecutionCallback();
            AgentSideEffects.tagTelemetryCommand("@plant_farm wheat=4", executor, plant);
            plant.accept(new CommandExecutionStopReason.Error("plant_farm " + i, "private error marker " + i,
                    PlantFarmCommand.plantFailureCode(plantReasons[i])));
            TaskOutcomeRecord row = last(got);
            require("plant_farm".equals(row.taskType()) && "error".equals(row.outcome())
                            && plantWire[i].equals(row.stopReason()),
                    "a planting failure (" + plantReasons[i] + ") reaches a row with code " + plantWire[i] + ": "
                            + row.toJson());
        }

        // farm setup: the command's real failure-code mapping
        require(SetupFarmCommand.farmFailureCode(FarmTaskReason.NO_SUITABLE_SITE) == CommandFailureCode.NO_SUITABLE_SITE
                        && SetupFarmCommand.farmFailureCode(FarmTaskReason.SETUP_TIMEOUT) == CommandFailureCode.TIMEOUT
                        && SetupFarmCommand.farmFailureCode(FarmTaskReason.WATER_EVAPORATES) == CommandFailureCode.OTHER
                        && SetupFarmCommand.farmFailureCode(null) == CommandFailureCode.OTHER,
                "farm setup failure codes: no_suitable_site, timeout, and 'other' for any other reason");
    }

    /**
     * Argument-validation failure codes, taken from the REAL decisions rather than stand-in commands:
     * {@code BodyLanguageCommand.gestureRejectionCode} (the call its unknown-gesture branch makes),
     * {@code CommandFailureCode.fromStorageAccessCode(s)} (the one mapping every storage command uses), and the
     * {@code preflightFailureCode} / {@code parseFailureCode} helpers the transfer and scan commands call. A real
     * command's {@code call()} cannot reach its terminal without a live controller (it reports through it), so
     * each decision is asserted directly and its code is then carried through the production tag, callback and
     * recorder path. Reverting any of these production decisions fails this case.
     */
    private static void argumentValidationTerminalRows(AgentConversationData data, List<TelemetryRecord> got) {
        require(BodyLanguageCommand.gestureRejectionCode("unknown_gesture") == CommandFailureCode.INVALID_ARGUMENT
                        && BodyLanguageCommand.gestureRejectionCode("greeting") == null,
                "an unknown gesture is rejected as invalid_argument and a known one is not rejected");
        for (StorageAccessCode code : StorageAccessCode.values()) {
            boolean argumentCode = code == StorageAccessCode.INVALID_ARGUMENT
                    || code == StorageAccessCode.INVALID_ITEM_NAME
                    || code == StorageAccessCode.INVALID_COUNT
                    || code == StorageAccessCode.INVALID_SLOT;
            require(CommandFailureCode.fromStorageAccessCode(code)
                            == (argumentCode ? CommandFailureCode.INVALID_ARGUMENT : CommandFailureCode.OTHER),
                    "storage code " + code + " maps to " + (argumentCode ? "invalid_argument" : "other"));
        }
        require(CommandFailureCode.fromStorageAccessCode(null) == CommandFailureCode.OTHER,
                "a missing storage code maps to 'other'");

        CommandFailureCode unknownItem = WithdrawFromStorageCommand.preflightFailureCode(List.of(
                new ScanReportFormatter.EntryFailure(StorageAccessCode.INVALID_ITEM_NAME, "wood", "x")));
        CommandFailureCode badCount = DepositToStorageCommand.preflightFailureCode(List.of(
                new ScanReportFormatter.EntryFailure(StorageAccessCode.INVALID_COUNT, "0", "x")));
        CommandFailureCode mixed = DepositToStorageCommand.preflightFailureCode(List.of(
                new ScanReportFormatter.EntryFailure(StorageAccessCode.CONTAINER_TOO_FAR, "", "x"),
                new ScanReportFormatter.EntryFailure(StorageAccessCode.INVALID_ITEM_NAME, "wood", "x")));
        CommandFailureCode scanItem = ScanStorageCommand.parseFailureCode(List.of(
                new StorageItemArgs.ParseFailure(StorageAccessCode.INVALID_ITEM_NAME, "wood", "x")));
        CommandFailureCode tooFar = WithdrawFromStorageCommand.preflightFailureCode(List.of(
                new ScanReportFormatter.EntryFailure(StorageAccessCode.CONTAINER_TOO_FAR, "", "x")));

        CommandExecutor executor = new CommandExecutor(null) {
            @Override
            public String getCommandPrefix() {
                return "@";
            }
        };
        for (String name : new String[] {"bodylang", "withdraw_from_storage", "deposit_to_storage",
                "scan_storage"}) {
            executor.registerNewCommand(new Command(name, "self-test " + name) {
                @Override
                protected void call(PlayerEngineController mod, ArgParser parser) {
                }
            });
        }
        // {command line, task type, expected wire}; the code under test is the matching entry of 'decided'
        String[][] cases = {
                {"@bodylang unknown_gesture", "bodylang", "invalid_argument"},
                {"@withdraw_from_storage 10 64 10 wood 5", "withdraw_from_storage", "invalid_argument"},
                {"@deposit_to_storage 10 64 10 dirt 0", "deposit_to_storage", "invalid_argument"},
                {"@deposit_to_storage 10 64 10 wood, dirt", "deposit_to_storage", "invalid_argument"},
                {"@scan_storage 10 64 10 targeted wood", "scan_storage", "invalid_argument"},
                {"@withdraw_from_storage 10 64 10 dirt 5", "withdraw_from_storage", "other"},
        };
        CommandFailureCode[] decided = {BodyLanguageCommand.gestureRejectionCode("unknown_gesture"), unknownItem,
                badCount, mixed, scanItem, tooFar};
        for (int i = 0; i < cases.length; i++) {
            Consumer<CommandExecutionStopReason> callback = data.captureCommandExecutionCallback();
            AgentSideEffects.tagTelemetryCommand(cases[i][0], executor, callback);
            callback.accept(new CommandExecutionStopReason.Error(
                    cases[i][1], "private error marker " + i, decided[i]));
            TaskOutcomeRecord row = last(got);
            require(cases[i][1].equals(row.taskType()) && "error".equals(row.outcome())
                            && cases[i][2].equals(row.stopReason()),
                    "'" + cases[i][0] + "' decided " + cases[i][2] + " and reached the task record: " + row.toJson());
        }
    }

    private static TaskOutcomeRecord last(List<TelemetryRecord> got) {
        List<TaskOutcomeRecord> all = rows(got);
        return all.get(all.size() - 1);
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
