package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter;
import com.player2.playerengine.agentic.steps.MineBlockStepFactory;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.automaton.utils.accessor.ServerChunkManagerAccessor;
import com.player2.playerengine.commands.BlockScanner;
import com.player2.playerengine.commands.BlockScannerWindowSelfTest;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.tasks.construction.DestroyBlockTask;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;

/** Ticks the real {@link MineBlockTask} in an offline JVM. Only the calls that need a running game are fakes. */
public final class MineBlockTaskStallSelfTest {
   private static final BlockPos FEET = new BlockPos(3, 1, 5);
   private static final BlockPos A = new BlockPos(5, 1, 5);
   private static final BlockPos B = new BlockPos(9, 1, 5);
   /** 21 blocks away, beyond the range of the direct check. */
   private static final BlockPos FAR = new BlockPos(15, 15, 15);

   public static void main(String[] args) throws Exception {
      SharedConstants.tryDetectVersion();
      Bootstrap.bootStrap();
      stuckBlockIsGivenUpAndStaysOut();
      pauseStopsTheLimit();
      suspendAndResumeKeepTheLimit();
      deadlineMarksAnIdleTarget();
      waterInTheHoleCountsAsBroken();
      failedRoutes();
      veinIsGivenUpAsOne();
      farTargetIsWalkedToFirst();
      failedCheckWalksNearer();
      sameCheckIsNotRepeated();
      blockedWalkEndsWithOneCheck();
      checksWaitForEachOther();
      walkSurvivesAPause();
      walkHasItsOwnTime();
      targetGoneDuringTheWalk();
      beyondTheRadius();
      shortBuilderPath();
      digEndedFromOutside();
      checksWithoutAnAnswer();
      stockThatIsStillWritten();
      nothingMovesThere();
      missingChunk();
      changedTarget();
      othersTakeAnotherVein();
      aSharedVeinNeverTheSameBlock();
      theNearerOneTakesOver();
      aClaimEnds();
      nobodyWaitsForAGivenUpBlock();
      aBuildReservesTheBlock();
      stepLinesAreKeys();
      aNumberWithAPoint();
      BlockScannerWindowSelfTest.run(); // What the mine knows. No task of its own runs it.
      System.out.println("MineBlockTaskStallSelfTest passed");
   }

   private static void stuckBlockIsGivenUpAndStaysOut() throws Exception {
      Site game = new Site(A, B);
      Run first = game.mine();
      int ticks = first.tickUntil(() -> B.equals(game.live.target), 1_000);
      check(ticks > MineBlockProgressLimit.STALL_FLOOR_TICKS && ticks < MineBlockProgressLimit.STALL_FLOOR_TICKS + 20,
            "A was given up after " + ticks + " ticks");
      check(game.live.targets.equals(List.of(A, B)), "chosen " + game.live.targets);
      check(first.progress().equals("mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0"
            + " skipStalled=1"), first.progress());
      check(game.controller.lines.stream().filter(line -> line.equals(
            "message.playerengine.mine.skipped_block.stalled[block.minecraft.dirt, 5, 1, 5]")).count() == 1,
            "skip line in " + game.controller.lines);
      first.task.stop();
      check(first.progress().equals("interrupted: skipped 1 block(s) whose breaking made no progress,"
            + " for about 5 min of game time pathAcquired=0 pathExcavated=0 skipStalled=1"), first.progress());

      Run second = game.mine();
      second.tickUntil(() -> game.live.targets.size() == 3, 20);
      check(game.live.targets.get(2).equals(B), "a second request chose " + game.live.targets);
      second.task.stop();

      game.world.states.remove(B);
      Run third = game.mine();
      third.tickUntil(third.task::stopped, 20);
      check(third.progress().equals("mine_blocks_skipped: mine failed: 1 minecraft:dirt block(s) in range were given up on"
            + " by an earlier request; skipped up to 5 min, try another block or place mined=0 noDrops=0 lostDrops=0"
            + " block=minecraft:dirt pathAcquired=0 pathExcavated=0 skipEarlier=1"), third.progress());
      check(third.task.outcome().kind() == MineBlockTask.OutcomeKind.FAILED, "outcome " + third.task.outcome());
      check(game.controller.lines.get(game.controller.lines.size() - 1).equals(
            "message.playerengine.mine.failed_blocks_skipped.earlier[block.minecraft.dirt, 1]"),
            "result line " + game.controller.lines);

      game.world.time += MineTargetSkipList.SKIP_TICKS - 1;
      Run early = game.mine();
      early.tickUntil(early.task::stopped, 20);
      check(game.live.targets.size() == 3, "A came back too early");
      game.world.time++;
      Run later = game.mine();
      later.tickUntil(() -> game.live.targets.size() == 4, 20);
      check(game.live.targets.get(3).equals(A), "A is allowed again after 6,000 ticks");
   }

   private static void pauseStopsTheLimit() throws Exception {
      Site game = new Site(A, B);
      game.live.paused = true;
      Run run = game.mine();
      run.tick(3_000);
      check(game.live.targets.equals(List.of(A)), "a paused companion gave up " + game.live.targets);
      game.live.paused = false;
      run.tickUntil(() -> B.equals(game.live.target), 450);
   }

   private static void suspendAndResumeKeepTheLimit() throws Exception {
      Site game = new Site(A, B);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      run.tick(300);
      run.task.interrupt(null);
      check(run.task.isTransientlySuspended(), "the mine did not suspend");
      run.task.reset();
      int ticks = run.tickUntil(() -> B.equals(game.live.target), 1_000);
      check(ticks < 120, "the limit started again after a suspend: " + ticks);
   }

