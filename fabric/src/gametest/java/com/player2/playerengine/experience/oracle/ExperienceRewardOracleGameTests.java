package com.player2.playerengine.experience.oracle;

import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardRequest;
import com.player2.playerengine.automaton.api.experience.VanillaExperienceCapture;
import com.player2.playerengine.mixins.MixinAbstractFurnaceBlockEntity;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DropExperienceBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Fabric-only source-line oracle for the common ExperienceOrb capture seam.
 * The test block is deliberately unregistered: native block behavior must not
 * require a PlayerEngine block or item registration.
 */
public final class ExperienceRewardOracleGameTests implements FabricGameTest {
    private static final String ORACLE_NAMESPACE = "playerengine_enchanting_oracle";
    private static final int CUSTOM_XP = 5;
    private static final int RECIPE_COUNT = 2;
    private static final int RECIPE_XP = 2;
    private static final Block CUSTOM_XP_BLOCK = Registry.register(
            BuiltInRegistries.BLOCK,
            ResourceLocation.fromNamespaceAndPath(ORACLE_NAMESPACE, "custom_xp_block"),
            new DropExperienceBlock(
                    ConstantInt.of(CUSTOM_XP), BlockBehaviour.Properties.of().strength(1.0F)));

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 200, required = true)
    public static void realAwardIsCancelledBeforeMerge(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        Vec3 center = center(helper, new BlockPos(3, 1, 3));
        clearOrbs(helper);

        List<ExperienceOrb> existing = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            ExperienceOrb orb = new ExperienceOrb(level, center.x(), center.y(), center.z(), CUSTOM_XP);
            level.addFreshEntity(orb);
            existing.add(orb);
        }

        try (VanillaExperienceCapture.Scope capture = open(level, center)) {
            ExperienceOrb.award(level, center, CUSTOM_XP);
            if (!capture.opened() || capture.capturedAmount() != CUSTOM_XP) {
                throw new GameTestAssertException("native award was not captured at the exact center");
            }
        }

        for (ExperienceOrb orb : existing) {
            if (orb.isRemoved() || orb.getValue() != CUSTOM_XP) {
                throw new GameTestAssertException("pre-existing mergeable orb was changed by captured award");
            }
            CompoundTag saved = orb.saveWithoutId(new CompoundTag());
            if (saved.getInt("Count") != 1) {
                throw new GameTestAssertException("captured award merged into a pre-existing orb");
            }
        }
        if (!orbsAt(level, center).containsAll(existing) || orbsAt(level, center).size() != existing.size()) {
            throw new GameTestAssertException("captured award created or removed an orb at the merge center");
        }
        helper.succeed();
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 200, required = true)
    public static void positiveAndZeroAwardsFollowNativeCapture(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        Vec3 center = center(helper, new BlockPos(3, 1, 3));
        clearOrbs(helper);

        try (VanillaExperienceCapture.Scope capture = open(level, center)) {
            ExperienceOrb.award(level, center, CUSTOM_XP);
            ExperienceOrb.award(level, center, 0);
            if (capture.capturedAmount() != CUSTOM_XP) {
                throw new GameTestAssertException("positive capture amount changed by a zero award");
            }
        }
        if (!orbsAt(level, center).isEmpty()) {
            throw new GameTestAssertException("captured positive/zero awards leaked an orb");
        }
        helper.succeed();
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 200, required = true)
    public static void unregisteredCustomXpBlockUsesNativeDrop(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pos = helper.absolutePos(new BlockPos(3, 1, 3));
        Vec3 center = Vec3.atCenterOf(pos);
        BlockState state = CUSTOM_XP_BLOCK.defaultBlockState();
        clearOrbs(helper);

        try (VanillaExperienceCapture.Scope capture = open(level, center)) {
            state.spawnAfterBreak(level, pos, ItemStack.EMPTY, true);
            if (!capture.opened() || capture.capturedAmount() != CUSTOM_XP) {
                throw new GameTestAssertException("unregistered standard XP block did not use native XP drop");
            }
        }
        if (!orbsAt(level, center).isEmpty()) {
            throw new GameTestAssertException("custom block XP was emitted despite capture cancellation");
        }
        helper.succeed();
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 200, required = true)
    public static void furnaceFamilyUsesNativeFullLedgerOnce(GameTestHelper helper) {
        clearOrbs(helper);
        assertNativeLedger(helper, new BlockPos(2, 1, 2), Blocks.FURNACE,
                ResourceLocation.fromNamespaceAndPath(ORACLE_NAMESPACE, "integer_smelting"));
        assertNativeLedger(helper, new BlockPos(4, 1, 2), Blocks.BLAST_FURNACE,
                ResourceLocation.fromNamespaceAndPath(ORACLE_NAMESPACE, "integer_blasting"));
        assertNativeLedger(helper, new BlockPos(6, 1, 2), Blocks.SMOKER,
                ResourceLocation.fromNamespaceAndPath(ORACLE_NAMESPACE, "integer_smoking"));
        if (!orbsAt(helper.getLevel(), center(helper, new BlockPos(2, 1, 2))).isEmpty()
                || !orbsAt(helper.getLevel(), center(helper, new BlockPos(4, 1, 2))).isEmpty()
                || !orbsAt(helper.getLevel(), center(helper, new BlockPos(6, 1, 2))).isEmpty()) {
            throw new GameTestAssertException("captured furnace-family XP leaked a world orb");
        }
        helper.succeed();
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 200, required = true)
    public static void missingRecipeStillClearsAfterNormalHelperReturn(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pos = helper.absolutePos(new BlockPos(2, 1, 2));
        level.setBlockAndUpdate(pos, Blocks.FURNACE.defaultBlockState());
        AbstractFurnaceBlockEntity furnace = furnaceAt(level, pos);
        MixinAbstractFurnaceBlockEntity bridge = (MixinAbstractFurnaceBlockEntity) furnace;
        bridge.playerEngine$getRecipesUsed().put(
                ResourceLocation.fromNamespaceAndPath(ORACLE_NAMESPACE, "missing_recipe"), 1);

        long captured = invokeAndClear(level, furnace, pos);
        if (captured != 0L) {
            throw new GameTestAssertException("missing recipe produced XP");
        }
        if (!bridge.playerEngine$getRecipesUsed().isEmpty()) {
            throw new GameTestAssertException("missing recipe ledger entry survived normal helper return");
        }
        helper.succeed();
    }

    private static void assertNativeLedger(
            GameTestHelper helper, BlockPos relativePos, Block machine, ResourceLocation recipeId) {
        ServerLevel level = helper.getLevel();
        BlockPos pos = helper.absolutePos(relativePos);
        level.setBlockAndUpdate(pos, machine.defaultBlockState());
        AbstractFurnaceBlockEntity furnace = furnaceAt(level, pos);
        MixinAbstractFurnaceBlockEntity bridge = (MixinAbstractFurnaceBlockEntity) furnace;
        bridge.playerEngine$getRecipesUsed().put(recipeId, RECIPE_COUNT);

        long first = invokeAndClear(level, furnace, pos);
        long expected = (long) RECIPE_COUNT * RECIPE_XP;
        if (first != expected) {
            throw new GameTestAssertException(
                    "native furnace-family ledger produced " + first + " XP instead of " + expected);
        }
        if (!bridge.playerEngine$getRecipesUsed().isEmpty()) {
            throw new GameTestAssertException("full furnace-family recipe ledger was not cleared");
        }
        if (invokeAndClear(level, furnace, pos) != 0L) {
            throw new GameTestAssertException("second native furnace-family withdrawal paid twice");
        }
    }

    private static long invokeAndClear(
            ServerLevel level, AbstractFurnaceBlockEntity furnace, BlockPos pos) {
        Vec3 center = Vec3.atCenterOf(pos);
        VanillaExperienceCapture.Scope capture = VanillaExperienceCapture.open(
                level, center, CompanionExperienceRewardRequest.Source.FURNACE_EXTRACTION);
        try (capture) {
            furnace.getRecipesToAwardAndPopExperience(level, center);
        }
        ((MixinAbstractFurnaceBlockEntity) furnace).playerEngine$getRecipesUsed().clear();
        return capture.capturedAmount();
    }

    private static AbstractFurnaceBlockEntity furnaceAt(ServerLevel level, BlockPos pos) {
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (blockEntity instanceof AbstractFurnaceBlockEntity furnace) {
            return furnace;
        }
        throw new GameTestAssertException("expected furnace-family block entity");
    }

    private static VanillaExperienceCapture.Scope open(ServerLevel level, Vec3 center) {
        return VanillaExperienceCapture.open(
                level, center, CompanionExperienceRewardRequest.Source.MINING);
    }

    private static Vec3 center(GameTestHelper helper, BlockPos relative) {
        return Vec3.atCenterOf(helper.absolutePos(relative));
    }

    private static void clearOrbs(GameTestHelper helper) {
        helper.killAllEntitiesOfClass(ExperienceOrb.class);
    }

    private static List<ExperienceOrb> orbsAt(ServerLevel level, Vec3 center) {
        AABB bounds = new AABB(
                center.x() - 1.0D, center.y() - 1.0D, center.z() - 1.0D,
                center.x() + 1.0D, center.y() + 1.0D, center.z() + 1.0D);
        return level.getEntitiesOfClass(ExperienceOrb.class, bounds, Entity::isAlive);
    }
}
