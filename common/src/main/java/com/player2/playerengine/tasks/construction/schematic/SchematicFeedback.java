package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.schematics.SchematicCatalogEntry;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/** Audience-separated, bounded command feedback for reviewed schematic operations. */
public final class SchematicFeedback {
    public static final int MAX_MODEL_LENGTH = 512;
    private static final int MAX_PLAYER_RESIDUE_NOTES = 4;
    private static final int MAX_MODEL_TOKEN_NOTES = 8;

    private SchematicFeedback() {}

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
        MutableComponent result;
        if (outcome.status() == SchematicBuildOutcome.Status.SUCCESS) {
            result = promotionPending(outcome)
                    ? Component.translatable("command.playerengine.build.promotion_pending", name)
                    : Component.translatable(
                            "command.playerengine.build.completed",
                            name,
                            formatPosition(outcome.origin()),
                            outcome.rotationToken().toLowerCase(Locale.ROOT));
        } else if (outcome.status() == SchematicBuildOutcome.Status.RESOURCE_DEFICIT) {
            result = Component.translatable("command.playerengine.build.materials_unavailable", name);
        } else if (outcome.status() == SchematicBuildOutcome.Status.CANCELLED) {
            result = Component.translatable("command.playerengine.build.cancelled", name);
        } else {
            result = Component.translatable(
                    "command.playerengine.build.failed", name, reasonComponent(outcome.status()));
        }
        if (!outcome.successful() && outcome.completedUnits() > 0) {
            result.append(" ").append(Component.translatable(
                    "command.playerengine.build.partial_preserved", name));
            result.append(" ").append(Component.translatable(
                    "command.playerengine.build.unfinished_saved",
                    name, formatPosition(outcome.origin())));
        }
        appendPlayerCaveats(result, outcome, false);
        return result;
    }

    public static Component repairPlayer(SchematicCatalogEntry entry, SchematicBuildOutcome outcome) {
        Component name = name(entry);
        BlockPos origin = outcome == null ? null : outcome.origin();
        if (outcome == null) {
            return Component.translatable(
                    "command.playerengine.repair_structure.failed", name, reasonComponent(null));
        }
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
                    "command.playerengine.repair_structure.failed", name, reasonComponent(outcome.status()));
        }
        appendPlayerCaveats(result, outcome, true);
        return result;
    }

    public static String buildModel(SchematicCatalogEntry entry, SchematicBuildOutcome outcome) {
        String label = reviewedName(entry);
        if (outcome == null) {
            return "the reviewed schematic build did not produce a terminal outcome";
        }
        String counts = outcome.completedUnits() + " of " + outcome.totalUnits() + " logical units verified";
        String result;
        if (outcome.status() == SchematicBuildOutcome.Status.SUCCESS) {
            result = "finished " + label + " at " + formatPosition(outcome.origin())
                    + " facing " + outcome.rotationToken().toLowerCase(Locale.ROOT)
                    + " (" + counts + ")";
        } else {
            result = "building " + label + " stopped safely: "
                    + modelReason(outcome.status()) + " (" + counts + ")";
        }
        if (promotionPending(outcome)) {
            result += "; the physical build is complete but EllieGPS still lists it as in progress";
        }
        result += residueNote(outcome);
        if (!outcome.successful() && outcome.completedUnits() > 0) {
            result += "; verified completed cells were preserved for manual repair";
        }
        result += degradationNote(outcome);
        return bound(result);
    }

    public static String repairModel(SchematicCatalogEntry entry, SchematicBuildOutcome outcome) {
        String label = reviewedName(entry);
        if (outcome == null) {
            return "the reviewed schematic repair did not produce a terminal outcome";
        }
        String result;
        if (outcome.status() == SchematicBuildOutcome.Status.ALREADY_INTACT) {
            result = label + " at " + formatPosition(outcome.origin()) + " is already intact";
        } else if (outcome.status() == SchematicBuildOutcome.Status.SUCCESS) {
            result = "repaired " + label + " at " + formatPosition(outcome.origin())
                    + " (" + outcome.completedUnits() + " of " + outcome.totalUnits()
                    + " logical units verified)";
        } else {
            result = "repairing " + label + " stopped safely: " + modelReason(outcome.status())
                    + " (" + outcome.completedUnits() + " of " + outcome.totalUnits()
                    + " logical units verified)";
        }
        if (promotionPending(outcome)) {
            result += "; the physical repair is complete but EllieGPS still lists it as in progress";
        }
        result += residueNote(outcome);
        result += degradationNote(outcome);
        return bound(result);
    }

    public static Completion completion(SchematicBuildOutcome outcome) {
        if (outcome == null || !outcome.successful()) {
            return Completion.ERROR;
        }
        return promotionPending(outcome)
                || !outcome.residueTokens().isEmpty()
                || !outcome.degradationTokens().isEmpty()
                ? Completion.NOTE
                : Completion.INFO;
    }

    public static String formatPosition(BlockPos position) {
        return position == null
                ? "? ? ?"
                : position.getX() + " " + position.getY() + " " + position.getZ();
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
                    reasonComponent(outcome.status())));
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
