package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.tasks.farming.FarmFeedback;
import com.player2.playerengine.tasks.farming.FarmTaskOutcome;
import com.player2.playerengine.tasks.farming.SetupFarmTask;
import com.player2.playerengine.tasks.farming.SugarCaneSetupTask;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;

/** Direct finite farm setup command: automatic, anchored to a participant, or at an exact center. */
public final class SetupFarmCommand extends Command {

    public SetupFarmCommand() throws CommandException {
        super(
                "setup_farm",
                "Builds and records a fixed 9x9 irrigated farm, or an eight-water sugar cane trench with 18 base positions via setup_farm sugar_cane [bot|owner|x y z]. Cane setup plants only unreserved sugar cane already on hand after water is verified; zero starters is a successful infrastructure setup. With no argument it resumes an eligible unfinished farm or selects a nearby safe site automatically. For ordinary conversational requests such as 'make a farm here' without a precise block, use coordinate-less setup_farm; use an exact anchor only when the owner explicitly requests exact feet or coordinates. Direct bot-command aliases (not JSON step args): setup_farm bot/setup_farm here selects the exact block beneath the NPC; setup_farm owner/setup_farm player selects the exact block beneath the owner. These aliases never use player or NPC gaze, and every exact anchor retains the hard safety gates. Ordinary setup prepares the plot for separate planting; cane setup plants only available unreserved starters after water is ready.",
                new Arg<>(Integer.class, "x", (Integer) null, 0, false),
                new Arg<>(Integer.class, "y", (Integer) null, 0, false),
                new Arg<>(Integer.class, "z", (Integer) null, 0, false));
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        String[] units = parser.getArgUnits();
        boolean cane = units.length > 0 && "sugar_cane".equalsIgnoreCase(units[0]);
        BlockPos surfaceAnchor = mod.getEntity().blockPosition().below().immutable();
        Player owner = mod.getOwner();
        BlockPos ownerSurfaceAnchor = owner != null && owner.level() == mod.getWorld()
                ? owner.blockPosition().below().immutable() : null;
        BlockPos exact = cane
                ? parseCaneLocation(units, surfaceAnchor, ownerSurfaceAnchor)
                : parseOrdinaryLocation(parser, surfaceAnchor, ownerSurfaceAnchor);
        if (exact == INVALID_LOCATION) {
            rejectArguments(mod);
            return;
        }
        String dimension = mod.getWorld().dimension().location().toString();
        if (cane) {
            SugarCaneSetupTask task = new SugarCaneSetupTask(surfaceAnchor, dimension, exact, null);
            mod.runUserTaskTracked("setup-farm", "setup_farm", task, RollbackPolicy.NONE,
                    () -> finishFromCaneOutcome(mod, task.outcome()));
            return;
        }
        SetupFarmTask task = new SetupFarmTask(surfaceAnchor, dimension, exact, null);
        mod.runUserTaskTracked("setup-farm", "setup_farm", task, RollbackPolicy.NONE,
                () -> finishFromOutcome(mod, task.outcome()));
    }

    private static final BlockPos INVALID_LOCATION = new BlockPos(0, Integer.MIN_VALUE, 0);

    static BlockPos parseCaneLocation(String[] units, BlockPos botSurface, BlockPos ownerSurface) {
        if (units == null || units.length == 0 || !"sugar_cane".equalsIgnoreCase(units[0])) {
            return INVALID_LOCATION;
        }
        if (units.length == 1) return null;
        if (units.length == 2) {
            BlockPos alias = resolveLocationAlias(units[1], botSurface, ownerSurface);
            return alias == null ? INVALID_LOCATION : alias;
        }
        if (units.length != 4) return INVALID_LOCATION;
        try {
            return new BlockPos(Integer.parseInt(units[1]), Integer.parseInt(units[2]),
                    Integer.parseInt(units[3]));
        } catch (NumberFormatException invalid) {
            return INVALID_LOCATION;
        }
    }

    private static BlockPos parseOrdinaryLocation(
            ArgParser parser, BlockPos botSurface, BlockPos ownerSurface) {
        String[] units = parser.getArgUnits();
        if (units.length == 0) return null;
        if (units.length == 1) {
            BlockPos alias = resolveLocationAlias(units[0], botSurface, ownerSurface);
            return alias == null ? INVALID_LOCATION : alias;
        }
        if (units.length != 3) return INVALID_LOCATION;
        try {
            return new BlockPos(parser.get(Integer.class), parser.get(Integer.class),
                    parser.get(Integer.class));
        } catch (CommandException invalid) {
            return INVALID_LOCATION;
        }
    }
    static BlockPos resolveLocationAlias(
            String rawAlias,
            BlockPos botSurfaceAnchor,
            BlockPos ownerSurfaceAnchor) {
        if (rawAlias == null) {
            return null;
        }
        BlockPos selected = switch (rawAlias.toLowerCase(Locale.ROOT)) {
            case "bot", "here" -> botSurfaceAnchor;
            case "owner", "player" -> ownerSurfaceAnchor;
            default -> null;
        };
        return selected == null ? null : selected.immutable();
    }

    private void rejectArguments(PlayerEngineController mod) {
        mod.reportAgenticProgress(
                net.minecraft.network.chat.Component.translatable(
                        "message.playerengine.farming.setup.invalid_arguments"),
                true);
        this.finishWithError(
                "invalid farm location: use setup_farm [bot|owner|x y z] or setup_farm sugar_cane [bot|owner|x y z]; here and player are aliases",
                CommandFailureCode.INVALID_ARGUMENT);
    }

    private void finishFromCaneOutcome(PlayerEngineController mod, SugarCaneSetupTask.Outcome outcome) {
        mod.reportAgenticProgress(FarmFeedback.sugarCaneSetupPlayer(outcome), true);
        String modelFeedback = FarmFeedback.sugarCaneSetupModel(outcome);
        if (outcome != null && outcome.success()) {
            if (FarmFeedback.isIndexDegraded(outcome)) this.finishWithNote(modelFeedback);
            else this.finishWithInfo(modelFeedback);
        } else {
            this.finishWithError(modelFeedback, farmFailureCode(outcome == null ? null : outcome.reason()));
        }
    }
    private void finishFromOutcome(PlayerEngineController mod, FarmTaskOutcome outcome) {
        mod.reportAgenticProgress(FarmFeedback.setupPlayer(outcome), true);
        String modelFeedback = FarmFeedback.setupModel(outcome);
        if (outcome != null && outcome.successful()) {
            if (FarmFeedback.isIndexDegraded(outcome)) {
                this.finishWithNote(modelFeedback);
            } else {
                this.finishWithInfo(modelFeedback);
            }
        } else {
            this.finishWithError(modelFeedback, farmFailureCode(outcome == null ? null : outcome.reason()));
        }
    }

    public static CommandFailureCode farmFailureCode(
            com.player2.playerengine.tasks.farming.FarmTaskReason reason) {
        if (reason == com.player2.playerengine.tasks.farming.FarmTaskReason.NO_SUITABLE_SITE) {
            return CommandFailureCode.NO_SUITABLE_SITE;
        }
        if (reason == com.player2.playerengine.tasks.farming.FarmTaskReason.SETUP_TIMEOUT
                || reason == com.player2.playerengine.tasks.farming.FarmTaskReason.HARVEST_TIMEOUT
                || reason == com.player2.playerengine.tasks.farming.FarmTaskReason.RESOURCE_TIMEOUT) {
            return CommandFailureCode.TIMEOUT;
        }
        return CommandFailureCode.OTHER;
    }
}