   private static void deadlineMarksAnIdleTarget() throws Exception {
      Site game = new Site(A, B);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      run.tick(150);
      run.expire();
      run.tick(1);
      check(run.progress().startsWith("mine_timeout: skipped 1 block(s) whose breaking made no progress,"
            + " for about 5 min of game time mined=0 ") && run.progress().endsWith(" skipStalled=1"), run.progress());

      Site brief = new Site(A, B);
      Run quick = brief.mine();
      quick.tickUntil(() -> A.equals(brief.live.target), 20);
      quick.tick(50);
      quick.expire();
      quick.tick(1);
      check(quick.progress().equals("mine_timeout mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt"
            + " pathAcquired=0 pathExcavated=0"), quick.progress());
      check(brief.controller.skips.size() == 0, "a target that wasn't idle long enough was skipped");
   }

   private static void waterInTheHoleCountsAsBroken() throws Exception {
      Site game = new Site(A, B);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      run.tick(5);
      game.world.states.put(A, Blocks.WATER.defaultBlockState());
      run.tick(1);
      check(run.progress().startsWith("mined=1 noDrops=0 "), run.progress());
      check(game.controller.skips.size() == 0, "a broken block was skipped");
   }

   private static void failedRoutes() throws Exception {
      // The builder gives up on the path three times while breaking.
      Site game = new Site(A);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      check(!game.live.pathFailure.getAsBoolean() && !game.live.pathFailure.getAsBoolean(), "gave up too early");
      run.tick(5);
      check(game.live.targets.size() == 1 && game.controller.skips.size() == 0, "two failed paths skipped the block");
      check(game.live.pathFailure.getAsBoolean(), "the third failed path is the last");
      run.tickUntil(run.task::stopped, 5);
      check(run.progress().equals("mine_blocks_skipped: mine failed: couldn't work out a way to 1 minecraft:dirt"
            + " block(s) in range in time; skipped about 5 min, try another block or place mined=0 noDrops=0 lostDrops=0"
            + " block=minecraft:dirt pathAcquired=0 pathExcavated=0 skipUnknown=1"), run.progress());

      // No route to anything: eight separate blocks are tried, and the player reads one line about them.
      BlockPos[] grid = new BlockPos[10];
      for (int i = 0; i < grid.length; i++) grid[i] = new BlockPos(2 + i % 5 * 2, 1, 7 + i / 5 * 2);
      Site walled = new Site(grid);
      walled.live.routes = from -> "path_material_route_unknown";
      Run all = walled.mine();
      all.tickUntil(all.task::stopped, 2_000);
      check(walled.controller.skips.size() == MineBlockTask.MAX_REJECTIONS, "skipped " + walled.controller.skips.size());
      check(all.progress().startsWith("mine_blocks_skipped: mine failed: no route to 8 minecraft:dirt"), all.progress());
      check(walled.controller.lines.equals(List.of(
            "message.playerengine.mine.failed_blocks_skipped.no_route[block.minecraft.dirt, 8]")),
            "one line for all: " + walled.controller.lines);
      check(all.task.isTerminal() && !all.task.isSuccessful()
            && all.task.controlledReason().equals("mine_no_route.8"), all.task.controlledReason());
      check(all.state.isFailureToldToPlayer(), "the plan would add a second line");
   }

   /** Blocks that touch each other have one answer. What is found elsewhere is still mined. */
   private static void veinIsGivenUpAsOne() throws Exception {
      BlockPos[] vein = {A, A.above(), A.offset(1, 1, 1), A.offset(2, 2, 1), A.offset(3, 2, 1), new BlockPos(3, 1, 14)};
      Site game = new Site(vein);
      game.live.routesTo = to -> to.equals(vein[5]) ? null : "path_material_route_unknown";
      Run run = game.mine();
      run.tickUntil(() -> vein[5].equals(game.live.target), 200);
      check(game.live.checkedTargets.equals(List.of(A, vein[5])), "checked " + game.live.checkedTargets);
      check(game.controller.skips.size() == 5, "skipped " + game.controller.skips.size());
      check(game.controller.lines.equals(List.of(
            "message.playerengine.mine.skipped_group.no_route[5, block.minecraft.dirt, 5, 1, 5]")),
            "lines " + game.controller.lines);
      check(run.progress().endsWith(" skipNoRoute=5"), run.progress());
   }

   private static void farTargetIsWalkedToFirst() throws Exception {
      Site game = new Site(FAR);
      Run run = game.mine();
      run.tickUntil(() -> FAR.equals(game.live.target), 50);
      check(game.live.walks.equals(List.of(12)), "walks " + game.live.walks);
      check(game.live.checks.equals(List.of(FAR.below(12))), "checked from " + game.live.checks);
      check(game.controller.lines.equals(List.of("message.playerengine.mine.walking[block.minecraft.dirt, 21]")),
            "lines " + game.controller.lines);
      Site near = new Site(A);
      Run direct = near.mine();
      direct.tickUntil(() -> A.equals(near.live.target), 20);
      check(near.live.walks.isEmpty() && near.controller.lines.isEmpty(), "a near block needs no walk");
   }

   private static void failedCheckWalksNearer() throws Exception {
      Site game = new Site(FAR);
      game.live.routes = from -> from.equals(FAR.below(6)) ? null : "path_material_route_unknown";
      Run run = game.mine();
      run.tickUntil(() -> FAR.equals(game.live.target), 50);
      check(game.live.walks.equals(List.of(12, 6)), "walks " + game.live.walks);
      check(game.live.checks.equals(List.of(FAR.below(12), FAR.below(6))), "checked from " + game.live.checks);
      check(game.controller.lines.size() == 1, "one line for the whole way: " + game.controller.lines);
   }

