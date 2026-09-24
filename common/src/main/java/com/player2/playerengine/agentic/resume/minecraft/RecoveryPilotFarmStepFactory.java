package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticStepFactory;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.steps.SetupFarmStepFactory;
import com.player2.playerengine.commands.RecoveryPilotFixtures.PilotFixture;
import com.player2.playerengine.commands.RecoveryPilotRuntime;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.farming.SetupFarmTask;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import net.minecraft.core.BlockPos;

/** Supplies the existing R4 one-shot farm fault seam only to a registered FARM pilot. */
final class RecoveryPilotFarmStepFactory implements AgenticStepFactory {
    private final RecoveryPilotRuntime pilots;
    private final SetupFarmStepFactory ordinary = new SetupFarmStepFactory();

    RecoveryPilotFarmStepFactory(RecoveryPilotRuntime pilots) {
        this.pilots = Objects.requireNonNull(pilots, "pilots");
    }

    @Override
    public Optional<Task> createTask(AgenticStepSpec step, AgenticExecutionContext context) {
        if (step == null || context == null || context.controller() == null) return Optional.empty();
        if ("sugar_cane".equals(step.args().get("kind"))) {
            return ordinary.createTask(step, context);
        }
        RecoveryPilotRuntime.Registration registration = pilots.registrationForBot(
                context.controller().getEntity().getUUID()).orElse(null);
        if (registration == null || registration.fixture() != PilotFixture.FARM) {
            return ordinary.createTask(step, context);
        }
        BlockPos center = parseExactCenter(step.args()).orElse(null);
        if (center == null || center.asLong() != registration.expectedFarmCenter()) {
            return Optional.empty();
        }
        BlockPos anchor = context.controller().getEntity().blockPosition().below().immutable();
        String dimension = context.controller().getWorld().dimension().location().toString();
        return Optional.of(new SetupFarmTask(anchor, dimension, center, context.runState(),
                registration.initialAttemptId(), pilots));
    }

    private static Optional<BlockPos> parseExactCenter(Map<String, String> args) {
        if (args == null || args.size() != 3 || !args.keySet().containsAll(java.util.Set.of("x", "y", "z"))) {
            return Optional.empty();
        }
        try {
            return Optional.of(new BlockPos(Integer.parseInt(args.get("x")),
                    Integer.parseInt(args.get("y")), Integer.parseInt(args.get("z"))));
        } catch (NumberFormatException | NullPointerException invalid) {
            return Optional.empty();
        }
    }
}
