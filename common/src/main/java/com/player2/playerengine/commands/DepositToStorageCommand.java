package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.containeraccess.ContainerResolver;
import com.player2.playerengine.containeraccess.ResolvedContainer;
import com.player2.playerengine.containeraccess.ScanReportFormatter;
import com.player2.playerengine.containeraccess.StorageAccessCode;
import com.player2.playerengine.containeraccess.StorageItemArgs;
import com.player2.playerengine.player2api.AiConversationFeedback;
import com.player2.playerengine.tasks.container.BoundedContainerTransferTask;
import com.player2.playerengine.util.Debug;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

/**
 * {@code deposit_to_storage <x> <y> <z> <items...>} — precise, validation-first deposit from the
 * bot's own inventory into the container at the given position (Part C4.5, WS4).
 *
 * <p>This is the PRECISE command: the legacy {@code deposit} keeps its bulk store-everything
 * behavior (and its non-gear keep rules), which deliberately do NOT apply here. The items tail
 * uses the {@link StorageItemArgs} grammar (Decision 11); an omitted count deposits all the bot
 * carries of that item (best-effort per entry). Explicit counts are atomic across the whole
 * entry list: if any explicit entry fails validation against the live 54-slot-aware container
 * view, nothing in the command moves — including its omitted-count entries — and the error
 * enumerates every failing entry with its exact live number.
 *
 * <p>{@code call()} only parses args and runs the travel-cap PRECHECK; the session logic lives
 * in {@link BoundedContainerTransferTask} (validation view == transfer view, Decision 4) and the
 * typed outcome is mapped to the finish paths inside the {@code runUserTask} callback. Every
 * failure and degradation reaches the model, the player
 * ({@code reportAgenticProgress(msg, true)}), and the server log — Decision 5.
 */
public class DepositToStorageCommand extends Command {

    public DepositToStorageCommand() throws CommandException {
        super(
                "deposit_to_storage",
                "deposit_to_storage <x> <y> <z> <items...>. Put a precise selection of your items into"
                        + " the container at x y z (chest/double chest/barrel/shulker). items: entries"
                        + " separated by \",\", each \"<item>\" or \"<item> <count>\"; omit the count to"
                        + " deposit all you carry. Example: deposit_to_storage 120 64 -33 dirt 64,"
                        + " oak_planks. Explicit counts are atomic: if any cannot fit, nothing moves and"
                        + " the error names the live room. Use deposit for bulk store-everything behavior.",
                new Arg<>(Integer.class, "x"),
                new Arg<>(Integer.class, "y"),
                new Arg<>(Integer.class, "z"),
                new Arg<>(String.class, "items", "", 3, false));
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        String[] u = parser.getArgUnits();
        if (u == null || u.length < 4) {
            failBeforeTask(mod, null,
                    List.of(new ScanReportFormatter.EntryFailure(
                            StorageAccessCode.INVALID_ARGUMENT, "",
                            "expected <x> <y> <z> <items...>; usage: " + this.getHelpRepresentation())),
                    "");
            return;
        }
        int x;
        int y;
        int z;
        try {
            x = Integer.parseInt(u[0].trim());
            y = Integer.parseInt(u[1].trim());
            z = Integer.parseInt(u[2].trim());
        } catch (NumberFormatException e) {
            failBeforeTask(mod, null,
                    List.of(new ScanReportFormatter.EntryFailure(
                            StorageAccessCode.INVALID_ARGUMENT, "",
                            "x y z must be integers; usage: " + this.getHelpRepresentation())),
                    "");
            return;
        }
        BlockPos pos = new BlockPos(x, y, z);

        String[] tail = Arrays.copyOfRange(u, 3, u.length);
        StorageItemArgs.ParseResult parsed = StorageItemArgs.parse(tail);
        if (!parsed.ok()) {
            // Parse phase: ONE error enumerating EVERY failing entry, command order; the bot
            // never moves.
            List<ScanReportFormatter.EntryFailure> entryFailures = new ArrayList<>();
            for (StorageItemArgs.ParseFailure f : parsed.failures()) {
                entryFailures.add(new ScanReportFormatter.EntryFailure(f.code(), f.token(), f.detail()));
            }
            failBeforeTask(mod, pos, entryFailures, String.join(" ", tail));
            return;
        }
        String reqSummary = summarizeRequest(parsed.queries());

        // PRECHECK: travel cap — beyond it no navigation ever starts.
        double cap = ContainerResolver.STORAGE_TRAVEL_CAP_BLOCKS;
        double distSq = mod.getEntity().position()
                .distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        if (distSq > cap * cap) {
            failBeforeTask(mod, pos,
                    List.of(new ScanReportFormatter.EntryFailure(
                            StorageAccessCode.CONTAINER_TOO_FAR, "",
                            "target " + ContainerResolver.formatPos(pos) + " is " + (int) Math.sqrt(distSq)
                                    + " blocks away, beyond the " + (int) cap + "-block storage travel cap")),
                    reqSummary);
            return;
        }

        BoundedContainerTransferTask task = new BoundedContainerTransferTask(
                ScanReportFormatter.TransferDirection.DEPOSIT, pos, parsed.queries());
        mod.runUserTask(task, () -> handleOutcome(mod, pos, reqSummary, task));
    }

