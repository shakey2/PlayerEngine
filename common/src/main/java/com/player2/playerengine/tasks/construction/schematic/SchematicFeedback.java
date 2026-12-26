package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/** Audience-separated, bounded command feedback for reviewed schematic operations. */
public final class SchematicFeedback {
    public static final int MAX_MODEL_LENGTH = 512;
    private static final int MAX_PLAYER_RESIDUE_NOTES = 4;
    private static final int MAX_MODEL_TOKEN_NOTES = 8;

    private SchematicFeedback() {}

    static Component obstructionWaitingPlayer() {
        return Component.translatable("command.playerengine.schematic.entity_wait");
    }

    static String obstructionWaitingModel() {
        return "placement is temporarily blocked by an entity; waiting for space and may use one safe empty-hand nudge";
    }

    static String nudgeReservationModel() {
        return "one empty-hand nudge may have been attempted; movement of the blocker is unconfirmed";
    }

    static String modelReason(SchematicBuildOutcome.Status status, String reasonToken) {
        return SchematicPlacementObstruction.TIMEOUT.equals(reasonToken)
                ? "an entity kept blocking placement after the bounded wait" : modelReason(status);
    }

    private static Component reasonComponent(SchematicBuildOutcome.Status status, String reasonToken) {
        return SchematicPlacementObstruction.TIMEOUT.equals(reasonToken)
                ? Component.translatable("command.playerengine.schematic.reason.entity_obstructed")
                : reasonComponent(status);
    }

    public enum Completion {
        INFO,
        NOTE,
        ERROR
    }

    public static Component selectedBuildPlayer(SchematicCatalogEntry entry) {
        SchematicBlueprint.Dimensions dimensions = entry.dimensions();
        return Component.translatable(
                "command.playerengine.build.selected",
                name(entry), dimensions.width(), dimensions.height(), dimensions.depth());
    }

    public static Component selectedRepairPlayer(SchematicCatalogEntry entry, BlockPos origin) {
        return Component.translatable(
                "command.playerengine.repair_structure.selected", name(entry), formatPosition(origin));
    }

    /** Fixed, query-free selection note queued for the model while the root is still running. */
    public static String selectedBuildModel(SchematicCatalogEntry entry) {
        if (entry == null) {
            return "selected a reviewed schematic and started bounded build preparation; it is not complete";
        }
        SchematicBlueprint.Dimensions dimensions = entry.dimensions();
        return bound("selected " + reviewedName(entry) + " ("
                + dimensions.width() + " x " + dimensions.height() + " x " + dimensions.depth()
                + "); bounded build preparation has started, but the structure is not complete");
    }

    /** Fixed, query-free inspection note queued for the model while repair selection is validated. */
    public static String selectedRepairModel(SchematicCatalogEntry entry, BlockPos origin) {
        return bound("selected " + reviewedName(entry) + " at " + formatPosition(origin)
                + " for bounded inspection; no repair or completion has been claimed yet");
    }

    /** Keyed, detail-free rejection feedback for the exact requested new-build site. */
    public static Component siteRejectedBuildPlayer(
            SchematicCatalogEntry entry, SchematicBuildSiteSelector.Selection selection) {
        if (selection == null || selection.dominantRejectionCategory() == null) {
            return Component.translatable("command.playerengine.build.exact_site_unavailable", name(entry));
        }
        return Component.translatable(
                "command.playerengine.build.exact_site_unavailable_typed",
                name(entry),
                rejectionComponent(selection.dominantRejectionCategory()),
                actionComponent(selection.allowedNextAction(), false));
    }

    /** Keyed rejection feedback for a saved repair target whose fixed site failed proof. */
    public static Component siteRejectedRepairPlayer(
            SchematicCatalogEntry entry, SchematicBuildSiteSelector.Selection selection) {
        return Component.translatable(
                "command.playerengine.repair_structure.site_unavailable",
                name(entry),
                rejectionComponent(selection == null ? null : selection.dominantRejectionCategory()),
                actionComponent(selection == null ? SchematicBuildSiteSelector.NextAction.NONE
                        : selection.allowedNextAction(), true));
    }

