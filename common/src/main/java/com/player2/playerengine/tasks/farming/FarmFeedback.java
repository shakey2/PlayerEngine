package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.agentic.elliegps.WaypointMutationStatus;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import java.util.Locale;

/** Audience-separated, bounded setup/harvest feedback. */
public final class FarmFeedback {
    public static final int MAX_MODEL_LENGTH = 512;
    public static final int MAX_REASON_LENGTH = 160;
    public static final int MAX_IDENTIFIER_LENGTH = 96;
    public static final int MAX_CROP_ENTRIES = 12;

    private FarmFeedback() {
    }

    /** Direct-command completion channel selected from the shared typed outcome. */
    public enum HarvestCompletion {
        INFO,
        NOTE,
        ERROR
    }

    public static boolean isIndexDegraded(SugarCaneSetupTask.Outcome outcome) {
        if (outcome == null || outcome.waypointResult() == null) return false;
        WaypointMutationStatus status = outcome.waypointResult().status();
        return status == WaypointMutationStatus.COMMITTED_INDEX_DEGRADED
                || status == WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED
                || status == WaypointMutationStatus.NOT_FOUND_INDEX_DEGRADED;
    }

    public static Component sugarCaneSetupPlayer(SugarCaneSetupTask.Outcome outcome) {
        if (outcome == null || !outcome.terminal()) {
            return Component.translatable("message.playerengine.farming.setup.cancelled");
        }
        MutableComponent message;
        if (!outcome.success()) {
            message = outcome.countsAvailable()
                    ? Component.translatable("message.playerengine.farming.setup.cane.failed",
                            formatCenter(outcome.source()),
                            Component.translatable(reasonKey(outcome.reason())),
                            outcome.livingBases(), outcome.openSlots(), outcome.plantedThisRun())
                    : Component.translatable(
                            "message.playerengine.farming.setup.cane.failed_counts_unavailable",
                            formatCenter(outcome.source()),
                            Component.translatable(reasonKey(outcome.reason())),
                            outcome.plantedThisRun());
        } else {
            String key = outcome.openSlots() > 0 && outcome.plantedThisRun() == 0
                    ? "message.playerengine.farming.setup.cane.ready_no_starters"
                    : "message.playerengine.farming.setup.cane.success";
            message = Component.translatable(key, formatCenter(outcome.source()),
                    outcome.livingBases(), outcome.openSlots(), outcome.plantedThisRun());
        }
        if (isIndexDegraded(outcome)) {
            message.append(" ").append(Component.translatable(
                    "message.playerengine.farming.setup.cane.index_degraded"));
        }
        return message;
    }

    public static String sugarCaneSetupModel(SugarCaneSetupTask.Outcome outcome) {
        if (outcome == null || !outcome.terminal()) {
            return "sugar cane setup was cancelled before a terminal outcome was recorded";
        }
        String source = outcome.source() == null ? "unresolved source" : formatCenter(outcome.source());
        String counts = outcome.countsAvailable()
                ? outcome.livingBases() + " living bases, " + outcome.openSlots()
                        + " open, " + outcome.plantedThisRun() + " planted this run"
                : "current living bases and open slots unavailable; "
                        + outcome.plantedThisRun() + " planted this run";
        String result = outcome.success()
                ? "sugar cane trench setup succeeded at " + source + " (" + counts + ")"
                : "sugar cane trench setup failed at " + source + ": "
                        + caneReasonForModel(outcome.reason()) + " (" + counts + ")";
        if (outcome.success() && outcome.openSlots() > 0 && outcome.plantedThisRun() == 0) {
            result += "; no unreserved sugar cane was on hand, so the remaining bases were not planted";
        }
        if (isIndexDegraded(outcome)) {
            result += "; waypoint JSON saved but EllieGPS indexing is degraded";
        }
        return bound(result, MAX_MODEL_LENGTH);
    }
    /** Read-only cane preflight failure before the durable chain accepts any world work. */
    public static Component canePreflightPlayer(FarmTaskReason reason) {
        return Component.translatable("message.playerengine.farming.setup.cane.preflight_failed",
                Component.translatable(reasonKey(reason)));
    }

