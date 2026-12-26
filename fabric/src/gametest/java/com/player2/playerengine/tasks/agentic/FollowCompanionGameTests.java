package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.tasks.agentic.MineRouteGameTests.Site;
import com.player2.playerengine.tasks.movement.FollowPlayerTask;
import com.player2.playerengine.util.helpers.CompanionIds;
import com.player2.playerengine.util.time.TimerGame;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.level.block.Blocks;

/** Playtest 6 (owner, 2026-12-25): Kale chose "follow Ellie", stood still for two minutes and said he was coming. */
public final class FollowCompanionGameTests implements FabricGameTest {
    /** Two companions with one name in two rooms with an open passage: the id takes her to that one, on her feet. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void sheWalksToTheCompanionWithThatId(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            for (BlockPos melon : MineRouteGameTests.PASSAGE) site.set(melon, Blocks.AIR);
            site.set(MineRouteGameTests.ORE, Blocks.AIR);
            MineTestBody namesake = companion(helper, site, new BlockPos(1, 1, 6));
            MineTestBody leader = companion(helper, site, MineRouteGameTests.ORE);
            try {
                site.body.setSpeed(0.4F);
                String id = CompanionIds.idOf(leader.getUUID());
                site.controller().getCommandExecutor().executeWithPrefix("follow " + id);
                double before = site.body.distanceTo(leader);
                for (int tick = 0; tick < 1_000 && site.body.distanceTo(leader) > 2.5; tick++) {
                    TimerGame.incrementServerTick();
                    site.controller().getUserTaskChain().tick();
                    site.baritone().serverTick();
                    site.body.tick();
                    Thread.sleep(2); // the search has its own thread
                }
                String where = "from " + before + " to " + site.body.distanceTo(leader) + " blocks, at " + site.body.position()
                        + ", task " + site.controller().getUserTaskChain().getCurrentTask();
                if (!(site.controller().getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask follow)
                        || !leader.getUUID().equals(follow.followedCompanion())) throw new IllegalStateException("not her task: " + where);
                if (site.body.distanceTo(leader) > 2.5) throw new IllegalStateException("she doesn't get there: " + where);
            } finally {
                for (MineTestBody other : new MineTestBody[]{namesake, leader}) {
                    other.controller.unregisterFromGlobalRegistry();
                    other.discard();
                }
            }
        }
        helper.succeed();
    }

    /** The wall between the rooms is closed: she says so, as she does with a player, and goes on trying. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void sheSaysThatShesShutOff(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            for (BlockPos melon : MineRouteGameTests.PASSAGE) site.set(melon, Blocks.BEDROCK);
            site.set(MineRouteGameTests.ORE, Blocks.AIR);
            MineTestBody leader = companion(helper, site, MineRouteGameTests.ORE);
            try {
                site.controller().getCommandExecutor().executeWithPrefix("follow " + CompanionIds.idOf(leader.getUUID()));
                for (int tick = 0; tick < 3_000 && !saysNoRoute(site); tick++) {
                    TimerGame.incrementServerTick();
                    site.controller().getUserTaskChain().tick();
                    site.baritone().serverTick();
                }
                if (!saysNoRoute(site)) throw new IllegalStateException("she says nothing: " + site.body.said);
                if (!(site.controller().getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask)) throw new IllegalStateException("she gave up");
            } finally {
                leader.controller.unregisterFromGlobalRegistry();
                leader.discard();
            }
        }
        helper.succeed();
    }

    private static boolean saysNoRoute(Site site) {
        return site.body.said.stream().anyMatch(line -> line.getContents() instanceof TranslatableContents text
                && text.getKey().equals("message.playerengine.path.no_route"));
    }

    /** In the world, so that it can be found by its body. */
    private static MineTestBody companion(GameTestHelper helper, Site site, BlockPos inTheRoom) {
        MineTestBody body = new MineTestBody(helper.getLevel());
        BlockPos feet = site.at(inTheRoom);
        body.moveTo(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 0.0F, 0.0F);
        body.start();
        if (!helper.getLevel().addFreshEntity(body)) throw new IllegalStateException("no companion at " + inTheRoom);
        return body;
    }
}