    /**
     * Bounded model rejection derived only from typed selector evidence. Representative block and
     * payload details are deliberately excluded from this egress surface.
     */
    public static String siteRejectedModel(
            SchematicBuildSiteSelector.Selection selection, boolean savedRepairTarget) {
        if (selection == null) {
            return savedRepairTarget
                    ? "the saved repair target could not be safely re-proved; no repair was started; repairEligible=true"
                    : "the exact requested site could not be safely proved; no relocation was attempted; no build was started; repairEligible=false";
        }
        SchematicBuildSiteSelector.RejectionReason dominant = selection.dominantRejectionCategory();
        SchematicBuildSiteSelector.NextAction action = selection.allowedNextAction();
        String actionToken = action == SchematicBuildSiteSelector.NextAction.RETRY_DIFFERENT_SITE
                ? savedRepairTarget ? "review_fixed_site" : "choose_explicit_site"
                : enumToken(action);
        StringJoiner histogram = new StringJoiner(",");
        Map<SchematicBuildSiteSelector.RejectionReason, Integer> counts = selection.rejectionHistogram();
        for (SchematicBuildSiteSelector.RejectionReason reason
                : SchematicBuildSiteSelector.RejectionReason.values()) {
            int count = counts.getOrDefault(reason, 0);
            if (count > 0) histogram.add(enumToken(reason) + ":" + count);
        }
        String operation = savedRepairTarget ? "repair" : "build";
        return bound((savedRepairTarget
                ? "the saved repair target could not be safely re-proved"
                : "the exact requested site could not be safely proved; no relocation was attempted")
                + "; no " + operation + " was started; status=" + enumToken(selection.status())
                + "; dominant rejection=" + (dominant == null ? "unknown" : enumToken(dominant))
                + "; rejection histogram=" + (histogram.length() == 0 ? "none" : histogram)
                + "; allowed next action=" + actionToken
                + "; repairEligible=" + savedRepairTarget);
    }

    public static Component trackingStartedPlayer(SchematicCatalogEntry entry, BlockPos origin) {
        return Component.translatable(
                "command.playerengine.build.tracking_started", name(entry), formatPosition(origin));
    }

    public static Component trackingIndexDegradedPlayer(BlockPos origin) {
        return Component.translatable(
                "command.playerengine.build.tracking_index_degraded", formatPosition(origin));
    }

    public static String trackingIndexDegradedModel(BlockPos origin) {
        return bound("EllieGPS indexing for the schematic waypoint at " + formatPosition(origin)
                + " is degraded; the durable operation remains authoritative, but lookup may lag");
    }

    public static Component repairStartedPlayer(SchematicCatalogEntry entry, BlockPos origin) {
        return Component.translatable(
                "command.playerengine.repair_structure.started", name(entry), formatPosition(origin));
    }

    public static String trackingStartedModel(SchematicCatalogEntry entry, BlockPos origin) {
        return bound("building " + reviewedName(entry) + " at " + formatPosition(origin)
                + " is now durably tracked as unfinished in EllieGPS; construction has started, not completed");
    }

    public static String repairStartedModel(SchematicCatalogEntry entry, BlockPos origin) {
        return bound("manual repair of " + reviewedName(entry) + " at " + formatPosition(origin)
                + " is now durably marked in progress; mutation may begin, but repair is not complete");
    }