   /** Only a check that ran out of time or met a missing chunk can answer differently from the same place. */
   private static void sameCheckIsNotRepeated() throws Exception {
      for (MinePathMaterialProbe.SearchEnd end : List.of(MinePathMaterialProbe.SearchEnd.EXHAUSTED,
            MinePathMaterialProbe.SearchEnd.NODE_LIMIT, MinePathMaterialProbe.SearchEnd.TIME_LIMIT,
            MinePathMaterialProbe.SearchEnd.MISSING_CHUNK)) {
         Site game = new Site(FAR);
         game.live.routes = from -> "path_material_route_unknown";
         game.live.end = end;
         Run run = game.mine();
         run.tickUntil(run.task::stopped, 500);
         check(game.live.walks.equals(List.of(12, 6, 3)), end + " walks " + game.live.walks);
         int last = switch (end) {
            case TIME_LIMIT -> MineBlockTask.MAX_SLOW_CHECKS;
            case MISSING_CHUNK -> 2;
            default -> 1;
         };
         check(game.live.checks.size() == 2 + last
               && game.live.checks.get(game.live.checks.size() - 1).equals(FAR.below(3)),
               end + " checked from " + game.live.checks);
         boolean sure = end == MinePathMaterialProbe.SearchEnd.EXHAUSTED;
         check(game.controller.lines.equals(List.of("message.playerengine.mine.walking[block.minecraft.dirt, 21]",
               "message.playerengine.mine.failed_blocks_skipped." + (sure ? "no_route" : "unknown") + "[block.minecraft.dirt, 1]")),
               end + " lines " + game.controller.lines);
         check(run.task.controlledReason().equals(sure ? "mine_no_route.1" : "mine_route_unknown.1"),
               end + " told the AI " + run.task.controlledReason());
      }
   }

   /** Whatever leaves the way unknown is never told as "no route", also beside a block that really has none. */
   private static void checksWithoutAnAnswer() throws Exception {
      for (String reason : List.of("path_material_route_uncountable", "path_material_route_too_large",
            "path_material_probe_failed", "path_material_route_protected")) {
         Site game = new Site(A);
         game.live.routes = from -> reason;
         Run run = game.mine();
         run.tickUntil(run.task::stopped, 200);
         check(run.task.controlledReason().equals("mine_route_unknown.1"), reason + " became " + run.task.controlledReason());
         check(game.controller.lines.equals(List.of(
               "message.playerengine.mine.failed_blocks_skipped.unknown[block.minecraft.dirt, 1]")),
               reason + " lines " + game.controller.lines);
      }
      Site both = new Site(A, B);
      both.live.routes = from -> "path_material_route_unknown";
      both.live.endOf = to -> to.equals(A) ? MinePathMaterialProbe.SearchEnd.EXHAUSTED
            : MinePathMaterialProbe.SearchEnd.NODE_LIMIT;
      Run run = both.mine();
      run.tickUntil(run.task::stopped, 200);
      check(run.task.controlledReason().equals("mine_mixed.0.1.1"), run.task.controlledReason());
      check(both.controller.lines.get(both.controller.lines.size() - 1).equals(
            "message.playerengine.mine.failed_blocks_skipped.no_route[block.minecraft.dirt, 1]"
            + "message.playerengine.mine.skipped_unknown_suffix[1]"), "lines " + both.controller.lines);
   }

   /** Something other than the pathfinder ended the builder: the block is looked at again, not given up. */
   private static void digEndedFromOutside() throws Exception {
      Site game = new Site(A);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      for (int times = 1; times < MineBlockTask.MAX_BREAK_PATH_FAILURES; times++) {
         int before = game.live.targets.size();
         game.live.child.cleared = true;
         run.tickUntil(() -> game.live.targets.size() > before, 50);
         check(game.controller.skips.size() == 0 && !run.task.stopped(), "given up after " + times);
      }
      game.live.child.cleared = true;
      run.tickUntil(run.task::stopped, 50);
      check(run.task.controlledReason().equals("mine_route_unknown.1"), run.task.controlledReason());
   }

   /** In a saved plan the ledger answers one tick later. The mine waits for it and uses no check meanwhile. */
   private static void stockThatIsStillWritten() throws Exception {
      Site game = new Site(A);
      game.live.supports = 2;
      game.live.stock = new MinePathMaterialProbe.Stock(0, "path_material_reservation_unavailable", true);
      Run run = game.mine();
      run.tick(30);
      check(!run.task.stopped() && game.live.checks.isEmpty(), "didn't wait: " + run.progress() + game.live.checks);
      game.live.stock = new MinePathMaterialProbe.Stock(64, null);
      run.tickUntil(() -> A.equals(game.live.target), 5);
      check(game.live.checks.size() == 1, "checks " + game.live.checks);

      Site never = new Site(A);
      never.live.stock = new MinePathMaterialProbe.Stock(0, "path_material_reservation_unavailable", true);
      Run waiting = never.mine();
      waiting.tickUntil(waiting.task::stopped, MineBlockTask.STOCK_WAIT_TICKS + 50);
      check(waiting.progress().startsWith("path_material_reservation_unavailable "), waiting.progress());
   }

