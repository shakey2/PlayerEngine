package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.enchanting.session.EnchantingOfferManager;
import com.player2.playerengine.enchanting.session.EnchantingOutcome;
import com.player2.playerengine.tasks.enchanting.EnchantPreviewTask;
import java.util.Objects;

/** Model command for the no-argument physical enchanting preview. */
public final class EnchantPreviewCommand extends Command {
    private static volatile EnchantingOfferManager defaultManager;
    private final EnchantingOfferManager manager;

    public EnchantPreviewCommand() throws CommandException {
        this(defaultManager);
    }

    public EnchantPreviewCommand(EnchantingOfferManager manager) throws CommandException {
        super(
                "enchant_preview",
                "Physically reach one frozen reachable real enchanting table and publish exactly three vanilla enchanting offer slots for the exact main-hand stack without applying an enchantment.");
        this.manager = manager;
    }

    /** Serial integration installs the server/controller-scoped manager before registration. */
    public static void installDefaultManager(EnchantingOfferManager manager) {
        defaultManager = Objects.requireNonNull(manager, "manager");
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        if (parser.getArgUnits() != null && parser.getArgUnits().length != 0) {
            report(mod, EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
            finishWithError(EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID).model(),
                    CommandFailureCode.INVALID_ARGUMENT);
            return;
        }
        if (manager == null) {
            EnchantingOutcome.Message unavailable =
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE);
            report(mod, unavailable);
            finishWithError(unavailable.model());
            return;
        }
        EnchantingOfferManager.BeginResult begin = manager.beginPreview(mod, outcome -> {
            report(mod, outcome);
            if (outcome.kind() == EnchantingOutcome.Kind.PREVIEW_READY
                    || outcome.kind() == EnchantingOutcome.Kind.NO_ROWS) {
                // The exact offer has already been synchronously queued as the ordinary autonomous event.
                finish();
            } else {
                finishWithError(outcome.model());
            }
        });
        if (!begin.accepted()) {
            report(mod, begin.rejection());
            finishWithError(begin.rejection().model());
            return;
        }
        EnchantPreviewTask task = new EnchantPreviewTask(manager, begin.context());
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