    /** Maps the task's typed outcome to the finish paths (runs inside the task callback). */
    private void handleOutcome(
            PlayerEngineController mod, BlockPos pos, String reqSummary, BoundedContainerTransferTask task) {
        BoundedContainerTransferTask.Outcome outcome = task.outcome();
        ResolvedContainer rc = task.resolvedContainer();
        if (outcome == BoundedContainerTransferTask.Outcome.MOVED_ALL) {
            String receipt = ScanReportFormatter.transferReceipt(
                    ScanReportFormatter.TransferDirection.DEPOSIT, rc, task.entryOutcomes());
            mod.reportAgenticProgress(
                    Component.translatable("message.playerengine.storage.deposit_ok",
                            humanItems(task.entryOutcomes()), humanKind(rc), humanPos(pos)),
                    true);
            Debug.logMessage("storage-tx ok dir=deposit pos=" + ContainerResolver.formatPos(pos)
                    + " kind=" + kindToken(rc) + " moved=" + movedSummary(task.entryOutcomes())
                    + " bot=" + botName(mod));
            AiConversationFeedback.enqueueInfo(mod, receipt);
            this.finish();
        } else if (outcome == BoundedContainerTransferTask.Outcome.MOVED_PARTIAL) {
            String receipt = ScanReportFormatter.transferReceipt(
                    ScanReportFormatter.TransferDirection.DEPOSIT, rc, task.entryOutcomes());
            mod.reportAgenticProgress(
                    Component.translatable("message.playerengine.storage.deposit_partial",
                            humanItems(task.entryOutcomes()), humanKind(rc), humanPos(pos),
                            firstShortReason(task.entryOutcomes())),
                    true);
            Debug.logMessage("storage-tx partial dir=deposit pos=" + ContainerResolver.formatPos(pos)
                    + " kind=" + kindToken(rc) + " code=" + task.code().token()
                    + " moved=" + movedSummary(task.entryOutcomes()) + " bot=" + botName(mod));
            // Degraded success: the receipt rides the note so the model sees per-entry truth.
            this.finishWithNote(receipt);
        } else {
            // NOTHING and FAILED both end via the error path with per-entry live numbers.
            reportFailure(mod, pos, rc, task.failures(), reqSummary, CommandFailureCode.OTHER);
        }
    }

    /** Failure exit shared by the pre-task gates and the task callback (Decision 5: model error
     * text + one player line + structured WARN log). */
    private void failBeforeTask(
            PlayerEngineController mod, BlockPos pos,
            List<ScanReportFormatter.EntryFailure> failures, String reqSummary) {
        reportFailure(mod, pos, null, failures, reqSummary, preflightFailureCode(failures));
    }

    private void reportFailure(
            PlayerEngineController mod, BlockPos pos, ResolvedContainer rc,
            List<ScanReportFormatter.EntryFailure> failures, String reqSummary,
            CommandFailureCode failureCode) {
        if (failures.isEmpty()) {
            // Defensive: an interrupted session can end without a recorded failure entry.
            failures = List.of(new ScanReportFormatter.EntryFailure(
                    StorageAccessCode.CONTAINER_UNREACHABLE, "",
                    "transaction ended without a result (session interrupted)"));
        }
        String text = ScanReportFormatter.transferFailure(failures);
        String where = pos == null ? "storage" : "the " + humanKind(rc) + " at " + humanPos(pos);
        mod.reportAgenticProgress(
                Component.translatable("message.playerengine.storage.deposit_fail",
                        where, failures.get(0).detail()),
                true);
        Debug.logWarning("storage-tx fail code=" + failures.get(0).code().token()
                + " pos=" + (pos == null ? "?" : ContainerResolver.formatPos(pos))
                + " kind=" + kindToken(rc)
                + " req=" + (reqSummary.isEmpty() ? "?" : reqSummary)
                + " detail=\"" + text + "\" bot=" + botName(mod));
        this.finishWithError(text, failureCode);
    }

    /** Pre-task failure code (argument gates and PRECHECK only); task-callback failures stay {@code other}. */
    public static CommandFailureCode preflightFailureCode(
            List<ScanReportFormatter.EntryFailure> failures) {
        return CommandFailureCode.fromStorageAccessCodes(
                failures.stream().map(ScanReportFormatter.EntryFailure::code).toList());
    }

    // ------------------------------------------------------------------ rendering helpers

    private static String summarizeRequest(List<StorageItemArgs.ItemQuery> queries) {
        StringBuilder sb = new StringBuilder();
        for (StorageItemArgs.ItemQuery q : queries) {
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(q.displayId()).append(":").append(q.isAll() ? "all" : q.countOrAll());
        }
        return sb.toString();
    }

    private static String movedSummary(List<ScanReportFormatter.EntryOutcome> outcomes) {
        StringBuilder sb = new StringBuilder();
        for (ScanReportFormatter.EntryOutcome eo : outcomes) {
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(eo.displayId()).append(":").append(eo.moved());
        }
        return sb.toString();
    }

    /** Human item list for the player chat line, e.g. {@code "64 dirt, 30 oak planks"}. */
    private static String humanItems(List<ScanReportFormatter.EntryOutcome> outcomes) {
        StringBuilder sb = new StringBuilder();
        for (ScanReportFormatter.EntryOutcome eo : outcomes) {
            if (eo.moved() <= 0) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(eo.moved()).append(" ").append(eo.displayId().replace('_', ' '));
        }
        return sb.length() == 0 ? "nothing" : sb.toString();
    }

    private static String firstShortReason(List<ScanReportFormatter.EntryOutcome> outcomes) {
        for (ScanReportFormatter.EntryOutcome eo : outcomes) {
            if (!eo.shortReason().isEmpty()) {
                return eo.shortReason();
            }
        }
        return "partial";
    }

    private static String humanKind(ResolvedContainer rc) {
        return rc == null ? "container" : rc.kind().token().replace('_', ' ');
    }

    private static String kindToken(ResolvedContainer rc) {
        return rc == null ? "?" : rc.kind().token();
    }

    private static String humanPos(BlockPos pos) {
        return pos.getX() + " " + pos.getY() + " " + pos.getZ();
    }

    private static String botName(PlayerEngineController mod) {
        return mod.getEntity().getName().getString();
    }
}
