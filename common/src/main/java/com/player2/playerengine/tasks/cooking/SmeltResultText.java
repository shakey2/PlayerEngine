package com.player2.playerengine.tasks.cooking;

import com.player2.playerengine.tasks.cooking.SmeltDeferredTask.Outcome;
import com.player2.playerengine.util.helpers.ItemHelper;
import net.minecraft.network.chat.Component;

/** The one line a player gets for the result of a smelt, whether a command or a plan asked for it. */
public final class SmeltResultText {
    private static final String KEY = "message.playerengine.smelt.";

    private SmeltResultText() {}

    public static Component playerLine(Outcome o) {
        Component out = ItemHelper.displayName(o.outputItem());
        return switch (o.kind()) {
            case CLEAN_SUCCESS -> line("success", o.collected(), out);
            case PARTIAL_OUT_OF_FUEL -> line("partial_fuel", o.collected(), o.expected(), out);
            case NO_FUEL -> line("no_fuel", o.fuelNeeded());
            case TAMPERED -> line("tampered", o.collected());
            case FURNACE_GONE -> line("furnace_gone");
            case STALLED_RETRYING -> line("stalled_retrying", o.collected(), o.expected());
            case STALLED_TIMEOUT -> line("stalled_timeout");
            case FURNACE_IN_USE -> line("furnace_in_use");
            case NO_RECIPE -> line("no_recipe");
            case SETUP_FAILED -> line("setup_failed", Component.translatable(KEY + "reason."
                    + switch (o.reasonLabel() == null ? "" : o.reasonLabel()) {
                        case "no_furnace_in_range" -> "no_furnace";
                        case "no_input_items", "no_input_after_fuel" -> "no_input";
                        default -> "unknown";
                    }));
        };
    }

    private static Component line(String key, Object... args) {
        return Component.translatable(KEY + "result." + key, args);
    }
}
