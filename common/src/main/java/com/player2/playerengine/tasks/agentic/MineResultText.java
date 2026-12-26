package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.tasks.agentic.MineBlockTask.Outcome;
import com.player2.playerengine.tasks.agentic.MineBlockTask.Reach;
import net.minecraft.network.chat.Component;

/** The one line a player gets for the result of a mine, and the bounded reason the model gets for a failed one. */
public final class MineResultText {
    private static final String KEY = "message.playerengine.mine.";
    /** For the model. Sending the companion there would leave it standing at the edge. */
    static final String STILL_NOTE = "too far from every player for me to move there; a player has to come nearer first";

    /** For the model. */
    public static final String INVENTORY_FULL_NOTE = "the inventory is full of things that must not be thrown away, so the"
            + " last drop still lies there; make room before mining more";

    private MineResultText() {}

    /** @param count the number of blocks asked for, or 0 when nobody named one: then no line may say "of 16" */
    public static Component playerLine(Outcome o, int count) {
        if (MineSkipReport.REASON.equals(o.reasonToken())) {
            return o.skips().playerLine(o.mined(), o.blockId());
        }
        Component block = MineSkipReport.blockName(o.blockId());
        return switch (o.kind()) {
            case CLEAN_SUCCESS -> Component.translatable(KEY + "success", o.mined(), block);
            case PARTIAL_NO_DROPS -> Component.translatable(KEY + "partial_no_drops", o.mined(), block, o.noDrops());
            case PARTIAL_TIMEOUT -> count == 0 ? Component.translatable(KEY + "success", o.mined(), block)
                    : Component.translatable(KEY + "partial_timeout", o.mined(), count, block);
            case PARTIAL_RANGE_EXHAUSTED -> Component.translatable(KEY + "partial_range_exhausted", o.mined(), block);
            case PARTIAL_DROPS_LOST -> Component.translatable(
                    KEY + "partial_drops_lost", o.mined(), block, o.lostDrops());
            case PARTIAL_PATH_MATERIAL -> Component.translatable(KEY + "partial_path_material", o.mined(), block,
                    MineBlockTask.pathFailureForPlayer(o.reasonToken()));
            case PARTIAL_INVENTORY_FULL -> Component.translatable(KEY + "partial_path_material", o.mined(), block,
                    Component.translatable(KEY + "reason.inventory_full"));
            case PARTIAL_BLOCKS_SKIPPED -> o.skips().playerLine(o.mined(), o.blockId());
            case FAILED -> failedLine(o, block);
        };
    }

    private static Component failedLine(Outcome o, Component block) {
        String reason = o.reasonToken() == null ? "" : o.reasonToken();
        Reach reach = o.reach();
        if (reason.equals("no_target_block_in_range") && reach != null) {
            return reach.farther() == null
                    ? Component.translatable(KEY + "failed_none_known", block, reach.radius())
                    : Component.translatable(KEY + "failed_too_far", block, reach.distance(),
                            reach.farther().getX(), reach.farther().getY(), reach.farther().getZ());
        }
        return Component.translatable(KEY + "failed", block, reason.startsWith("path_material_")
                ? MineBlockTask.pathFailureForPlayer(reason)
                : Component.translatable(KEY + "reason." + reasonKey(reason)));
    }

    private static String reasonKey(String reason) {
        return switch (reason) {
            case "unknown_block_id" -> "unknown_block";
            case "no_target_block_in_range" -> "none_in_range";
            case "mine_timeout" -> "timeout";
            case "mine_pending_checkpoint_invalid", "mine_pending_block_drift" -> "block_changed";
            case "could_not_acquire_tool:wood" -> "no_wooden_pickaxe";
            case "could_not_acquire_tool:stone" -> "no_stone_pickaxe";
            case "could_not_acquire_tool:iron" -> "no_iron_pickaxe";
            case "could_not_acquire_tool:diamond" -> "no_diamond_pickaxe";
            case "cancelled", "interrupted" -> "cancelled";
            default -> "unknown";
        };
    }

    /** What the model reads when nothing is in reach: where the nearest known one is, or that none is known. */
    public static String reachNote(Reach reach) {
        if (reach.farther() == null) return "none known within " + reach.radius() + " blocks of the start";
        String at = reach.farther().getX() + " " + reach.farther().getY() + " " + reach.farther().getZ();
        String nearest = "the nearest known one is " + reach.distance() + " blocks away at " + at + ", ";
        if (reach.still()) return nearest + STILL_NOTE;
        return nearest + "beyond the " + reach.radius() + "-block reach of one job; goto " + at + " first, then mine";
    }
}