    public static Component buildPlayer(SchematicCatalogEntry entry, SchematicBuildOutcome outcome) {
        Component name = name(entry);
        if (outcome == null) {
            return Component.translatable(
                    "command.playerengine.build.failed", name, reasonComponent(null));
        }
        if (outcome.truth() != null) return terminalPlayer(outcome.truth());
        MutableComponent result;
        if (outcome.status() == SchematicBuildOutcome.Status.SUCCESS) {
            result = promotionPending(outcome)
                    ? Component.translatable("command.playerengine.build.promotion_pending", name)
                    : Component.translatable(
                            "command.playerengine.build.completed",
                            name,
                            formatPosition(outcome.origin()),
                            facing(outcome.rotationToken()));
        } else if (outcome.status() == SchematicBuildOutcome.Status.RESOURCE_DEFICIT) {
            result = Component.translatable("command.playerengine.build.materials_unavailable", name);
        } else if (outcome.status() == SchematicBuildOutcome.Status.CANCELLED) {
            result = Component.translatable("command.playerengine.build.cancelled", name);
        } else {
            result = Component.translatable(
                    "command.playerengine.build.failed", name, reasonComponent(outcome.status(), outcome.reasonToken()));
        }
        if (!outcome.successful() && outcome.completedUnits() > 0) {
            result.append(" ").append(Component.translatable(
                    "command.playerengine.build.partial_preserved", name));
            result.append(" ").append(Component.translatable(
                    "command.playerengine.build.unfinished_saved",
                    name, formatPosition(outcome.origin())));
        }
        appendPlayerCaveats(result, outcome, false);
        appendTerminalOwner(result, outcome.truth());
        return result;
    }

    public static Component repairPlayer(SchematicCatalogEntry entry, SchematicBuildOutcome outcome) {
        Component name = name(entry);
        BlockPos origin = outcome == null ? null : outcome.origin();
        if (outcome == null) {
            return Component.translatable(
                    "command.playerengine.repair_structure.failed", name, reasonComponent(null));
        }
        if (outcome.truth() != null) return terminalPlayer(outcome.truth());
        MutableComponent result;
        if (outcome.status() == SchematicBuildOutcome.Status.ALREADY_INTACT) {
            result = Component.translatable(
                    "command.playerengine.repair_structure.already_intact",
                    name, formatPosition(origin));
        } else if (outcome.status() == SchematicBuildOutcome.Status.SUCCESS) {
            result = promotionPending(outcome)
                    ? Component.translatable("command.playerengine.repair_structure.promotion_pending", name)
                    : Component.translatable(
                            "command.playerengine.repair_structure.completed",
                            name, formatPosition(origin));
        } else if (outcome.status() == SchematicBuildOutcome.Status.FOREIGN_CONFLICT
                || outcome.status() == SchematicBuildOutcome.Status.UNSAFE) {
            result = Component.translatable(
                    "command.playerengine.repair_structure.conflict",
                    name, formatPosition(origin));
        } else {
            result = Component.translatable(
                    "command.playerengine.repair_structure.failed", name, reasonComponent(outcome.status(), outcome.reasonToken()));
        }
        appendPlayerCaveats(result, outcome, true);
        appendTerminalOwner(result, outcome.truth());
        return result;
    }

    public static String buildModel(SchematicCatalogEntry entry, SchematicBuildOutcome outcome) {
        String label = reviewedName(entry);
        if (outcome == null) {
            return "the reviewed schematic build did not produce a terminal outcome";
        }
        if (outcome.truth() != null) return terminalModel(outcome.truth());
        String counts = outcome.completedUnits() + " of " + outcome.totalUnits() + " logical units verified";
        String result;
        if (outcome.status() == SchematicBuildOutcome.Status.SUCCESS) {
            result = "finished " + label + " at " + formatPosition(outcome.origin())
                    + " facing " + outcome.rotationToken().toLowerCase(Locale.ROOT)
                    + " (" + counts + ")";
        } else {
            result = "building " + label + " stopped safely: "
                    + modelReason(outcome.status(), outcome.reasonToken()) + " (" + counts + ")";
        }
        if (promotionPending(outcome)) {
            result += "; the physical build is complete but EllieGPS still lists it as in progress";
        }
        result += residueNote(outcome);
        if (!outcome.successful() && outcome.completedUnits() > 0) {
            result += "; verified completed cells were preserved for manual repair";
        }
        result += degradationNote(outcome);
        result += typedTerminalAttribution(outcome.truth());
        return bound(result);
    }

