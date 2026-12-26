package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.tasks.agentic.MineBlockTask.Outcome;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Why a mine failed or fell short, as one bounded token. The durable path keeps only such a token about a finished step,
 * so the token carries the few numbers the model needs, and nothing a player or a world could have written.
 */
public final class MineFailureToken {
    private static final Pattern NUMBERS = Pattern.compile(
            "(mine_no_route|mine_route_unknown|mine_stalled|mine_given_up_earlier|mine_none_known)\\.(\\d{1,3})");
    /** Stalled, no route, and route unknown if there is any. */
    private static final Pattern MIXED = Pattern.compile("mine_mixed\\.(\\d{1,3})\\.(\\d{1,3})(?:\\.(\\d{1,3}))?");
    private static final Pattern STILL = Pattern.compile(
            "mine_out_of_area\\.(\\d{1,8})\\.(-?\\d{1,8})\\.(-?\\d{1,5})\\.(-?\\d{1,8})");
    private static final Pattern FAR = Pattern.compile(
            "mine_out_of_reach\\.(\\d{1,3})\\.(\\d{1,8})\\.(-?\\d{1,8})\\.(-?\\d{1,5})\\.(-?\\d{1,8})");
    /** With the number of blocks mined before the tool was gone, if there is any. */
    private static final Pattern TOOL = Pattern.compile("mine_no_tool\\.(wood|stone|iron|diamond)(?:\\.(\\d{1,3}))?");
    private static final Pattern PATH = Pattern.compile("path_material_[a-z_]{1,40}");

    /**
     * A mine that got some of the blocks: how many, of how many (0 when nobody named a number), and one of
     * {@link #SHORT_REASONS} or a failure token.
     */
    private static final Pattern SHORT = Pattern.compile("mined\\.(\\d{1,3})\\.(\\d{1,3})\\.([a-z].*)");
    private static final Pattern LOSS = Pattern.compile("(lost|no_drops)\\.(\\d{1,3})");
    private static final List<String> SHORT_REASONS = List.of("range", "time", "early", "full", "lost.1", "no_drops.1");
    private static final String FAILED = "mining failed: ";

    private static final Pattern NUMBER = Pattern.compile("-?\\d+");
    private static final int MAX_MODEL_TEXT = 400;
    private static final List<String> FAILURES = List.of(
                    "mine_no_route.1", "mine_stalled.1", "mine_given_up_earlier.1", "mine_none_known.1", "mine_mixed.1.1",
                    "mine_route_unknown.1", "mine_mixed.1.1.1", "mine_mixed.1.0.1", "mine_mixed.0.1.1",
                    "mine_out_of_area.1.1.1.1",
                    "mine_out_of_reach.1.1.1.1.1", "mine_no_tool.wood", "mine_no_tool.stone", "mine_no_tool.iron",
                    "mine_no_tool.diamond", "mine_no_tool.wood.1", "mine_no_tool.stone.1", "mine_no_tool.iron.1",
                    "mine_no_tool.diamond.1", "mine_timeout", "mine_unknown_block", "mine_unexpected_drop",
                    "path_material_inventory_full",
                    "path_material_stock_short", "path_material_reservation_unavailable", "path_material_timeout",
                    "path_material_source_exhausted", "path_material_source_changed", "path_material_pickup_unverified",
                    "path_material_return_blocked", "path_material_chunk_unavailable", "path_material_limit",
                    "path_material_legacy_contract", "path_material_route_unknown");
    /** Every text of {@link #modelText} with its numbers taken out. */
    private static final Set<String> SHAPES = FAILURES.stream()
            .map(token -> shape(modelText(token).orElseThrow())).collect(Collectors.toUnmodifiableSet());
    /** The same for {@link #shortText}. */
    private static final Set<String> SHORT_SHAPES = Stream.concat(SHORT_REASONS.stream(), FAILURES.stream())
            .flatMap(reason -> Stream.of("mined.1.1." + reason, "mined.1.0." + reason))
            .flatMap(token -> shortText(token).stream()).map(MineFailureToken::shape)
            .collect(Collectors.toUnmodifiableSet());

    private static final String ALL_THERE_WAS = shape(shortText("mined.1.0.range").orElseThrow());

    private MineFailureToken() {}