    public static String canePreflightModel(FarmTaskReason reason) {
        return bound("sugar cane site selection failed before any farm changes: "
                + caneReasonForModel(reason), MAX_MODEL_LENGTH);
    }

    /**
     * Short curated English for the cane site-search reasons, each with the fix the model can pass
     * on; any other reason keeps the generic humanized token. Never carries world or log text.
     */
    static String caneReasonForModel(FarmTaskReason reason) {
        if (reason == null) {
            return humanize("unknown");
        }
        return switch (reason) {
            case CANE_RECOVERY_CONFLICT -> "the saved trench belongs to another operation or has an"
                    + " unresolved action. Do not clear the site or start a replacement farm";
            case NO_SITE_FREEZE_RISK -> "the water source would freeze (cold biome, not bright enough);"
                    + " place a torch or other light by the spot, or pick a warmer place";
            case NO_SITE_UNSAFE_GROUND -> "no spot had safe solid dirt, grass or sand ground for the"
                    + " trench; pick flatter, solid ground";
            case NO_SITE_UNSAFE_OBSTRUCTION -> "a container, unbreakable block or loose falling block"
                    + " was in the way of the trench; pick another spot";
            case NO_SITE_BLOCKED_HEADROOM -> "blocks above the cane rows could not be cleared;"
                    + " pick a more open spot";
            case NO_SITE_WATER_CONFLICT -> "other water or lava was in the way; pick a spot without"
                    + " fluids nearby";
            case NO_SITE_PROTECTED -> "every spot was inside a protected build or farm; pick another area";
            case LIGHT_NOT_PLACED -> "the light could not be placed, or did not brighten the water"
                    + " source enough, so the water would freeze; place a torch by the spot or pick a"
                    + " warmer place";
            default -> humanize(reason.name());
        };
    }
    public static Component setupPlayer(FarmTaskOutcome outcome) {
        if (outcome == null) {
            return Component.translatable("message.playerengine.farming.setup.cancelled");
        }
        if (!outcome.terminal()) {
            return Component.translatable("message.playerengine.farming.setup.not_started");
        }
        if (outcome.successful()) {
            String key = isIndexDegraded(outcome)
                    ? "message.playerengine.farming.setup.success_index_degraded"
                    : "message.playerengine.farming.setup.success";
            return Component.translatable(
                    key,
                    formatCenter(outcome.center()),
                    outcome.cleared(),
                    outcome.filled(),
                    outcome.tilled());
        }
        Component phase = Component.translatable(phaseKey(outcome.phase()));
        Component reason = Component.translatable(setupPlayerReasonKey(outcome));
        if (exactSetupPlayerResultKey(outcome) != null) {
            return Component.translatable(
                    exactSetupPlayerResultKey(outcome),
                    formatCenter(outcome.center()),
                    phase,
                    reason);
        }
        MutableComponent result;
        if (outcome.center() == null) {
            result = Component.translatable(
                    "message.playerengine.farming.setup.failed", phase, reason);
        } else {
            result = Component.translatable(
                    "message.playerengine.farming.setup.failed_at",
                    formatCenter(outcome.center()),
                    phase,
                    reason,
                    outcome.cleared(),
                    outcome.filled(),
                    outcome.tilled());
        }
        if (outcome.returnStatus().incomplete()
                && outcome.reason() != FarmTaskReason.RESOURCE_RETURN_FAILED) {
            result.append(" ").append(Component.translatable(
                    "message.playerengine.farming.setup.return_incomplete"));
        }
        return result;
    }

