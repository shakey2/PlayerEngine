package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.enchanting.session.EnchantingOfferManager;
import com.player2.playerengine.enchanting.session.EnchantingOutcome;
import com.player2.playerengine.tasks.enchanting.EnchantApplyTask;
import java.util.Objects;

/** Code-owned continuation command; it is never a retrievable alias/gloss. */
public final class EnchantChooseCommand extends Command {
    private static volatile EnchantingOfferManager defaultManager;
    private final EnchantingOfferManager manager;

    public EnchantChooseCommand() throws CommandException {
        this(defaultManager);
    }

    public EnchantChooseCommand(EnchantingOfferManager manager) throws CommandException {
        super(
                "enchant_choose",
                "Continue the exact server-issued enchanting offer by choosing one displayed row.",
                new Arg<>(String.class, "offer_token"),
                new Arg<>(String.class, "row_1_to_3"));
        this.manager = manager;
    }

    public static void installDefaultManager(EnchantingOfferManager manager) {
        defaultManager = Objects.requireNonNull(manager, "manager");
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        String[] units = parser.getArgUnits();
        if (units == null || units.length != 2) {
            EnchantingOutcome.Message invalid =
                    EnchantingOutcome.message(EnchantingOutcome.Kind.CHOOSE_SYNTAX_INVALID);
            report(mod, invalid);
            finishWithError(invalid.model(), CommandFailureCode.INVALID_ARGUMENT);
            return;
        }
        String token = parser.get(String.class);
        String rowText = parser.get(String.class);
        if (token == null || !EnchantingOutcome.OFFER_TOKEN_PATTERN.matcher(token).matches()
                || rowText == null || !(rowText.equals("1") || rowText.equals("2") || rowText.equals("3"))) {
            EnchantingOutcome.Message invalid =
                    EnchantingOutcome.message(EnchantingOutcome.Kind.CHOOSE_SYNTAX_INVALID);
            report(mod, invalid);
            finishWithError(invalid.model(), CommandFailureCode.INVALID_ARGUMENT);
            return;
        }
        int row = Integer.parseInt(rowText);
        if (manager == null) {
            EnchantingOutcome.Message unavailable =
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE);
            report(mod, unavailable);
            finishWithError(unavailable.model());
            return;
        }
        EnchantingOfferManager.Claim claim = manager.claim(mod, token, row, outcome -> {
            report(mod, outcome);
            boolean success = outcome.kind() == EnchantingOutcome.Kind.COMMITTED
                    || outcome.kind() == EnchantingOutcome.Kind.COMMITTED_VISUAL_DEGRADED;
            if (success) finishWithInfo(outcome.model());
            else finishWithError(outcome.model());
        });
        if (!claim.accepted()) {
            report(mod, claim.validation());
            finishWithError(claim.validation().model());
            return;
        }
        EnchantApplyTask task = new EnchantApplyTask(manager, claim);
        mod.getUserTaskChain().runTask(mod, task, () -> {
            if (!task.isFinished()) {
                EnchantingOutcome.Message cancelled =
                        EnchantingOutcome.message(EnchantingOutcome.Kind.CANCELLED);
                report(mod, cancelled);
                finishWithError(cancelled.model());
            }
        });
    }

    private static void report(PlayerEngineController mod, EnchantingOutcome.Message outcome) {
        if (mod != null && outcome != null) {
            mod.reportAgenticProgress(outcome.player(), true);
        }
    }
}
