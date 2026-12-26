package com.player2.playerengine.tasks.smithing;

import com.player2.playerengine.tasks.smithing.SmithDeferredTask.Outcome;
import com.player2.playerengine.util.helpers.ItemHelper;
import net.minecraft.network.chat.Component;

/** The one line a player gets for the result of a smithing upgrade, whether a command or a plan asked for it. */
public final class SmithResultText {
    private static final String KEY = "message.playerengine.smith.";

    private SmithResultText() {}

    public static Component playerLine(Outcome o) {
        Component out = ItemHelper.displayName(o.outputItem());
        return switch (o.kind()) {
            case CLEAN_SUCCESS -> line("success", o.collected(), out);
            case PARTIAL -> line("partial", o.collected(), o.expected(), out);
            case TAMPERED -> line("tampered", o.collected(), o.expected(), out);
            case NO_RECIPE -> line("no_recipe", out);
            case NO_TABLE -> line("no_table", out);
            case MISSING_TEMPLATE -> line("missing_template", out, reason("not_gathered"));
            case MISSING_BASE -> line("missing_base", out, reason("not_gathered"));
            case MISSING_ADDITION -> line("missing_addition", out, reason("not_gathered"));
            case SETUP_FAILED -> line("setup_failed", out, reason("unknown"));
        };
    }

    private static Component line(String key, Object... args) {
        return Component.translatable(KEY + "result." + key, args);
    }

    private static Component reason(String key) {
        return Component.translatable(KEY + "reason." + key);
    }
}
