package com.player2.playerengine.automaton.api.entity;

import net.minecraft.core.Direction;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;

public final class LivingEntityPlacementContextSelfTest {
    private LivingEntityPlacementContextSelfTest() {
    }

    public static void runAll() {
        ArmorStand outer = new ArmorStand(EntityType.ARMOR_STAND, null);
        outer.setYRot(35.0F);
        outer.setXRot(-20.0F);
        ArmorStand inner = new ArmorStand(EntityType.ARMOR_STAND, null);
        inner.setYRot(-120.0F);
        inner.setXRot(55.0F);

        check(LivingEntityPlacementContext.peek() == null, "placement context leaked into self-test");
        Direction[] directions = LivingEntityPlacementContext.withEntity(outer, () -> {
            check(LivingEntityPlacementContext.peek() == outer, "outer placement entity was not scoped");
            Direction[] ordered = Direction.orderedByNearest(LivingEntityPlacementContext.peek());
            check(ordered.length == Direction.values().length, "ordered direction set was incomplete");

            boolean failedAsExpected = false;
            try {
                LivingEntityPlacementContext.withEntity(inner, () -> {
                    check(LivingEntityPlacementContext.peek() == inner, "nested placement entity was not scoped");
                    throw new ExpectedFailure();
                });
            } catch (ExpectedFailure expected) {
                failedAsExpected = true;
            }
            check(failedAsExpected, "nested failure did not propagate");
            check(LivingEntityPlacementContext.peek() == outer, "nested failure did not restore outer placement entity");
            return ordered;
        });

        check(directions.length == Direction.values().length, "scoped direction evaluation failed");
        check(LivingEntityPlacementContext.peek() == null, "placement context was not cleared");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class ExpectedFailure extends RuntimeException {
    }
}
