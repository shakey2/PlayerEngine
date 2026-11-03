package com.player2.playerengine.player2api.routing;

import org.jetbrains.annotations.Nullable;

import java.time.DayOfWeek;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Immutable surge schedule: per model id, the UTC windows in which the model costs more, and the other provider of
 * the same model to suggest instead ({@code target}, or {@code null} when no flat provider is cheaper, so the model
 * stays put). Built from the built-in data plus the per-model overrides of {@code surge_schedule.json}.
 *
 * <p>Pure data: nothing in here reads a clock or a time zone. Windows are evaluated by the caller on an
 * {@link OffsetDateTime} in {@link ZoneOffset#UTC}.
 */
public final class SurgeSchedule {

    private static final SurgeSchedule EMPTY = new SurgeSchedule(new TreeMap<>());

    /**
     * One UTC window on a set of UTC weekdays, half-open {@code [start, end)} at millisecond precision. Minutes
     * since 00:00; {@code end} may be 1440 ({@code 24:00}). A window that crosses midnight is written as two.
     */
    public record Window(Set<DayOfWeek> days, int startMinute, int endMinute) {
        public Window {
            if (days == null || days.isEmpty()) {
                throw new IllegalArgumentException("window needs at least one day");
            }
            if (startMinute < 0 || endMinute > 24 * 60 || startMinute >= endMinute) {
                throw new IllegalArgumentException("window needs 00:00 <= start < end <= 24:00");
            }
            days = Set.copyOf(EnumSet.copyOf(days));
        }

        /** {@code [start, end)} on the UTC weekday of {@code utc}; the offset must be UTC. */
        public boolean contains(OffsetDateTime utc) {
            if (!ZoneOffset.UTC.equals(utc.getOffset())) {
                throw new IllegalArgumentException("window evaluation needs a UTC instant");
            }
            if (!days.contains(utc.getDayOfWeek())) {
                return false;
            }
            long millisOfDay = utc.toLocalTime().toNanoOfDay() / 1_000_000L;
            return millisOfDay >= startMinute * 60_000L && millisOfDay < endMinute * 60_000L;
        }

        /** {@code "HH:MM"} text of a minute-of-day value, {@code 1440} as {@code "24:00"}. */
        public static String format(int minuteOfDay) {
            return String.format("%02d:%02d", minuteOfDay / 60, minuteOfDay % 60);
        }
    }

    /**
     * Surge rule for one exact model id.
     *
     * @param multiplier informational only ({@code > 0}); the schedule never prices anything
     * @param target     another provider id of the same model, or {@code null} to leave the model on its own provider
     * @param windows    possibly empty: an explicit empty list turns switching off for this model
     */
    public record Rule(String model, double multiplier, @Nullable String target, List<Window> windows) {
        public Rule {
            Objects.requireNonNull(model, "model");
            windows = List.copyOf(windows);
        }

        public boolean inWindow(OffsetDateTime utc) {
            for (Window window : windows) {
                if (window.contains(utc)) {
                    return true;
                }
            }
            return false;
        }
    }

    private final TreeMap<String, Rule> rules;

    private SurgeSchedule(TreeMap<String, Rule> rules) {
        this.rules = rules;
    }

    public static SurgeSchedule empty() {
        return EMPTY;
    }

    /** One rule per model; two rules for the same model are a programming error here (the file parser rejects them). */
    public static SurgeSchedule of(Collection<Rule> rules) {
        TreeMap<String, Rule> map = new TreeMap<>();
        for (Rule rule : rules) {
            if (map.put(rule.model(), rule) != null) {
                throw new IllegalArgumentException("duplicate surge rule for " + rule.model());
            }
        }
        return map.isEmpty() ? EMPTY : new SurgeSchedule(map);
    }

    /** This schedule with every rule of {@code overrides} replacing the rule for the same model. */
    public SurgeSchedule withOverrides(Collection<Rule> overrides) {
        TreeMap<String, Rule> map = new TreeMap<>(rules);
        for (Rule rule : overrides) {
            map.put(rule.model(), rule);
        }
        return map.isEmpty() ? EMPTY : new SurgeSchedule(map);
    }

    /** Exact model-id match only; a provider id never matches the rule of its model. */
    public @Nullable Rule ruleForExactModel(@Nullable String modelId) {
        return modelId == null ? null : rules.get(modelId);
    }

    /** All rules sorted by model id. */
    public List<Rule> rules() {
        return List.copyOf(new ArrayList<>(rules.values()));
    }

    public Map<String, Rule> byModel() {
        return java.util.Collections.unmodifiableMap(rules);
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /** Appends a canonical text form (rules sorted by model id) used by the list identity digest. */
    void appendCanonical(StringBuilder out) {
        out.append("surge{");
        Iterator<Rule> it = rules.values().iterator();
        while (it.hasNext()) {
            Rule rule = it.next();
            out.append(rule.model().length()).append(':').append(rule.model())
                    .append('|').append(Double.toString(rule.multiplier()))
                    .append('|').append(rule.target() == null ? "-" : rule.target().length() + ":" + rule.target())
                    .append('|');
            for (Window window : rule.windows()) {
                EnumSet<DayOfWeek> days = EnumSet.copyOf(window.days());
                for (DayOfWeek day : days) {
                    out.append(day.getValue());
                }
                out.append('@').append(window.startMinute()).append('-').append(window.endMinute()).append(';');
            }
            out.append('\n');
        }
        out.append('}');
    }
}
