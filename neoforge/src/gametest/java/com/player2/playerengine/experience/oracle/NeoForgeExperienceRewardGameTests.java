package com.player2.playerengine.experience.oracle;

import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardRequest;
import com.player2.playerengine.automaton.api.experience.VanillaExperienceCapture;
import com.player2.playerengine.mixins.MixinAbstractFurnaceBlockEntity;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterGameTestsEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredRegister;
import org.jetbrains.annotations.Nullable;

/** NeoForge-only executable oracle for the final block-XP event and native furnace ledger. */
@Mod(NeoForgeExperienceRewardGameTests.MOD_ID)
@PrefixGameTestTemplate(false)
public final class NeoForgeExperienceRewardGameTests {
    static final String MOD_ID = "playerengine_experience_oracle";
    private static final int BASE_XP = 3;
    private static final int MUTATED_XP = 7;
    private static final int RECIPE_COUNT = 2;
    private static final int RECIPE_XP = 2;

    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MOD_ID);
    private static final DeferredBlock<OracleXpBlock> MUTATED_BLOCK = BLOCKS.registerBlock(
            "mutated_xp_block", properties -> new OracleXpBlock(properties, EventMode.MUTATE));
    private static final DeferredBlock<OracleXpBlock> ZEROED_BLOCK = BLOCKS.registerBlock(
            "zeroed_xp_block", properties -> new OracleXpBlock(properties, EventMode.ZERO));
    private static final DeferredBlock<OracleXpBlock> CANCELLED_BLOCK = BLOCKS.registerBlock(
            "cancelled_xp_block", properties -> new OracleXpBlock(properties, EventMode.CANCEL));

    public NeoForgeExperienceRewardGameTests(IEventBus modEventBus, ModContainer ignored) {
        BLOCKS.register(modEventBus);
        modEventBus.addListener(NeoForgeExperienceRewardGameTests::registerGameTests);
        NeoForge.EVENT_BUS.addListener(NeoForgeExperienceRewardGameTests::onBlockDrops);
    }

    private static void registerGameTests(RegisterGameTestsEvent event) {
        event.register(NeoForgeExperienceRewardGameTests.class);
    }

    private static void onBlockDrops(BlockDropsEvent event) {
        if (!(event.getState().getBlock() instanceof OracleXpBlock block)) {
            return;
        }
        switch (block.mode) {
            case MUTATE -> event.setDroppedExperience(MUTATED_XP);
            case ZERO -> event.setDroppedExperience(0);
            case CANCEL -> event.setCanceled(true);
        }
    }

    @GameTest(templateNamespace = MOD_ID, template = "empty", timeoutTicks = 200)
    public static void blockDropsEventMutationIsCaptured(GameTestHelper helper) {
        OracleXpBlock block = MUTATED_BLOCK.get();
        block.resetSpawnAfterBreakCalls();
        long captured = dropUnderCapture(helper, block, new BlockPos(2, 1, 2));
        assertEquals(MUTATED_XP, captured, "mutated final XP was not captured");
        assertEquals(1, block.spawnAfterBreakCalls(), "mutated event skipped native spawn-after-break");
        assertNoOrbs(helper);
        helper.succeed();
    }

    @GameTest(templateNamespace = MOD_ID, template = "empty", timeoutTicks = 200)
    public static void blockDropsEventZeroIsQuiet(GameTestHelper helper) {
        OracleXpBlock block = ZEROED_BLOCK.get();
        block.resetSpawnAfterBreakCalls();
        long captured = dropUnderCapture(helper, block, new BlockPos(2, 1, 2));
        assertEquals(0, captured, "zeroed final XP produced a capture");
        assertEquals(1, block.spawnAfterBreakCalls(), "zeroed event skipped native spawn-after-break");
        assertNoOrbs(helper);
        helper.succeed();
    }

    @GameTest(templateNamespace = MOD_ID, template = "empty", timeoutTicks = 200)
    public static void blockDropsEventCancellationStopsNativeAfterBreak(GameTestHelper helper) {
        OracleXpBlock block = CANCELLED_BLOCK.get();
        block.resetSpawnAfterBreakCalls();
        long captured = dropUnderCapture(helper, block, new BlockPos(2, 1, 2));
        assertEquals(0, captured, "cancelled block-drops event produced a capture");
        assertEquals(0, block.spawnAfterBreakCalls(), "cancelled event reached native spawn-after-break");
        assertNoOrbs(helper);
        helper.succeed();
    }

    @GameTest(templateNamespace = MOD_ID, template = "empty", timeoutTicks = 200)
    public static void furnaceFamilyUsesNativeFullLedgerOnce(GameTestHelper helper) {
        assertNativeLedger(helper, new BlockPos(2, 1, 2), Blocks.FURNACE,
                ResourceLocation.fromNamespaceAndPath(MOD_ID, "integer_smelting"));
        assertNativeLedger(helper, new BlockPos(4, 1, 2), Blocks.BLAST_FURNACE,
                ResourceLocation.fromNamespaceAndPath(MOD_ID, "integer_blasting"));
        assertNativeLedger(helper, new BlockPos(6, 1, 2), Blocks.SMOKER,
                ResourceLocation.fromNamespaceAndPath(MOD_ID, "integer_smoking"));
        assertNoOrbs(helper);
        helper.succeed();
    }

    @GameTest(templateNamespace = MOD_ID, template = "empty", timeoutTicks = 200)
    public static void missingRecipeStillClearsAfterNormalHelperReturn(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pos = helper.absolutePos(new BlockPos(2, 1, 2));
        level.setBlockAndUpdate(pos, Blocks.FURNACE.defaultBlockState());
        AbstractFurnaceBlockEntity furnace = furnaceAt(level, pos);
        MixinAbstractFurnaceBlockEntity bridge = (MixinAbstractFurnaceBlockEntity) furnace;
        bridge.playerEngine$getRecipesUsed().put(
                ResourceLocation.fromNamespaceAndPath(MOD_ID, "missing_recipe"), 1);

        long captured = invokeAndClear(level, furnace, pos);
        assertEquals(0, captured, "missing recipe produced XP");
        if (!bridge.playerEngine$getRecipesUsed().isEmpty()) {
            throw new GameTestAssertException("missing recipe ledger entry survived normal helper return");
        }
        helper.succeed();
    }

    private static long dropUnderCapture(GameTestHelper helper, OracleXpBlock block, BlockPos relativePos) {
        ServerLevel level = helper.getLevel();
        BlockPos pos = helper.absolutePos(relativePos);
        Vec3 center = Vec3.atCenterOf(pos);
        BlockState state = block.defaultBlockState();
        level.setBlockAndUpdate(pos, state);
        helper.killAllEntitiesOfClass(ExperienceOrb.class);
        try (VanillaExperienceCapture.Scope capture = VanillaExperienceCapture.open(
                level, center, CompanionExperienceRewardRequest.Source.MINING)) {
            Block.dropResources(state, level, pos, null, null, ItemStack.EMPTY);
            return capture.capturedAmount();
        }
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
        assertEquals((long) RECIPE_COUNT * RECIPE_XP, first,
                "native furnace-family ledger produced the wrong XP total");
        if (!bridge.playerEngine$getRecipesUsed().isEmpty()) {
            throw new GameTestAssertException("full furnace-family recipe ledger was not cleared");
        }
        long second = invokeAndClear(level, furnace, pos);
        assertEquals(0, second, "second native furnace-family withdrawal paid twice");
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

    private static void assertNoOrbs(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        AABB bounds = new AABB(helper.absolutePos(BlockPos.ZERO)).inflate(12.0D);
        List<ExperienceOrb> orbs = level.getEntitiesOfClass(ExperienceOrb.class, bounds, Entity::isAlive);
        if (!orbs.isEmpty()) {
            throw new GameTestAssertException("captured native XP leaked world orbs");
        }
    }

    private static void assertEquals(long expected, long actual, String message) {
        if (expected != actual) {
            throw new GameTestAssertException(message + " (expected " + expected + ", got " + actual + ")");
        }
    }

    private enum EventMode {
        MUTATE,
        ZERO,
        CANCEL
    }

    private static final class OracleXpBlock extends Block {
        private final EventMode mode;
        private final AtomicInteger spawnAfterBreakCalls = new AtomicInteger();

        private OracleXpBlock(BlockBehaviour.Properties properties, EventMode mode) {
            super(properties.strength(1.0F));
            this.mode = mode;
        }

        @Override
        public int getExpDrop(
                BlockState state,
                LevelAccessor level,
                BlockPos pos,
                @Nullable BlockEntity blockEntity,
                @Nullable Entity breaker,
                ItemStack tool) {
            return BASE_XP;
        }

        @Override
        protected void spawnAfterBreak(
                BlockState state, ServerLevel level, BlockPos pos, ItemStack stack, boolean dropExperience) {
            spawnAfterBreakCalls.incrementAndGet();
            super.spawnAfterBreak(state, level, pos, stack, dropExperience);
        }

        private int spawnAfterBreakCalls() {
            return spawnAfterBreakCalls.get();
        }

        private void resetSpawnAfterBreakCalls() {
            spawnAfterBreakCalls.set(0);
        }
    }
}