    public static String repairModel(SchematicCatalogEntry entry, SchematicBuildOutcome outcome) {
        String label = reviewedName(entry);
        if (outcome == null) {
            return "the reviewed schematic repair did not produce a terminal outcome";
        }
        if (outcome.truth() != null) return terminalModel(outcome.truth());
        String result;
        if (outcome.status() == SchematicBuildOutcome.Status.ALREADY_INTACT) {
            result = label + " at " + formatPosition(outcome.origin()) + " is already intact";
        } else if (outcome.status() == SchematicBuildOutcome.Status.SUCCESS) {
            result = "repaired " + label + " at " + formatPosition(outcome.origin())
                    + " (" + outcome.completedUnits() + " of " + outcome.totalUnits()
                    + " logical units verified)";
        } else {
            result = "repairing " + label + " stopped safely: " + modelReason(outcome.status(), outcome.reasonToken())
                    + " (" + outcome.completedUnits() + " of " + outcome.totalUnits()
                    + " logical units verified)";
        }
        if (promotionPending(outcome)) {
            result += "; the physical repair is complete but EllieGPS still lists it as in progress";
        }
        result += residueNote(outcome);
        result += degradationNote(outcome);
        result += typedTerminalAttribution(outcome.truth());
        return bound(result);
    }

    public static Completion completion(SchematicBuildOutcome outcome) {
        if (outcome == null) {
            return Completion.ERROR;
        }
        SchematicBuildTruth truth = outcome.truth();
        if (truth != null) {
            if (!terminalSuccessful(truth)) return Completion.ERROR;
            return truthPromotionPending(truth)
                    || !truth.residueTokens().isEmpty()
                    || !truth.degradationTokens().isEmpty()
                    ? Completion.NOTE : Completion.INFO;
        }
        if (!outcome.successful()) return Completion.ERROR;
        return promotionPending(outcome)
                || !outcome.residueTokens().isEmpty()
                || !outcome.degradationTokens().isEmpty()
                ? Completion.NOTE
                : Completion.INFO;
    }

    /** The compass word of a finished build, in the player's language. */
    private static Component facing(String rotationToken) {
        String token = rotationToken.toLowerCase(Locale.ROOT);
        return switch (token) {
            case "north", "east", "south", "west" ->
                    Component.translatable("command.playerengine.build.facing." + token);
            default -> Component.literal(token);
        };
    }

    /** Renders a restart-safe player terminal message solely from the durable typed envelope. */
    public static Component terminalPlayer(SchematicBuildTruth truth) {
        if (truth == null) return Component.translatable("message.playerengine.recovery.terminal_failure");
        Component name = Component.translatable(truth.structure().playerNameKey());
        String position = formatPosition(truth.origin());
        SchematicBuildOutcome.Status status = SchematicBuildOutcome.Status.valueOf(truth.status().name());
        MutableComponent result;
        if (truth.mode() == SchematicBuildTruth.Mode.NEW_BUILD) {
            if (truth.status() == SchematicBuildTruth.Status.SUCCESS) {
                result = truthPromotionPending(truth)
                        ? Component.translatable("command.playerengine.build.promotion_pending", name)
                        : Component.translatable("command.playerengine.build.completed", name, position,
                        facing(truth.rotationToken()));
            } else if (truth.status() == SchematicBuildTruth.Status.RESOURCE_DEFICIT) {
                result = Component.translatable("command.playerengine.build.materials_unavailable", name);
            } else if (truth.status() == SchematicBuildTruth.Status.CANCELLED) {
                result = Component.translatable("command.playerengine.build.cancelled", name);
            } else {
                result = Component.translatable(
                        "command.playerengine.build.failed", name, reasonComponent(status, truth.reasonToken()));
            }
            if (!terminalSuccessful(truth) && truth.mutationOccurred()) {
                result.append(" ").append(Component.translatable(
                        "command.playerengine.build.partial_preserved", name));
            }
            if (truth.repairEligible()) {
                result.append(" ").append(Component.translatable(
                        "command.playerengine.build.unfinished_saved", name, position));
            }
        } else {
            if (truth.status() == SchematicBuildTruth.Status.ALREADY_INTACT) {
                result = Component.translatable(
                        "command.playerengine.repair_structure.already_intact", name, position);
            } else if (truth.status() == SchematicBuildTruth.Status.SUCCESS) {
                result = truthPromotionPending(truth)
                        ? Component.translatable(
                        "command.playerengine.repair_structure.promotion_pending", name)
                        : Component.translatable(
                        "command.playerengine.repair_structure.completed", name, position);
            } else if (truth.status() == SchematicBuildTruth.Status.FOREIGN_CONFLICT
                    || truth.status() == SchematicBuildTruth.Status.UNSAFE) {
                result = Component.translatable(
                        "command.playerengine.repair_structure.conflict", name, position);
            } else {
                result = Component.translatable(
                        "command.playerengine.repair_structure.failed", name, reasonComponent(status, truth.reasonToken()));
            }
        }
        appendTruthPlayerCaveats(result, truth);
        appendTerminalOwner(result, truth);
        return result;
    }