   /** Where entities don't tick a companion freezes. Such a block counts as too far away, and nothing is skipped. */
   private static void nothingMovesThere() throws Exception {
      Site game = new Site(FAR);
      game.live.workable = pos -> pos.getX() < 12;
      Run run = game.mine();
      run.tickUntil(run.task::stopped, 20);
      check(game.live.walks.isEmpty() && game.live.checks.isEmpty(), "went for it: " + game.live.walks);
      check(game.controller.lines.equals(List.of(
            "message.playerengine.mine.failed_too_far[block.minecraft.dirt, 21, 15, 15, 15]")),
            "lines " + game.controller.lines);
      check(run.task.controlledReason().equals("mine_out_of_area.21.15.15.15"), run.task.controlledReason());
      check(run.progress().startsWith("no_target_block_in_range (the nearest known one is 21 blocks away at 15 15 15,"
            + " too far from every player for me to move there; a player has to come nearer first) "), run.progress());

      Site choice = new Site(A, B);
      choice.live.workable = pos -> !pos.equals(A);
      Run other = choice.mine();
      other.tickUntil(() -> choice.live.target != null, 20);
      check(choice.live.targets.equals(List.of(B)), "chose " + choice.live.targets);

      Site left = new Site(FAR);
      left.live.walkEndless = true;
      Run walking = left.mine();
      walking.tickUntil(() -> left.live.walks.size() == 1, 20);
      left.live.workable = pos -> false;
      walking.tickUntil(walking.task::stopped, 20);
      check(walking.task.controlledReason().equals("mine_out_of_area.21.15.15.15") && left.controller.skips.size() == 0,
            walking.task.controlledReason() + ", skipped " + left.controller.skips.size());
   }

   /** Another companion's check has used this tick: this one waits and loses nothing. */
   private static void checksWaitForEachOther() throws Exception {
      Site game = new Site(A);
      game.live.checkFree = false;
      Run run = game.mine();
      run.tick(30);
      check(game.live.checks.isEmpty() && !run.task.stopped(), "checked in a tick that was taken");
      game.live.checkFree = true;
      run.tickUntil(() -> A.equals(game.live.target), 5);
      check(game.live.checks.size() == 1 && game.controller.skips.size() == 0, "checks " + game.live.checks);
   }

   private static void blockedWalkEndsWithOneCheck() throws Exception {
      Site game = new Site(FAR);
      game.live.walkBlocked = true;
      game.live.routes = from -> "path_material_route_unknown";
      Run run = game.mine();
      run.tickUntil(run.task::stopped, 200);
      check(game.live.walks.equals(List.of(12)) && game.live.checks.equals(List.of(FEET)),
            "walks " + game.live.walks + ", checked from " + game.live.checks);

      Site stuck = new Site(FAR);
      stuck.live.walkEndless = true;
      stuck.live.routes = from -> "path_material_route_unknown";
      Run waiting = stuck.mine();
      int ticks = waiting.tickUntil(waiting.task::stopped, 2_000);
      check(ticks > MineBlockProgressLimit.STALL_FLOOR_TICKS && ticks < 1_300, "a walk that stands still took " + ticks);
   }

   private static void walkSurvivesAPause() throws Exception {
      Site game = new Site(FAR);
      game.live.walkEndless = true;
      Run run = game.mine();
      run.tickUntil(() -> game.live.walks.size() == 1, 20);
      run.task.interrupt(null);
      check(run.task.isTransientlySuspended(), "the walk did not suspend");
      game.live.walkEndless = false;
      run.task.reset();
      run.tickUntil(() -> FAR.equals(game.live.target), 50);
      check(game.live.walks.equals(List.of(12, 12)), "walks " + game.live.walks);
      check(game.controller.lines.size() == 1, "the walk was announced twice: " + game.controller.lines);
   }

   private static void walkHasItsOwnTime() throws Exception {
      Site far = new Site(FAR);
      Run walked = far.mine();
      walked.tickUntil(() -> FAR.equals(far.live.target), 50);
      walked.age(130_000L);
      walked.tick(1);
      check(!walked.task.stopped(), "the walk used up the time for the work");
      walked.age(145_000L);
      walked.tick(1);
      check(walked.task.stopped() && walked.progress().startsWith("mine_timeout "), walked.progress());
      Site near = new Site(A);
      Run direct = near.mine();
      direct.tickUntil(() -> A.equals(near.live.target), 20);
      direct.age(121_000L);
      direct.tick(1);
      check(direct.task.stopped(), "a near block keeps the normal time");
   }

   private static void targetGoneDuringTheWalk() throws Exception {
      Site game = new Site(FAR, A);
      game.world.states.put(A, Blocks.OAK_PLANKS.defaultBlockState());
      game.live.walkEndless = true;
      Run run = game.mine();
      run.tickUntil(() -> game.live.walks.size() == 1, 20);
      game.world.states.remove(FAR);
      game.world.states.put(A, Blocks.DIRT.defaultBlockState());
      run.tickUntil(() -> A.equals(game.live.target), 10);
      check(game.controller.skips.size() == 0, "a block that is gone is no reason to skip it");
   }

   private static void beyondTheRadius() throws Exception {
      Site game = new Site(FAR);
      Run run = new Run(game, 10.0);
      run.tickUntil(run.task::stopped, 20);
      MineBlockTask.Reach reach = run.task.outcome().reach();
      check(reach.radius() == 10 && reach.distance() == 21 && FAR.equals(reach.farther()), "reach " + reach);
      check(run.progress().startsWith("no_target_block_in_range (the nearest known one is 21 blocks away at 15 15 15,"
            + " beyond the 10-block reach of one job; goto 15 15 15 first, then mine) mined=0 "), run.progress());
      check(game.controller.lines.equals(List.of(
            "message.playerengine.mine.failed_too_far[block.minecraft.dirt, 21, 15, 15, 15]")),
            "lines " + game.controller.lines);
      check(run.task.controlledReason().equals("mine_out_of_reach.10.21.15.15.15"), run.task.controlledReason());

      Site empty = new Site();
      Run none = empty.mine();
      none.tickUntil(none.task::stopped, 20);
      check(empty.controller.lines.equals(List.of(
            "message.playerengine.mine.failed_none_known[block.minecraft.dirt, 32]")),
            "lines " + empty.controller.lines);
      check(none.task.controlledReason().equals("mine_none_known.32"), none.task.controlledReason());
   }

