package com.player2.playerengine.tasks.agentic;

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
 * Why a mine failed, as one bounded token. The durable path keeps only such a token about a finished step, so the token
 * carries the few numbers the model needs, and nothing a player or a world could have written.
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
    private static final Pattern TOOL = Pattern.compile("mine_no_tool\\.(wood|stone|iron|diamond)");
    private static final Pattern PATH = Pattern.compile("path_material_[a-z_]{1,40}");

    private static final Pattern NUMBER = Pattern.compile("-?\\d+");
    private static final int MAX_MODEL_TEXT = 400;
    /** Every text of {@link #modelText} with its numbers taken out. */
    private static final Set<String> SHAPES = Stream.of(
                    "mine_no_route.1", "mine_stalled.1", "mine_given_up_earlier.1", "mine_none_known.1", "mine_mixed.1.1",
                    "mine_route_unknown.1", "mine_mixed.1.1.1", "mine_mixed.1.0.1", "mine_mixed.0.1.1",
                    "mine_out_of_area.1.1.1.1",
                    "mine_out_of_reach.1.1.1.1.1", "mine_no_tool.wood", "mine_no_tool.stone", "mine_no_tool.iron",
                    "mine_no_tool.diamond", "mine_timeout", "mine_unknown_block", "mine_unexpected_drop",
                    "path_material_inventory_full",
                    "path_material_stock_short", "path_material_reservation_unavailable", "path_material_timeout",
                    "path_material_source_exhausted", "path_material_source_changed", "path_material_pickup_unverified",
                    "path_material_return_blocked", "path_material_chunk_unavailable", "path_material_limit",
                    "path_material_legacy_contract", "path_material_route_unknown")
            .map(token -> shape(modelText(token).orElseThrow())).collect(Collectors.toUnmodifiableSet());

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
            MineBlockTask.Reach reach = o.reach();
            if (reach.farther() == null) return "mine_none_known." + reach.radius();
            String place = reach.distance() + "." + reach.farther().getX() + "." + reach.farther().getY() + "."
                    + reach.farther().getZ();
            return reach.still() ? "mine_out_of_area." + place : "mine_out_of_reach." + reach.radius() + "." + place;
        }
        if (reason.startsWith("could_not_acquire_tool:")) {
            String token = "mine_no_tool." + reason.substring("could_not_acquire_tool:".length());
            return TOOL.matcher(token).matches() ? token : "mine_failed";
        }
        return switch (reason) {
            case "mine_timeout" -> reason;
            case "unknown_block_id" -> "mine_unknown_block";
            case "cancelled", "interrupted" -> "cancelled";
            default -> PATH.matcher(reason).matches() ? reason : "mine_failed";
        };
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
            return Optional.of("mining failed: could not get a " + tool.group(1) + " pickaxe or better");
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