    /** Renders bounded model feedback from typed fields; raw diagnostics are never accepted here. */
    public static String terminalModel(SchematicBuildTruth truth) {
        if (truth == null) return "the reviewed schematic operation ended without durable terminal truth";
        String operation = truth.mode() == SchematicBuildTruth.Mode.NEW_BUILD ? "build" : "repair";
        String result = terminalSuccessful(truth)
                ? "the reviewed schematic " + operation + " finished"
                : "the reviewed schematic " + operation + " stopped safely: "
                + modelReason(SchematicBuildOutcome.Status.valueOf(truth.status().name()), truth.reasonToken());
        if (truth.degradationTokens().contains(SchematicPlacementObstruction.NUDGE_RESERVED)) {
            result += "; " + nudgeReservationModel();
        }
        result += "; " + truth.completedLogicalUnits() + " of " + truth.totalLogicalUnits()
                + " logical units are verified";
        if (truth.mutationOccurred()) {
            result += "; authenticated mutations recorded " + truth.clearedCount() + " clears, "
                    + truth.placedCount() + " placements, and " + truth.scaffoldCount()
                    + " temporary-support placements";
        }
        if (truthPromotionPending(truth)) {
            result += "; the physical " + operation
                    + " is complete but EllieGPS still lists it as in progress";
        }
        if (truth.repairEligible()) {
            result += "; the unfinished reviewed target remains eligible for explicit repair";
        }
        result += truthResidueNote(truth);
        if (truth.degradationTokens().stream().anyMatch(token ->
                token.equals("waypoint_index_degraded")
                        || token.equals("index_degraded")
                        || token.equals("structure_waypoint_index_degraded"))) {
            result += "; EllieGPS indexing is degraded, so waypoint lookup may lag the durable result";
        }
        if (truth.degradationTokens().stream().anyMatch(token ->
                token.equals("storage_degraded") || token.equals("storage_residue"))) {
            result += "; temporary storage cleanup remains degraded";
        }
        if (!truth.degradationTokens().isEmpty()) {
            result += "; a bounded degradation was recorded";
        }
        result += typedTerminalAttribution(truth);
        return bound(result);
    }

    private static void appendTerminalOwner(MutableComponent result, SchematicBuildTruth truth) {
        if (truth == null) return;
        Component reason = switch (truth.ownerCategory()) {
            case OPERATOR -> Component.translatable("message.playerengine.recovery.reason.owner_cancelled");
            case REPLACEMENT -> Component.translatable("message.playerengine.recovery.reason.replacement");
            case OWNER_DISCONNECTED -> Component.translatable(
                    "message.playerengine.recovery.reason.owner_disconnected");
            case OWNER_DESPAWNED -> Component.translatable(
                    "message.playerengine.recovery.reason.owner_despawned");
            case RUNNER_SHUTDOWN -> Component.translatable(
                    "message.playerengine.recovery.reason.orderly_shutdown");
            default -> null;
        };
        if (reason != null) {
            result.append(" ").append(Component.translatable(
                    "command.playerengine.schematic.terminal_owner", reason));
        }
    }

