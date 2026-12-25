package com.player2.playerengine.player2api;

import com.player2.playerengine.automaton.Baritone;
import com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;

/** A saved plan writes its progress once a second. The dig it interrupts for that goes on where it was. */
public final class BaritoneHoldSelfTest {
    private static final BlockPos BLOCK = new BlockPos(2, 65, 0);

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try (AutonomyFixture game = new AutonomyFixture()) {
            game.world.solidCell = BLOCK;
            LivingEntityInteractionManager hands = new LivingEntityInteractionManager(game.body);
            game.body.hands = hands;
            Baritone baritone = (Baritone) game.body.baritone;
            var builder = baritone.getBuilderProcess();

            builder.clearArea(BLOCK, BLOCK);
            require(builder.isActive(), "the builder didn't take the block");
            AutonomyFixture.set(hands, "mining", true);
            AutonomyFixture.set(hands, "tickCounter", 100);
            AutonomyFixture.set(hands, "startMiningTime", 88);
            game.body.xxa = 1.0F;

            boolean[] saving = {true};
            baritone.holdWhile(() -> saving[0]);
            for (int tick = 0; tick < 40; tick++) {
                require(builder.isActive(), "the wait ended the dig");
                baritone.serverTick();
                AutonomyFixture.set(hands, "tickCounter", read(hands, "tickCounter") + 1);
                require(game.body.xxa == 0.0F, "the body went on walking");
            }
            int dug = read(hands, "tickCounter") - read(hands, "startMiningTime");
            require(dug == 11, "40 ticks of waiting changed the dig from 12 to " + dug + " ticks");
            AutonomyFixture.set(hands, "mining", false);
            saving[0] = false;
            baritone.serverTick();
            saving[0] = true;
            int before = read(hands, "startMiningTime");
            AutonomyFixture.set(hands, "mining", true);
            baritone.serverTick();
            require(read(hands, "startMiningTime") == before, "an ended wait came back");

            // What the wait did before: the builder forgets its work.
            builder.clearArea(BLOCK, BLOCK);
            baritone.getPathingBehavior().forceCancel();
            require(!builder.isActive(), "a cancel is still a cancel");
        }
        System.out.println("BaritoneHoldSelfTest passed");
    }

    private static int read(Object target, String name) throws Exception {
        var field = LivingEntityInteractionManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(target);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