    static String of(Outcome o) {
        String reason = o.reasonToken();
        MineSkipReport skips = o.skips();
        if (MineSkipReport.REASON.equals(reason) && skips.kind() != null) {
            if (skips.unknownBeside() > 0 && skips.kind() != MineSkipReport.Kind.EARLIER) {
                return "mine_mixed." + skips.stalled() + "." + skips.noRoute() + "." + skips.unknown();
            }
            return switch (skips.kind()) {
                case STALLED -> "mine_stalled." + skips.stalled();
                case NO_ROUTE -> "mine_no_route." + skips.noRoute();
                case UNKNOWN -> "mine_route_unknown." + skips.unknown();
                case MIXED -> "mine_mixed." + skips.stalled() + "." + skips.noRoute();
                case EARLIER -> "mine_given_up_earlier." + skips.earlier();
            };
        }
        if ("no_target_block_in_range".equals(reason) && o.reach() != null) {
            return o.reach().farther() == null ? "mine_none_known." + o.reach().radius() : fartherOne(o.reach());
        }
        if (reason.startsWith("could_not_acquire_tool:")) {
            String token = "mine_no_tool." + reason.substring("could_not_acquire_tool:".length())
                    + (o.mined() > 0 ? "." + o.mined() : "");
            return TOOL.matcher(token).matches() ? token : "mine_failed";
        }
        return switch (reason) {
            case "mine_timeout" -> reason;
            case "unknown_block_id" -> "mine_unknown_block";
            case "cancelled", "interrupted" -> "cancelled";
            default -> PATH.matcher(reason).matches() ? reason : "mine_failed";
        };
    }

    private static String fartherOne(MineBlockTask.Reach reach) {
        String place = reach.distance() + "." + reach.farther().getX() + "." + reach.farther().getY() + "."
                + reach.farther().getZ();
        return reach.still() ? "mine_out_of_area." + place : "mine_out_of_reach." + reach.radius() + "." + place;
    }

    /**
     * For a mine that ended with a part of the {@code asked} blocks, or without some of their drops. {@code asked} is 0
     * when nobody named a number: then "no more in range" is a full result and gives no hint to go on.
     */
    static String ofShort(Outcome o, int asked) {
        String start = "mined." + o.mined() + "." + asked + ".";
        String reason = switch (o.kind()) {
            case PARTIAL_DROPS_LOST -> "lost." + o.lostDrops();
            case PARTIAL_NO_DROPS -> "no_drops." + o.noDrops();
            case PARTIAL_TIMEOUT -> "time";
            case PARTIAL_INVENTORY_FULL -> "full";
            case PARTIAL_RANGE_EXHAUSTED -> asked == 0 || o.reach() == null || o.reach().farther() == null
                    ? "range" : fartherOne(o.reach());
            default -> of(o);
        };
        if (isShort(start + reason)) return start + reason;
        return start + (o.kind() == MineBlockTask.OutcomeKind.PARTIAL_RANGE_EXHAUSTED ? "range" : "early");
    }

    /** True for a token of {@link #ofShort}. */
    public static boolean isShort(String token) {
        return shortText(token).isPresent();
    }

    /** False for a token of {@link #ofShort} without a number that somebody asked for. */
    public static boolean namesNumber(String token) {
        Matcher part = SHORT.matcher(token);
        return part.matches() && !part.group(2).equals("0");
    }

    /** The model's words for a token of {@link #ofShort}; empty for every other text. Printable ASCII. */
    public static Optional<String> shortText(String token) {
        Matcher part = token == null || token.length() > RecoverySchema.MAX_REASON_TOKEN_CHARS ? null : SHORT.matcher(token);
        if (part == null || !part.matches()) return Optional.empty();
        boolean named = namesNumber(token);
        String reason = part.group(3);
        Matcher loss = LOSS.matcher(reason);
        Optional<String> why = loss.matches() ? Optional.of(loss.group(2) + (loss.group(1).equals("lost")
                        ? " drop(s) could not be reached and are lost" : " of them gave no drops (tool too weak)"))
                : switch (reason) {
                    case "range" -> Optional.of("no more of them within range" + (named ? ", move on to mine more" : ""));
                    case "time" -> Optional.of("the time for the job ran out, more of them may be left");
                    case "early" -> Optional.of("the job stopped early");
                    case "full" -> Optional.of(MineResultText.INVENTORY_FULL_NOTE);
                    default -> modelText(reason).filter(text -> text.startsWith(FAILED))
                            .map(text -> text.substring(FAILED.length()));
                };
        return why.map(text -> "mined " + part.group(1) + (named ? " of " + part.group(2) : "") + " matching block(s); "
                + text);
    }

