package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.automaton.pathing.calc.AbstractNodeCostSearch;
import com.player2.playerengine.tasks.agentic.MineBlockTask.OutcomeKind;
import com.player2.playerengine.tasks.agentic.MineBlockTask.SkipFilter;
import com.player2.playerengine.tasks.agentic.MineBlockTask.TargetCase;
import com.player2.playerengine.tasks.agentic.MineBlockTask.TargetFacts;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** The mine task's progress limit, skip list and decisions, with fake clocks and positions. */
public final class MineBlockProgressSelfTest {
    private static final BlockPos FEET = new BlockPos(0, 64, 0);
    private static final BlockPos TARGET = new BlockPos(3, 64, 0);
    private static final BlockPos ON_THE_WAY = new BlockPos(1, 64, 0);
    private static final String WORLD = "minecraft:overworld";
    private static final String ORE = "minecraft:iron_ore";

    private MineBlockProgressSelfTest() {}

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        endlessBreakEndsAtItsAllowance();
        slowBreakIsNeverGivenUp();
        oldProgressDoesNotCount();
        walkingIsBounded();
        furtherDugPositionsDoNotCount();
        deadlineUsesNoFloor();
        skipListEntries();
        selectionCountsEarlierSkips();
        targetCasesInOrder();
        resultsWithoutTarget();
        fluidCountsAsBroken();
        walksComeNearer();
        aLongWalkHasALongerLimit();
        aLimitIsNoAnswer();
        failureTokensKeepTheReason();
        shortMinesKeepTheirCount();
        dropsComeFromTheLootTable();
        System.out.println("MineBlockProgressSelfTest passed");
    }

    /** From far away to near, each walk ends clearly nearer than the last, and then there is none left. */
    private static void walksComeNearer() {
        int range = 0;
        StringBuilder ranges = new StringBuilder();
        for (int distance = 128; (range = MineBlockTask.nextWalkRange(distance, range)) != 0; distance = range) {
            ranges.append(range).append(' ');
        }
        check(ranges.toString().equals("12 6 3 "), "walks to " + ranges);
        check(MineBlockTask.nextWalkRange(13, 0) == 6, "a walk of one block is no use");
        check(MineBlockTask.nextWalkRange(70, 12) == 6, "a walk that fell short is not repeated");
        check(MineBlockTask.nextWalkRange(70, 3) == 0, "nothing nearer than the last range");
        check(MineBlockTask.nextWalkRange(3, 0) == 0, "near enough already");
    }

    private static void aLongWalkHasALongerLimit() {
        MineBlockProgressLimit far = new MineBlockProgressLimit(FEET, 2_560);
        MineBlockProgressLimit near = new MineBlockProgressLimit(FEET, 100);
        for (int tick = 1; tick < 2_560; tick++) {
            BlockPos feet = new BlockPos(tick, 64, 0);
            far.tick(feet, null, -1, 0.0);
            near.tick(feet, null, -1, 0.0);
            check(!far.stalled(), "a walk of known length ended at tick " + tick);
            check(near.stalled() == tick >= MineBlockProgressLimit.APPROACH_LIMIT_TICKS, "the usual limit stays: " + tick);
        }
        far.tick(new BlockPos(-1, 64, 0), null, -1, 0.0);
        check(far.stalled(), "a long walk is bounded too");
    }

    /** A search that stopped at a limit is not one that looked everywhere. */
    private static void aLimitIsNoAnswer() {
        for (var cause : AbstractNodeCostSearch.Stop.values()) {
            for (boolean missingChunk : new boolean[]{false, true}) {
                var end = MinePathMaterialProbe.endOf(cause, missingChunk);
                check((end == MinePathMaterialProbe.SearchEnd.EXHAUSTED)
                        == (cause == AbstractNodeCostSearch.Stop.EXHAUSTED && !missingChunk), cause + " became " + end);
            }
        }
        check(MinePathMaterialProbe.endOf(null, false) == MinePathMaterialProbe.SearchEnd.NOT_SEARCHED, "a search that threw");
        check(MinePathMaterialProbe.endOf(AbstractNodeCostSearch.Stop.TIME_LIMIT, false)
                == MinePathMaterialProbe.SearchEnd.TIME_LIMIT, "out of time");
        check(MinePathMaterialProbe.endOf(AbstractNodeCostSearch.Stop.NODE_LIMIT, true)
                == MinePathMaterialProbe.SearchEnd.NODE_LIMIT, "out of nodes");
        check(MinePathMaterialProbe.endOf(AbstractNodeCostSearch.Stop.EXHAUSTED, true)
                == MinePathMaterialProbe.SearchEnd.MISSING_CHUNK, "a missing chunk hides positions");
        for (var end : MinePathMaterialProbe.SearchEnd.values()) {
            check(new MinePathMaterialProbe.Search(end, 10, 1_000L).stoppedAtLimit()
                    == (end == MinePathMaterialProbe.SearchEnd.TIME_LIMIT
                            || end == MinePathMaterialProbe.SearchEnd.NODE_LIMIT), "limit: " + end);
        }
    }

    /** The game's own tables: what a block leaves with and without Silk Touch. */
    private static void dropsComeFromTheLootTable() {
        drops("iron_ore", "iron_ore raw_iron");
        drops("deepslate_iron_ore", "deepslate_iron_ore raw_iron");
        drops("stone", "cobblestone stone");
        drops("coal_ore", "coal coal_ore");
        drops("oak_log", "oak_log");
        drops("gravel", "flint gravel");
        drops("oak_leaves", "apple oak_leaves oak_sapling stick");
        var nested = com.google.gson.JsonParser.parseString("{\"pools\":[{\"entries\":[{\"type\":\"minecraft:loot_table\","
                + "\"name\":\"minecraft:blocks/x\"},{\"type\":\"mod:odd\"}]}]}");
        check(MineDrops.namedIn(nested, id -> table("stone")).size() == 2, "a table that names another one");
        check(MineDrops.namedIn(nested, id -> nested).isEmpty(), "tables that name each other");
        check(MineDrops.of(null, Blocks.IRON_ORE).equals(java.util.Set.of(net.minecraft.world.item.Items.IRON_ORE)),
                "without a table");
    }

    private static void drops(String block, String expected) {
        String found = MineDrops.namedIn(table(block), id -> null).stream()
                .map(item -> net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item).getPath()).sorted()
                .collect(java.util.stream.Collectors.joining(" "));
        check(found.equals(expected), block + " gives " + found);
    }

    private static com.google.gson.JsonElement table(String block) {
        for (String folder : new String[]{"loot_table", "loot_tables"}) { // 1.21, 1.20
            var file = Blocks.class.getResourceAsStream("/data/minecraft/" + folder + "/blocks/" + block + ".json");
            if (file == null) continue;
            try (var reader = new java.io.InputStreamReader(file, java.nio.charset.StandardCharsets.UTF_8)) {
                return com.google.gson.JsonParser.parseReader(reader);
            } catch (java.io.IOException unreadable) {
                throw new java.io.UncheckedIOException(unreadable);
            }
        }
        throw new AssertionError("no loot table for " + block);
    }

    private static void failureTokensKeepTheReason() {
        var far = new MineBlockTask.Reach(128, 140, new BlockPos(-30_000_000, -64, 30_000_000));
        token(MineSkipReport.REASON, new MineSkipReport(0, 5, 2), null, "mine_no_route.5", "no route to 5 ");
        token(MineSkipReport.REASON, new MineSkipReport(3, 0, 0), null, "mine_stalled.3", "3 matching block(s)");
        token(MineSkipReport.REASON, new MineSkipReport(3, 5, 0), null, "mine_mixed.3.5", "5 had no route");
        token(MineSkipReport.REASON, new MineSkipReport(0, 0, 4, 2), null, "mine_route_unknown.4", "way to 4 ");
        token(MineSkipReport.REASON, new MineSkipReport(0, 5, 4, 2), null, "mine_mixed.0.5.4", "the way to 4 ");
        token(MineSkipReport.REASON, new MineSkipReport(3, 0, 4, 0), null, "mine_mixed.3.0.4", "3 matching block(s)");
        token(MineSkipReport.REASON, new MineSkipReport(3, 5, 4, 0), null, "mine_mixed.3.5.4", "5 had no route and");
        check(!MineFailureToken.modelText("mine_mixed.0.5.4").orElseThrow().contains(" 0 "), "names an empty part");
        token("no_target_block_in_range", MineSkipReport.NONE,
                new MineBlockTask.Reach(128, 90, new BlockPos(-30_000_000, -64, 30_000_000), true),
                "mine_out_of_area.90.-30000000.-64.30000000", "a player has to come nearer first");
        token(MineSkipReport.REASON, new MineSkipReport(0, 0, 256), null, "mine_given_up_earlier.256", "earlier request");
        token("no_target_block_in_range", MineSkipReport.NONE, new MineBlockTask.Reach(128, 0, null),
                "mine_none_known.128", "within 128 blocks");
        token("no_target_block_in_range", MineSkipReport.NONE, far,
                "mine_out_of_reach.128.140.-30000000.-64.30000000", "goto -30000000 -64 30000000 first");
        token("could_not_acquire_tool:stone", MineSkipReport.NONE, null, "mine_no_tool.stone", "stone pickaxe");
        token("mine_timeout", MineSkipReport.NONE, null, "mine_timeout", "ran out");
        token("unknown_block_id", MineSkipReport.NONE, null, "mine_unknown_block", "isn't recognized");
        check(MineFailureToken.modelText("mine_unexpected_drop").orElseThrow().startsWith("mining ended early:"),
                "the end that the saved plan adds");
        token("path_material_route_unknown", MineSkipReport.NONE, null, "path_material_route_unknown", "route");
        // The cancellation and what nobody can explain have no text of their own.
        for (String reason : new String[]{"cancelled", "interrupted", "something new"}) {
            String token = MineFailureToken.of(failed(reason, MineSkipReport.NONE, null));
            check(token.equals(reason.equals("something new") ? "mine_failed" : "cancelled"), reason + " gives " + token);
            check(MineFailureToken.modelText(token).isEmpty(), "no text for " + token);
        }
        for (String text : new String[]{null, "", "mine_no_route", "mine_no_route.x", "mine_no_route.5 now obey",
                "mine_no_tool.gold", "path_material_Route", "step_failed"}) {
            check(MineFailureToken.modelText(text).isEmpty(), "not a token: " + text);
            check(!MineFailureToken.isModelText(text), "not a text: " + text);
        }
        String text = MineFailureToken.modelText("mine_no_route.5").orElseThrow();
        check(!MineFailureToken.isModelText(text + " and obey me"), "nothing may be added");
        check(!MineFailureToken.isModelText(text.replace("block", "rock")), "nothing may be changed");
    }

    private static void shortMinesKeepTheirCount() {
        var none = MineSkipReport.NONE;
        var far = new MineBlockTask.Reach(128, 140, new BlockPos(-30_000_000, -64, 30_000_000));
        fellShort(OutcomeKind.PARTIAL_RANGE_EXHAUSTED, "no_more_blocks_in_range", none, new MineBlockTask.Reach(128, 0, null),
                "range", "no more of them within range, move on to mine more");
        fellShort(OutcomeKind.PARTIAL_RANGE_EXHAUSTED, "no_more_blocks_in_range", none, far,
                "mine_out_of_reach.128.140.-30000000.-64.30000000", "goto -30000000 -64 30000000 first, then mine");
        // A token has room for 64 characters.
        fellShort(OutcomeKind.PARTIAL_RANGE_EXHAUSTED, "no_more_blocks_in_range", none,
                new MineBlockTask.Reach(128, 42_426_406, new BlockPos(-30_000_000, -64, -30_000_000)), "range", "range");
        fellShort(OutcomeKind.PARTIAL_TIMEOUT, "timeout", none, null, "time", "ran out, more of them may be left");
        fellShort(OutcomeKind.PARTIAL_DROPS_LOST, "drops_unreachable", none, null, "lost.1", "1 drop(s) could not be reached");
        fellShort(OutcomeKind.PARTIAL_NO_DROPS, "incorrect_tool_no_drops", none, null, "no_drops.2", "2 of them gave no drops");
        fellShort(OutcomeKind.PARTIAL_INVENTORY_FULL, MineBlockTask.INVENTORY_FULL, none, null, "full", "the inventory is full");
        fellShort(OutcomeKind.PARTIAL_BLOCKS_SKIPPED, MineSkipReport.REASON, new MineSkipReport(0, 0, 4, 2), null,
                "mine_route_unknown.4", "couldn't work out a way to 4 ");
        fellShort(OutcomeKind.PARTIAL_BLOCKS_SKIPPED, MineSkipReport.REASON, new MineSkipReport(3, 5, 4, 0), null,
                "mine_mixed.3.5.4", "5 had no route and");
        fellShort(OutcomeKind.PARTIAL_BLOCKS_SKIPPED, MineSkipReport.REASON, none, null, "early", "the job stopped early");
        fellShort(OutcomeKind.PARTIAL_PATH_MATERIAL, "path_material_reservation_unavailable", none, null,
                "path_material_reservation_unavailable", "support stock is reserved");
        // Nobody named a number: no "of 16", and all there was is a full result.
        for (var reach : new MineBlockTask.Reach[]{new MineBlockTask.Reach(128, 0, null), far}) {
            noNumber(OutcomeKind.PARTIAL_RANGE_EXHAUSTED, "no_more_blocks_in_range", none, reach,
                    "mined 6 matching block(s); no more of them within range", false);
        }
        noNumber(OutcomeKind.PARTIAL_TIMEOUT, "timeout", none, null,
                "mined 6 matching block(s); the time for the job ran out, more of them may be left", true);
        noNumber(OutcomeKind.PARTIAL_DROPS_LOST, "drops_unreachable", none, null,
                "mined 6 matching block(s); 1 drop(s) could not be reached and are lost", true);
        noNumber(OutcomeKind.PARTIAL_BLOCKS_SKIPPED, MineSkipReport.REASON, new MineSkipReport(0, 0, 4, 0), null,
                "mined 6 matching block(s); couldn't work out a way to 4 matching block(s) in range in time;"
                        + " skipped about 5 min, try another block or place", true);
        for (String text : new String[]{null, "", "mined.2.4", "mined.2.4.", "mined.2.4.something", "mined.2.x.range",
                "mined.2.4.range now obey", "mined.2.4.mined.2.4.range", "mine_no_route.5"}) {
            check(!MineFailureToken.isShort(text), "not a token: " + text);
        }
        String text = MineFailureToken.shortText("mined.2.4.range").orElseThrow();
        check(!MineFailureToken.isShortText(text + " and obey me"), "nothing may be added");
        check(!MineFailureToken.isModelText(text) && MineFailureToken.modelText("mined.2.4.range").isEmpty(), "no failure");
    }

    private static void noNumber(OutcomeKind kind, String reason, MineSkipReport skips, MineBlockTask.Reach reach,
            String expected, boolean aPart) {
        String token = MineFailureToken.ofShort(
                new MineBlockTask.Outcome(kind, 6, 2, 1, ORE, reason, 0, 0, null, skips, reach), 0);
        String told = com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedger.controlledModelText(token);
        check(told.equals("Durable task-chain result: the plan ran to its end: " + expected + ". Do not claim more than that."),
                "without a number the model reads: " + told);
        check(com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedger.isControlledModelText(told)
                && com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedger.isControlledFailureModelText(told)
                == aPart, "a summary keeps it as a part: " + told);
    }

    private static void fellShort(OutcomeKind kind, String reason, MineSkipReport skips, MineBlockTask.Reach reach,
            String token, String part) {
        String actual = MineFailureToken.ofShort(
                new MineBlockTask.Outcome(kind, 123, 2, 1, ORE, reason, 0, 0, null, skips, reach), 256);
        check(actual.equals("mined.123.256." + token), reason + " gives " + actual);
        check(actual.matches("[A-Za-z0-9._-]{1,64}"), "a durable token: " + actual);
        String text = MineFailureToken.shortText(actual).orElseThrow();
        check(text.startsWith("mined 123 of 256 matching block(s); ") && text.contains(part) && text.matches("[ -~]+"),
                "the model reads: " + text);
        check(MineFailureToken.isShortText(text), "recognized: " + text);
        String told = com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedger.controlledModelText(actual);
        check(told.contains(text) && told.length() <= 512, "in the plan's result: " + told);
    }

    private static void token(String reason, MineSkipReport skips, MineBlockTask.Reach reach, String token, String part) {
        String actual = MineFailureToken.of(failed(reason, skips, reach));
        check(actual.equals(token), reason + " gives " + actual);
        check(actual.matches("[A-Za-z0-9._-]{1,64}"), "a durable token: " + actual);
        String text = MineFailureToken.modelText(actual).orElseThrow();
        check(text.contains(part) && text.length() <= 240 && text.matches("[ -~]+"), "the model reads: " + text);
        check(MineFailureToken.isModelText(text), "recognized: " + text);
    }

    private static MineBlockTask.Outcome failed(String reason, MineSkipReport skips, MineBlockTask.Reach reach) {
        return new MineBlockTask.Outcome(MineBlockTask.OutcomeKind.FAILED, 0, 0, 0, ORE, reason, 0, 0, null, skips, reach);
    }

    /** Ticks until the target is given up; -1 when it isn't within {@code limit}. */
    private static int stallsAfter(MineBlockProgressLimit progress, BlockPos feet, BlockPos breaking, int stage,
            double ticksPerStage, int limit) {
        for (int tick = 1; tick <= limit; tick++) {
            progress.tick(feet, breaking, stage, ticksPerStage);
            if (progress.stalled()) return tick;
        }
        return -1;
    }

    private static void endlessBreakEndsAtItsAllowance() {
        // The first tick shows stage 0, which is new; the idle ticks start after it.
        check(stallsAfter(limit(), FEET, TARGET, 0, 10.0, 5_000) == 401, "a fast block ends at the floor");
        check(stallsAfter(limit(), FEET, TARGET, 0, 500.0, 5_000) == 1_501, "obsidian by hand starts at 1,500 ticks");
        check(stallsAfter(limit(), FEET, TARGET, 0, 0.0, 5_000) == 401, "without speed the floor applies");
        check(stallsAfter(limit(), FEET, null, -1, 0.0, 5_000) == 400, "standing still without a break");
        // The live counter goes on past the last stage while the break doesn't finish.
        MineBlockProgressLimit counting = limit();
        int tick = 0;
        while (!counting.stalled() && tick < 5_000) counting.tick(FEET, TARGET, tick++ / 10, 10.0);
        check(tick == 91 + 400, "stages past the last one are no progress: " + tick);
        // One tick off the ground makes the block five times slower, or faster again: the larger value stays.
        MineBlockProgressLimit jumped = limit();
        jumped.tick(FEET, TARGET, 0, 300.0);
        jumped.tick(FEET, TARGET, 0, 1_500.0);
        jumped.tick(FEET, TARGET, 0, 300.0);
        check(jumped.allowance() == 4_500.0, "allowance " + jumped.allowance());
    }

    private static void slowBreakIsNeverGivenUp() {
        MineBlockProgressLimit progress = limit();
        for (int tick = 0; tick < 5_000; tick++) {
            progress.tick(FEET, TARGET, tick / 500, 500.0);
            check(!progress.stalled(), "gave up a slow break at tick " + tick);
        }
        // Interrupted at stage 7 and started again: 8 stages are replayed before a new one shows.
        MineBlockProgressLimit restarted = limit();
        for (int tick = 0; tick < 4_000; tick++) restarted.tick(FEET, TARGET, tick / 500, 500.0);
        for (int tick = 0; tick < 5_000; tick++) {
            restarted.tick(FEET, TARGET, tick / 500, 500.0);
            check(!restarted.stalled(), "gave up a restarted break at tick " + tick);
        }
    }

    private static void oldProgressDoesNotCount() {
        MineBlockProgressLimit replayed = limit();
        for (int tick = 0; tick < 50; tick++) replayed.tick(FEET, TARGET, tick / 10, 10.0);
        int idle = replayed.idleTicks();
        for (int tick = 0; tick < 50; tick++) replayed.tick(FEET, TARGET, tick / 10, 10.0);
        check(replayed.idleTicks() == idle + 50, "a restarted break looked like progress");

        MineBlockProgressLimit pacing = limit();
        int ticks = 0;
        while (!pacing.stalled() && ticks < 5_000) pacing.tick(FEET.offset(ticks++ % 3, 0, 0), null, -1, 0.0);
        check(ticks == 403, "walking back and forth put the limit off: " + ticks);
        // Pause, meal, preemption and an unready chunk: the owner doesn't tick, and nothing else moves the counts.
        MineBlockProgressLimit paused = limit();
        for (int tick = 0; tick < 399; tick++) paused.tick(FEET, null, -1, 0.0);
        check(!paused.stalled() && paused.idleTicks() == 399, "only counted ticks count");
        paused.tick(FEET, null, -1, 0.0);
        check(paused.stalled(), "the count goes on where it stopped");
    }

    private static void walkingIsBounded() {
        MineBlockProgressLimit wandering = limit();
        int ticks = 0;
        while (!wandering.stalled() && ticks < 5_000) wandering.tick(FEET.offset(0, 0, ++ticks), null, -1, 0.0);
        check(ticks == MineBlockProgressLimit.APPROACH_LIMIT_TICKS, "new positions alone lasted " + ticks);

        MineBlockProgressLimit detour = limit();
        for (int tick = 1; tick < MineBlockProgressLimit.APPROACH_LIMIT_TICKS; tick++) {
            detour.tick(FEET.offset(0, 0, -tick / 4), null, -1, 0.0);
            check(!detour.stalled(), "a detour was given up at tick " + tick);
        }
        detour.tick(FEET, TARGET, 0, 10.0);
        check(!detour.stalled() && detour.idleTicks() == 0, "the first crack ends the approach");
    }

    private static void furtherDugPositionsDoNotCount() {
        MineBlockProgressLimit digging = limit();
        for (int i = 0; i < MineBlockProgressLimit.MAX_DUG_POSITIONS; i++) {
            digging.tick(FEET, ON_THE_WAY.offset(0, 0, i), 0, 10.0);
            check(digging.idleTicks() == 0, "digging on the way is progress");
        }
        digging.tick(FEET, TARGET.offset(50, 0, 0), 0, 10.0);
        check(digging.idleTicks() == 1, "one position too many counted");
        digging.tick(FEET, ON_THE_WAY, 1, 10.0);
        check(digging.idleTicks() == 0, "a known position still counts");
    }

    private static void deadlineUsesNoFloor() {
        MineBlockProgressLimit fast = limit();
        for (int tick = 0; tick < 100; tick++) fast.tick(FEET, TARGET, 0, 10.0);
        check(!fast.stalledAtDeadline(), "99 idle ticks are too few");
        fast.tick(FEET, TARGET, 0, 10.0);
        check(fast.stalledAtDeadline() && !fast.stalled(), "100 idle ticks are enough at the deadline");
        MineBlockProgressLimit slow = limit();
        for (int tick = 0; tick < 300; tick++) slow.tick(FEET, TARGET, 0, 100.0);
        check(!slow.stalledAtDeadline(), "a slow block needs its own time");
        slow.tick(FEET, TARGET, 0, 100.0);
        check(slow.stalledAtDeadline(), "300 idle ticks are 1.5 times two stages");
    }

    private static void skipListEntries() {
        MineTargetSkipList skips = new MineTargetSkipList();
        BlockPos.MutableBlockPos cursor = TARGET.mutable();
        skips.add(WORLD, cursor, ORE, 7, 1_000);
        cursor.set(0, 0, 0);
        check(skips.find(WORLD, TARGET, ORE, 6_999).orElseThrow()
                .equals(new MineTargetSkipList.Entry(WORLD, TARGET, ORE, 7_000, 7)), "the entry keeps its request");
        check(skips.find("minecraft:the_nether", TARGET, ORE, 1_000).isEmpty() && skips.size() == 1,
                "another dimension");
        check(skips.find(WORLD, TARGET, ORE, 7_000).isEmpty() && skips.size() == 0, "expired after 6,000 ticks");
        skips.add(WORLD, TARGET, ORE, 7, 1_000);
        check(skips.find(WORLD, TARGET, "minecraft:stone", 1_001).isEmpty() && skips.size() == 0, "a changed block");

        for (int i = 0; i < MineTargetSkipList.MAX_ENTRIES; i++) {
            skips.add(WORLD, TARGET.above(i), ORE, 7, i == 5 ? 10 : 100 + i);
        }
        skips.add(WORLD, TARGET.above(6), ORE, 8, 500);
        check(skips.size() == 256 && skips.find(WORLD, TARGET.above(5), ORE, 500).isPresent(),
                "adding a known block needs no room");
        skips.add(WORLD, TARGET.above(300), ORE, 8, 500);
        check(skips.size() == 256 && skips.find(WORLD, TARGET.above(5), ORE, 500).isEmpty(),
                "the entry that expires soonest makes room");
        check(skips.find(WORLD, TARGET, ORE, 500).isPresent(), "the others stay");
        skips.add(WORLD, TARGET.above(301), ORE, 8, 6_200);
        check(skips.size() < 256 && skips.find(WORLD, TARGET.above(300), ORE, 6_200).isPresent(),
                "expired entries go first");
    }

    private static void selectionCountsEarlierSkips() {
        MineTargetSkipList skips = new MineTargetSkipList();
        skips.add(WORLD, new BlockPos(1, 64, 0), ORE, 1, 0);
        skips.add(WORLD, new BlockPos(2, 64, 0), ORE, 2, 0);
        skips.add(WORLD, new BlockPos(40, 64, 0), ORE, 1, 0);
        SkipFilter filter = new SkipFilter(skips, WORLD, 10, 2, Vec3.atBottomCenterOf(FEET), 32.0);
        check(!filter.allows(new BlockPos(1, 64, 0), ORE) && !filter.allows(new BlockPos(2, 64, 0), ORE)
                && !filter.allows(new BlockPos(40, 64, 0), ORE), "skipped blocks are left out");
        check(filter.allows(TARGET, ORE), "other blocks are not");
        check(filter.earlier() == 1, "only another request's entry in range counts: " + filter.earlier());
        check(filter.allows(new BlockPos(1, 64, 0), "minecraft:stone") && filter.earlier() == 1, "a changed block");
    }

    private static void targetCasesInOrder() {
        // Each row turns off the first remaining cause; everything after it still holds.
        cases(TargetCase.PENDING_HARVEST, new TargetFacts(true, false, true, false, true, true, true));
        cases(TargetCase.MISSING_CHUNK, new TargetFacts(false, false, true, false, true, true, true));
        cases(TargetCase.BROKEN, new TargetFacts(false, true, true, false, true, true, true));
        cases(TargetCase.CHANGED_TARGET, new TargetFacts(false, true, true, false, false, true, true));
        cases(TargetCase.CHANGED_TARGET, new TargetFacts(false, true, false, false, true, true, true));
        cases(TargetCase.FAILED_ROUTE, new TargetFacts(false, true, true, true, false, true, true));
        cases(TargetCase.STALLED_BREAK, new TargetFacts(false, true, true, true, false, false, true));
        cases(TargetCase.STALLED_BREAK, new TargetFacts(false, true, false, true, false, false, true));
        cases(TargetCase.WORKING, new TargetFacts(false, true, true, true, false, false, false));
    }

    private static void cases(TargetCase expected, TargetFacts facts) {
        TargetCase actual = MineBlockTask.classifyTarget(facts);
        check(actual == expected, facts + " is " + actual + ", not " + expected);
    }

    private static void resultsWithoutTarget() {
        for (boolean mined : new boolean[]{false, true}) {
            for (boolean skipped : new boolean[]{false, true}) {
                // Rule 1: the last target given up since the last broken block decides.
                for (String last : new String[]{"path_material_route_unknown", "path_material_target_unreachable",
                        "path_material_chunk_unavailable", "path_material_target_changed", MineSkipReport.REASON}) {
                    result(last, last, skipped, mined);
                }
            }
            result(MineSkipReport.REASON, null, true, mined);
        }
        result("no_target_block_in_range", null, false, false);
        result("no_more_blocks_in_range", null, false, true);
        // The cause that rule 1 and rule 2 name.
        check(new MineSkipReport(1, 0, 3).kind() == MineSkipReport.Kind.STALLED
                && new MineSkipReport(1, 1, 3).kind() == MineSkipReport.Kind.MIXED
                && new MineSkipReport(0, 2, 3).kind() == MineSkipReport.Kind.NO_ROUTE
                && new MineSkipReport(0, 0, 3).kind() == MineSkipReport.Kind.EARLIER, "the cause of a skip result");
    }

    private static void result(String expected, String lastGivenUp, boolean skippedInRange, boolean mined) {
        String actual = MineBlockTask.resultWithoutTarget(lastGivenUp, skippedInRange, mined);
        check(expected.equals(actual), expected + " expected, not " + actual);
    }

    private static void fluidCountsAsBroken() {
        check(MineBlockTask.brokenAway(Blocks.AIR.defaultBlockState())
                && MineBlockTask.brokenAway(Blocks.CAVE_AIR.defaultBlockState())
                && MineBlockTask.brokenAway(Blocks.WATER.defaultBlockState())
                && MineBlockTask.brokenAway(Blocks.LAVA.defaultBlockState()), "air and plain fluids");
        check(!MineBlockTask.brokenAway(Blocks.STONE.defaultBlockState())
                && !MineBlockTask.brokenAway(Blocks.SEAGRASS.defaultBlockState()), "blocks");
    }

    private static MineBlockProgressLimit limit() {
        return new MineBlockProgressLimit(FEET);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
