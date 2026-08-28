package com.player2.playerengine.enchanting.oracle;

import com.mojang.authlib.GameProfile;
import com.player2.playerengine.enchanting.EnchantingKernel;
import com.player2.playerengine.enchanting.EnchantingOffer;
import com.player2.playerengine.enchanting.EnchantingOfferRow;
import com.player2.playerengine.enchanting.EnchantingPlatform;
import com.player2.playerengine.enchanting.EnchantingPreparedResult;
import com.player2.playerengine.enchanting.EnchantingPlatformImpl;
import com.player2.playerengine.enchanting.EnchantingReloadGeneration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.EnchantmentMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

/**
 * Production-excluded Fabric oracle.  Every assertion uses a real
 * ServerLevel/EnchantmentMenu and a test-only Player actor; no surrogate is
 * reachable from common/main production sources.
 */
public final class EnchantingMenuOracleGameTests implements FabricGameTest {
    private static final int[] SEEDS = {0, 1, 0x12345678, -1};

    @GameTest(
            template = FabricGameTest.EMPTY_STRUCTURE,
            timeoutTicks = 200,
            required = true)
    public void realMenuMatchesKernel(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos relativeTable = new BlockPos(3, 1, 3);
        BlockPos table = helper.absolutePos(relativeTable);
        helper.setBlock(relativeTable, Blocks.ENCHANTING_TABLE);

        EnchantingPlatform platform = EnchantingPlatformImpl.INSTANCE;
        for (int shelfPower : new int[]{0, 1, 15}) {
            configureShelves(helper, relativeTable, shelfPower);
            for (int seed : SEEDS) {
                for (ItemStack input : List.of(new ItemStack(Items.DIAMOND_SWORD), new ItemStack(Items.BOOK))) {
                    EnchantingOffer offer = EnchantingKernel.preview(
                            platform,
                            level,
                            table,
                            0,
                            input,
                            seed,
                            UUID.randomUUID(),
                            UUID.randomUUID(),
                            1,
                            30,
                            List.of(input.copy(), new ItemStack(Items.LAPIS_LAZULI, 3)),
                            platform::isEnchantingFuel);
                    assertRows(helper, level, seed, input, table, offer);
                    assertLiveContextRejectsChangedTags(helper, level, platform, table, input, offer, shelfPower);
                }
            }
        }
        helper.succeed();
    }

    private static void assertLiveContextRejectsChangedTags(
            GameTestHelper helper,
            ServerLevel level,
            EnchantingPlatform platform,
            BlockPos table,
            ItemStack input,
            EnchantingOffer offer,
            int originalShelfPower) {
        if (originalShelfPower <= 0) {
            return; // Replacing zero shelves with zero shelves is not a context change.
        }
        int row = -1;
        for (int index = 1; index <= 3; index++) {
            if (offer.row(index).selectable()) {
                row = index;
                break;
            }
        }
        if (row < 0) return;
        // GameTest block mutators take template-relative positions; the live
        // table argument above is absolute only for the kernel call.
        BlockPos relative = new BlockPos(3, 1, 3);
        configureShelves(helper, relative, 0);
        boolean rejected = false;
        try {
            EnchantingKernel.recomputeForApply(
                    platform, level, offer, row, input.copyWithCount(1));
        } catch (RuntimeException expected) {
            rejected = true;
        }
        if (!rejected) {
            throw new GameTestAssertException("changed live shelf tags accepted a stale offer");
        }
        configureShelves(helper, relative, originalShelfPower);
    }

    private static void configureShelves(GameTestHelper helper, BlockPos table, int count) {
        int index = 0;
        for (BlockPos offset : net.minecraft.world.level.block.EnchantmentTableBlock.BOOKSHELF_OFFSETS) {
            helper.setBlock(table.offset(offset), index++ < count ? Blocks.BOOKSHELF : Blocks.AIR);
        }
    }

    @GameTest(
            template = FabricGameTest.EMPTY_STRUCTURE,
            timeoutTicks = 200,
            required = true)
    public void realReloadAdvancesAfterLiveCompletion(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        EnchantingReloadGeneration.onServerStarted(server);
        long before = EnchantingReloadGeneration.current(server);
        CompletableFuture<Void> reload = server.reloadResources(
                Set.copyOf(server.getPackRepository().getSelectedIds()));
        helper.startSequence()
                .thenWaitUntil(() -> {
                    if (!reload.isDone()) {
                        throw new GameTestAssertException("resource reload is not complete yet");
                    }
                    if (reload.isCompletedExceptionally()) {
                        throw new GameTestAssertException("resource reload failed");
                    }
                })
                .thenExecute(() -> {
                    if (EnchantingReloadGeneration.current(server) != before + 1L) {
                        throw new GameTestAssertException("reload generation did not advance after live swap");
                    }
                })
                .thenSucceed();
    }

