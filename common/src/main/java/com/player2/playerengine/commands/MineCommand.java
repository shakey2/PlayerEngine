package com.player2.playerengine.commands;

import net.minecraft.network.chat.Component;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.tasks.agentic.MineBlockParams;
import com.player2.playerengine.tasks.agentic.MineBlockTask;
import com.player2.playerengine.tasks.agentic.MineBlockTask.Outcome;
import com.player2.playerengine.tasks.agentic.MineBlockTask.OutcomeKind;
import com.player2.playerengine.tasks.agentic.MineSkipReport;

/**
 * Standalone {@code mine <block> [count]} command — the generic block-mining trigger surface (R2).
 *
 * <p>Mirrors {@link SmeltCommand}/{@link SmithCommand}: it wraps the shared agentic
 * {@link MineBlockTask} as a tracked user step. Because no agentic run is in flight when the user
 * issues {@code mine} directly, the task is constructed with a {@code null} run-state and
 * {@code null} reservation ledger — every run-state/ledger access in {@link MineBlockTask} is
 * null-guarded, so the standalone path never NPEs. The task resolves the required pickaxe tier
 * deterministically, acquires a tool if it lacks one, breaks the nearest matching block(s), and
 * collects the drops; it NEVER auto-stores the result.
 *
 * <p><b>Dual-audience reporting (DESIGN.md §3).</b> Every terminal outcome reaches BOTH the player
 * (a concise chat line via {@code reportAgenticProgress(msg, true)}) AND the model (via
 * {@code finishWithInfo}/{@code finishWithNote}/{@code finishWithError}). On every terminal path the
 * player line fires FIRST, then the model-facing finish (canonical order). The single
 * {@link Outcome} the task records is the shared source for both surfaces. Failure/degradation
 * tokens emitted by the task are humanized by {@link #readable(String)} so no raw snake_case/colon
 * machine token ever leaks to either audience.
 */
public class MineCommand extends Command {

    public MineCommand() throws CommandException {
        super(
                "mine",
                "mine <block> [count]. Mine and collect up to [count] of the nearest matching blocks"
                        + " of the named type (ores, stone, deepslate, obsidian, gravel, etc.). The"
                        + " companion deterministically picks and acquires the right pickaxe tier if it"
                        + " lacks one, breaks the block(s), and collects the drops. Count is a number of"
                        + " BLOCKS to break (a block may drop multiple items or, with too-weak a tool,"
                        + " none) and defaults to 1. When a complete feasible path needs more support"
                        + " blocks than usable carried stock, mining pauses on the same target and"
                        + " gathers exactly the missing route supports plus ten reserve, preferring"
                        + " dirt and other safe soft blocks that need no tool. Incidental excavation"
                        + " does not count toward the requested blocks; sufficient stock skips gathering."
                        + " Then mining resumes that target. Route/source failures are bounded. Examples: `mine iron_ore 8`, `mine cobblestone 32`,"
                        + " `mine minecraft:deepslate`.",
                new Arg<>(String.class, "block"),
                new Arg<>(Integer.class, "count", 1, 1));
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        String blockId;
        int requested;
        try {
            blockId = parser.get(String.class);
            requested = parser.get(Integer.class);
        } catch (CommandException e) {
            // Missing/invalid arg (a bare `mine` throws "Not enough arguments supplied"): player line
            // BEFORE the model-facing finish so both audiences see the friendly message rather than a
            // raw executor error (DESIGN.md §3 / AGENTS.md dual-audience requirement).
            mod.reportAgenticProgress(e.getMessage(), true);
            this.finishWithError(e.getMessage(), CommandFailureCode.INVALID_ARGUMENT);
            return;
        }

        if (blockId == null || blockId.isBlank()) {
            // Player sees the localized form; model keeps a fixed English token (cardinal rule).
            mod.reportAgenticProgress(Component.translatable("message.playerengine.mine.specify_block"), true);
            this.finishWithError("Specify a block to mine, e.g. `mine iron_ore 8`.",
                    CommandFailureCode.INVALID_ARGUMENT);
            return;
        }

        String block = blockId.trim();
        int count = Math.max(1, Math.min(256, requested));

        // radius 32, timeout 120s, tool-acquire container budget 8, climb budget 6 — mirrors the
        // agentic mine_block defaults; numeric fields are clamped inside MineBlockParams' contract.
        MineBlockParams params = new MineBlockParams(block, count, 32.0, 120.0, 8, 6);
        final MineBlockTask task = new MineBlockTask(params, null, null);
        mod.runUserTaskTracked(
                "mine:" + block + "x" + count,
                "mine_block",
                task,
                RollbackPolicy.NONE,
                () -> onMineComplete(mod, task, count));
    }

    /**
     * Tracked-step completion gate: maps the task's single {@link Outcome} to the dual-audience
     * report. The player line fires FIRST (milestone, bypasses the throttle), then the model-facing
     * finish: clean success -> {@code finishWithInfo}; partial (no-drops / timeout / skipped) ->
     * {@code finishWithNote}; hard failure -> {@code finishWithError} with a humanized reason.
     */
    private void onMineComplete(PlayerEngineController mod, MineBlockTask task, int count) {
        Outcome o = task.outcome();
        if (o == null) {
            // Interrupted / superseded before a terminal outcome was recorded — a lifecycle stop is
            // not a mine failure (mirrors SmeltCommand.onSmeltComplete's null branch).
            this.finish();
            return;
        }
        Component playerLine = playerLine(o, count);
        mod.reportAgenticProgress(playerLine, true);
        String modelText = modelText(o, count);
        switch (o.kind()) {
            case CLEAN_SUCCESS -> this.finishWithInfo(modelText);
            case FAILED -> this.finishWithError(modelText);
            default -> this.finishWithNote(modelText);
        }
    }

