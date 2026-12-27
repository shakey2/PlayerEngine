package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.tasks.agentic.MineRouteGameTests.Site;
import com.player2.playerengine.tasks.movement.PickupDroppedItemTask;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

/** Which item {@code mine_block} takes for the drop of the block it just broke. */
public final class MineCollectGameTests implements FabricGameTest {
    private static final List<ItemEntity> ITEMS = new ArrayList<>();

    /** The block was mined ten blocks away from where she is now, and its drop came down the water with her. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void aDropThatDriftedToHer(GameTestHelper helper) throws Exception {
        found(helper, 8.0, MineRouteGameTests.START.offset(10, 0, 0), site -> drop(site, MineRouteGameTests.START.offset(1, 0, 0), 0));
        helper.succeed();
    }

    /** A mine of radius 4: a fight ended between five and six blocks from the block, and the drop still lies there. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void aDropAtTheBlockAfterAFight(GameTestHelper helper) throws Exception {
        found(helper, 4.0, MineRouteGameTests.ORE, site -> drop(site, MineRouteGameTests.ORE, 0));
        helper.succeed();
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void anOldPileIsNotTheDrop(GameTestHelper helper) throws Exception {
        found(helper, 8.0, MineRouteGameTests.ORE, site -> {
            drop(site, MineRouteGameTests.START.offset(1, 0, 0), 1_000); // Nearer to her than the drop is to anything.
            return drop(site, MineRouteGameTests.ORE.offset(0, 0, 2), 0);
        });
        // The only one there is still taken: a drop can be older than the count, after a fight.
        found(helper, 8.0, MineRouteGameTests.ORE, site -> drop(site, MineRouteGameTests.START.offset(1, 0, 0), 1_000));
        helper.succeed();
    }

    /** No slot is empty, and nothing in them may be thrown away: the job ends, and says why. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void aFullInventoryEndsTheJob(GameTestHelper helper) throws Exception {
        // Throwing away iron to pick up iron helps nobody.
        for (ItemStack last : List.of(new ItemStack(Items.TOTEM_OF_UNDYING), new ItemStack(Items.RAW_IRON, 64))) {
            var outcome = withInventory(helper, last);
            if (outcome == null || outcome.kind() != MineBlockTask.OutcomeKind.PARTIAL_INVENTORY_FULL || outcome.mined() != 3
                    || outcome.lostDrops() != 0) {
                throw new AssertionError("the job goes on without room, " + last + ": " + outcome);
            }
        }
        // There is room: in an empty slot, on a stack of the same item, or in place of something that may go.
        for (ItemStack room : List.of(ItemStack.EMPTY, new ItemStack(Items.RAW_IRON, 63), new ItemStack(Items.COBBLESTONE, 64))) {
            var outcome = withInventory(helper, room);
            if (outcome != null) throw new AssertionError("ended with room for the drop: " + room + " " + outcome);
        }
        helper.succeed();
    }

    /** All slots but the last hold what she must not throw away. */
    private static MineBlockTask.Outcome withInventory(GameTestHelper helper, ItemStack last) throws Exception {
        try (Site site = new Site(helper)) {
            var main = site.body.getLivingInventory().main;
            for (int i = 0; i < main.size(); i++) main.set(i, new ItemStack(Items.TOTEM_OF_UNDYING));
            main.set(main.size() - 1, last);
            drop(site, MineRouteGameTests.ORE, 0);
            MineBlockTask task = collecting(site, 8.0, MineRouteGameTests.ORE);
            clear();
            if (task.outcome() == null && field("pickupTarget").get(task) == null) throw new AssertionError("the test has no drop");
            return task.outcome();
        }
    }

    private static void clear() {
        ITEMS.forEach(ItemEntity::discard);
        ITEMS.clear();
    }

    /** A mine of three blocks so far, after its first look at the drops. */
    private static MineBlockTask collecting(Site site, double radius, BlockPos block) throws Exception {
        MineBlockTask task = new MineBlockTask(new MineBlockParams("minecraft:iron_ore", 4, radius, 120.0, 8, 6), null, null);
        task.controller = site.controller();
        field("minedTotal").set(task, 3);
        field("activePos").set(task, site.at(block));
        field("activeBlockId").set(task, "minecraft:iron_ore");
        var collect = MineBlockTask.class.getDeclaredMethod("collect");
        collect.setAccessible(true);
        collect.invoke(task);
        return task;
    }

    private static void found(GameTestHelper helper, double radius, BlockPos block, Function<Site, ItemEntity> drops) throws Exception {
        try (Site site = new Site(helper)) {
            ItemEntity expected = drops.apply(site);
            MineBlockTask task = collecting(site, radius, block);
            Object target = field("pickupTarget").get(task);
            var closest = PickupDroppedItemTask.class.getDeclaredMethod("getClosestTo", PlayerEngineController.class, Vec3.class);
            closest.setAccessible(true);
            var goal = (Optional<?>) closest.invoke(field("pickupChild").get(task), site.controller(), site.body.position());
            clear();
            if (goal.orElse(null) != expected) throw new AssertionError("runs to " + goal + ", the drop is " + expected);
            if (target != expected) throw new AssertionError("took " + target + ", the drop is " + expected);
        }
    }

    private static ItemEntity drop(Site site, BlockPos at, int age) {
        ServerLevel level = (ServerLevel) site.body.level();
        Vec3 place = Vec3.atBottomCenterOf(site.at(at));
        ItemEntity item = new ItemEntity(level, place.x, place.y, place.z, new ItemStack(Items.RAW_IRON), 0.0, 0.0, 0.0);
        CompoundTag tag = item.saveWithoutId(new CompoundTag());
        tag.putShort("Age", (short) age);
        item.load(tag);
        level.addFreshEntity(item);
        ITEMS.add(item);
        return item;
    }

    private static Field field(String name) throws Exception {
        Field field = MineBlockTask.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