   /** A route was found, but the builder's own path keeps ending before the block. */
   private static void shortBuilderPath() throws Exception {
      Site game = new Site(A);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      for (int i = 0; i < 2; i++) {
         run.fellShort();
         run.tick(1);
         check(!run.task.stopped(), "one short path ended the run");
         run.tickUntil(() -> game.live.childRunning, 20);
      }
      run.fellShort();
      run.tickUntil(run.task::stopped, 20);
      check(run.task.controlledReason().equals("mine_route_unknown.1"), run.task.controlledReason());
   }

   private static void missingChunk() throws Exception {
      Site game = new Site(A);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      game.world.chunks.missing = true;
      run.tick(MineBlockTask.CHUNK_WAIT_TICKS - 1);
      check(!run.task.stopped(), "the chunk wait ended early");
      game.world.chunks.missing = false;
      run.tick(3);
      check(game.live.targets.equals(List.of(A, A)), "a ready chunk goes on with the same block");
      game.world.chunks.missing = true;
      run.tickUntil(run.task::stopped, MineBlockTask.CHUNK_WAIT_TICKS + 5);
      check(run.progress().startsWith("path_material_chunk_unavailable mined=0 "), run.progress());
      check(game.controller.skips.size() == 0, "a missing chunk is no reason to skip a block");
   }

   private static void changedTarget() throws Exception {
      Site game = new Site(A);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      game.world.states.put(A, Blocks.OAK_PLANKS.defaultBlockState());
      run.tickUntil(run.task::stopped, 5);
      check(run.progress().startsWith("path_material_target_changed mined=0 "), run.progress());
      check(game.controller.skips.size() == 0, "a changed block is no reason to skip it");
   }

   /** Two veins: the second companion goes to the farther one, although the nearer one still has blocks. */
   private static void othersTakeAnotherVein() throws Exception {
      BlockPos[] veins = {A, A.above(), new BlockPos(9, 1, 5), new BlockPos(9, 2, 5)};
      Site first = new Site(veins);
      Site second = new Site(first);
      Run one = first.mine();
      one.tickUntil(() -> first.live.target != null, 20);
      Run two = second.mine();
      two.tickUntil(() -> second.live.target != null, 20);
      check(first.live.target.getX() == 5 && second.live.target.getX() == 9,
            "one at " + first.live.target + ", two at " + second.live.target);
   }

   /** Only one vein: she helps, but at another block. With one block left she waits, and then says what is true. */
   private static void aSharedVeinNeverTheSameBlock() throws Exception {
      Site first = new Site(A, A.above());
      Site second = new Site(first);
      Run one = first.mine();
      one.tickUntil(() -> first.live.target != null, 20);
      Run two = second.mine();
      two.tickUntil(() -> second.live.target != null, 20);
      check(!first.live.target.equals(second.live.target), "both dig " + first.live.target);

      Site third = new Site(first);
      third.controller.mob.feet = A.below();
      Run waiting = third.mine();
      for (int i = 0; i < 300; i++) {
         one.tick(1);
         two.tick(1);
         waiting.tick(1);
      }
      check(third.live.targets.isEmpty() && !waiting.task.stopped() && third.controller.lines.isEmpty(),
            "didn't wait: " + third.live.targets + third.controller.lines);
      BlockPos left = second.live.target;
      two.task.stop();
      waiting.tickUntil(() -> third.live.target != null, MineBlockTask.SHARED_WAIT_TICKS + 5);
      check(third.live.target.equals(left), "took " + third.live.target);
   }

   /** The last block, and its companion is still on the way: one who stands beside it doesn't wait in the tunnel. */
   private static void theNearerOneTakesOver() throws Exception {
      Site far = new Site(A);
      far.controller.mob.feet = new BlockPos(13, 1, 5);
      far.live.onTheWay = true;
      Run one = far.mine();
      one.tickUntil(() -> A.equals(far.live.target), 20);

      Site beside = new Site(far);
      beside.controller.mob.feet = new BlockPos(13, 1, 5);
      Run two = beside.mine();
      two.tick(40);
      check(beside.live.targets.isEmpty(), "took a block over without being nearer");
      beside.controller.mob.feet = FEET;
      two.tickUntil(() -> A.equals(beside.live.target), MineBlockTask.SHARED_WAIT_TICKS + 5);
      one.tick(1);
      check(!far.live.childRunning, "two companions go on to the same block");
      for (int i = 0; i < 100; i++) {
         one.tick(1);
         two.tick(1);
      }
      check(far.live.targets.size() == 1 && beside.live.targets.size() == 1 && !one.task.stopped() && far.controller.lines.isEmpty(),
            "the farther one didn't wait: " + far.live.targets + beside.live.targets + far.controller.lines);
   }

