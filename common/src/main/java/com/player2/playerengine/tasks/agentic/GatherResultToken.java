package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask.EndCause;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What a gathering step picked up and why it ended, as one bounded token: {@code gathered.<all>.<end>}, then as many
 * {@code .<item>.<units>} as fit. A saved plan keeps only such a token about a finished step, as with
 * {@link MineFailureToken}.
 */
public final class GatherResultToken {
    private static final List<String> ENDS = List.of("all", "limit", "full", "time", "rest");
    private static final Pattern TOKEN = Pattern.compile(
            "gathered\\.(\\d{1,6})\\.(" + String.join("|", ENDS) + ")((?:\\.[a-z0-9_]+\\.\\d{1,6})*)");
    private static final Pattern ITEM = Pattern.compile("\\.([a-z0-9_]+)\\.(\\d{1,6})");
    private static final Pattern NAME = Pattern.compile("[a-z0-9_]+");
    private static final Pattern MODEL_TEXT = Pattern.compile("(?:confirmed no pickup|picked up at least \\d{1,6} item\\(s\\)"
            + "(?:: \\d{1,6} [a-z0-9_]+(?:, \\d{1,6} [a-z0-9_]+)*(?:, \\d{1,6} other\\(s\\))?)?)(?:; (?:"
            + ENDS.stream().flatMap(end -> Stream.of(why(end, true), why(end, false))).filter(why -> !why.isEmpty())
                    .map(Pattern::quote).collect(Collectors.joining("|")) + "))?");

    private GatherResultToken() {}

    /** Null for an ending from outside, which has its own words. {@code pickedUp}: by item id, all of the step. */
    static String of(EndCause cause, long all, Map<String, Long> pickedUp) {
        String end = cause == null ? null : switch (cause) {
            case SETTLED -> "all";
            case REACHED_MAX_ITEMS, REACHED_MAX_STACKS -> "limit";
            case INVENTORY_FULL -> "full";
            case TIMEOUT -> "time";
            case NO_REACHABLE_DROPS -> "rest";
            case INTERRUPTED, CANCELLED -> null;
        };
        if (end == null) return null;
        StringBuilder token = new StringBuilder("gathered." + Math.min(all, 999_999L) + "." + end);
        pickedUp.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey())).forEach(entry -> {
            String name = entry.getKey().substring(entry.getKey().indexOf(':') + 1);
            String item = "." + name + "." + entry.getValue();
            if (NAME.matcher(name).matches() && token.length() + item.length() <= RecoverySchema.MAX_REASON_TOKEN_CHARS) {
                token.append(item);
            }
        });
        return token.toString();
    }

    public static boolean isToken(String token) {
        return token != null && token.length() <= RecoverySchema.MAX_REASON_TOKEN_CHARS && TOKEN.matcher(token).matches();
    }

    /** Nothing was picked up although something lay there: then the step failed. */
    public static boolean isFailure(String token) {
        return isToken(token) && token.matches("gathered\\.0\\.(full|time).*");
    }

    /** Something was left. Where nothing lay, she has done all there was to do. */
    public static boolean isShort(String token) {
        return isToken(token) && token.matches("gathered\\.\\d+\\.(full|time|rest).*");
    }

    /**
     * The model's words for a token of {@link #of}; empty for every other text. Printable ASCII. The count is what the
     * step has confirmed: what she picks up in passing can be more.
     */
    public static Optional<String> modelText(String token) {
        Matcher parts = isToken(token) ? TOKEN.matcher(token) : null;
        if (parts == null || !parts.matches()) return Optional.empty();
        long others = Long.parseLong(parts.group(1));
        boolean nothing = others == 0L;
        List<String> items = new ArrayList<>();
        Matcher item = ITEM.matcher(parts.group(3));
        while (item.find()) {
            items.add(item.group(2) + " " + item.group(1));
            others -= Long.parseLong(item.group(2));
        }
        if (!items.isEmpty() && others > 0L) items.add(others + " other(s)");
        String why = why(parts.group(2), nothing);
        return Optional.of((nothing ? "confirmed no pickup" : "picked up at least " + parts.group(1) + " item(s)"
                + (items.isEmpty() ? "" : ": " + String.join(", ", items))) + (why.isEmpty() ? "" : "; " + why));
    }

    /** True only for a text {@link #modelText} can give. */
    public static boolean isModelText(String text) {
        return text != null && MODEL_TEXT.matcher(text).matches();
    }

    private static String why(String end, boolean nothing) {
        return switch (end) {
            case "all" -> nothing ? "no matching items were left nearby" : "";
            case "limit" -> "that is the limit of this job";
            case "full" -> "the inventory is full, so more may be lying there";
            case "time" -> "the time for the job ran out, so more may be lying there";
            default -> nothing ? "could not get what was lying nearby" : "could not get the others nearby";
        };
    }
}
