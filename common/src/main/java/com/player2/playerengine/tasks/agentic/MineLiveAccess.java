package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.automaton.Baritone;
import com.player2.playerengine.automaton.api.entity.IInteractionManagerProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.tasks.construction.DestroyBlockTask;
import com.player2.playerengine.util.helpers.WorldHelper;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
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

    void installScopes(Object owner, Predicate<ItemStack> throwaway, Predicate<IPath> admission);

    void clearScopes(Object owner);

    MinePathMaterialProbe.Result probe(BlockPos start, BlockPos target, double radius, int generation);

    MinePathMaterialProbe.Stock stock();

    DestroyBlockTask newBreakChild(BlockPos pos, BooleanSupplier stopAfterPathFailure);

    BreakSight breakSight();

    /** The one production implementation. The task gets its controller after construction, so it is read live. */
    final class Game implements MineLiveAccess {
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
        public void installScopes(Object owner, Predicate<ItemStack> throwaway, Predicate<IPath> admission) {
            Baritone baritone = (Baritone) controller.get().getBaritone();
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
    }
}