   /** With the job, with a pause, and by itself when nobody keeps it up: a death or an unloaded companion. */
   private static void aClaimEnds() throws Exception {
      for (String end : List.of("stop", "pause", "pause on the way to material", "gone")) {
         boolean pause = end.startsWith("pause");
         Site first = new Site(A);
         Site second = new Site(first);
         Run one = first.mine();
         one.tickUntil(() -> A.equals(first.live.target), 20);
         Run two = second.mine();
         two.tick(40);
         check(second.live.targets.isEmpty() && !two.task.stopped(), end + ": took a block that another one digs");
         if (end.equals("stop")) one.task.stop();
         if (end.endsWith("material")) {
            one.set("materialCheckpoint", new MineBlockRecoveryAdapter.MaterialAcquisition(8, 8, 3, 3, 3, 1L, false, null));
         }
         if (pause) one.task.interrupt(null);
         if (end.equals("gone")) first.world.time += MineVeinClaims.KEPT_TICKS;
         two.tickUntil(() -> A.equals(second.live.target), MineBlockTask.SHARED_WAIT_TICKS + 5);
         if (pause) {
            one.task.reset();
            one.tick(40);
            check(first.live.targets.size() == 1 && !one.task.stopped(), "back from the pause she dug the other's block");
            two.task.stop();
            one.tickUntil(() -> first.live.targets.size() == 2, MineBlockTask.SHARED_WAIT_TICKS + 5);
            one.task.stop();
            int brought = end.endsWith("material") ? 3 : 0;
            check(one.progress().contains("pathAcquired=" + brought + " pathExcavated=" + brought), one.progress());
         }
      }
   }

   /** Two single blocks, and each companion gives her own one up: then each may have the other's. */
   private static void nobodyWaitsForAGivenUpBlock() throws Exception {
      Site first = new Site(A, B);
      Site second = new Site(first);
      Run one = first.mine();
      one.tickUntil(() -> A.equals(first.live.target), 20);
      Run two = second.mine();
      two.tickUntil(() -> B.equals(second.live.target), 20);
      for (int i = 0; i < 2 * MineBlockProgressLimit.STALL_FLOOR_TICKS + 3 * MineBlockTask.SHARED_WAIT_TICKS; i++) {
         one.tick(1);
         two.tick(1);
      }
      check(first.live.targets.equals(List.of(A, B)) && second.live.targets.equals(List.of(B, A)),
            "they wait for each other: " + first.live.targets + second.live.targets);

      // Without a target nothing is kept up.
      MineVeinClaims.of(first.world).claim(first.controller.mob.id, A, Set.of(A), 0.0, first.world.time);
      one.set("activePos", null);
      one.set("sharedWaitTicks", 1_000);
      first.world.time += MineVeinClaims.KEPT_TICKS - 1;
      one.tick(1);
      first.world.time++;
      check(!MineVeinClaims.of(first.world).isTargetOfAnother(second.controller.mob.id, A, first.world.time), "a claim without a target");
      one.task.stop();
      two.task.stop();
   }

   private static void aBuildReservesTheBlock() throws Exception {
      Site game = new Site(A, B);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      game.live.reserved.add(A);
      run.tick(1);
      check(!game.live.childRunning, "she went on digging a block that a build had reserved");
      run.tickUntil(() -> B.equals(game.live.target), 10);
      check(game.controller.skips.size() == 0, "a reserved block is no reason to skip it");
   }

   private static void stepLinesAreKeys() throws Exception {
      Site game = new Site(A);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      check(game.controller.steps.equals(List.of("message.playerengine.mine.step.start[block.minecraft.dirt]",
            "message.playerengine.mine.step.breaking[block.minecraft.dirt]")), "steps " + game.controller.steps);
   }

   /** Some models write 4.0 for 4 blocks. */
   private static void aNumberWithAPoint() throws Exception {
      Field params = MineBlockTask.class.getDeclaredField("params");
      params.setAccessible(true);
      Map<String, Integer> asked = Map.of("4", 4, "4.0", 4, " 7.00 ", 7, "900.0", 256, "4.5", 16, "many", 16);
      for (Map.Entry<String, Integer> number : asked.entrySet()) {
         var step = new AgenticStepSpec("s1", "mine_block", Map.of("blockId", "minecraft:dirt", "maxBlocks", number.getKey()), "");
         var context = new AgenticExecutionContext(stub(Controller.class), new AgenticRunState("run", "goal", "test"));
         MineBlockParams made = (MineBlockParams)params.get(new MineBlockStepFactory().createTask(step, context).orElseThrow());
         check(made.maxBlocks() == number.getValue() && made.countNamed() == (number.getValue() != 16),
               "\"" + number.getKey() + "\" became " + made);
      }
   }

   private static void check(boolean ok, String message) {
      if (!ok) throw new AssertionError(message);
   }

   private static String show(Component line) {
      if (!(line.getContents() instanceof TranslatableContents text)) return line.getString();
      List<String> args = new ArrayList<>();
      for (Object arg : text.getArgs()) args.add(arg instanceof Component part ? show(part) : String.valueOf(arg));
      StringBuilder shown = new StringBuilder(text.getKey() + (args.isEmpty() ? "" : args.toString()));
      line.getSiblings().forEach(part -> shown.append(show(part)));
      return shown.toString();
   }

   // Skip constructors that require a running server. Only the overridden boundaries are used.
   private static <T> T stub(Class<T> type) throws Exception {
      Field field = Unsafe.class.getDeclaredField("theUnsafe");
      field.setAccessible(true);
      return type.cast(((Unsafe)field.get(null)).allocateInstance(type));
   }

   /** One world with dirt at the given places, one controller, and the fake game calls. */
   private static final class Site {
      final Controller controller = stub(Controller.class);
      final World world;
      final Live live = new Live(this);

      /** Another companion in the same world. */
      Site(Site other) throws Exception {
         this(other.world, new BlockPos[0]);
      }

      Site(BlockPos... dirt) throws Exception {
         this(stub(World.class), dirt);
      }

