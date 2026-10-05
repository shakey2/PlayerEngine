package com.player2.playerengine.experience.oracle;

import com.player2.playerengine.automaton.api.entity.LivingEntityPlacementContext;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardRequest;
import com.player2.playerengine.automaton.api.experience.VanillaExperienceCapture;
import com.player2.playerengine.automaton.api.utils.IBucketAccessor;
import com.player2.playerengine.mixins.MixinAbstractFurnaceBlockEntity;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.Direction;
import net.minecraftforge.event.ForgeEventFactory;
import net.minecraftforge.event.entity.player.PlayerDestroyItemEvent;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.FluidUtil;

/** Forge-only executable oracle for its native getExpDrop path and furnace recipe ledger. */
@Mod(ForgeExperienceRewardGameTests.MOD_ID)
@GameTestHolder(ForgeExperienceRewardGameTests.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ForgeExperienceRewardGameTests {
    static final String MOD_ID = "playerengine_experience_oracle";
    private static final int POSITIVE_XP = 7;
    private static final int RECIPE_COUNT = 2;
    private static final int RECIPE_XP = 2;
    private static final AtomicInteger SUPPLIER_BUCKET_LOOKUPS = new AtomicInteger();
    private static final AtomicInteger PLAYER_DESTROY_ITEM_EVENTS = new AtomicInteger();
    private static final AtomicInteger NULL_DESTROY_ITEM_EVENTS = new AtomicInteger();
    private static volatile boolean rejectNullDestroyItemEvent;
    private static final DeferredRegister<Block> BLOCKS =
            DeferredRegister.create(ForgeRegistries.BLOCKS, MOD_ID);
    private static final DeferredRegister<Item> ITEMS =
            DeferredRegister.create(ForgeRegistries.ITEMS, MOD_ID);
    private static final RegistryObject<BucketItem> SUPPLIER_BUCKET = ITEMS.register(
            "supplier_bucket", () -> new BucketItem(() -> {
                SUPPLIER_BUCKET_LOOKUPS.incrementAndGet();
                return Fluids.WATER;
            }, new Item.Properties()));
    private static final RegistryObject<OracleXpBlock> POSITIVE_BLOCK = BLOCKS.register(
            "positive_xp_block", () -> new OracleXpBlock(POSITIVE_XP));
    private static final RegistryObject<OracleXpBlock> ZERO_BLOCK = BLOCKS.register(
            "zero_xp_block", () -> new OracleXpBlock(0));

    public ForgeExperienceRewardGameTests() {
        BLOCKS.register(FMLJavaModLoadingContext.get().getModEventBus());
        ITEMS.register(FMLJavaModLoadingContext.get().getModEventBus());
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener(
                ForgeExperienceRewardGameTests::onPlayerDestroyItem);
    }

    private static void onPlayerDestroyItem(PlayerDestroyItemEvent event) {
        if (!event.getOriginal().is(Items.DIRT)) {
            return;
        }
        if (event.getEntity() == null) {
            NULL_DESTROY_ITEM_EVENTS.incrementAndGet();
            if (rejectNullDestroyItemEvent) {
                throw new NullPointerException("test observer requires a player");
            }
        } else {
            PLAYER_DESTROY_ITEM_EVENTS.incrementAndGet();
        }
    }

    @GameTest(template = "empty", timeoutTicks = 100)
    public static void nonPlayerPlacementSkipsPlayerOnlyDestroyEvent(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos support = helper.absolutePos(new BlockPos(2, 1, 2));
        level.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(support.above(), Blocks.AIR.defaultBlockState());
        LivingEntity placer = EntityType.PIG.create(level);
        if (placer == null) {
            throw new GameTestAssertException("could not create placement entity");
        }
        ItemStack stack = new ItemStack(Items.DIRT);
        BlockHitResult hit = new BlockHitResult(
                Vec3.atCenterOf(support).add(0, 0.5, 0), Direction.UP, support, false);
        UseOnContext context = new UseOnContext(level, null, InteractionHand.MAIN_HAND, stack, hit);
        int playerEventsBefore = PLAYER_DESTROY_ITEM_EVENTS.get();
        int nullEventsBefore = NULL_DESTROY_ITEM_EVENTS.get();
        InteractionResult result;
        rejectNullDestroyItemEvent = true;
        try {
            result = LivingEntityPlacementContext.withEntity(placer, () -> stack.useOn(context));
        } finally {
            rejectNullDestroyItemEvent = false;
        }
        if (!result.consumesAction() || !stack.isEmpty()
                || !level.getBlockState(support.above()).is(Blocks.DIRT)) {
            throw new GameTestAssertException("one-item NPC placement did not complete: result=" + result
                    + ", count=" + stack.getCount() + ", block=" + level.getBlockState(support.above()));
        }
        assertEquals(playerEventsBefore, PLAYER_DESTROY_ITEM_EVENTS.get(),
                "NPC placement dispatched a player destroy-item event");
        assertEquals(nullEventsBefore, NULL_DESTROY_ITEM_EVENTS.get(),
                "NPC placement dispatched a null-player destroy-item event");
        if (level.captureBlockSnapshots || !level.capturedBlockSnapshots.isEmpty()) {
            throw new GameTestAssertException("placement snapshot capture was not cleaned up");
        }
        assertEquals(playerEventsBefore + 1,
                LivingEntityPlacementContext.withEntity(placer, () -> {
                    ForgeEventFactory.onPlayerDestroyItem(helper.makeMockPlayer(),
                            new ItemStack(Items.DIRT), InteractionHand.MAIN_HAND);
                    return PLAYER_DESTROY_ITEM_EVENTS.get();
                }), "real-player destroy-item event was suppressed");
        ForgeEventFactory.onPlayerDestroyItem(null, new ItemStack(Items.DIRT), InteractionHand.MAIN_HAND);
        assertEquals(nullEventsBefore + 1, NULL_DESTROY_ITEM_EVENTS.get(),
                "null-player event outside NPC placement scope was suppressed");
        helper.succeed();
    }
    @GameTest(template = "empty", timeoutTicks = 200)
    public static void bucketFluidAccessorPreservesForgeSupplierBuckets(GameTestHelper helper) {
        assertEquals(0, SUPPLIER_BUCKET_LOOKUPS.get(),
                "supplier-backed bucket resolved its fluid during construction or registration");

        BucketItem supplierBucket = SUPPLIER_BUCKET.get();
        assertSame(Fluids.WATER, supplierBucket.getFluid(),
                "native BucketItem.getFluid did not resolve the supplied fluid");
        assertSame(Fluids.WATER, ((IBucketAccessor) supplierBucket).getFluid(),
                "bucket accessor did not preserve the native supplier-backed getFluid");
        assertEquals(2, SUPPLIER_BUCKET_LOOKUPS.get(),
                "native and accessor calls did not resolve the deferred supplier");

        FluidStack contained = FluidUtil.getFluidContained(new ItemStack(supplierBucket)).orElse(null);
        if (contained == null || contained.getFluid() != Fluids.WATER || contained.getAmount() != 1000) {
            throw new GameTestAssertException("FluidUtil did not expose the registered supplier bucket's water");
        }

        assertVanillaBucket(Items.BUCKET, Fluids.EMPTY, null);
        assertVanillaBucket(Items.WATER_BUCKET, Fluids.WATER, Fluids.WATER);
        assertVanillaBucket(Items.LAVA_BUCKET, Fluids.LAVA, Fluids.LAVA);
        helper.succeed();
    }

    @GameTest(template = "empty", timeoutTicks = 200)
    public static void positiveForgeExpDropIsCaptured(GameTestHelper helper) {
        OracleXpBlock block = POSITIVE_BLOCK.get();
        block.resetSpawnAfterBreakCalls();
        long captured = dropUnderCapture(helper, block, new BlockPos(2, 1, 2));
        assertEquals(POSITIVE_XP, captured, "positive Forge getExpDrop XP was not captured");
        assertEquals(1, block.spawnAfterBreakCalls(),
                "positive Forge path skipped native spawn-after-break");
        assertNoOrbs(helper);
        helper.succeed();
    }

    @GameTest(template = "empty", timeoutTicks = 200)
    public static void zeroForgeExpDropIsQuiet(GameTestHelper helper) {
        OracleXpBlock block = ZERO_BLOCK.get();
        block.resetSpawnAfterBreakCalls();
        long captured = dropUnderCapture(helper, block, new BlockPos(2, 1, 2));
        assertEquals(0, captured, "zero Forge getExpDrop produced a capture");
        assertEquals(1, block.spawnAfterBreakCalls(),
                "zero Forge path skipped native spawn-after-break");
        assertNoOrbs(helper);
        helper.succeed();
    }

    @GameTest(template = "empty", timeoutTicks = 200)
    public static void furnaceFamilyUsesNativeFullLedgerOnce(GameTestHelper helper) {
        assertNativeLedger(helper, new BlockPos(2, 1, 2), Blocks.FURNACE,
                new ResourceLocation(MOD_ID, "integer_smelting"));
        assertNativeLedger(helper, new BlockPos(4, 1, 2), Blocks.BLAST_FURNACE,
                new ResourceLocation(MOD_ID, "integer_blasting"));
        assertNativeLedger(helper, new BlockPos(6, 1, 2), Blocks.SMOKER,
                new ResourceLocation(MOD_ID, "integer_smoking"));
        assertNoOrbs(helper);
        helper.succeed();
    }

    @GameTest(template = "empty", timeoutTicks = 200)
    public static void missingRecipeStillClearsAfterNormalHelperReturn(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pos = helper.absolutePos(new BlockPos(2, 1, 2));
        level.setBlockAndUpdate(pos, Blocks.FURNACE.defaultBlockState());
        AbstractFurnaceBlockEntity furnace = furnaceAt(level, pos);
        MixinAbstractFurnaceBlockEntity bridge = (MixinAbstractFurnaceBlockEntity) furnace;
        bridge.playerEngine$getRecipesUsed().put(new ResourceLocation(MOD_ID, "missing_recipe"), 1);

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
            // Forge 1.20.1's companion path reaches getExpDrop through spawnAfterBreak;
            // unlike NeoForge 1.21.1, there is no final mutable BlockDropsEvent here.
            state.spawnAfterBreak(level, pos, ItemStack.EMPTY, true);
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
        assertEquals(0, invokeAndClear(level, furnace, pos),
                "second native furnace-family withdrawal paid twice");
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

    private static void assertSame(Fluid expected, Fluid actual, String message) {
        if (expected != actual) {
            throw new GameTestAssertException(message);
        }
    }

    private static void assertVanillaBucket(Item item, Fluid expected, Fluid expectedContained) {
        if (!(item instanceof BucketItem bucket)) {
            throw new GameTestAssertException("vanilla bucket item is not a BucketItem");
        }
        assertSame(expected, bucket.getFluid(), "vanilla BucketItem.getFluid returned the wrong fluid");
        assertSame(expected, ((IBucketAccessor) bucket).getFluid(),
                "vanilla bucket accessor returned the wrong fluid");
        FluidStack contained = FluidUtil.getFluidContained(new ItemStack(bucket)).orElse(null);
        if (expectedContained == null) {
            if (contained != null) {
                throw new GameTestAssertException("empty vanilla bucket unexpectedly exposed contained fluid");
            }
        } else if (contained == null || contained.getFluid() != expectedContained || contained.getAmount() != 1000) {
            throw new GameTestAssertException("vanilla filled bucket exposed the wrong contained fluid");
        }
    }

    private static final class OracleXpBlock extends Block {
        private final int experience;
        private final AtomicInteger spawnAfterBreakCalls = new AtomicInteger();

        private OracleXpBlock(int experience) {
            super(BlockBehaviour.Properties.of().strength(1.0F));
            this.experience = experience;
        }

        @Override
        public int getExpDrop(
                BlockState state,
                LevelReader level,
                RandomSource randomSource,
                BlockPos pos,
                int fortuneLevel,
                int silkTouchLevel) {
            return experience;
        }

        @Override
        public void spawnAfterBreak(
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
