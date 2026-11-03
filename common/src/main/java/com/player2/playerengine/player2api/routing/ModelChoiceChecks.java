package com.player2.playerengine.player2api.routing;

import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The short checks every model choice in a preset file must pass (plan "Model checks", R4). A choice that fails falls
 * back to its base preset's choice, with a warning. Model ids are opaque strings: the checks are a format test, a
 * "not made by Google" prefix test, and membership in the two shipped lists (the patron-only ids and the frontier
 * ids), where a provider id ({@code <listed id>__<provider>}) counts as its model.
 *
 * <p>An id the shipped data does not mention at all is {@link Outcome#UNCHECKED}: accepted (Player2 replaces an
 * unusable suggestion with the player's own default, so the call still works) but reported once as "sent as written,
 * not checked against a catalog".
 */
public final class ModelChoiceChecks {

    public enum Outcome {
        /** Passed every check and the shipped data mentions the id. */
        OK,
        /** Passed every check, but the shipped data never mentions the id: accepted with a warning. */
        UNCHECKED,
        /** Empty, longer than 128 UTF-8 bytes, or holds a control character or whitespace. */
        BAD_FORMAT,
        /** Starts with {@code gemini} or {@code gemma} (ignoring case). */
        GOOGLE,
        /** A patron-only id (or one of its providers) in a non-patron choice. */
        PATRON_ONLY_FOR_NON_PATRON,
        /** A frontier id (priced at 3.70 J/k or more), or one of its providers. */
        FRONTIER;

        public boolean accepted() {
            return this == OK || this == UNCHECKED;
        }

        /** Short operator-facing reason, used in warnings and {@code suggestions list}. */
        public String reason() {
            return switch (this) {
                case OK -> "ok";
                case UNCHECKED -> "not checked against a catalog (sent as written)";
                case BAD_FORMAT -> "not a valid model id (1-128 bytes, no whitespace or control characters)";
                case GOOGLE -> "Google models are not suggested";
                case PATRON_ONLY_FOR_NON_PATRON -> "patron-only model in a non-patron choice";
                case FRONTIER -> "frontier models (3.70 J/k or more) are not suggested";
            };
        }
    }

    private ModelChoiceChecks() {
    }

    /** Checks one choice against the shipped data. */
    public static Outcome check(String id, boolean patronChoice, BuiltinSuggestionData data) {
        return check(id, patronChoice, data.patronOnlyIds(), data.frontierIds(), data::mentions);
    }

    /** Checks one choice against explicit lists; {@code mentioned} answers "does the shipped data name this id". */
    public static Outcome check(String id, boolean patronChoice, Set<String> patronOnlyIds, Set<String> frontierIds,
            Predicate<String> mentioned) {
        if (!Player2RoutingHeaders.isValidModelId(id)) {
            return Outcome.BAD_FORMAT;
        }
        if (isGoogleId(id)) {
            return Outcome.GOOGLE;
        }
        if (!patronChoice && matchesListed(id, patronOnlyIds)) {
            return Outcome.PATRON_ONLY_FOR_NON_PATRON;
        }
        if (isFrontierId(id, frontierIds)) {
            return Outcome.FRONTIER;
        }
        return mentioned.test(id) ? Outcome.OK : Outcome.UNCHECKED;
    }

    /** "Not Google" is the maker, not the host: {@code gemini...} / {@code gemma...} prefixes only. */
    public static boolean isGoogleId(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        return lower.startsWith("gemini") || lower.startsWith("gemma");
    }

    public static boolean isFrontierId(String id, Set<String> frontierIds) {
        return matchesListed(id, frontierIds);
    }

    public static boolean isPatronOnlyId(String id, Set<String> patronOnlyIds) {
        return matchesListed(id, patronOnlyIds);
    }

    /** True when {@code id} is listed, or starts with a listed id followed by {@code __} (a provider id). */
    private static boolean matchesListed(String id, Set<String> listed) {
        if (listed.contains(id)) {
            return true;
        }
        for (String entry : listed) {
            if (id.startsWith(entry + "__")) {
                return true;
            }
        }
        return false;
    }
}