    public static String setupModel(FarmTaskOutcome outcome) {
        if (outcome == null) {
            return "farm setup was cancelled before a terminal outcome was recorded";
        }
        if (!outcome.terminal()) {
            return "farm setup could not start because the NPC was not available in-game";
        }
        String center = outcome.center() == null ? "unresolved center" : formatCenter(outcome.center());
        String counts = outcome.cleared() + " cleared, " + outcome.filled() + " filled, "
                + outcome.tilled() + " tilled";
        if (outcome.successful()) {
            String result = "farm setup succeeded at " + center + " (" + counts + ")";
            if (isIndexDegraded(outcome)) {
                result += "; the waypoint JSON was saved but EllieGPS indexing is degraded";
            }
            return bound(result, MAX_MODEL_LENGTH);
        }
        if (isExactSiteReason(outcome.reason())) {
            String result = "farm setup rejected the requested fixed 9x9 footprint centered at "
                    + center + " during " + humanize(outcome.phase().name()) + ": "
                    + setupFailureReasonForModel(outcome);
            if (outcome.cleared() == 0 && outcome.filled() == 0 && outcome.tilled() == 0) {
                result += "; no blocks were changed";
            } else {
                result += " (" + counts + ")";
            }
            result += "; retrying this exact center unchanged will fail again; choose another dry, clear 9x9 center or run coordinate-less setup_farm for automatic nearby selection";
            return bound(result, MAX_MODEL_LENGTH);
        }
        String result = "farm setup failed at " + center + " during "
                + humanize(outcome.phase().name()) + ": "
                + setupFailureReasonForModel(outcome)
                + " (" + counts + ")";
        if (outcome.returnStatus().incomplete()
                && outcome.reason() != FarmTaskReason.RESOURCE_RETURN_FAILED) {
            result += "; the NPC could not return to the selected surface site and may still be away from the plot";
        }
        return bound(result, MAX_MODEL_LENGTH);
    }

    static String setupFailureReasonForModel(FarmTaskOutcome outcome) {
        if (outcome != null
                && outcome.reason() == FarmTaskReason.RESOURCE_RETURN_FAILED) {
            return "resource acquisition succeeded, but return to the selected surface site failed";
        }
        if (outcome != null
                && outcome.phase() == FarmTaskPhase.ACQUIRE_RESOURCES
                && outcome.reason() == FarmTaskReason.INTERACTION_DENIED) {
            return "water pickup produced no verified water-bucket inventory change";
        }
        if (outcome != null
                && outcome.phase() == FarmTaskPhase.PLACE_WATER
                && outcome.reason() == FarmTaskReason.INTERACTION_DENIED) {
            return "water placement produced no verified source or bucket-inventory change";
        }
        if (outcome != null
                && outcome.reason() == FarmTaskReason.REPAIR_TOOL_UNAVAILABLE) {
            return "required farm-repair tools were not present in inventory or EllieGPS storage and could not be crafted";
        }
        if (outcome != null && isExactSiteReason(outcome.reason())) {
            return switch (outcome.reason()) {
                case EXACT_SITE_UNSAFE_SUPPORT ->
                        "the footprint lacks safe solid support beneath at least one plot cell";
                case EXACT_SITE_UNSAFE_OBSTRUCTION ->
                        "the footprint contains a block entity, unbreakable block, or falling-block hazard";
                case EXACT_SITE_FLUID_CONFLICT ->
                        "the footprint contains fluid outside the permitted center water cell";
                case EXACT_SITE_CROP_CONFLICT ->
                        "the footprint contains a crop outside a supported farmland planting cell";
                case EXACT_SITE_REPAIR_LIMIT_EXCEEDED ->
                        "the footprint needs repairs in more than 16 surface columns";
                case EXACT_SITE_NO_SAFE_STANCE ->
                        "the footprint has no safe farm-level stance for the required work";
                case EXACT_SITE_FREEZE_RISK ->
                        "the center water would freeze at this exact site";
                default -> "the requested footprint failed an exact-site safety gate";
            };
        }
        if (outcome != null && outcome.reason() == FarmTaskReason.WATER_EVAPORATES) {
            return "water cannot remain placed in this ultra-warm dimension; choose a different dimension";
        }
        if (outcome != null && outcome.reason() == FarmTaskReason.NO_SUITABLE_SITE) {
            return "automatic nearby selection found no safe, sufficiently flat grass site";
        }
        FarmTaskReason reason = outcome == null || outcome.reason() == null
                ? FarmTaskReason.INTERNAL_CONTRACT_FAILURE
                : outcome.reason();
        return bound(humanize(reason.name()), MAX_REASON_LENGTH);
    }