    /** The model's raw-English text for each terminal outcome. */
    static String modelText(Outcome o, int count) {
        String materialNote = o.pathExcavated() > 0
                ? "; incidentally excavated " + o.pathExcavated() + " extra path-material blocks and collected "
                        + o.pathAcquired() + " usable support blocks (excluded from the requested count)"
                : "";
        if (o.pathFailure() != null) materialNote += "; support resupply incomplete: "
                + MineBlockTask.pathFailureForModel(o.pathFailure());
        if (o.kind() == OutcomeKind.PARTIAL_BLOCKS_SKIPPED || MineSkipReport.REASON.equals(o.reasonToken())) {
            return o.skips().modelNote(o.mined(), o.blockId()) + materialNote;
        }
        String result = switch (o.kind()) {
            case CLEAN_SUCCESS -> "mined " + o.mined() + " " + o.blockId();
            case PARTIAL_NO_DROPS -> "partial: mined " + o.mined() + " " + o.blockId() + "; "
                    + o.noDrops() + " gave no drops (tool too weak)";
            case PARTIAL_TIMEOUT -> "partial: mined " + o.mined() + " of " + count + " "
                    + o.blockId() + "; timed out before finishing (more may remain — "
                    + "retrying can continue)";
            case PARTIAL_RANGE_EXHAUSTED -> "partial: mined " + o.mined() + " "
                    + o.blockId() + "; no more " + o.blockId() + " within range "
                    + "(relocate to mine more)";
            case PARTIAL_DROPS_LOST -> "partial: mined " + o.mined() + " " + o.blockId() + "; "
                    + o.lostDrops() + " drop(s) fell into water/void and could not be collected";
            case PARTIAL_PATH_MATERIAL -> "partial: mined " + o.mined() + " " + o.blockId()
                    + "; " + MineBlockTask.pathFailureForModel(o.reasonToken());
            case PARTIAL_BLOCKS_SKIPPED, FAILED -> "could not mine " + o.blockId() + ": "
                    + readable(o.reasonToken());
        };
        String skipNote = o.skips().skipNote();
        return result + materialNote + (skipNote == null ? "" : "; " + skipNote);
    }

    /** Concise, human-readable player chat line for each terminal outcome. */
    static Component playerLine(Outcome o, int count) {
        if (MineSkipReport.REASON.equals(o.reasonToken())) {
            return o.skips().playerLine(o.mined(), o.blockId());
        }
        Component block = MineSkipReport.blockName(o.blockId());
        return switch (o.kind()) {
            case CLEAN_SUCCESS -> Component.translatable(
                    "message.playerengine.mine.success", o.mined(), block);
            case PARTIAL_NO_DROPS -> Component.translatable(
                    "message.playerengine.mine.partial_no_drops", o.mined(), block, o.noDrops());
            case PARTIAL_TIMEOUT -> Component.translatable(
                    "message.playerengine.mine.partial_timeout", o.mined(), count, block);
            case PARTIAL_RANGE_EXHAUSTED -> Component.translatable(
                    "message.playerengine.mine.partial_range_exhausted", o.mined(), block);
            case PARTIAL_DROPS_LOST -> Component.translatable(
                    "message.playerengine.mine.partial_drops_lost", o.mined(), block, o.lostDrops());
            case PARTIAL_PATH_MATERIAL -> Component.translatable(
                    "message.playerengine.mine.partial_path_material", o.mined(), block,
                    MineBlockTask.pathFailureForPlayer(o.reasonToken()));
            case PARTIAL_BLOCKS_SKIPPED -> o.skips().playerLine(o.mined(), o.blockId());
            case FAILED -> Component.translatable(
                    "message.playerengine.mine.failed", block,
                    o.reasonToken() != null && o.reasonToken().startsWith("path_material_")
                            ? MineBlockTask.pathFailureForPlayer(o.reasonToken()) : readable(o.reasonToken()));
        };
    }

    /**
     * Humanizes EVERY failure/degradation token {@link MineBlockTask} can emit so no raw
     * snake_case/colon machine token leaks to the player chat or the model finish (DESIGN.md §3).
     * Tokens enumerated from {@code MineBlockTask.terminateFailed}/{@code finishPartial}/{@code onStop}:
     * {@code unknown_block_id}, {@code no_target_block_in_range}, {@code mine_timeout},
     * {@code timeout}, {@code no_more_blocks_in_range}, {@code incorrect_tool_no_drops},
     * {@code drops_unreachable}, {@code interrupted}, {@code mine_blocks_skipped}, and the compound
     * {@code could_not_acquire_tool:<tier>}. Any unrecognized token falls back to stripping
     * underscores and colons rather than surfacing a raw machine token.
     */
    static String readable(String token) {
        if (token == null || token.isBlank()) {
            return "unknown reason";
        }
        String t = token.trim();
        if (t.startsWith("path_material_")) return MineBlockTask.pathFailureForModel(t);
        if (t.startsWith("could_not_acquire_tool:")) {
            String tier = t.substring("could_not_acquire_tool:".length());
            return "couldn't get a " + tier + " pickaxe";
        }
        return switch (t) {
            case "unknown_block_id" -> "that block name isn't recognized";
            case "no_target_block_in_range" -> "no matching block within range";
            case "mine_timeout", "timeout" -> "timed out";
            case "no_more_blocks_in_range" -> "no more matching blocks within range";
            case "incorrect_tool_no_drops" -> "tool too weak";
            case "drops_unreachable" -> "drops fell into water or void";
            case "interrupted" -> "interrupted";
            case MineSkipReport.REASON -> MineSkipReport.FALLBACK;
            default -> t.replace('_', ' ').replace(':', ' ');
        };
    }
}
