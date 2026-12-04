package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouter;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointMutationResult;
import com.player2.playerengine.agentic.elliegps.WaypointMutationStatus;
import com.player2.playerengine.agentic.elliegps.WaypointReportFormatter;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.containeraccess.ContainerResolver;
import com.player2.playerengine.containeraccess.StorageAccessCode;
import com.player2.playerengine.player2api.AiConversationFeedback;
import com.player2.playerengine.util.Debug;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;

/**
 * {@code delete_waypoint <x> <y> <z>} — remove the EllieGPS record whose stored canonical or
 * secondary position equals {@code (x,y,z)} in the bot's current dimension (Part C5, WS5).
 *
 * <p>No navigation, no scan, works with the block absent. The only removal path for EllieGPS
 * records — never auto-deletes (Decision 8). Dual-audience: one player chat line +
 * {@code finishWithError}/{@code finish} for the model.
 */
public class DeleteWaypointCommand extends Command {

    public DeleteWaypointCommand() throws CommandException {
        super(
                "delete_waypoint",
                "delete_waypoint <x> <y> <z>. Removes the EllieGPS waypoint record whose stored"
                        + " canonical or secondary position equals (x,y,z) in the bot's current dimension."
                        + " Does not navigate; works even when the container block is gone. The only explicit"
                        + " delete path — EllieGPS never auto-deletes records (use after audit_waypoint"
                        + " reports stale).",
                new Arg<>(Integer.class, "x"),
                new Arg<>(Integer.class, "y"),
                new Arg<>(Integer.class, "z"));
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        // Guard 1: EllieGPS enabled
        if (!mod.getModSettings().getEllieGpsEnabled()) {
            mod.reportAgenticProgress(WaypointReportFormatter.ellieGpsDisabledPlayerComponent(), true);
            this.finishWithError(WaypointReportFormatter.ellieGpsDisabledModel());
            return;
        }
        ServerLevel level = mod.getWorld();
        EllieGPSAccess access = resolveAccess(mod, level);
        if (access == null) return;

        // Guard 2: parse coordinates
        String[] u = parser.getArgUnits();
        if (u.length < 3) {
            fail(mod, StorageAccessCode.INVALID_ARGUMENT, "usage: delete_waypoint <x> <y> <z>");
            return;
        }
        int x, y, z;
        try {
            x = Integer.parseInt(u[0].trim());
            y = Integer.parseInt(u[1].trim());
            z = Integer.parseInt(u[2].trim());
        } catch (NumberFormatException e) {
            fail(mod, StorageAccessCode.INVALID_ARGUMENT, "x y z must be integers");
            return;
        }
        BlockPos pos = new BlockPos(x, y, z);

        // Dimension is the bot's current dimension (no cross-dimension addressing)
        if (level == null) {
            fail(mod, StorageAccessCode.CONTAINER_UNREACHABLE, "no world available");
            return;
        }
        String dimensionId = level.dimension().location().toString();
        String posStr = ContainerResolver.formatPos(pos);

        // Look up by position in current dimension (matches canonical OR secondary)
        WaypointRecord record = access.byPosition(dimensionId, pos);
        if (record == null) {
            // Player path: translatable Component; model path: English String (separate for AI truthfulness)
            mod.reportAgenticProgress(
                    WaypointReportFormatter.noWaypointAtComponent(posStr, dimensionId), true);
            this.finishWithError(WaypointReportFormatter.noWaypointAt(posStr, dimensionId));
            return;
        }

        // Delete from the authoritative store before reporting success.
        String deletedId = record.id;
        WaypointMutationResult mutation = access.delete(deletedId);
        switch (mutation.status()) {
            case COMMITTED, COMMITTED_INDEX_DEGRADED -> {
                // Continue below; JSON is authoritative even if the derived index degraded.
            }
            case NOT_FOUND, NOT_FOUND_INDEX_DEGRADED, NO_CHANGE, NO_CHANGE_INDEX_DEGRADED -> {
                mod.reportAgenticProgress(WaypointReportFormatter.mutationNotFoundComponent(), true);
                boolean degraded = mutation.status() == WaypointMutationStatus.NOT_FOUND_INDEX_DEGRADED
                        || mutation.status() == WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED;
                if (degraded) {
                    mod.reportAgenticProgress(
                            WaypointReportFormatter.indexDegradedComponent(false), true);
                }
                this.finishWithError(WaypointReportFormatter.boundModel(
                        WaypointReportFormatter.mutationNotFoundModel()
                                + (degraded ? " " + WaypointReportFormatter.indexDegradedModel(false) : "")));
                return;
            }
            case FAILED_JSON_COMMIT -> {
                mod.reportAgenticProgress(WaypointReportFormatter.jsonCommitFailedComponent(), true);
                this.finishWithError(WaypointReportFormatter.jsonCommitFailedModel());
                return;
            }
            case REJECTED_TYPE_CONFLICT, REJECTED_TARGET_CONFLICT -> {
                mod.reportAgenticProgress(WaypointReportFormatter.waypointConflictComponent(), true);
                this.finishWithError(WaypointReportFormatter.waypointConflictModel(mutation.status()));
                return;
            }
            case FAILED_STORE_UNAVAILABLE -> {
                fail(mod, StorageAccessCode.CONTAINER_UNREACHABLE,
                        "EllieGPS store not available (no world loaded)");
                return;
            }
        }

        // Model path: English String; player path: translatable Component (separate audiences)
        boolean indexDegraded = mutation.status() == WaypointMutationStatus.COMMITTED_INDEX_DEGRADED;
        String modelResult = WaypointReportFormatter.waypointDeleted(posStr, dimensionId);
        if (indexDegraded) {
            modelResult += " " + WaypointReportFormatter.indexDegradedModel(true);
        }
        AiConversationFeedback.enqueueInfo(mod, WaypointReportFormatter.boundModel(modelResult));
        mod.reportAgenticProgress(
                WaypointReportFormatter.waypointDeletedComponent(posStr, dimensionId), true);
        if (indexDegraded) {
            mod.reportAgenticProgress(WaypointReportFormatter.indexDegradedComponent(true), true);
        }
        Debug.logMessage("waypoint-delete ok id=" + deletedId
                + " bot=" + mod.getEntity().getName().getString());
        if (indexDegraded) {
            this.finishWithNote(WaypointReportFormatter.indexDegradedModel(true));
        } else {
            this.finish();
        }
    }

