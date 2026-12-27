package com.player2.playerengine.tasks.cooking;

import com.player2.playerengine.agentic.AgenticDegradationSummary;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.AgenticRunRegistry.DegradationLevel;
import com.player2.playerengine.agentic.resume.FurnaceExperienceSettlementReceipt;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardFeedback;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.item.Items;

/** Pure checks for smelt experience feedback ownership, snapshots, aggregation, and summary order. */
public final class SmeltExperienceFeedbackSelfTest {
    private SmeltExperienceFeedbackSelfTest() {}

    public static void runAll() {
        aFurnaceThatSomebodyEmptied();
        constructorDefaultsAndRoutes();
        settlementReceiptCategories();
        deliveryModesUseProductionRoute();
        immutableOrderedOutcomeSnapshot();
        earlyReturnPreservesCategories();
        summaryCoexistsInDeclarationOrderWithoutDuplicates();
    }

    /** Four were in it. What a player took out of it never comes, so she doesn't wait for it. */
    private static void aFurnaceThatSomebodyEmptied() {
        DeferredCookProcess four = new DeferredCookProcess("minecraft:overworld", net.minecraft.core.BlockPos.ZERO,
                com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccess.CookKind.SMELTING, Items.RAW_IRON, 4, Items.IRON_INGOT, 4, 200, Items.COAL, 1, 0L, 100, 600, null);
        require(four.nothingLeftToCook(furnace(true, 0, 0)), "all of it was taken");
        require(four.nothingLeftToCook(furnace(true, 3, 0)), "one ingot was taken");
        require(!four.nothingLeftToCook(furnace(true, 1, 3)), "it still cooks");
        require(!four.nothingLeftToCook(furnace(true, 4, 0)), "all of it is done");
        require(!four.nothingLeftToCook(furnace(false, 0, 0)), "nobody can see it now");
    }

    private static com.player2.playerengine.tasks.deferred.DeferredProgress furnace(boolean seen, int done, int left) {
        return new com.player2.playerengine.tasks.deferred.DeferredProgress(true, seen, done, left, 0, 0, 200, 100, 20L);
    }

    private static void constructorDefaultsAndRoutes() {
        SmeltDeferredParams params = new SmeltDeferredParams.Builder(Items.RAW_IRON, 1).build();
        require(new SmeltDeferredTask(params).experienceFeedbackDelivery()
                        == SmeltDeferredTask.ExperienceFeedbackDelivery.DEFER_TO_CONVERSATION,
                "standalone constructor must defer feedback to the conversation");
        require(new SmeltDeferredTask(params, null).experienceFeedbackDelivery()
                        == SmeltDeferredTask.ExperienceFeedbackDelivery.DEFER_TO_CONVERSATION,
                "ledger constructor must defer feedback to the conversation");
        require(new SmeltDeferredTask(params, null, null).experienceFeedbackDelivery()
                        == SmeltDeferredTask.ExperienceFeedbackDelivery.DEFER_TO_CONVERSATION,
                "resume constructor must defer feedback to the conversation");
        require(SmeltDeferredTask.forAgentic(params, null).experienceFeedbackDelivery()
                        == SmeltDeferredTask.ExperienceFeedbackDelivery.AGGREGATE_IN_OUTCOME,
                "agentic factory must aggregate feedback in the outcome");
    }

    private static void immutableOrderedOutcomeSnapshot() {
        ArrayList<CompanionExperienceRewardFeedback> source = new ArrayList<>(List.of(
                CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED,
                CompanionExperienceRewardFeedback.RELEASED_TO_WORLD,
                CompanionExperienceRewardFeedback.RELEASED_TO_WORLD,
                CompanionExperienceRewardFeedback.FURNACE_LEDGER_PRESERVED));
        SmeltDeferredTask.Outcome outcome = new SmeltDeferredTask.Outcome(
                SmeltDeferredTask.OutcomeKind.CLEAN_SUCCESS,
                null, 1, 1, null, 0, null, "clean", source);
        source.clear();
        require(outcome.experienceRewardDegradations().equals(List.of(
                        CompanionExperienceRewardFeedback.RELEASED_TO_WORLD,
                        CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED,
                        CompanionExperienceRewardFeedback.FURNACE_LEDGER_PRESERVED)),
                "outcome must deduplicate and normalize feedback in enum order");
        expectFailure(() -> outcome.experienceRewardDegradations().add(
                        CompanionExperienceRewardFeedback.RELEASED_TO_WORLD),
                "outcome feedback snapshot must be immutable");
    }

    private static void settlementReceiptCategories() {
        require(SmeltDeferredTask.feedbackForSettlementReceipt(
                        FurnaceExperienceSettlementReceipt.released())
                        == CompanionExperienceRewardFeedback.RELEASED_TO_WORLD,
                "released receipt must restore the release category");
        require(SmeltDeferredTask.feedbackForSettlementReceipt(
                        FurnaceExperienceSettlementReceipt.ambiguous())
                        == CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED,
                "ambiguous receipt must restore the no-replay category");
        require(SmeltDeferredTask.feedbackForSettlementReceipt(
                        FurnaceExperienceSettlementReceipt.ledgerPreserved())
                        == CompanionExperienceRewardFeedback.FURNACE_LEDGER_PRESERVED,
                "ledger-preserved receipt must restore its category");
        require(SmeltDeferredTask.feedbackForSettlementReceipt(
                        FurnaceExperienceSettlementReceipt.applied()) == null,
                "applied receipt must remain quiet");
    }