    /** True for the one text of {@link #shortText} that is a full result: all there was, and nobody named a number. */
    public static boolean isAllThereWas(String text) {
        return text != null && ALL_THERE_WAS.equals(shape(text));
    }

    /** True only for a text {@link #shortText} can give. */
    public static boolean isShortText(String text) {
        return text != null && text.length() <= MAX_MODEL_TEXT && SHORT_SHAPES.contains(shape(text));
    }

    /** True only for a text {@link #modelText} can give. */
    public static boolean isModelText(String text) {
        return text != null && text.length() <= MAX_MODEL_TEXT && SHAPES.contains(shape(text));
    }

    private static String shape(String text) {
        return NUMBER.matcher(text).replaceAll("#");
    }

    /** The model's words for a token of {@link #of}; empty for every other text. Printable ASCII, under 240 characters. */
    public static Optional<String> modelText(String token) {
        if (token == null) return Optional.empty();
        Matcher numbers = NUMBERS.matcher(token);
        if (numbers.matches()) {
            String count = numbers.group(2);
            return Optional.of("mining failed: " + switch (numbers.group(1)) {
                case "mine_no_route" -> "no route to " + count + " matching block(s) in range, also from as near as I"
                        + " could get; skipped about 5 min, try another block or place";
                case "mine_route_unknown" -> "couldn't work out a way to " + count + " matching block(s) in range in time;"
                        + " skipped about 5 min, try another block or place";
                case "mine_stalled" -> count + " matching block(s) in range made no progress when broken; skipped about"
                        + " 5 min, try another block or place";
                case "mine_given_up_earlier" -> count + " matching block(s) in range were given up on by an earlier"
                        + " request; skipped up to 5 min, try another block or place";
                default -> "no matching block known within " + count + " blocks of the start; look for one first";
            });
        }
        Matcher mixed = MIXED.matcher(token);
        if (mixed.matches()) {
            String unknown = mixed.group(3);
            List<String> parts = new ArrayList<>();
            if (unknown == null || !mixed.group(1).equals("0")) {
                parts.add(mixed.group(1) + " matching block(s) made no progress when broken");
            }
            if (unknown == null || !mixed.group(2).equals("0")) parts.add(mixed.group(2) + " had no route");
            if (unknown != null) parts.add("the way to " + unknown + " couldn't be worked out in time");
            return Optional.of("mining failed: " + String.join(" and ", parts)
                    + "; skipped about 5 min, try another block or place");
        }
        Matcher still = STILL.matcher(token);
        if (still.matches()) {
            return Optional.of("mining failed: the nearest known matching block is " + still.group(1) + " blocks away at "
                    + still.group(2) + " " + still.group(3) + " " + still.group(4) + ", " + MineResultText.STILL_NOTE);
        }
        Matcher far = FAR.matcher(token);
        if (far.matches()) {
            String at = far.group(3) + " " + far.group(4) + " " + far.group(5);
            return Optional.of("mining failed: the nearest known matching block is " + far.group(2) + " blocks away at "
                    + at + ", beyond the " + far.group(1) + "-block reach of one job; goto " + at + " first, then mine");
        }
        Matcher tool = TOOL.matcher(token);
        if (tool.matches()) {
            return Optional.of("mining failed: could not get a " + tool.group(1) + " pickaxe or better"
                    + (tool.group(2) == null ? "" : "; " + tool.group(2) + " matching block(s) were mined before that"));
        }
        if (PATH.matcher(token).matches()) {
            return Optional.of("mining failed: " + MineBlockTask.pathFailureForModel(token));
        }
        return switch (token) {
            case "mine_timeout" -> Optional.of("mining failed: the time for the job ran out before a block was mined");
            case "mine_unknown_block" -> Optional.of("mining failed: that block name isn't recognized");
            // From the saved plan, not from the mine: it broke the blocks, but got something no such block should drop.
            case "mine_unexpected_drop" -> Optional.of("mining ended early: the block dropped something it normally doesn't,"
                    + " so the saved plan can't count it; look at the inventory before mining more");
            default -> Optional.empty();
        };
    }
}