    static boolean isExactSiteReason(FarmTaskReason reason) {
        return reason == FarmTaskReason.EXACT_SITE_UNSAFE_SUPPORT
                || reason == FarmTaskReason.EXACT_SITE_UNSAFE_OBSTRUCTION
                || reason == FarmTaskReason.EXACT_SITE_FLUID_CONFLICT
                || reason == FarmTaskReason.EXACT_SITE_CROP_CONFLICT
                || reason == FarmTaskReason.EXACT_SITE_REPAIR_LIMIT_EXCEEDED
                || reason == FarmTaskReason.EXACT_SITE_NO_SAFE_STANCE
                || reason == FarmTaskReason.EXACT_SITE_FREEZE_RISK;
    }

    /** Package-visible keyed-result seam used by the contract self-test. */
    static String exactSetupPlayerResultKey(FarmTaskOutcome outcome) {
        return outcome != null && isExactSiteReason(outcome.reason())
                ? "message.playerengine.farming.setup.exact_rejected_at"
                : null;
    }

    public static boolean isIndexDegraded(FarmTaskOutcome outcome) {
        if (outcome == null || outcome.waypointResult() == null) {
            return false;
        }
        WaypointMutationStatus status = outcome.waypointResult().status();
        return status == WaypointMutationStatus.COMMITTED_INDEX_DEGRADED
                || status == WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED
                || status == WaypointMutationStatus.NOT_FOUND_INDEX_DEGRADED;
    }

    public static Component harvestPlayer(HarvestFarmOutcome outcome) {
        if (outcome == null) {
            return Component.translatable("message.playerengine.farming.harvest.cancelled");
        }
        if (!outcome.terminal()) {
            return Component.translatable("message.playerengine.farming.harvest.not_started");
        }
        MutableComponent result;
        if (outcome.successful()) {
            result = Component.translatable(
                    harvestBasePlayerKey(outcome),
                    formatCenter(outcome.center()),
                    outcome.matureFound(),
                    outcome.harvested(),
                    outcome.raceSkipped(),
                    outcome.denied());
        } else if (outcome.center() == null) {
            result = Component.translatable(
                    "message.playerengine.farming.harvest.failed",
                    Component.translatable(phaseKey(outcome.phase())),
                    Component.translatable(reasonKey(outcome.reason())));
        } else {
            result = Component.translatable(
                    "message.playerengine.farming.harvest.failed_at",
                    formatCenter(outcome.center()),
                    Component.translatable(phaseKey(outcome.phase())),
                    Component.translatable(reasonKey(outcome.reason())),
                    outcome.matureFound(),
                    outcome.harvested(),
                    outcome.raceSkipped(),
                    outcome.denied());
        }
        if (outcome.pickupItemUnitsLeft() > 0) {
            result.append(" ").append(Component.translatable(
                    "message.playerengine.farming.harvest.pickup_incomplete",
                    outcome.pickupItemUnitsLeft()));
        }
        if (outcome.pickupEntityOverflow()) {
            result.append(" ").append(Component.translatable(
                    "message.playerengine.farming.harvest.pickup_overflow"));
        }
        if (isIndexDegraded(outcome)) {
            result.append(" ").append(Component.translatable(
                    "message.playerengine.farming.harvest.index_degraded"));
        }
        return result;
    }

    static String harvestBasePlayerKey(HarvestFarmOutcome outcome) {
        if (outcome == null) {
            return "message.playerengine.farming.harvest.cancelled";
        }
        if (!outcome.terminal()) {
            return "message.playerengine.farming.harvest.not_started";
        }
        if (outcome.successful()) {
            return "message.playerengine.farming.harvest.success";
        }
        return outcome.center() == null
                ? "message.playerengine.farming.harvest.failed"
                : "message.playerengine.farming.harvest.failed_at";
    }

    public static HarvestCompletion harvestCompletion(HarvestFarmOutcome outcome) {
        if (outcome == null || !outcome.terminal() || !outcome.successful()) {
            return HarvestCompletion.ERROR;
        }
        return outcome.raceSkipped() > 0
                || outcome.pickupItemUnitsLeft() > 0
                || outcome.pickupEntityOverflow()
                || isIndexDegraded(outcome)
                ? HarvestCompletion.NOTE
                : HarvestCompletion.INFO;
    }