    private static String typedTerminalAttribution(SchematicBuildTruth truth) {
        if (truth == null) return "";
        return "; cause=" + truth.causeCategory().name().toLowerCase(Locale.ROOT)
                + ", owner=" + truth.ownerCategory().name().toLowerCase(Locale.ROOT);
    }

    private static boolean terminalSuccessful(SchematicBuildTruth truth) {
        return truth.status() == SchematicBuildTruth.Status.SUCCESS
                || truth.status() == SchematicBuildTruth.Status.ALREADY_INTACT;
    }

    private static boolean truthPromotionPending(SchematicBuildTruth truth) {
        return truth.degradationTokens().stream().anyMatch(token ->
                token.equals("waypoint_promotion_pending")
                        || token.equals("waypoint_commit_pending"));
    }

    private static String truthResidueNote(SchematicBuildTruth truth) {
        if (truth == null || truth.residueTokens().isEmpty()) return "";
        boolean storage = truth.residueTokens().stream().anyMatch(SchematicFeedback::storageToken);
        boolean scaffold = truth.residueTokens().stream().anyMatch(token -> !storageToken(token));
        String note = scaffold ? "; owned scaffold residue remains" : "";
        if (storage) note += "; temporary storage residue remains";
        return note;
    }

    private static void appendTruthPlayerCaveats(
            MutableComponent result, SchematicBuildTruth truth) {
        if (truth.degradationTokens().contains(SchematicPlacementObstruction.NUDGE_RESERVED)) {
            result.append(" ").append(Component.translatable("command.playerengine.schematic.nudge_reserved"));
        }
        boolean repair = truth.mode() == SchematicBuildTruth.Mode.MANUAL_REPAIR;
        if (truth.degradationTokens().stream().anyMatch(token -> token.equals("waypoint_index_degraded")
                || token.equals("index_degraded")
                || token.equals("structure_waypoint_index_degraded"))) {
            result.append(" ").append(Component.translatable(
                    repair
                            ? "message.playerengine.elliegps.index_degraded_saved"
                            : "command.playerengine.build.tracking_index_degraded",
                    repair ? new Object[0] : new Object[] {formatPosition(truth.origin())}));
        }
        int shown = 0;
        for (String token : truth.residueTokens()) {
            if (shown++ >= MAX_PLAYER_RESIDUE_NOTES) break;
            result.append(" ").append(Component.translatable(
                    storageToken(token)
                            ? "command.playerengine.build.storage_left"
                            : "command.playerengine.build.scaffold_left",
                    safeToken(residuePositionToken(token)),
                    reasonComponent(SchematicBuildOutcome.Status.valueOf(truth.status().name()))));
        }
    }

    public static String formatPosition(BlockPos position) {
        return position == null
                ? "? ? ?"
                : position.getX() + " " + position.getY() + " " + position.getZ();
    }

    public static String formatPosition(SchematicBuildTruth.Coordinate position) {
        return position == null ? "? ? ?"
                : position.x() + " " + position.y() + " " + position.z();
    }

    static String reasonKey(SchematicBuildOutcome.Status status) {
        SchematicBuildOutcome.Status safe = status == null
                ? SchematicBuildOutcome.Status.INTERNAL_FAILURE
                : status;
        return "command.playerengine.schematic.reason."
                + safe.name().toLowerCase(Locale.ROOT);
    }

