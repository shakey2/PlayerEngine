package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.util.helpers.WorldHelper;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/** A companion without a job stands in a Nether portal. An error in her tick would end the whole game. */
public final class PortalWithoutAJobGameTests implements FabricGameTest {
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void aPortalWithoutAJob(GameTestHelper helper) {
        var level = helper.getLevel();
        BlockPos portal = helper.absolutePos(new BlockPos(1, 2, 1));
        level.setBlock(portal, Blocks.NETHER_PORTAL.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        MineTestBody body = new MineTestBody(level);
        body.moveTo(portal.getX() + 0.5, portal.getY(), portal.getZ() + 0.5, 0.0F, 0.0F);
        body.start();
        level.getBlockState(portal).entityInside(level, portal, body); // as the game does when she stands in it
        helper.assertTrue(WorldHelper.isInNetherPortal(body.controller), "she isn't in the portal");
        helper.assertTrue(body.controller.getUserTaskChain().getCurrentTask() == null, "she has a job");
        body.controller.getTaskRunner().enable();
        body.controller.getTaskRunner().tick();
        helper.succeed();
    }
}