      private Site(World world, BlockPos... dirt) throws Exception {
         this.world = world;
         if (world.states == null) world.states = new HashMap<>();
         for (BlockPos pos : dirt) world.states.put(pos, Blocks.DIRT.defaultBlockState());
         world.time = 1_000L;
         world.chunks = stub(Chunks.class);
         world.chunks.chunk = stub(Chunk.class);
         Section section = stub(Section.class);
         section.world = world;
         world.chunks.chunk.sections = new LevelChunkSection[]{section};
         controller.mob = stub(Mob.class);
         controller.mob.world = world;
         controller.mob.feet = FEET;
         controller.mob.id = UUID.randomUUID();
         controller.lines = new ArrayList<>();
         controller.steps = new ArrayList<>();
         controller.skips = new MineTargetSkipList();
         controller.scanner = stub(Scanner.class);
         controller.scanner.world = world;
      }

      Run mine() {
         return new Run(this);
      }
   }

   private static final class Run {
      final AgenticRunState state = new AgenticRunState("run", "goal", "test");
      final MineBlockTask task;
      final TaskChain chain;

      Run(Site game) {
         this(game, 32.0);
      }

      Run(Site game, double radius) {
         task = new MineBlockTask(new MineBlockParams("minecraft:dirt", 5, radius, 120.0, 8, 6), state, null)
               .withLiveAccess(game.live);
         chain = new Chain(new TaskRunner(game.controller), task);
      }

      String progress() {
         return state.getMineProgress();
      }

      void tick(int ticks) {
         for (int i = 0; i < ticks; i++) chain.tick();
      }

      int tickUntil(BooleanSupplier done, int limit) {
         for (int i = 0; i < limit; i++) {
            if (done.getAsBoolean()) return i;
            chain.tick();
         }
         check(done.getAsBoolean(), "still waiting after " + limit + " ticks: " + task + " " + progress());
         return limit;
      }

      /** Moves the start of the mine back beyond its deadline. */
      void expire() throws Exception {
         set("startMs", 1L);
      }

      /** The mine began this long ago. */
      void age(long millis) throws Exception {
         set("startMs", System.currentTimeMillis() - millis);
      }

      /** What the path admission notes for a path that ends before the block. */
      void fellShort() throws Exception {
         set("pathRecheckRequested", true);
         set("pathFellShort", true);
      }

      private void set(String name, Object value) throws Exception {
         Field field = MineBlockTask.class.getDeclaredField(name);
         field.setAccessible(true);
         field.set(task, value);
      }
   }

   private static final class Chain extends TaskChain {
      private final Task task;

      Chain(TaskRunner runner, Task task) {
         super(runner);
         this.task = task;
      }

      @Override protected void onStop() {}
      @Override public void onInterrupt(TaskChain other) {}
      @Override protected void onTick() { task.tick(this); }
      @Override public float getPriority() { return 0; }
      @Override public boolean isActive() { return true; }
      @Override public String getName() { return "test"; }
   }

   private static final class Live implements MineLiveAccess {
      private final Site game;
      final List<BlockPos> targets = new ArrayList<>();
      BlockPos target;
      BooleanSupplier pathFailure;
      /** The reason why there is no route, by start and by target; null for a route. */
      Function<BlockPos, String> routes = from -> null;
      Function<BlockPos, String> routesTo = to -> null;
      MinePathMaterialProbe.SearchEnd end = MinePathMaterialProbe.SearchEnd.EXHAUSTED;
      final List<BlockPos> checks = new ArrayList<>();
      final List<BlockPos> checkedTargets = new ArrayList<>();
      final List<Integer> walks = new ArrayList<>();
      final Set<BlockPos> reserved = new HashSet<>();
      boolean walkBlocked;
      boolean walkEndless;
      boolean childRunning;
      boolean checkFree = true;
      boolean paused;
      /** The block isn't being hit yet. */
      boolean onTheWay;
      int supports;
      MinePathMaterialProbe.Stock stock = new MinePathMaterialProbe.Stock(64, null);
      Predicate<BlockPos> workable = pos -> true;
      Function<BlockPos, MinePathMaterialProbe.SearchEnd> endOf = to -> end;
      EndlessBreak child;

      Live(Site game) {
         this.game = game;
      }

      @Override public boolean canBreak(BlockPos pos) { return !reserved(pos); }
      @Override public boolean reserved(BlockPos pos) { return reserved.contains(pos); }
      @Override public void installScopes(Object owner, Predicate<ItemStack> throwaway, Predicate<IPath> admission,
            Predicate<BlockPos> breakable) {}
      @Override public void clearScopes(Object owner) {}

      @Override public MinePathMaterialProbe.Result probe(BlockPos start, BlockPos end, double radius, int generation) {
         checks.add(start);
         checkedTargets.add(end);
         String reason = routes.apply(start) != null ? routes.apply(start) : routesTo.apply(end);
         List<BlockPos> placed = new ArrayList<>();
         for (int i = 0; reason == null && i < supports; i++) placed.add(start.offset(0, 1 + i, 1));
         return new MinePathMaterialProbe.Result(reason, start, end, start, generation, placed, Set.of(start.below()),
               new MinePathMaterialProbe.Search(reason == null || !reason.equals("path_material_route_unknown")
                     ? MinePathMaterialProbe.SearchEnd.FOUND : endOf.apply(end), 1, 1L));
      }

      @Override public BlockPos standing() { return game.controller.mob.blockPosition(); }

      @Override public int stepOf(IPath path) { return 0; }

      @Override public boolean claimCheck() { return checkFree; }

      @Override public boolean roomFor(ItemStack drop) { return true; }

      @Override public Predicate<BlockPos> workable() { return workable; }

      @Override public MineApproachTask newApproachChild(BlockPos to, int range) {
         walks.add(range);
         return new Walk(game, to, range);
      }

      @Override public MinePathMaterialProbe.Stock stock() { return stock; }