    public static String harvestModel(HarvestFarmOutcome outcome) {
        if (outcome == null) {
            return "farm harvest was cancelled before a terminal outcome was recorded";
        }
        if (!outcome.terminal()) {
            return "farm harvest could not start because the NPC was not available in-game";
        }
        String center = outcome.center() == null
                ? "unresolved center"
                : formatCenter(outcome.center());
        String waypointStatus = outcome.waypointResult() == null
                ? "not_attempted"
                : outcome.waypointResult().status().name().toLowerCase(Locale.ROOT);
        String counts = "phase=" + outcome.phase().name().toLowerCase(Locale.ROOT)
                + " waypoint=" + waypointStatus
                + " mature=" + outcome.matureFound()
                + " harvested=" + outcome.harvested()
                + " raceSkipped=" + outcome.raceSkipped()
                + " denied=" + outcome.denied();
        StringBuilder result = new StringBuilder(outcome.successful()
                ? "farm harvest succeeded at " + center + " (" + counts + ")"
                : "farm harvest failed at " + center + " during "
                + humanize(outcome.phase().name()) + ": "
                + bound(humanize(outcome.reason().name()), MAX_REASON_LENGTH)
                + " (" + counts + ")");
        if (outcome.pickupItemUnitsLeft() > 0) {
            result.append("; at least ")
                    .append(outcome.pickupItemUnitsLeft())
                    .append(" newly dropped item units remain nearby");
        }
        if (outcome.pickupEntityOverflow()) {
            result.append("; additional new drop entities remain beyond the scan cap");
        }
        if (isIndexDegraded(outcome)) {
            result.append("; EllieGPS search indexing is degraded");
        }
        return bound(result.toString(), MAX_MODEL_LENGTH);
    }

    public static boolean isIndexDegraded(HarvestFarmOutcome outcome) {
        if (outcome == null || outcome.waypointResult() == null) {
            return false;
        }
        WaypointMutationStatus status = outcome.waypointResult().status();
        return status == WaypointMutationStatus.COMMITTED_INDEX_DEGRADED
                || status == WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED
                || status == WaypointMutationStatus.NOT_FOUND_INDEX_DEGRADED;
    }

    public static String phaseKey(FarmTaskPhase phase) {
        FarmTaskPhase safe = phase == null ? FarmTaskPhase.FAILED : phase;
        return "message.playerengine.farming.phase."
                + safe.name().toLowerCase(Locale.ROOT);
    }

    public static String reasonKey(FarmTaskReason reason) {
        FarmTaskReason safe = reason == null
                ? FarmTaskReason.INTERNAL_CONTRACT_FAILURE
                : reason;
        return "message.playerengine.farming.reason."
                + safe.name().toLowerCase(Locale.ROOT);
    }

    static String setupPlayerReasonKey(FarmTaskOutcome outcome) {
        if (outcome != null
                && outcome.phase() == FarmTaskPhase.ACQUIRE_RESOURCES
                && outcome.reason() == FarmTaskReason.INTERACTION_DENIED) {
            return "message.playerengine.farming.reason.water_pickup_no_change";
        }
        if (outcome != null
                && outcome.phase() == FarmTaskPhase.PLACE_WATER
                && outcome.reason() == FarmTaskReason.INTERACTION_DENIED) {
            return "message.playerengine.farming.reason.water_placement_no_change";
        }
        return reasonKey(outcome == null ? null : outcome.reason());
    }

    public static String formatCenter(BlockPos center) {
        if (center == null) {
            return "? ? ?";
        }
        return bound(center.getX() + " " + center.getY() + " " + center.getZ(),
                MAX_IDENTIFIER_LENGTH);
    }

    public static String bound(String value, int maximum) {
        String safe = value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').strip();
        return safe.length() <= maximum ? safe : safe.substring(0, maximum);
    }

    private static String humanize(String token) {
        return token.toLowerCase(Locale.ROOT).replace('_', ' ');
    }
}
