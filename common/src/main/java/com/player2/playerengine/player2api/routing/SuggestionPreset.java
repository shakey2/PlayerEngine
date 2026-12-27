package com.player2.playerengine.player2api.routing;

import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One loaded suggestion preset: seven features, each with a non-patron and a patron model id (R3). Immutable.
 *
 * <p>The label is either a translation key ({@code nameKey}: every built-in, and a replacement file that left
 * {@code name} out) or literal text ({@code name}); the kind does not depend on the origin (R7). Exactly one of
 * the two is non-null.
 */
public final class SuggestionPreset {

    /** The pair of suggestions for one feature. Both ids are always present (no "send nothing" choice exists). */
    public record Choice(String nonPatron, String patron) {
        public Choice {
            Objects.requireNonNull(nonPatron, "nonPatron");
            Objects.requireNonNull(patron, "patron");
        }

        public String select(boolean patronColumn) {
            return patronColumn ? patron : nonPatron;
        }
    }

    private final String id;
    private final ModelSuggestionStore.PresetOrigin origin;
    private final @Nullable String nameKey;
    private final @Nullable String name;
    private final String description;
    private final String basedOn;
    private final Map<Player2Feature, Choice> choices;
    private final int rejectedChoices;
    private final int uncheckedChoices;
    private final List<String> warnings;

    SuggestionPreset(String id, ModelSuggestionStore.PresetOrigin origin, @Nullable String nameKey,
            @Nullable String name, String description, String basedOn, Map<Player2Feature, Choice> choices,
            int rejectedChoices, int uncheckedChoices, List<String> warnings) {
        if ((nameKey == null) == (name == null)) {
            throw new IllegalArgumentException("exactly one of nameKey and name must be set");
        }
        if (choices.size() != Player2Feature.values().length) {
            throw new IllegalArgumentException("a preset needs a choice for every feature");
        }
        this.id = id;
        this.origin = origin;
        this.nameKey = nameKey;
        this.name = name;
        this.description = description == null ? "" : description;
        this.basedOn = basedOn;
        this.choices = Collections.unmodifiableMap(new EnumMap<>(choices));
        this.rejectedChoices = rejectedChoices;
        this.uncheckedChoices = uncheckedChoices;
        this.warnings = List.copyOf(warnings);
    }

    public String id() {
        return id;
    }

    public ModelSuggestionStore.PresetOrigin origin() {
        return origin;
    }

    public @Nullable String nameKey() {
        return nameKey;
    }

    public @Nullable String name() {
        return name;
    }

    public String description() {
        return description;
    }

    /** The built-in preset this one started from (its own id for a built-in or a replacement). */
    public String basedOn() {
        return basedOn;
    }

    public Choice choice(Player2Feature feature) {
        return choices.get(feature);
    }

    /** Choices that were given in a file and rejected by the Model checks (each fell back to the base's choice). */
    public int rejectedChoices() {
        return rejectedChoices;
    }

    /** Choices (of the 14) whose id the shipped data does not mention: sent as written, never checked. */
    public int uncheckedChoices() {
        return uncheckedChoices;
    }

    /** Load warnings for this preset (bounded; operator status and {@code suggestions list} only). */
    public List<String> warnings() {
        return warnings;
    }

    public ModelSuggestionStore.PresetMenuEntry menuEntry() {
        return new ModelSuggestionStore.PresetMenuEntry(id, origin, nameKey, name, description);
    }

    /**
     * Appends the canonical text form hashed into the list identity (R6): id, origin, label, description, base, choices.
     * Every variable string (id, label, description, base, choice ids) is length-prefixed, so no value can imitate a
     * separator and move text from one field into the next.
     */
    void appendCanonical(StringBuilder out) {
        out.append("preset{");
        appendPrefixed(out, id);
        out.append('|').append(origin.name())
                .append('|').append(nameKey != null ? "k" : "n")
                .append(':');
        appendPrefixed(out, nameKey != null ? nameKey : name);
        out.append('|');
        appendPrefixed(out, description);
        out.append('|');
        appendPrefixed(out, basedOn);
        for (Player2Feature feature : Player2Feature.values()) {
            Choice choice = choices.get(feature);
            out.append('|').append(feature.key()).append('=');
            appendPrefixed(out, choice.nonPatron());
            out.append(',');
            appendPrefixed(out, choice.patron());
        }
        out.append("}\n");
    }

    private static void appendPrefixed(StringBuilder out, String value) {
        out.append(value.length()).append(':').append(value);
    }
}