      @Override public DestroyBlockTask newBreakChild(BlockPos pos, BooleanSupplier stopAfterPathFailure) {
         target = pos;
         targets.add(pos);
         childRunning = true;
         EndlessBreak child = new EndlessBreak(pos, this);
         this.child = child;
         pathFailure = () -> child.failed = stopAfterPathFailure.getAsBoolean();
         return child;
      }

      @Override public BreakSight breakSight() {
         return target == null || onTheWay ? BreakSight.nothing(paused) : new BreakSight(paused, target, 0, 10.0);
      }
   }

   /** Arrives straight below the target on its first tick, unless there is no way or no end. */
   private static final class Walk extends MineApproachTask {
      private final Site game;
      private final BlockPos to;
      private final int range;

      Walk(Site game, BlockPos to, int range) {
         super(to, range);
         this.game = game;
         this.to = to;
         this.range = range;
      }

      @Override protected void onStart() {}
      @Override protected void onStop(Task next) {}
      @Override public boolean isFinished() { return false; }
      @Override boolean noWayOn() { return game.live.walkBlocked; }
      @Override protected Task onTick() {
         if (!game.live.walkBlocked && !game.live.walkEndless) game.controller.mob.feet = to.below(range);
         return null;
      }
   }

   /** A break that shows the same crack stage for ever. */
   private static final class EndlessBreak extends DestroyBlockTask {
      private final BlockPos pos;
      private final Live live;
      private boolean failed;
      /** The builder has lost its work, as after a forced cancel. */
      private boolean cleared;

      EndlessBreak(BlockPos pos, Live live) {
         super(pos);
         this.pos = pos;
         this.live = live;
      }

      @Override protected void onStart() {}
      @Override protected Task onTick() { return null; }
      @Override protected void onStop(Task next) { live.childRunning = false; }
      @Override public boolean isFinished() { return cleared || !failed && live.game.world.getBlockState(pos).isAir(); }
      @Override public boolean pathFailed() { return failed; }
   }

   private static final class Controller extends PlayerEngineController {
      Mob mob;
      Scanner scanner;
      MineTargetSkipList skips;
      List<String> lines;
      /** What she is doing right now. */
      List<String> steps;
      private Controller() { super(null, null, null); }
      @Override public Mob getPlayer() { return mob; }
      @Override public ServerLevel getWorld() { return mob.world; }
      @Override public IBaritone getBaritone() { return null; }
      @Override public BlockScanner getBlockScanner() { return scanner; }
      @Override public MineTargetSkipList getMineTargetSkipList() { return skips; }
      @Override public void log(String message) {}
      @Override public void reportAgenticProgress(String message, boolean milestone) {}
      @Override public void reportAgenticProgress(Component message, boolean milestone) {
         (show(message).startsWith("message.playerengine.mine.step.") ? steps : lines).add(show(message));
      }
   }

   /** Returns the nearest known block that passes the task's own predicate. */
   private static final class Scanner extends BlockScanner {
      World world;
      private Scanner() { super(null); }
      @Override public boolean isUnreachable(BlockPos pos) { return false; }
      @Override public Optional<BlockPos> getNearestBlock(Vec3 from, Predicate<BlockPos> valid, Block... blocks) {
         List<Block> wanted = List.of(blocks);
         return List.copyOf(world.states.keySet()).stream()
               .filter(pos -> wanted.contains(world.states.get(pos).getBlock()) && valid.test(pos))
               .min(Comparator.comparingDouble(pos -> from.distanceToSqr(Vec3.atCenterOf(pos))));
      }
   }

   private static final class Mob extends Zombie {
      World world;
      BlockPos feet;
      UUID id;
      private Mob() { super(null); }
      @Override public ServerLevel level() { return world; }
      @Override public UUID getUUID() { return id; }
      @Override public Vec3 position() { return Vec3.atBottomCenterOf(feet); }
      @Override public BlockPos blockPosition() { return feet; }
   }

   private static final class World extends ServerLevel {
      Map<BlockPos, BlockState> states;
      Chunks chunks;
      long time;
      private World() { super(null, null, null, null, null, null, null, false, 0, null, false, null); }
      @Override public ServerChunkCache getChunkSource() { return chunks; }
      @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
      @Override public long getGameTime() { return time; }
      @Override public boolean isOutsideBuildHeight(int y) { return y < 0 || y >= 16; }
      @Override public int getSectionIndex(int y) { return 0; }
      @Override public BlockState getBlockState(BlockPos pos) {
         check(!chunks.missing, "blocking read of a missing chunk");
         return states.getOrDefault(pos, Blocks.AIR.defaultBlockState());
      }
   }

   private static final class Chunks extends ServerChunkCache implements ServerChunkManagerAccessor {
      Chunk chunk;
      boolean missing;
      private Chunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
      @Override public LevelChunk getChunkNow(int x, int z) { throw new AssertionError("Vanilla getChunkNow"); }
      @Override public LevelChunk automatone$getChunkNow(int x, int z) { return missing ? null : chunk; }
   }

   private static final class Chunk extends LevelChunk {
      LevelChunkSection[] sections;
      private Chunk() { super(null, (ChunkPos)null); }
      @Override public boolean isEmpty() { return false; }
      @Override public ChunkPos getPos() { return new ChunkPos(0, 0); }
      @Override public LevelChunkSection[] getSections() { return sections; }
   }

   private static final class Section extends LevelChunkSection {
      World world;
      private Section() { super(null, null); }
      @Override public boolean hasOnlyAir() { return false; }
      @Override public BlockState getBlockState(int x, int y, int z) { return world.getBlockState(new BlockPos(x, y, z)); }
   }
}
