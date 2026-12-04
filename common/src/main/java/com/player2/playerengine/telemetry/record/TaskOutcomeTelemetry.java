package com.player2.playerengine.telemetry.record;

import com.player2.playerengine.player2api.AgentSideEffects.CommandExecutionStopReason;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.telemetry.record.records.TaskOutcomeRecord;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Row F2 (plan 3; ZAR-641 T13): one {@link TaskOutcomeRecord} per command terminal, recorded at the authoritative
 * completion boundary ({@code AgentConversationData.onCommandFinish}; a captured command's one-shot callback reaches
 * it at most once, with that command's own start time), including the durable task-chain terminal
 * ({@code DurablyReported}). The command's note, error message and any model-facing text are never read.
 *
 * <p>Degradation codes come only from the typed per-run levels, handed over when the run ends
 * ({@code AgenticRunRegistry.clear}), and they belong to the captured command that started the run, never to the bot
 * (ZAR-669 S5):
 * <ul>
 *   <li>a captured command is a {@link Command} identity; its execution, every later part of its command line and the
 *       planner's asynchronous continuation run inside its dispatch scope ({@link #dispatch}, {@link #inDispatch});</li>
 *   <li>a run registered inside that scope is owned by that command ({@link #runStarted}); a run registered outside
 *       any scope (a recovered durable run after a restart) is owned by no command;</li>
 *   <li>when the run ends its codes are kept for its owner only ({@link #runEnded}) and taken once by that owner's
 *       terminal ({@link #commandFinished}); a stale, cancelled or later command never takes them, a later capture
 *       never clears them, and untagged completions (gestures) take none.</li>
 * </ul>
 */
public final class TaskOutcomeTelemetry {
    private static final int MAX_TRACKED = 256;
    private static final AtomicLong SEQUENCE = new AtomicLong();
    /** The captured command whose execution (or continuation) runs on this thread. */
    private static final ThreadLocal<Command> DISPATCH = new ThreadLocal<>();
    /** The command that started each registered run (by the identity of the run's state object). */
    private static final Map<Object, Command> RUN_OWNERS = new IdentityHashMap<>();
    /** Codes of ended runs, kept for the command that owns them until its terminal takes them. */
    private static final Map<Long, List<String>> HANDOVER = new ConcurrentHashMap<>();

    private TaskOutcomeTelemetry() {
    }

    /** One captured command: the identity its terminal row and its runs' codes belong to. */
    public static final class Command {
        private final long id;
        private final @Nullable UUID bot;
        private volatile @Nullable String commandId;

        private Command(long id, @Nullable UUID bot) {
            this.id = id;
            this.bot = bot;
        }

        @Override
        public String toString() {
            return "command#" + id;
        }
    }

    /** A captured command's one-shot completion callback, carrying the command's identity. */
    private record OwnedCallback<T>(Command command, Consumer<T> body) implements Consumer<T> {
        @Override
        public void accept(T value) {
            body.accept(value);
        }
    }

    /** A command is captured for the bot: a new identity (codes kept for earlier commands stay theirs). */
    public static Command commandStarted(@Nullable UUID bot) {
        return new Command(SEQUENCE.incrementAndGet(), bot);
    }

    /** Attaches the first canonical registered command ID before dispatch gates can reject the command. */
    public static void commandAccepted(@Nullable Command command, @Nullable String commandId) {
        if (command == null || commandId == null || !commandId.matches("[a-z0-9_]{1,64}")) {
            return;
        }
        synchronized (command) {
            if (command.commandId == null) {
                command.commandId = commandId;
            }
        }
    }

    /** The completion callback of {@code command}, recognisable by {@link #commandOf} where the command is dispatched. */
    public static <T> Consumer<T> owned(Command command, Consumer<T> callback) {
        return command == null || callback == null ? callback : new OwnedCallback<>(command, callback);
    }

    /** The captured command a completion callback belongs to, or null for any other callback. */
    public static @Nullable Command commandOf(@Nullable Object callback) {
        return callback instanceof OwnedCallback<?> owned ? owned.command() : null;
    }

    /** The captured command whose dispatch scope this thread is in, or null. */
    public static @Nullable Command currentDispatch() {
        return DISPATCH.get();
    }

    /** Runs {@code body} inside the dispatch scope of {@code command} (unchanged when null); the scope never leaks. */
    public static void dispatch(@Nullable Command command, Runnable body) {
        if (command == null) {
            body.run();
            return;
        }
        Command outer = DISPATCH.get();
        DISPATCH.set(command);
        try {
            body.run();
        } finally {
            if (outer == null) {
                DISPATCH.remove();
            } else {
                DISPATCH.set(outer);
            }
        }
    }

    /** {@code body} as a task that re-enters the dispatch scope of {@code command} wherever and whenever it runs. */
    public static Runnable inDispatch(@Nullable Command command, Runnable body) {
        return command == null ? body : () -> dispatch(command, body);
    }

    /**
     * A run of the bot was registered: it is owned by the captured command dispatching on this thread when that
     * command is the bot's; the first owner of a run state stays (a re-registration of the same run keeps it).
     */
    public static void runStarted(@Nullable UUID bot, @Nullable Object run) {
        Command command = DISPATCH.get();
        if (bot == null || run == null || command == null || !bot.equals(command.bot)) {
            return;
        }
        synchronized (RUN_OWNERS) {
            if (RUN_OWNERS.containsKey(run)) {
                return;
            }
            if (RUN_OWNERS.size() >= MAX_TRACKED) {
                RUN_OWNERS.clear(); // bounded: owners of runs that were replaced without ending are dropped
            }
            RUN_OWNERS.put(run, command);
        }
    }

    /**
     * A run of the bot ended (every terminal path clears its registry entry): its typed codes are kept for the
     * command that started it; a run without an owner hands its codes to no command.
     */
    public static void runEnded(@Nullable UUID bot, @Nullable Object run, @Nullable List<String> codes) {
        if (bot == null || run == null) {
            return;
        }
        Command owner;
        synchronized (RUN_OWNERS) {
            owner = RUN_OWNERS.remove(run);
        }
        if (owner == null || codes == null || codes.isEmpty()) {
            return;
        }
        if (HANDOVER.size() >= MAX_TRACKED && !HANDOVER.containsKey(owner.id)) {
            HANDOVER.clear(); // bounded: codes of commands whose terminal never came are dropped
        }
        HANDOVER.put(owner.id, List.copyOf(codes));
    }

    /**
     * The terminal of a captured command ({@code command}: it takes only the codes of the runs it started) or of an
     * untagged completion ({@code command == null}: no codes). Records the F2 row for the host account (the recorder
     * keeps only the host's).
     */
    public static void commandFinished(UUID owner, @Nullable Command command, CommandExecutionStopReason reason,
                                       long startedNanos) {
        List<String> codes = command == null ? null : HANDOVER.remove(command.id);
        if (owner == null || reason == null) {
            return;
        }
        String outcome;
        String stopReason = null;
        if (reason instanceof CommandExecutionStopReason.Cancelled cancelled) {
            outcome = "cancelled";
            stopReason = cancelled.reason() == null ? null : cancelled.reason().name();
        } else if (reason instanceof CommandExecutionStopReason.Error error) {
            outcome = "error";
            stopReason = error.code().wire();
        } else if (reason instanceof CommandExecutionStopReason.DurablyReported durable) {
            outcome = durable.successful() ? "finished" : "error";
            if (!durable.successful()) stopReason = CommandFailureCode.OTHER.wire();
        } else {
            outcome = "finished";
        }
        long duration = startedNanos <= 0L ? 0L : Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000_000L);
        TelemetryRecorder.record(owner, new TaskOutcomeRecord(Instant.now(), TelemetryRecordSupport.nextSequence(),
                command == null || command.commandId == null ? "unrecognized_command" : command.commandId,
                outcome, stopReason, duration, codes == null ? List.of() : codes));
    }
}