    /** Dual-audience failure (player chat + model finishWithError). */
    private void fail(PlayerEngineController mod, StorageAccessCode code, String detail) {
        String bounded = WaypointReportFormatter.boundReason(detail);
        Debug.logWarning("waypoint-delete fail code=" + code.token()
                + " detail=" + bounded
                + " bot=" + mod.getEntity().getName().getString());
        // Player path: translatable prefix; detail stays English (shared with model — not localized)
        mod.reportAgenticProgress(
                Component.translatable("message.playerengine.elliegps.delete_fail", bounded),
                true);
        // Model path: English token:detail for AI truthfulness
        this.finishWithError(WaypointReportFormatter.boundModel(code.token() + ": " + bounded),
                CommandFailureCode.fromStorageAccessCode(code));
    }

    private EllieGPSAccess resolveAccess(PlayerEngineController mod, ServerLevel level) {
        EllieGPSRouter.RouteResult route = level == null
                ? new EllieGPSRouter.RouteResult(null, EllieGPSRouter.RouteReason.RUNTIME_CLOSED)
                : EllieGPSRouter.forServer(level.getServer()).resolve(mod);
        if (route.available()) return route.access();
        mod.reportAgenticProgress(Component.translatable(route.playerTranslationKey()), true);
        this.finishWithError(route.modelPhrase());
        return null;
    }
}