    @GameTest(
            template = FabricGameTest.EMPTY_STRUCTURE,
            timeoutTicks = 200,
            required = true)
    public void exceptionalWrongAndStoppedReloadsDoNotAdvance(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        EnchantingReloadGeneration.onServerStarted(server);
        long before = EnchantingReloadGeneration.current(server);
        AtomicInteger invalidations = new AtomicInteger();
        EnchantingReloadGeneration.registerReloadInvalidator(ignored -> invalidations.incrementAndGet());
        EnchantingReloadGeneration.onReloadSucceeded(null);
        if (EnchantingReloadGeneration.current(server) != before || invalidations.get() != 0) {
            throw new GameTestAssertException("wrong-server reload advanced the active epoch");
        }
        CompletableFuture<Void> exceptional = new CompletableFuture<>();
        exceptional.completeExceptionally(new IllegalStateException("oracle fixture"));
        CompletableFuture<Void> decorated = EnchantingReloadGeneration.decorateReloadFutureForMixin(
                server, exceptional);
        helper.startSequence()
                .thenWaitUntil(() -> {
                    if (!decorated.isCompletedExceptionally()) {
                        throw new GameTestAssertException("exceptional decorated reload did not remain failed");
                    }
                })
                .thenExecute(() -> {
                    if (EnchantingReloadGeneration.current(server) != before
                            || invalidations.get() != 0) {
                        throw new GameTestAssertException("exceptional reload advanced the epoch");
                    }
                    EnchantingReloadGeneration.onServerStopped(server);
                    EnchantingReloadGeneration.onReloadSucceeded(server);
                    if (EnchantingReloadGeneration.current(server) != 0L) {
                        throw new GameTestAssertException("stopped server accepted a reload epoch");
                    }
                    EnchantingReloadGeneration.onServerStarted(server);
                })
                .thenSucceed();
    }

    private static void assertRows(
            GameTestHelper helper,
            ServerLevel level,
            int seed,
            ItemStack input,
            BlockPos table,
            EnchantingOffer offer) {
        OraclePlayer oracle = new OraclePlayer(level, table.above(), seed);
        EnchantmentMenu menu = new EnchantmentMenu(
                0,
                oracle.getInventory(),
                ContainerLevelAccess.create(level, table));
        menu.getSlot(0).set(input.copy());
        menu.getSlot(1).set(new ItemStack(Items.LAPIS_LAZULI, 3));
        Registry<Enchantment> registry = level.registryAccess().registryOrThrow(Registries.ENCHANTMENT);
        for (int row = 0; row < 3; row++) {
            EnchantingOfferRow expected = offer.rows().get(row);
            if (menu.costs[row] != expected.displayedMinimum()) {
                throw new GameTestAssertException("cost mismatch at row " + (row + 1));
            }
            if (menu.enchantClue[row] < 0) {
                if (expected.selectable()) {
                    throw new GameTestAssertException("kernel exposed a clue-less row");
                }
            } else {
                Holder<Enchantment> holder = registry.asHolderIdMap().byId(menu.enchantClue[row]);
                if (holder == null || !registry.getKey(holder.value()).toString().equals(expected.clueResourceId())
                        || menu.levelClue[row] != expected.clueLevel()) {
                    throw new GameTestAssertException("clue mismatch at row " + (row + 1));
                }
            }
        }

        for (int row = 1; row <= 3; row++) {
            if (!offer.row(row).selectable()) {
                continue;
            }
            OraclePlayer clicker = new OraclePlayer(level, table.above(), seed);
            clicker.experienceLevel = 30;
            clicker.getRandom().setSeed(0x5eedL);
            int expectedNextSeed = nextRandomInt(0x5eedL);
            EnchantmentMenu fresh = new EnchantmentMenu(
                    1,
                    clicker.getInventory(),
                    ContainerLevelAccess.create(level, table));
            fresh.getSlot(0).set(input.copy());
            fresh.getSlot(1).set(new ItemStack(Items.LAPIS_LAZULI, 3));
            if (!fresh.clickMenuButton(clicker, row - 1)) {
                throw new GameTestAssertException("real menu rejected enabled row " + row);
            }
            EnchantingPreparedResult prepared = EnchantingKernel.recomputeForApply(
                    EnchantingPlatformImpl.INSTANCE,
                    level,
                    offer,
                    row,
                    input.copyWithCount(1));
            if (!ItemStack.matches(prepared.result(), fresh.getSlot(0).getItem())) {
                throw new GameTestAssertException("chosen result mismatch at row " + row);
            }
            if (fresh.getSlot(1).getItem().getCount() != 3 - row
                    || clicker.experienceLevel != 30 - row
                    || clicker.getEnchantmentSeed() != expectedNextSeed) {
                throw new GameTestAssertException("real menu resource/seed mismatch at row " + row);
            }
        }
    }

    private static int nextRandomInt(long seed) {
        RandomSource random = RandomSource.create(seed);
        return random.nextInt();
    }

    private static final class OraclePlayer extends Player {
        private OraclePlayer(ServerLevel level, BlockPos position, int seed) {
            super(level, position, 0.0F, new GameProfile(UUID.randomUUID(), "enchanting-oracle"));
            this.enchantmentSeed = seed;
            this.experienceLevel = 30;
        }

        @Override
        public boolean isSpectator() {
            return false;
        }

        @Override
        public boolean isCreative() {
            return false;
        }

        @Override
        public boolean mayBuild() {
            return true;
        }
    }
}