    private static void deliveryModesUseProductionRoute() {
        AtomicInteger aggregatePlayer = new AtomicInteger();
        AtomicInteger aggregateDeferred = new AtomicInteger();
        EnumSet<CompanionExperienceRewardFeedback> aggregateCarrier =
                EnumSet.noneOf(CompanionExperienceRewardFeedback.class);
        require(SmeltDeferredTask.routeExperienceRewardDegradation(
                        aggregateCarrier,
                        SmeltDeferredTask.ExperienceFeedbackDelivery.AGGREGATE_IN_OUTCOME,
                        CompanionExperienceRewardFeedback.RELEASED_TO_WORLD,
                        ignored -> aggregatePlayer.incrementAndGet(),
                        ignored -> aggregateDeferred.incrementAndGet()),
                "aggregate route did not record its first category");
        require(!SmeltDeferredTask.routeExperienceRewardDegradation(
                        aggregateCarrier,
                        SmeltDeferredTask.ExperienceFeedbackDelivery.AGGREGATE_IN_OUTCOME,
                        CompanionExperienceRewardFeedback.RELEASED_TO_WORLD,
                        ignored -> aggregatePlayer.incrementAndGet(),
                        ignored -> aggregateDeferred.incrementAndGet()),
                "aggregate route did not deduplicate its category");
        require(aggregatePlayer.get() == 1 && aggregateDeferred.get() == 0,
                "aggregate route must emit one player copy and no deferred model duplicate");

        AtomicInteger deferredPlayerAndModel = new AtomicInteger();
        AtomicInteger deferredAggregate = new AtomicInteger();
        EnumSet<CompanionExperienceRewardFeedback> deferredCarrier =
                EnumSet.noneOf(CompanionExperienceRewardFeedback.class);
        SmeltDeferredTask.routeExperienceRewardDegradation(
                deferredCarrier,
                SmeltDeferredTask.ExperienceFeedbackDelivery.DEFER_TO_CONVERSATION,
                CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED,
                ignored -> deferredAggregate.incrementAndGet(),
                ignored -> deferredPlayerAndModel.incrementAndGet());
        SmeltDeferredTask.routeExperienceRewardDegradation(
                deferredCarrier,
                SmeltDeferredTask.ExperienceFeedbackDelivery.DEFER_TO_CONVERSATION,
                CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED,
                ignored -> deferredAggregate.incrementAndGet(),
                ignored -> deferredPlayerAndModel.incrementAndGet());
        require(deferredPlayerAndModel.get() == 1 && deferredAggregate.get() == 0,
                "deferred route must emit one fixed two-audience delivery");
    }

    private static void earlyReturnPreservesCategories() {
        AgenticRunState state = new AgenticRunState("run", "goal", "self-test");
        SmeltDeferredTask.Outcome outcome = new SmeltDeferredTask.Outcome(
                SmeltDeferredTask.OutcomeKind.NO_FUEL,
                null, 0, 1, null, 1, null, "no_fuel",
                List.of(CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED));
        SmeltDeferredTask.copyExperienceRewardDegradations(
                outcome, state::addSmeltExperienceDegradation);
        state.setSmeltDegraded(DegradationLevel.SKIPPED, "no_fuel");
        require(state.getSmeltExperienceDegradations().equals(List.of(
                        CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED)),
                "item early-return branch must not discard XP categories");
    }

    private static void summaryCoexistsInDeclarationOrderWithoutDuplicates() {
        AgenticRunState state = new AgenticRunState("run", "goal", "self-test");
        state.setSmeltDegraded(DegradationLevel.PARTIAL, "partial out_of_fuel");
        state.addSmeltExperienceDegradation(CompanionExperienceRewardFeedback.FURNACE_LEDGER_PRESERVED);
        state.addSmeltExperienceDegradation(CompanionExperienceRewardFeedback.RELEASED_TO_WORLD);
        state.addSmeltExperienceDegradation(CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED);
        state.addSmeltExperienceDegradation(CompanionExperienceRewardFeedback.RELEASED_TO_WORLD);
        String summary = AgenticDegradationSummary.forModel(state);
        String itemClause = "smelt partial: ran out of fuel mid-batch";
        require(summary.contains(itemClause), "summary must retain the ordinary smelt clause");
        int released = summary.indexOf(CompanionExperienceRewardFeedback.RELEASED_TO_WORLD.modelNote());
        int ambiguous = summary.indexOf(
                CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED.modelNote());
        int preserved = summary.indexOf(
                CompanionExperienceRewardFeedback.FURNACE_LEDGER_PRESERVED.modelNote());
        require(summary.indexOf(itemClause) < released && released < ambiguous && ambiguous < preserved,
                "summary must emit item then XP categories in enum order");
        require(summary.indexOf(CompanionExperienceRewardFeedback.RELEASED_TO_WORLD.modelNote())
                        == summary.lastIndexOf(CompanionExperienceRewardFeedback.RELEASED_TO_WORLD.modelNote()),
                "duplicate XP categories must produce one model clause");
        expectFailure(() -> state.getSmeltExperienceDegradations().add(
                        CompanionExperienceRewardFeedback.RELEASED_TO_WORLD),
                "run-state XP snapshot must be immutable");
    }

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        runAll();
        System.out.println("SmeltExperienceFeedbackSelfTest: all checks passed");
    }

    private static void expectFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
