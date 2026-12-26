package com.player2.playerengine.player2api;

import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.config.PlayerBudgetConfig;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;

/**
 * One change of the spending limits, for the commands, the Budget tab and the setup guide.
 *
 * <p>The limit that acts first must be the soft one. Calls count up, so the soft call limit is the lower number.
 * The Joules balance goes down and stops the AI when it is below a limit, so the soft Joules limit is the higher
 * number. A change is refused only when it breaks a pair that was in order: a pair saved in the wrong order keeps
 * working as it is and never blocks another change. Nothing that is refused or can't be saved takes effect.
 */
public final class BudgetLimitChange {
    public enum Result {
        SAVED("ok"),
        SOFT_CALLS_NOT_BELOW_HARD("soft_calls_not_below_hard"),
        SOFT_JOULES_NOT_ABOVE_HARD("soft_joules_not_above_hard"),
        SAVE_FAILED("save_failed");

        private final String code;

        Result(String code) {
            this.code = code;
        }

        /** The answer the server sends to the mod menu. */
        public String code() {
            return code;
        }
    }

    private BudgetLimitChange() {
    }

    /** True when the soft call limit acts before the hard one, or one of them is off (0). */
    public static boolean callsInOrder(int soft, int hard) {
        return soft <= 0 || hard <= 0 || soft < hard;
    }

    /** True when the soft Joules limit acts before the hard one, or one of them is off (0). */
    public static boolean joulesInOrder(int soft, int hard) {
        return soft <= 0 || hard <= 0 || soft > hard;
    }

    /** The pair that is in order in {@code before} and no longer in {@code after}; {@code SAVED} when there is none. */
    public static Result madeWrong(BudgetThresholds before, BudgetThresholds after) {
        if (callsInOrder(before.getSoftBudgetCallsPerWindow(), before.getHardBudgetCallsPerWindow())
                && !callsInOrder(after.getSoftBudgetCallsPerWindow(), after.getHardBudgetCallsPerWindow())) {
            return Result.SOFT_CALLS_NOT_BELOW_HARD;
        }
        if (joulesInOrder(before.getSoftJoulesThreshold(), before.getHardJoulesThreshold())
                && !joulesInOrder(after.getSoftJoulesThreshold(), after.getHardJoulesThreshold())) {
            return Result.SOFT_JOULES_NOT_ABOVE_HARD;
        }
        return Result.SAVED;
    }

    /** Changes the shared limits in {@code server_player2.json}. */
    public static Result shared(Consumer<Player2ServerRuntimeConfig> change) {
        Player2ServerRuntimeConfig next = Player2ServerConfigHolder.copyCurrent();
        change.accept(next);
        Result refused = madeWrong(Player2ServerConfigHolder.get(), next);
        if (refused != Result.SAVED) {
            return refused;
        }
        return Player2ServerConfigHolder.setAndSaveChecked(next) ? Result.SAVED : Result.SAVE_FAILED;
    }

    /** Changes one player's own limits in {@code player-budget.json}. */
    public static Result own(MinecraftServer server, UUID playerUuid, Consumer<PlayerBudgetConfig> change) {
        PlayerBudgetConfig current = PlayerBudgetConfigHolder.load(server, playerUuid);
        PlayerBudgetConfig next = current.copy();
        change.accept(next);
        Result refused = madeWrong(current, next);
        if (refused != Result.SAVED) {
            return refused;
        }
        return PlayerBudgetConfigHolder.save(server, playerUuid, current, next) ? Result.SAVED : Result.SAVE_FAILED;
    }
}