    static String modelReason(SchematicBuildOutcome.Status status) {
        SchematicBuildOutcome.Status safe = status == null
                ? SchematicBuildOutcome.Status.INTERNAL_FAILURE
                : status;
        return switch (safe) {
            case SUCCESS -> "the operation completed";
            case ALREADY_INTACT -> "the saved structure was already intact";
            case PARTIAL -> "the operation made only verified partial progress";
            case RESOURCE_DEFICIT -> "required materials were unavailable";
            case FOREIGN_CONFLICT -> "a foreign or protected block conflicted with the reviewed design";
            case UNSAFE -> "the site or live contents failed a safety check";
            case UNLOADED -> "a required area was not loaded";
            case TIMEOUT -> "the bounded operation deadline expired";
            case CANCELLED -> "the operation was cancelled";
            case PERSISTENCE_FAILURE -> "the durable checkpoint or structure record could not be saved";
            case UNSUPPORTED -> "the reviewed catalog content is unsupported by this game version";
            case INTERNAL_FAILURE -> "an internal safety check failed";
        };
    }

    private static Component rejectionComponent(
            SchematicBuildSiteSelector.RejectionReason reason) {
        String suffix = reason == null ? "unknown" : switch (reason) {
            case PAYLOAD_UNSAFE, ROTATED_PAYLOAD_UNSAFE, AIR_BLOCK_ENTITY,
                    REPLACEMENT_PAYLOAD_MISMATCH -> "payload";
            case FINAL_PROTECTED, AIR_CONSTRAINT_PROTECTED, FOOTPRINT_PROTECTED -> "protection";
            case FINAL_UNREADABLE, AIR_CONSTRAINT_UNREADABLE, FOOTPRINT_UNREADABLE -> "unreadable";
            case SCAFFOLD_UNAVAILABLE -> "support";
            case DUPLICATE_TARGET, CLEAR_PLAN_CONFLICT, CLEAR_PLAN_INVALID -> "reviewed_plan";
            case FINAL_CLEAR_UNSAFE, AIR_CONSTRAINT_CLEAR_UNSAFE, FOOTPRINT_CLEAR_UNSAFE,
                    NEIGHBOR_STATE_MUTATION, REMOVAL_CLOSURE_UNSAFE -> "world_physics";
        };
        return Component.translatable("command.playerengine.schematic.rejection." + suffix);
    }

    private static Component actionComponent(
            SchematicBuildSiteSelector.NextAction action, boolean fixedRepairTarget) {
        SchematicBuildSiteSelector.NextAction safe = action == null
                ? SchematicBuildSiteSelector.NextAction.NONE : action;
        String suffix = safe == SchematicBuildSiteSelector.NextAction.RETRY_DIFFERENT_SITE
                ? fixedRepairTarget ? "review_fixed_site" : "choose_explicit_site"
                : enumToken(safe);
        return Component.translatable("command.playerengine.schematic.action." + suffix);
    }

    private static String enumToken(Enum<?> value) {
        return value == null ? "none" : value.name().toLowerCase(Locale.ROOT);
    }

    private static Component reasonComponent(SchematicBuildOutcome.Status status) {
        return Component.translatable(reasonKey(status));
    }

    private static Component name(SchematicCatalogEntry entry) {
        return entry == null
                ? Component.translatable("command.playerengine.schematic.unknown_name")
                : Component.translatable(entry.playerNameKey());
    }

    private static String reviewedName(SchematicCatalogEntry entry) {
        return entry == null ? "the selected reviewed schematic" : entry.canonicalName();
    }

    private static boolean promotionPending(SchematicBuildOutcome outcome) {
        return outcome != null && outcome.degradationTokens().stream()
                .anyMatch(token -> token.equals("waypoint_promotion_pending")
                        || token.equals("waypoint_commit_pending"));
    }

    private static boolean indexDegraded(SchematicBuildOutcome outcome) {
        return outcome != null && outcome.degradationTokens().stream()
                .anyMatch(token -> token.equals("waypoint_index_degraded")
                        || token.equals("index_degraded")
                        || token.equals("structure_waypoint_index_degraded"));
    }

