package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticStepFactory;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.steps.GatherLooseItemsParams;
import com.player2.playerengine.agentic.steps.GatherLooseItemsStepFactory;
import com.player2.playerengine.commands.RecoveryPilotFixtures;
import com.player2.playerengine.commands.RecoveryPilotFixtures.PilotFixture;
import com.player2.playerengine.commands.RecoveryPilotRuntime;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask;
import com.player2.playerengine.tasks.base.Task;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Supplies the R4 scan/pickup fault seam only to the frozen GATHER pilot's initial attempt. */
final class RecoveryPilotGatherStepFactory implements AgenticStepFactory {
    private final RecoveryPilotRuntime pilots;
    private final GatherLooseItemsStepFactory ordinary = new GatherLooseItemsStepFactory();

    RecoveryPilotGatherStepFactory(RecoveryPilotRuntime pilots) {
        this.pilots = Objects.requireNonNull(pilots, "pilots");
    }

    @Override
    public Optional<Task> createTask(AgenticStepSpec step, AgenticExecutionContext context) {
        if (step == null || context == null || context.controller() == null) return Optional.empty();
        RecoveryPilotRuntime.Registration registration = pilots.registrationForBot(
                context.controller().getEntity().getUUID()).orElse(null);
        if (registration == null || registration.fixture() != PilotFixture.GATHER) {
            return ordinary.createTask(step, context);
        }
        if (!RecoveryPilotFixtures.GATHER_STEP_ID.equals(step.id())
                || !frozenArgs(step.args())) {
            return Optional.empty();
        }
        double settleSeconds = Math.max(0.5, Math.min(20.0,
                context.settings().getGatherLooseItemsSettleSeconds()));
        GatherLooseItemsParams params = new GatherLooseItemsParams(
                RecoveryPilotFixtures.MATERIAL_RADIUS,
                RecoveryPilotFixtures.GATHER_MAX_ITEMS,
                RecoveryPilotFixtures.GATHER_MAX_STACKS,
                settleSeconds,
                RecoveryPilotFixtures.MATERIAL_TIMEOUT_SECONDS,
                true,
                List.of(RecoveryPilotFixtures.OAK_LOG_ITEM_ID));
        return Optional.of(new GatherLooseItemsTask(
                params, context.runState(), RecoveryPilotFixtures.GATHER_MAX_ITEMS,
                RecoveryPilotFixtures.GATHER_MAX_STACKS, 0L, 0,
                registration.initialAttemptId(), pilots));
    }

    private static boolean frozenArgs(Map<String, String> args) {
        return args != null && args.size() == 5
                && Integer.toString(RecoveryPilotFixtures.GATHER_MAX_ITEMS)
                .equals(args.get("maxItems"))
                && Integer.toString(RecoveryPilotFixtures.GATHER_MAX_STACKS)
                .equals(args.get("maxStacks"))
                && Integer.toString(RecoveryPilotFixtures.MATERIAL_RADIUS)
                .equals(args.get("radius"))
                && Integer.toString(RecoveryPilotFixtures.MATERIAL_TIMEOUT_SECONDS)
                .equals(args.get("timeoutSeconds"))
                && RecoveryPilotFixtures.OAK_LOG_ITEM_ID.equals(args.get("itemFilters"));
    }
}
