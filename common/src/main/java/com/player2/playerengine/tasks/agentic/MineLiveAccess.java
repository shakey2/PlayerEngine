package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.automaton.Baritone;
import com.player2.playerengine.automaton.api.entity.IInteractionManagerProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.chunkloading.CompanionChunkHolds;
import com.player2.playerengine.tasks.construction.DestroyBlockTask;
import com.player2.playerengine.util.helpers.StorageHelper;
import com.player2.playerengine.util.helpers.WorldHelper;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;

/**
 * The calls of {@link MineBlockTask} that need a running game. A seam for {@code MineBlockTaskStallSelfTest}: every
 * decision stays in the task.
 */
interface MineLiveAccess {
    /**
     * What the companion is breaking now.
     *
     * @param paused        interaction is paused or the companion has to eat
     * @param pos           the position being mined, or null
     * @param stage         its crack stage
     * @param ticksPerStage its ticks per crack stage; 0 when it can't advance
     */
    record BreakSight(boolean paused, BlockPos pos, int stage, double ticksPerStage) {
        static BreakSight nothing(boolean paused) {
            return new BreakSight(paused, null, -1, 0.0);
        }
    }

    boolean canBreak(BlockPos pos);

    /** A build in progress has reserved the block, perhaps only after it was chosen. */
    boolean reserved(BlockPos pos);

    /** @param breakable asked for the block in front of the pickaxe on every tick of a dig */
    void installScopes(Object owner, Predicate<ItemStack> throwaway, Predicate<IPath> admission,
            Predicate<BlockPos> breakable);

    void clearScopes(Object owner);

    /** One route check of any kind in a server tick, for all companions together. The others wait a tick. */
    boolean claimCheck();

    /** Where the companion can work: everywhere while its own chunks are held, otherwise only where entities tick. */
    Predicate<BlockPos> workable();

    MinePathMaterialProbe.Result probe(BlockPos start, BlockPos target, double radius, int generation);

    MinePathMaterialProbe.Stock stock();

    /** Where a route starts: the block that carries the companion, also when it stands over an edge. */
    BlockPos standing();

    /** The step of the path the companion is on now; the steps before it are done. */
    int stepOf(IPath path);

    MineApproachTask newApproachChild(BlockPos target, int range);

    DestroyBlockTask newBreakChild(BlockPos pos, BooleanSupplier stopAfterPathFailure);

    BreakSight breakSight();

    /** She can pick some of it up, or throw something else away for it. */
    boolean roomFor(ItemStack drop);

    /** The one production implementation. The task gets its controller after construction, so it is read live. */
    final class Game implements MineLiveAccess {
        /** Server thread only. */
        private static int lastCheckTick = -1;

        private final Supplier<PlayerEngineController> controller;
        private final MaterialReservationService ledger;

        Game(Supplier<PlayerEngineController> controller, MaterialReservationService ledger) {
            this.controller = controller;
            this.ledger = ledger;
        }

        @Override
        public boolean canBreak(BlockPos pos) {
            return WorldHelper.canBreak(controller.get(), pos);
        }

        @Override
        public boolean reserved(BlockPos pos) {
            return WorldHelper.isHardLeased(controller.get(), pos);
        }

        @Override
        public void installScopes(Object owner, Predicate<ItemStack> throwaway, Predicate<IPath> admission,
                Predicate<BlockPos> breakable) {
            Baritone baritone = (Baritone) controller.get().getBaritone();
            baritone.getExtraBaritoneSettings().setBreakGuard(owner, breakable);
            baritone.getInventoryBehavior().setThrowawayPolicy(owner, throwaway);
            baritone.getPathingBehavior().setPathAdmission(owner, admission);
        }

        @Override
        public void clearScopes(Object owner) {
            PlayerEngineController mod = controller.get();
            if (mod == null || mod.getBaritone() == null) return;
            Baritone baritone = (Baritone) mod.getBaritone();
            baritone.getInventoryBehavior().clearThrowawayPolicy(owner);
            baritone.getPathingBehavior().clearPathAdmission(owner);
            baritone.getExtraBaritoneSettings().clearBreakGuard(owner);
        }

        @Override
        public boolean claimCheck() {
            int tick = controller.get().getWorld().getServer().getTickCount();
            if (tick == lastCheckTick) return false;
            lastCheckTick = tick;
            return true;
        }

        @Override
        public Predicate<BlockPos> workable() {
            PlayerEngineController mod = controller.get();
            ServerLevel level = mod.getWorld();
            Boolean[] holding = new Boolean[1]; // Read once, and only if it matters.
            return pos -> {
                if (level.isPositionEntityTicking(pos)) return true;
                if (holding[0] == null) {
                    holding[0] = !CompanionChunkHolds.heldChunks(mod.getPlayer().getUUID(), level).isEmpty();
                }
                return holding[0];
            };
        }

        @Override
        public MinePathMaterialProbe.Result probe(BlockPos start, BlockPos target, double radius, int generation) {
            return MinePathMaterialProbe.probe(controller.get(), start, target, radius, generation, true, Set.of());
        }

        @Override
        public MinePathMaterialProbe.Stock stock() {
            return MinePathMaterialProbe.stock(controller.get(), ledger);
        }

        @Override
        public BlockPos standing() {
            return new BlockPos(((Baritone) controller.get().getBaritone()).getPathingBehavior().pathStart());
        }

        @Override
        public int stepOf(IPath path) {
            var executor = ((Baritone) controller.get().getBaritone()).getPathingBehavior().getCurrent();
            return executor != null && executor.getPath() == path ? Math.max(0, executor.getPosition()) : 0;
        }

        @Override
        public MineApproachTask newApproachChild(BlockPos target, int range) {
            return new MineApproachTask(target, range);
        }

        @Override
        public DestroyBlockTask newBreakChild(BlockPos pos, BooleanSupplier stopAfterPathFailure) {
            return new DestroyBlockTask(pos, stopAfterPathFailure);
        }

        @Override
        public BreakSight breakSight() {
            PlayerEngineController mod = controller.get();
            boolean paused = mod.getExtraBaritoneSettings().isInteractionPaused() || mod.getFoodChain().needsToEat();
            LivingEntityInteractionManager manager = mod.getEntity() instanceof IInteractionManagerProvider provider
                    ? provider.getInteractionManager() : null;
            if (manager == null || !manager.isMining()) return BreakSight.nothing(paused);
            BlockPos pos = manager.getMiningPos();
            if (!MinePathMaterialProbe.loaded(mod.getWorld(), pos)) return BreakSight.nothing(paused);
            double delta = manager.calcBlockBreakingDelta(
                    MinePathMaterialProbe.liveState(mod, pos), mod.getPlayer(), mod.getWorld(), pos);
            return new BreakSight(paused, pos, manager.getBlockBreakingProgress(), delta > 0.0 ? 0.1 / delta : 0.0);
        }

        @Override
        public boolean roomFor(ItemStack drop) {
            PlayerEngineController mod = controller.get();
            LivingEntityInventory inventory = mod.getInventory();
            if (inventory.getOccupiedSlotWithRoomForStack(drop) >= 0 || inventory.getEmptySlot() >= 0) return true;
            return StorageHelper.getGarbageSlot(mod).map(StorageHelper::getItemStackInSlot)
                    .filter(junk -> !junk.is(drop.getItem())).isPresent();
        }
    }
}
