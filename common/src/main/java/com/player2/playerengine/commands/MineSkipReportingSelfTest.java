package com.player2.playerengine.commands;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.agentic.AgenticDegradationSummary;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.AgenticRunRegistry.DegradationLevel;
import com.player2.playerengine.tasks.agentic.MineBlockTask.Outcome;
import com.player2.playerengine.tasks.agentic.MineBlockTask.OutcomeKind;
import com.player2.playerengine.tasks.agentic.MineBlockTask.Reach;
import com.player2.playerengine.tasks.agentic.MineSkipReport;
import com.player2.playerengine.tasks.agentic.MineSkipReport.Kind;
import com.player2.playerengine.tasks.agentic.MineTargetSkipList;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;

/** What the player and the model read about skipped blocks, on the agentic path and from the {@code mine} command. */
public final class MineSkipReportingSelfTest {
    private static final String BLOCK = "minecraft:dirt";
    private static final String SKIP = MineSkipReport.REASON;
    private static final int COUNT = 5;

    private MineSkipReportingSelfTest() {}

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        withoutSkipsNothingChanges();
        skipLines();
        reachTexts();
        skippedResultTexts();
        textLimits();
        skipNoteOnEveryOtherResult();
        progressFieldsRoundTrip();
        blockNames();
        textsFitAnyName();
        System.out.println("MineSkipReportingSelfTest passed");
    }

    /**
     * The expected strings were recorded from the code as it was before skipping existed (2026-12-22). Since then only
     * the player's block name changed, to the game's own.
     */
    private static void withoutSkipsNothingChanges() {
        same(OutcomeKind.CLEAN_SUCCESS, 3, 0, 0, null, 0, 0, null,
                "mined=3 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "mined 3 minecraft:dirt",
                "message.playerengine.mine.success[3, block.minecraft.dirt]",
                "mined 3 minecraft:dirt");
        same(OutcomeKind.CLEAN_SUCCESS, 3, 0, 0, null, 12, 14, null,
                "mined=3 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=12 pathExcavated=14",
                "mined 3 minecraft:dirt; incidentally excavated 14 extra path-material blocks and collected 12 support blocks; these do not count as requested mined blocks",
                "message.playerengine.mine.success[3, block.minecraft.dirt]",
                "mined 3 minecraft:dirt; incidentally excavated 14 extra path-material blocks and collected 12 usable support blocks (excluded from the requested count)");
        same(OutcomeKind.PARTIAL_TIMEOUT, 2, 0, 0, "timeout", 0, 0, null,
                "mined=2 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "mine partial: timed out after 2 minecraft:dirt \u2014 more may remain, retrying can continue",
                "message.playerengine.mine.partial_timeout[2, 5, block.minecraft.dirt]",
                "partial: mined 2 of 5 minecraft:dirt; timed out before finishing (more may remain \u2014 retrying can continue)");
        equal(show(MineCommand.playerLine(new Outcome(OutcomeKind.PARTIAL_TIMEOUT, 2, 0, 0, BLOCK, "timeout", 0, 0, null), 0)),
                "message.playerengine.mine.success[2, block.minecraft.dirt]"); // Nobody named a number.
        same(OutcomeKind.PARTIAL_TIMEOUT, 2, 0, 0, "timeout", 5, 6, null,
                "mined=2 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=5 pathExcavated=6",
                "mine partial: timed out after 2 minecraft:dirt \u2014 more may remain, retrying can continue; incidentally excavated 6 extra path-material blocks and collected 5 support blocks; these do not count as requested mined blocks",
                "message.playerengine.mine.partial_timeout[2, 5, block.minecraft.dirt]",
                "partial: mined 2 of 5 minecraft:dirt; timed out before finishing (more may remain \u2014 retrying can continue); incidentally excavated 6 extra path-material blocks and collected 5 usable support blocks (excluded from the requested count)");
        same(OutcomeKind.PARTIAL_RANGE_EXHAUSTED, 2, 0, 0, "no_more_blocks_in_range", 0, 0, null,
                "mined=2 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "mine partial: mined 2 minecraft:dirt then exhausted range \u2014 no more within reach, relocate to mine more",
                "message.playerengine.mine.partial_range_exhausted[2, block.minecraft.dirt]",
                "partial: mined 2 minecraft:dirt; no more minecraft:dirt within range (relocate to mine more)");
        same(OutcomeKind.PARTIAL_NO_DROPS, 4, 2, 0, "incorrect_tool_no_drops", 0, 0, null,
                "mined=4 noDrops=2 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "broke 2 minecraft:dirt with an insufficient tool \u2014 no drops collected",
                "message.playerengine.mine.partial_no_drops[4, block.minecraft.dirt, 2]",
                "partial: mined 4 minecraft:dirt; 2 gave no drops (tool too weak)");
        same(OutcomeKind.PARTIAL_DROPS_LOST, 4, 0, 1, "drops_unreachable", 0, 0, null,
                "mined=4 noDrops=0 lostDrops=1 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "mine partial: mined 4 minecraft:dirt but 1 drop(s) were unreachable (fell into water/void) \u2014 the ore WAS broken but those items could not be collected",
                "message.playerengine.mine.partial_drops_lost[4, block.minecraft.dirt, 1]",
                "partial: mined 4 minecraft:dirt; 1 drop(s) fell into water/void and could not be collected");
        same(OutcomeKind.PARTIAL_INVENTORY_FULL, 4, 0, 0, "mine_inventory_full", 0, 0, null,
                "mined=4 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "mine partial: mined 4 minecraft:dirt; the inventory is full of things that must not be thrown away, so the last drop still lies there; make room before mining more",
                "message.playerengine.mine.partial_path_material[4, block.minecraft.dirt, message.playerengine.mine.reason.inventory_full]",
                "partial: mined 4 minecraft:dirt; the inventory is full of things that must not be thrown away, so the last drop still lies there; make room before mining more");
        same(OutcomeKind.PARTIAL_PATH_MATERIAL, 1, 0, 0, "path_material_route_unknown", 0, 0, "path_material_route_unknown",
                "mined=1 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_route_unknown",
                "mine partial: no complete countable route to the selected mining block; support resupply incomplete: no complete countable route to the selected mining block",
                "message.playerengine.mine.partial_path_material[1, block.minecraft.dirt, message.playerengine.mine.path_material_reason.route_unknown]",
                "partial: mined 1 minecraft:dirt; no complete countable route to the selected mining block; support resupply incomplete: no complete countable route to the selected mining block");
        same(OutcomeKind.FAILED, 0, 0, 0, "path_material_route_unknown", 0, 0, "path_material_route_unknown",
                "path_material_route_unknown mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_route_unknown",
                "support resupply incomplete: no complete countable route to the selected mining block",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.path_material_reason.route_unknown]",
                "could not mine minecraft:dirt: no complete countable route to the selected mining block; support resupply incomplete: no complete countable route to the selected mining block");
        same(OutcomeKind.PARTIAL_PATH_MATERIAL, 1, 0, 0, "path_material_target_unreachable", 0, 0, "path_material_target_unreachable",
                "mined=1 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_target_unreachable",
                "mine partial: no complete countable route to the selected mining block; support resupply incomplete: no complete countable route to the selected mining block",
                "message.playerengine.mine.partial_path_material[1, block.minecraft.dirt, message.playerengine.mine.path_material_reason.route_unknown]",
                "partial: mined 1 minecraft:dirt; no complete countable route to the selected mining block; support resupply incomplete: no complete countable route to the selected mining block");
        same(OutcomeKind.FAILED, 0, 0, 0, "path_material_target_unreachable", 0, 0, "path_material_target_unreachable",
                "path_material_target_unreachable mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_target_unreachable",
                "support resupply incomplete: no complete countable route to the selected mining block",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.path_material_reason.route_unknown]",
                "could not mine minecraft:dirt: no complete countable route to the selected mining block; support resupply incomplete: no complete countable route to the selected mining block");
        same(OutcomeKind.PARTIAL_PATH_MATERIAL, 1, 0, 0, "path_material_chunk_unavailable", 0, 0, "path_material_chunk_unavailable",
                "mined=1 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_chunk_unavailable",
                "mine partial: the required world chunk is unavailable; support resupply incomplete: the required world chunk is unavailable",
                "message.playerengine.mine.partial_path_material[1, block.minecraft.dirt, message.playerengine.mine.path_material_reason.chunk_unavailable]",
                "partial: mined 1 minecraft:dirt; the required world chunk is unavailable; support resupply incomplete: the required world chunk is unavailable");
        same(OutcomeKind.FAILED, 0, 0, 0, "path_material_chunk_unavailable", 0, 0, "path_material_chunk_unavailable",
                "path_material_chunk_unavailable mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_chunk_unavailable",
                "support resupply incomplete: the required world chunk is unavailable",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.path_material_reason.chunk_unavailable]",
                "could not mine minecraft:dirt: the required world chunk is unavailable; support resupply incomplete: the required world chunk is unavailable");
        same(OutcomeKind.PARTIAL_PATH_MATERIAL, 1, 0, 0, "path_material_target_changed", 0, 0, "path_material_target_changed",
                "mined=1 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_target_changed",
                "mine partial: the frozen block changed during path-material work; support resupply incomplete: the frozen block changed during path-material work",
                "message.playerengine.mine.partial_path_material[1, block.minecraft.dirt, message.playerengine.mine.path_material_reason.target_changed]",
                "partial: mined 1 minecraft:dirt; the frozen block changed during path-material work; support resupply incomplete: the frozen block changed during path-material work");
        same(OutcomeKind.FAILED, 0, 0, 0, "path_material_target_changed", 0, 0, "path_material_target_changed",
                "path_material_target_changed mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_target_changed",
                "support resupply incomplete: the frozen block changed during path-material work",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.path_material_reason.target_changed]",
                "could not mine minecraft:dirt: the frozen block changed during path-material work; support resupply incomplete: the frozen block changed during path-material work");
        same(OutcomeKind.PARTIAL_PATH_MATERIAL, 1, 0, 0, "path_material_limit", 0, 0, "path_material_limit",
                "mined=1 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_limit",
                "mine partial: the bounded support-material limit was reached; support resupply incomplete: the bounded support-material limit was reached",
                "message.playerengine.mine.partial_path_material[1, block.minecraft.dirt, message.playerengine.mine.path_material_reason.limit]",
                "partial: mined 1 minecraft:dirt; the bounded support-material limit was reached; support resupply incomplete: the bounded support-material limit was reached");
        same(OutcomeKind.FAILED, 0, 0, 0, "path_material_limit", 0, 0, "path_material_limit",
                "path_material_limit mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0 pathFailure=path_material_limit",
                "support resupply incomplete: the bounded support-material limit was reached",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.path_material_reason.limit]",
                "could not mine minecraft:dirt: the bounded support-material limit was reached; support resupply incomplete: the bounded support-material limit was reached");
        same(OutcomeKind.PARTIAL_PATH_MATERIAL, 1, 0, 0, "path_material_stock_short", 5, 6, "path_material_stock_short",
                "mined=1 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=5 pathExcavated=6 pathFailure=path_material_stock_short",
                "mine partial: the original support quota was exhausted or stock fell short during return; incidentally excavated 6 extra path-material blocks and collected 5 support blocks; these do not count as requested mined blocks; support resupply incomplete: the original support quota was exhausted or stock fell short during return",
                "message.playerengine.mine.partial_path_material[1, block.minecraft.dirt, message.playerengine.mine.path_material_reason.stock_short]",
                "partial: mined 1 minecraft:dirt; the original support quota was exhausted or stock fell short during return; incidentally excavated 6 extra path-material blocks and collected 5 usable support blocks (excluded from the requested count); support resupply incomplete: the original support quota was exhausted or stock fell short during return");
        same(OutcomeKind.FAILED, 0, 0, 0, "unknown_block_id", 0, 0, null,
                "unknown_block_id mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.reason.unknown_block]",
                "could not mine minecraft:dirt: that block name isn't recognized");
        same(OutcomeKind.FAILED, 0, 0, 0, "no_target_block_in_range", 0, 0, null,
                "no_target_block_in_range mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.reason.none_in_range]",
                "could not mine minecraft:dirt: no matching block within range");
        same(OutcomeKind.FAILED, 0, 0, 0, "mine_timeout", 0, 0, null,
                "mine_timeout mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.reason.timeout]",
                "could not mine minecraft:dirt: timed out");
        same(OutcomeKind.FAILED, 0, 0, 0, "could_not_acquire_tool:stone", 0, 0, null,
                "could_not_acquire_tool:stone mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.reason.no_stone_pickaxe]",
                "could not mine minecraft:dirt: couldn't get a stone pickaxe");
        same(OutcomeKind.FAILED, 0, 0, 0, "cancelled", 0, 0, null,
                "cancelled mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0",
                "",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.reason.cancelled]",
                "could not mine minecraft:dirt: cancelled");
        same(OutcomeKind.FAILED, 1, 0, 0, "interrupted", 0, 0, null,
                "interrupted pathAcquired=0 pathExcavated=0",
                "",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.reason.cancelled]",
                "could not mine minecraft:dirt: interrupted");
        same(OutcomeKind.FAILED, 1, 0, 0, "interrupted", 5, 6, null,
                "interrupted pathAcquired=5 pathExcavated=6",
                "incidentally excavated 6 extra path-material blocks and collected 5 support blocks; these do not count as requested mined blocks",
                "message.playerengine.mine.failed[block.minecraft.dirt, message.playerengine.mine.reason.cancelled]",
                "could not mine minecraft:dirt: interrupted; incidentally excavated 6 extra path-material blocks and collected 5 usable support blocks (excluded from the requested count)");
        check(MineSkipReport.NONE.progressFields().isEmpty() && MineSkipReport.NONE.skipNote() == null
                && MineSkipReport.NONE.kind() == null, "nothing skipped, nothing said");
    }

    private static void same(OutcomeKind kind, int mined, int noDrops, int lostDrops, String reason,
            int pathAcquired, int pathExcavated, String pathFailure,
            String progress, String forModel, String player, String model) {
        Outcome outcome = new Outcome(kind, mined, noDrops, lostDrops, BLOCK, reason,
                pathAcquired, pathExcavated, pathFailure);
        AgenticRunState state = run(outcome);
        equal(state.getMineProgress(), progress);
        equal(AgenticDegradationSummary.forModel(state), forModel);
        equal(show(MineCommand.playerLine(outcome, COUNT)), player);
        equal(MineCommand.modelText(outcome, COUNT), model);
    }

    /** Fills a run state as the mine task does at its end. */
    private static AgenticRunState run(Outcome o) {
        AgenticRunState state = new AgenticRunState("run", "goal", "test");
        String path = " pathAcquired=" + o.pathAcquired() + " pathExcavated=" + o.pathExcavated()
                + (o.pathFailure() == null ? "" : " pathFailure=" + o.pathFailure());
        if ("interrupted".equals(o.reasonToken())) {
            state.setMineProgress(MineSkipReport.interruptedLine(path, o.skips()));
        } else if (o.kind() == OutcomeKind.FAILED) {
            state.setMineProgress(MineSkipReport.failureLine(o.reasonToken(), o.mined(), o.noDrops(),
                    o.lostDrops(), o.blockId(), path, o.skips()));
        } else {
            state.setMineProgress(MineSkipReport.progressLine(o.mined(), o.noDrops(), o.lostDrops(),
                    o.blockId(), path, o.skips()));
            if (o.kind() != OutcomeKind.CLEAN_SUCCESS) state.setMineDegraded(DegradationLevel.PARTIAL, o.reasonToken());
        }
        return state;
    }

    private static void skipLines() {
        BlockPos pos = new BlockPos(-12, 63, 7);
        equal(show(MineSkipReport.skipLine(Kind.STALLED, Component.literal("Dirt"), pos)),
                "message.playerengine.mine.skipped_block.stalled[Dirt, -12, 63, 7]");
        equal(show(MineSkipReport.skipLine(Kind.NO_ROUTE, Component.literal("Dirt"), pos)),
                "message.playerengine.mine.skipped_block.no_route[Dirt, -12, 63, 7]");
        // One block of a group reads as before; more of them are one line with their number.
        equal(show(MineSkipReport.skipLine(Kind.NO_ROUTE, Component.literal("Dirt"), pos, 1)),
                "message.playerengine.mine.skipped_block.no_route[Dirt, -12, 63, 7]");
        equal(show(MineSkipReport.skipLine(Kind.NO_ROUTE, Component.literal("Dirt"), pos, 5)),
                "message.playerengine.mine.skipped_group.no_route[5, Dirt, -12, 63, 7]");
        equal(show(MineSkipReport.skipLine(Kind.STALLED, Component.literal("Dirt"), pos, 5)),
                "message.playerengine.mine.skipped_group.stalled[5, Dirt, -12, 63, 7]");
    }

    /** Nothing in reach: both hear whether one is known farther away, and where. */
    private static void reachTexts() {
        Reach far = new Reach(128, 140, new BlockPos(-16, 61, 162));
        Reach none = new Reach(128, 0, null);
        String at = "the nearest known one is 140 blocks away at -16 61 162";
        reach(OutcomeKind.FAILED, 0, far, "message.playerengine.mine.failed_too_far[block.minecraft.dirt, 140, -16, 61, 162]",
                "could not mine minecraft:dirt: no matching block within range; " + at
                        + ", beyond the 128-block reach of one job; goto -16 61 162 first, then mine");
        reach(OutcomeKind.FAILED, 0, none, "message.playerengine.mine.failed_none_known[block.minecraft.dirt, 128]",
                "could not mine minecraft:dirt: no matching block within range; none known within 128 blocks of the start");
        AgenticRunState state = run(outcome(OutcomeKind.PARTIAL_RANGE_EXHAUSTED, 2, 0, 0, "no_more_blocks_in_range",
                MineSkipReport.NONE));
        String before = AgenticDegradationSummary.forModel(state);
        state.setMineProgress(state.getMineProgress() + " nextKnown=140@-16/61/162");
        equal(MineSkipReport.nextNote(state.getMineProgress()), "; " + at);
        equal(AgenticDegradationSummary.forModel(state), before + "; " + at);
        equal(MineSkipReport.nextNote("mined=2"), "");
        equal(MineSkipReport.nextNote(null), "");
    }

    private static void reach(OutcomeKind kind, int mined, Reach reach, String player, String model) {
        Outcome outcome = new Outcome(kind, mined, 0, 0, BLOCK, "no_target_block_in_range", 0, 0, null,
                MineSkipReport.NONE, reach);
        equal(show(MineCommand.playerLine(outcome, COUNT)), player);
        equal(MineCommand.modelText(outcome, COUNT), model);
    }

    private static void skippedResultTexts() {
        String end = "; skipped about 5 min, try another block or place";
        String more = "; 4 more skipped by an earlier request";
        // counts, some mined: player and model, none mined: player and model
        skipped(2, 0, "partial_blocks_skipped.stalled[3, block.minecraft.dirt, 2]",
                "mine partial: mined 3 minecraft:dirt; 2 more in range made no progress when broken",
                "failed_blocks_skipped.stalled[block.minecraft.dirt, 2]",
                "mine failed: 2 minecraft:dirt block(s) in range made no progress when broken", more, end);
        skipped(0, 1, "partial_blocks_skipped.no_route[3, block.minecraft.dirt, 1]",
                "mine partial: mined 3 minecraft:dirt; no route to 1 more in range",
                "failed_blocks_skipped.no_route[block.minecraft.dirt, 1]",
                "mine failed: no route to 1 minecraft:dirt block(s) in range", more, end);
        skipped(2, 1, "partial_blocks_skipped.mixed[3, block.minecraft.dirt, 2, 1]",
                "mine partial: mined 3 minecraft:dirt; 2 more made no progress when broken, 1 had no route",
                "failed_blocks_skipped.mixed[block.minecraft.dirt, 2, 1]",
                "mine failed: 2 minecraft:dirt block(s) made no progress when broken, 1 had no route", more, end);
        MineSkipReport unknown = new MineSkipReport(0, 0, 2, 0);
        both(unknown, 3, "message.playerengine.mine.partial_blocks_skipped.unknown[3, block.minecraft.dirt, 2]",
                "mine partial: mined 3 minecraft:dirt; couldn't work out a way to 2 more in range in time" + end);
        both(unknown, 0, "message.playerengine.mine.failed_blocks_skipped.unknown[block.minecraft.dirt, 2]",
                "mine failed: couldn't work out a way to 2 minecraft:dirt block(s) in range in time" + end);
        // Beside another reason the unknown ones are never counted as blocks without a route.
        both(new MineSkipReport(0, 1, 2, 4), 0, "message.playerengine.mine.failed_blocks_skipped.no_route[block.minecraft.dirt, 1]"
                        + "+message.playerengine.mine.skipped_unknown_suffix[2]"
                        + "+message.playerengine.mine.skipped_earlier_suffix[4]",
                "mine failed: no route to 1 minecraft:dirt block(s) in range; the way to 2 more is unknown" + more
                        + "; skipped about 5 min");
        MineSkipReport earlier = new MineSkipReport(0, 0, 4);
        both(earlier, 3, "message.playerengine.mine.partial_blocks_skipped.earlier[3, block.minecraft.dirt, 4]",
                "mine partial: mined 3 minecraft:dirt; 4 more in range were given up on by an earlier request"
                        + "; skipped up to 5 min, try another block or place");
        both(earlier, 0, "message.playerengine.mine.failed_blocks_skipped.earlier[block.minecraft.dirt, 4]",
                "mine failed: 4 minecraft:dirt block(s) in range were given up on by an earlier request"
                        + "; skipped up to 5 min, try another block or place");
        // The end rules never allow this; it must still read well and name no number.
        both(MineSkipReport.NONE, 0, "message.playerengine.mine.failed[block.minecraft.dirt, " + MineCommand.readable(SKIP) + "]",
                "mine failed: " + MineCommand.readable(SKIP));
        check(!MineCommand.readable(SKIP).matches(".*(\\d|_|=).*"), "the fallback is plain text");
    }

    private static void skipped(int stalled, int noRoute, String partialPlayer, String partialModel,
            String failedPlayer, String failedModel, String more, String end) {
        String key = "message.playerengine.mine.";
        String suffix = "+" + key + "skipped_earlier_suffix[4]";
        MineSkipReport alone = new MineSkipReport(stalled, noRoute, 0);
        MineSkipReport withEarlier = new MineSkipReport(stalled, noRoute, 4);
        both(alone, 3, key + partialPlayer, partialModel + end);
        both(alone, 0, key + failedPlayer, failedModel + end);
        both(withEarlier, 3, key + partialPlayer + suffix, partialModel + more + end);
        both(withEarlier, 0, key + failedPlayer + suffix, failedModel + more + end);
    }

    /** One formatter: the command and the agentic path give the model the same text. */
    private static void both(MineSkipReport skips, int mined, String player, String model) {
        Outcome outcome = outcome(mined > 0 ? OutcomeKind.PARTIAL_BLOCKS_SKIPPED : OutcomeKind.FAILED, mined, 0, 0,
                SKIP, skips);
        equal(show(MineCommand.playerLine(outcome, COUNT)), player);
        equal(MineCommand.modelText(outcome, COUNT), model);
        AgenticRunState state = run(outcome);
        if (mined > 0) {
            equal(AgenticDegradationSummary.forModel(state), model);
        } else {
            check(state.progressForKind("mine_block").startsWith(SKIP + ": " + model + " mined=0 "),
                    state.getMineProgress());
        }
        checkModelText(model, skips);
        check(!state.getMineProgress().contains("whose breaking") && !state.getMineProgress().contains("with no route,"),
                "the skip note never stands on " + SKIP);
    }

    private static void textLimits() {
        int most = MineTargetSkipList.MAX_ENTRIES;
        String longest = "x".repeat(100);
        for (int stalled : new int[]{0, most}) {
            for (int noRoute : new int[]{0, most}) {
                for (int rest = 0; rest < 4; rest++) {
                    int unknown = rest / 2 * most;
                    MineSkipReport skips = new MineSkipReport(stalled, noRoute, unknown, rest % 2 * most);
                    for (int mined : new int[]{0, 256}) {
                        checkModelText(skips.modelNote(mined, longest), skips);
                        check(!skips.modelNote(mined, longest).contains("x".repeat(65)), "the block id is cut to 64");
                    }
                    if (skips.skipNote() != null) {
                        checkModelText(skips.skipNote(), skips);
                        check(skips.skipNote().length() <= (unknown == 0 ? 113 : 152), "skip note of " + skips.skipNote().length());
                    }
                }
            }
        }
        check(new MineSkipReport(most, most, most).modelNote(256, longest).length() == 234, "the longest text");
        check(new MineSkipReport(most, most, most, most).modelNote(256, longest).length() == 238, "the longest with all four");
        check(!new MineSkipReport(1, 0, 0).modelNote(0, "a=b").contains("="), "a block id can't add a field");
    }

    private static void checkModelText(String text, MineSkipReport skips) {
        check(text.length() <= 240, text.length() + " characters: " + text);
        check(!text.contains("="), "looks like a field: " + text);
        check(!text.matches("(?s).*\\b0\\b.*"), "a count of 0: " + text);
        check(!text.contains("no more") && !text.contains("no matching") && !text.contains("exist"),
                "says the blocks are not there: " + text);
        check(skips.stalled() > 0 || !text.contains("break") && !text.contains("broken"),
                "a route text mentions breaking: " + text);
    }

    private static void skipNoteOnEveryOtherResult() {
        MineSkipReport skips = new MineSkipReport(2, 1, 0);
        String note = "skipped 2 block(s) whose breaking made no progress and 1 block(s) with no route,"
                + " for about 5 min of game time";
        equal(skips.skipNote(), note);
        equal(new MineSkipReport(2, 0, 9).skipNote(),
                "skipped 2 block(s) whose breaking made no progress, for about 5 min of game time");
        equal(new MineSkipReport(0, 1, 9).skipNote(), "skipped 1 block(s) with no route, for about 5 min of game time");
        equal(new MineSkipReport(0, 0, 1, 9).skipNote(),
                "skipped 1 block(s) with an unknown route, for about 5 min of game time");
        check(new MineSkipReport(0, 0, 9).skipNote() == null, "this request skipped nothing");
        for (Outcome outcome : List.of(
                outcome(OutcomeKind.CLEAN_SUCCESS, 3, 0, 0, null, skips),
                outcome(OutcomeKind.PARTIAL_TIMEOUT, 3, 0, 0, "timeout", skips),
                outcome(OutcomeKind.PARTIAL_RANGE_EXHAUSTED, 3, 0, 0, "no_more_blocks_in_range", skips),
                outcome(OutcomeKind.PARTIAL_PATH_MATERIAL, 3, 0, 0, "path_material_route_unknown", skips),
                outcome(OutcomeKind.PARTIAL_NO_DROPS, 3, 2, 0, "incorrect_tool_no_drops", skips),
                outcome(OutcomeKind.PARTIAL_DROPS_LOST, 3, 0, 1, "drops_unreachable", skips),
                outcome(OutcomeKind.PARTIAL_INVENTORY_FULL, 3, 0, 0, "mine_inventory_full", skips),
                outcome(OutcomeKind.FAILED, 0, 0, 0, "mine_timeout", skips),
                outcome(OutcomeKind.FAILED, 0, 0, 0, "no_target_block_in_range", skips),
                outcome(OutcomeKind.FAILED, 0, 0, 0, "path_material_route_unknown", skips),
                outcome(OutcomeKind.FAILED, 1, 0, 0, "interrupted", skips))) {
            Outcome plain = new Outcome(outcome.kind(), outcome.mined(), outcome.noDrops(), outcome.lostDrops(),
                    BLOCK, outcome.reasonToken(), 0, 0, outcome.pathFailure());
            equal(MineCommand.modelText(outcome, COUNT), MineCommand.modelText(plain, COUNT) + "; " + note);
            equal(show(MineCommand.playerLine(outcome, COUNT)), show(MineCommand.playerLine(plain, COUNT)));
            AgenticRunState state = run(outcome);
            String before = run(plain).getMineProgress();
            String fields = " skipStalled=2 skipNoRoute=1";
            if (outcome.kind() == OutcomeKind.FAILED) {
                String reason = outcome.reasonToken();
                equal(state.progressForKind("mine_block"),
                        reason + ": " + note + before.substring(reason.length()) + fields);
            } else {
                equal(state.getMineProgress(), before + fields);
                equal(AgenticDegradationSummary.forModel(state),
                        AgenticDegradationSummary.forModel(run(plain)) + "; " + note);
            }
        }
    }

    private static void progressFieldsRoundTrip() {
        for (MineSkipReport skips : List.of(MineSkipReport.NONE, new MineSkipReport(1, 0, 0),
                new MineSkipReport(0, 2, 0), new MineSkipReport(0, 0, 3), new MineSkipReport(1, 20, 256),
                new MineSkipReport(0, 0, 7, 0), new MineSkipReport(1, 20, 7, 256))) {
            equal(MineSkipReport.fromProgress(skips.progressFields()), skips);
            equal(MineSkipReport.fromProgress(run(outcome(OutcomeKind.CLEAN_SUCCESS, 3, 0, 0, null, skips))
                    .getMineProgress()), skips);
        }
        equal(new MineSkipReport(1, 0, 3).progressFields(), " skipStalled=1 skipEarlier=3");
        equal(MineSkipReport.fromProgress(" skipStalled=99999999999999 skipNoRoute=-3 skipEarlier=x"),
                new MineSkipReport(256, 0, 0));
        equal(MineSkipReport.fromProgress(null), MineSkipReport.NONE);
        // The tokens AgenticDegradationSummary looks for anywhere in a progress string.
        String fields = new MineSkipReport(1, 1, 1, 1).progressFields();
        for (String token : List.of("block=", "deposited=", "gathered=", "item=", "lostDrops=", "mined=", "noDrops=",
                "pathAcquired=", "pathExcavated=", "pathFailure=", "smelted=", "upgraded=")) {
            check(!fields.contains(token), "a skip field contains " + token);
        }
    }

    /** The player reads the game's own name of a known block. What the model reads is the id it asked for. */
    private static void blockNames() {
        addBlockOfAnotherMod("examplemod:glow_ore");
        named("minecraft:iron_ore", "block.minecraft.iron_ore");
        named("iron_ore", "block.minecraft.iron_ore");
        named(" iron_ore ", "block.minecraft.iron_ore");
        named("examplemod:glow_ore", "block.examplemod.glow_ore");
        named("examplemod:missing_ore", "missing ore");
        named("glow_ore", "glow ore");
        named("#minecraft:iron_ores", "iron ores");
        named("#iron_ore", "iron ore");
        named("logs", "logs");
        named("mineable/pickaxe", "mineable/pickaxe");
        named("Iron Ore", "Iron Ore");
        equal(show(MineSkipReport.blockName(null)), "message.playerengine.mine.block_fallback");
        equal(show(MineSkipReport.blockName(" ")), "message.playerengine.mine.block_fallback");
    }

    private static void named(String id, String name) {
        equal(show(MineSkipReport.blockName(id)), name);
        Outcome mined = new Outcome(OutcomeKind.CLEAN_SUCCESS, 3, 0, 0, id, null, 0, 0, null);
        equal(show(MineCommand.playerLine(mined, COUNT)), "message.playerengine.mine.success[3, " + name + "]");
        equal(MineCommand.modelText(mined, COUNT), "mined 3 " + id);
        MineSkipReport skips = new MineSkipReport(2, 0, 0);
        equal(show(skips.playerLine(0, id)), "message.playerengine.mine.failed_blocks_skipped.stalled[" + name + ", 2]");
    }

    /** The game's block list is closed after its start; a loader opens it for the blocks of the mods. */
    private static void addBlockOfAnotherMod(String id) {
        try {
            var closed = MappedRegistry.class.getDeclaredField("frozen");
            var pending = MappedRegistry.class.getDeclaredField("unregisteredIntrusiveHolders");
            closed.setAccessible(true);
            pending.setAccessible(true);
            closed.set(BuiltInRegistries.BLOCK, false);
            pending.set(BuiltInRegistries.BLOCK, new IdentityHashMap<>());
            Registry.register(BuiltInRegistries.BLOCK, ResourceLocation.tryParse(id),
                    new Block(BlockBehaviour.Properties.of()));
            BuiltInRegistries.BLOCK.freeze();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * A block's name can be of any gender and number and can start with "Block of", and a count can be 1. So in French
     * and Spanish the name stands in brackets, and a count that can be 1 stands beside no noun.
     */
    private static void textsFitAnyName() {
        String prefix = "message.playerengine.mine.";
        JsonObject english = texts("en_us");
        for (String language : List.of("fr_fr", "es_es", "es_mx", "es_cl")) {
            JsonObject translated = texts(language);
            for (String key : english.keySet()) {
                // Nothing sends path_material_failed.
                if (!key.startsWith(prefix) || key.equals(prefix + "path_material_failed")) continue;
                check(translated.has(key), language + " has no " + key);
                String text = translated.get(key).getAsString();
                equal(placeholders(text), placeholders(english.get(key).getAsString()));
                String name = namePlaceholder(key.substring(prefix.length()));
                check(name == null || text.contains("(" + name + ")"), language + " " + key + ": " + text);
                check(name == null || !text.matches(".*(J'ai miné|Minado|Miné) %.*"), language + " " + key + ": " + text);
                check(!key.contains("path_material_") || !text.matches(".*%(\\d\\$)?s blo.*"),
                        language + " " + key + ": " + text);
                check(!text.contains("(s)"), language + " " + key + ": " + text);
            }
        }
        for (String key : english.keySet()) {
            if (!key.startsWith(prefix)) continue;
            String text = english.get(key).getAsString();
            check(!text.contains("(s)") && !text.contains("skipping them"), key + ": " + text);
        }
    }

    /** Where the block's name goes in a text, or null when it has none. */
    private static String namePlaceholder(String key) {
        if (key.equals("walking") || key.startsWith("failed") || key.startsWith("skipped_block.")) return "%1$s";
        if (key.equals("partial_timeout")) return "%3$s";
        return key.equals("success") || key.startsWith("partial_") || key.startsWith("skipped_group.") ? "%2$s" : null;
    }

    private static List<String> placeholders(String text) {
        return Pattern.compile("%(\\d\\$)?s").matcher(text).results().map(MatchResult::group).sorted().toList();
    }

    private static JsonObject texts(String language) {
        try (var file = MineSkipReportingSelfTest.class.getResourceAsStream(
                "/assets/playerengine/lang/" + language + ".json")) {
            return JsonParser.parseReader(new InputStreamReader(file, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static Outcome outcome(OutcomeKind kind, int mined, int noDrops, int lostDrops, String reason,
            MineSkipReport skips) {
        String pathFailure = reason != null && reason.startsWith("path_material_") ? reason : null;
        return new Outcome(kind, mined, noDrops, lostDrops, BLOCK, reason, 0, 0, pathFailure, skips);
    }

    private static String show(Component line) {
        if (!(line.getContents() instanceof TranslatableContents text)) return line.getString();
        List<String> args = new ArrayList<>();
        for (Object arg : text.getArgs()) args.add(arg instanceof Component part ? show(part) : String.valueOf(arg));
        StringBuilder shown = new StringBuilder(text.getKey()).append(args.isEmpty() ? "" : args.toString());
        for (Component sibling : line.getSiblings()) shown.append('+').append(show(sibling));
        return shown.toString();
    }

    private static void equal(Object actual, Object expected) {
        if (!expected.equals(actual)) throw new AssertionError("expected <" + expected + "> but was <" + actual + ">");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