    /** Appends only existing keyed player messages; model-only token detail stays in degradationNote. */
    private static void appendPlayerCaveats(
            MutableComponent result, SchematicBuildOutcome outcome, boolean repair) {
        if (result == null || outcome == null) return;
        if (outcome.degradationTokens().contains(SchematicPlacementObstruction.NUDGE_RESERVED)) {
            result.append(" ").append(Component.translatable("command.playerengine.schematic.nudge_reserved"));
        }
        if (indexDegraded(outcome)) {
            result.append(" ").append(Component.translatable(
                    repair
                            ? "message.playerengine.elliegps.index_degraded_saved"
                            : "command.playerengine.build.tracking_index_degraded",
                    repair ? new Object[0] : new Object[] {formatPosition(outcome.origin())}));
        }
        int shown = 0;
        for (String token : outcome.residueTokens()) {
            if (shown++ >= MAX_PLAYER_RESIDUE_NOTES) break;
            String residueKey = storageToken(token)
                    ? "command.playerengine.build.storage_left"
                    : "command.playerengine.build.scaffold_left";
            result.append(" ").append(Component.translatable(
                    residueKey, safeToken(residuePositionToken(token)),
                    reasonComponent(outcome.status(), outcome.reasonToken())));
        }
    }

    private static String residueNote(SchematicBuildOutcome outcome) {
        if (outcome == null || outcome.residueTokens().isEmpty()) return "";
        java.util.List<String> scaffold = outcome.residueTokens().stream()
                .filter(token -> !storageToken(token))
                .map(SchematicFeedback::residuePositionToken).toList();
        java.util.List<String> storage = outcome.residueTokens().stream()
                .filter(SchematicFeedback::storageToken)
                .map(SchematicFeedback::residuePositionToken).toList();
        String note = "";
        if (!scaffold.isEmpty()) {
            note += "; owned scaffold residue remains at bounded positions "
                    + boundedTokenList(scaffold, MAX_MODEL_TOKEN_NOTES);
        }
        if (!storage.isEmpty()) {
            note += "; temporary storage residue remains at bounded positions "
                    + boundedTokenList(storage, MAX_MODEL_TOKEN_NOTES);
        }
        return note;
    }

    private static boolean storageToken(String token) {
        return token != null && (token.startsWith("storage:") || token.startsWith("storage@"));
    }

    static String residuePositionToken(String token) {
        if (token == null) return null;
        if (token.startsWith("storage:") || token.startsWith("storage@")) return token.substring(8);
        if (token.startsWith("scaffold:") || token.startsWith("scaffold@")) return token.substring(9);
        return token;
    }

    private static String boundedTokenList(java.util.List<String> tokens, int limit) {
        if (tokens == null || tokens.isEmpty() || limit < 1) return "";
        java.util.List<String> safe = tokens.stream().limit(limit)
                .map(SchematicFeedback::safeToken).toList();
        String result = String.join(", ", safe);
        if (tokens.size() > limit) result += ", …";
        return result;
    }

    private static String safeToken(String token) {
        if (token == null || token.isBlank()) return "unknown";
        String safe = token.replaceAll("[^A-Za-z0-9_.:-]", "_");
        return safe.length() <= 64 ? safe : safe.substring(0, 64);
    }

    private static String degradationNote(SchematicBuildOutcome outcome) {
        if (outcome == null) return "";
        String note = "";
        if (indexDegraded(outcome)) {
            note += "; EllieGPS indexing is degraded, so waypoint lookup may lag the durable result";
        }
        if (outcome.degradationTokens().stream().anyMatch(token -> token.equals("storage_degraded")
                || token.equals("storage_residue"))) {
            note += "; temporary storage cleanup remains degraded";
        }
        if (!outcome.degradationTokens().isEmpty()) {
            note += "; durable degradation tokens: "
                    + boundedTokenList(outcome.degradationTokens(), MAX_MODEL_TOKEN_NOTES);
        }
        return note;
    }

    private static String bound(String value) {
        String safe = value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').strip();
        return safe.length() <= MAX_MODEL_LENGTH ? safe : safe.substring(0, MAX_MODEL_LENGTH);
    }
}
