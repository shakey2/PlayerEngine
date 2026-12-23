package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.CreditIntent;
import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.FurnaceExperienceSettlementReceipt;
import com.player2.playerengine.agentic.resume.InventoryDigest;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.automaton.api.entity.IInventoryProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.List;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;

/** Process-loss classifier for a PREPARED furnace-output to owner-inventory credit. */
public final class MinecraftFurnaceCreditIntentReconciler
        implements ClaimBackedReservationService.CreditIntentReconciler {

    private static final int INPUT_SLOT = 0;
    private static final int OUTPUT_SLOT = 2;

    private final PlayerEngineController controller;
    private final MinecraftResourceKeyAdapter resourceKeys;
    private final MinecraftLiveCustodyObserver observer;

    public MinecraftFurnaceCreditIntentReconciler(PlayerEngineController controller) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.resourceKeys = new MinecraftResourceKeyAdapter();
        this.observer = new MinecraftLiveCustodyObserver(controller, resourceKeys);
    }

    @Override
    public ClaimBackedReservationService.CreditMutationResult reconcile(CreditIntent intent) {
        Objects.requireNonNull(intent, "intent");
        ServerLevel world = controller.getWorld();
        if (world == null) {
            return result(ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                    "credit_source_dimension_unavailable");
        }
        BlockPos source = BlockPos.of(intent.sourceBlockPosition());
        FrozenFurnaceCustodyGate.Result<?> access = FrozenFurnaceCustodyGate.resolve(
                intent.sourceDimensionId(), world.dimension().location().toString(),
                () -> ChunkReadiness.isReady(world, source), () -> world.getBlockEntity(source));
        if (!access.available()) {
            return result(ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                    "credit_furnace_unavailable");
        }
        if (!(access.destination() instanceof AbstractFurnaceBlockEntity furnace)) {
            return result(ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                    "credit_furnace_unavailable");
        }
        if (!observer.ownerInventoryIdentity().equals(intent.targetBotCustody())) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_target_custody_mismatch");
        }
        Item item = resourceKeys.item(intent.resource()).orElse(null);
        if (item == null) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_resource_unresolvable");
        }
        if (intent.transferJournal().protocol() != CustodyTransferJournal.Protocol.NONE) {
            return reconcileJournal(world, furnace, intent);
        }

        InventoryDigest liveDigest;
        long liveTargetCount;
        try {
            LiveClaimObservation observation = observer.observe(
                    new LiveCustodyObserver.ObservationRequest(
                            intent.operationId(), intent.preCreditTargetDigest().observationEpoch(),
                            List.of(intent.targetBotCustody())));
            if (observation.contextState(intent.targetBotCustody())
                    == LiveClaimObservation.ContextState.UNAVAILABLE) {
                return result(ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                        "credit_target_unavailable");
            }
            if (observation.contextState(intent.targetBotCustody())
                    != LiveClaimObservation.ContextState.AVAILABLE) {
                return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_target_custody_ambiguous");
            }
            liveDigest = InventoryDigest.fresh(observation);
            liveTargetCount = controller.getItemStorage().getItemCountInventoryOnly(item);
        } catch (RuntimeException unavailable) {
            return result(ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                    "credit_target_unavailable");
        }

        ItemStack sourceInput = furnace.getItem(INPUT_SLOT);
        ItemStack sourceOutput = furnace.getItem(OUTPUT_SLOT);
        boolean inputCountUnchanged = sourceInput.getCount() == intent.preCreditSourceItemCount();
        boolean outputUnchanged = sourceOutput.is(item)
                && sourceOutput.getCount() == intent.preCreditOutputCount();
        boolean targetUnchanged = liveTargetCount == intent.preCreditTargetItemCount()
                && liveDigest.sameBoundedContent(intent.preCreditTargetDigest());
        if (inputCountUnchanged && outputUnchanged && targetUnchanged) {
            return result(ClaimBackedReservationService.CreditMutationStatus.NOT_APPLIED,
                    "credit_prestate_unchanged");
        }
        return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                "legacy_credit_lacks_exact_receipts");
    }

    private ClaimBackedReservationService.CreditMutationResult reconcileJournal(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            CreditIntent intent
    ) {
        CustodyTransferJournal journal = intent.transferJournal();
        if (journal.protocol() != CustodyTransferJournal.Protocol.CONTAINER_TO_OWNER
                || journal.units() != intent.units()
                || journal.sourceSlots().size() != 1
                || journal.sourceSlots().get(0).slot() != OUTPUT_SLOT
                || !journal.furnaceOutputLock().active()) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_transfer_journal_mismatch");
        }
        LivingEntityInventory inventory =
                ((IInventoryProvider) controller.getEntity()).getLivingInventory();
        if (intent.state() == CreditIntent.State.APPLIED) {
            return reconcileAppliedCleanup(world, furnace, intent, journal);
        }
        if (journal.furnaceOutputLock().state()
                == CustodyTransferJournal.FurnaceOutputLock.State.PLANNED) {
            ItemStack output = furnace.getItem(OUTPUT_SLOT);
            if (hasOutputLock(furnace, journal, 0) && destinationPre(world, inventory, journal)) {
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_furnace_output_lock_observed",
                        journal.acknowledgeFurnaceOutputLock());
            }
            if (MinecraftCustodyTransferPayload.exactPayloadMatches(
                    world, output,
                    journal.furnaceOutputLock().expectedOutputPayloadBase64(),
                    journal.furnaceOutputLock().expectedOutputPayloadSha256())
                    && destinationPre(world, inventory, journal)) {
                return result(ClaimBackedReservationService.CreditMutationStatus.NOT_APPLIED,
                        "credit_prestate_unchanged");
            }
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_furnace_output_lock_prestate_drift");
        }
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.HELD) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_furnace_output_lock_state_invalid");
        }
        if (journal.destinationInstalledSlots() == journal.destinationSlots().size()) {
            // The exact installed-slot receipt was persisted while the full output lock remained
            // present. If ARMED is still durable, the helper/port side effect may already have run
            // before process loss. Persist a terminal ambiguity with the item APPLIED revision and
            // let normal cleanup release the output lock; recovery must never invoke the helper.
            if (intent.settlementReceipt().phase()
                    == FurnaceExperienceSettlementReceipt.Phase.ARMED) {
                return ClaimBackedReservationService.CreditMutationResult.applied(
                        "credit_settlement_position_unknown",
                        journal,
                        FurnaceExperienceSettlementReceipt.ambiguous());
            }
            return ClaimBackedReservationService.CreditMutationResult.applied(
                    "credit_receipts_verified", journal);
        }
        boolean exactLock = hasOutputLock(
                furnace, journal, journal.destinationInstalledSlots());
        boolean nextLock = hasOutputLock(
                furnace, journal, journal.destinationInstalledSlots() + 1);
        if (!exactLock && !nextLock) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_furnace_output_lock_missing");
        }
        ProgressState source = sourceProgress(world, furnace, journal);
        if (source == ProgressState.DRIFT) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_source_receipt_drift");
        }
        if (journal.phase() == CustodyTransferJournal.Phase.PLANNED) {
            if (!destinationPre(world, inventory, journal)) {
                return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_destination_precedes_durable_source_receipt");
            }
            if (source == ProgressState.NEXT_MUTATED) {
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_source_slot_observed", journal.acknowledgeNextSourceSlot());
            }
            if (source == ProgressState.COMPLETE) {
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_source_phase_observed",
                        journal.advance(CustodyTransferJournal.Phase.SOURCE_REMOVED));
            }
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_source_lock_receipt_missing");
        }
        if (journal.phase() == CustodyTransferJournal.Phase.SOURCE_REMOVED) {
            if (source != ProgressState.COMPLETE) {
                return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_source_receipt_drift");
            }
            ProgressState escrow = destinationEscrow(world, inventory, journal);
            if (escrow == ProgressState.NEXT_MUTATED) {
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_destination_escrow_observed",
                        journal.acknowledgeNextDestinationEscrow());
            }
            if (escrow == ProgressState.COMPLETE) {
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_destination_phase_observed",
                        journal.advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED));
            }
            if (escrow == ProgressState.READY
                    && installNextDestinationEscrow(world, inventory, journal)) {
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_destination_escrow_observed",
                        journal.acknowledgeNextDestinationEscrow());
            }
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_destination_escrow_drift");
        }
        if (journal.phase() != CustodyTransferJournal.Phase.DESTINATION_COMMITTED
                || source != ProgressState.COMPLETE) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_transfer_receipts_incomplete");
        }
        if (journal.destinationProgressSlots() == journal.destinationInstalledSlots()) {
            int index = journal.destinationInstalledSlots();
            CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
            if (!exactLock || !MinecraftCustodyTransferLineage.isOwnSentinel(
                    inventory.main.get(slot.slot()), journal.destinationReceiptId(), slot.slot())) {
                return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_destination_install_prestate_drift");
            }
            return ClaimBackedReservationService.CreditMutationResult.progress(
                    "credit_destination_install_authorized",
                    journal.authorizeNextDestinationInstall());
        }
        if (journal.destinationProgressSlots() == journal.destinationInstalledSlots() + 1
                && installNextAuthorizedDestination(world, furnace, inventory, journal)) {
            return ClaimBackedReservationService.CreditMutationResult.progress(
                    "credit_destination_install_observed",
                    journal.acknowledgeNextDestinationInstall());
        }
        return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                "credit_destination_install_drift");
    }

    private ClaimBackedReservationService.CreditMutationResult reconcileAppliedCleanup(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            CreditIntent intent,
            CustodyTransferJournal journal
    ) {
        if (!journal.complete()) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_applied_transfer_receipt_incomplete");
        }
        CustodyTransferJournal.FurnaceOutputLock.State state =
                journal.furnaceOutputLock().state();
        if (state == CustodyTransferJournal.FurnaceOutputLock.State.HELD) {
            if (!hasOutputLock(furnace, journal, journal.destinationInstalledSlots())) {
                return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_output_lock_missing_before_release");
            }
            return ClaimBackedReservationService.CreditMutationResult.progress(
                    "credit_output_release_authorized",
                    journal.authorizeFurnaceOutputRelease());
        }
        if (state == CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED) {
            ItemStack output = furnace.getItem(OUTPUT_SLOT);
            ItemStack restore;
            try {
                restore = MinecraftCustodyTransferPayload.decodeOptional(
                        world,
                        journal.furnaceOutputLock().restoreOutputPayloadBase64(),
                        journal.furnaceOutputLock().restoreOutputPayloadSha256());
            } catch (RuntimeException invalidPayload) {
                return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_output_restore_payload_invalid");
            }
            return finishAuthorizedOutputRelease(
                    journal,
                    new MinecraftFurnaceOutputReleaseGuard.Attempt<>(
                            hasOutputLock(furnace, journal, journal.destinationInstalledSlots()),
                            MinecraftCustodyTransferLineage.hasAnyMarker(output),
                            restore,
                            () -> furnace.getItem(OUTPUT_SLOT),
                            expected -> {
                                furnace.setItem(OUTPUT_SLOT, expected.copy());
                                furnace.setChanged();
                            },
                            MinecraftCustodyTransferPayload::exactStackMatches));
        }
        return state == CustodyTransferJournal.FurnaceOutputLock.State.RELEASED
                ? ClaimBackedReservationService.CreditMutationResult.applied(
                        "credit_receipts_verified", journal)
                : result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_furnace_output_lock_state_invalid");
    }

    static ClaimBackedReservationService.CreditMutationResult finishAuthorizedOutputRelease(
            CustodyTransferJournal journal,
            MinecraftFurnaceOutputReleaseGuard.Attempt<?> attempt
    ) {
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_furnace_output_lock_state_invalid");
        }
        MinecraftFurnaceOutputReleaseGuard.Status release = attempt.evaluate();
        if (release == MinecraftFurnaceOutputReleaseGuard.Status.FOREIGN_MARKER) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_output_lock_replaced_by_foreign_marker");
        }
        if (release != MinecraftFurnaceOutputReleaseGuard.Status.EXACT) {
            return result(ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_output_restore_not_exact");
        }
        return ClaimBackedReservationService.CreditMutationResult.progress(
                "credit_output_release_observed",
                journal.acknowledgeFurnaceOutputReleased());
    }

    private ProgressState sourceProgress(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal
    ) {
        if (journal.sourceProgressSlots() == 0) {
            return hasOutputLock(furnace, journal, 0)
                    ? ProgressState.NEXT_MUTATED : ProgressState.DRIFT;
        }
        if (journal.destinationInstalledSlots() == journal.destinationSlots().size()) {
            return ProgressState.COMPLETE;
        }
        return hasOutputLock(furnace, journal, journal.destinationInstalledSlots())
                || hasOutputLock(furnace, journal, journal.destinationInstalledSlots() + 1)
                ? ProgressState.COMPLETE : ProgressState.DRIFT;
    }

    private boolean destinationPre(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        for (CustodyTransferJournal.SlotPlan slot : journal.destinationSlots()) {
            if (slot.slot() < 0 || slot.slot() >= inventory.main.size()) return false;
            ItemStack live = inventory.main.get(slot.slot());
            if (MinecraftCustodyTransferLineage.lineage(
                    live, journal.destinationReceiptId(), slot.slot())
                    != MinecraftCustodyTransferLineage.Lineage.UNMARKED
                    || !matches(world, live, slot, slot.beforeUnits())) return false;
        }
        return resourceCount(inventory, journal.resource())
                == journal.preDestinationResourceUnits();
    }

    private ProgressState destinationEscrow(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        long escrowedPre = 0L;
        boolean nextMutated = false;
        for (int index = 0; index < journal.destinationSlots().size(); index++) {
            CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
            ItemStack live = inventory.main.get(slot.slot());
            if (index < journal.destinationEscrowSlots()) {
                if (!MinecraftCustodyTransferLineage.isOwnSentinel(
                        live, journal.destinationReceiptId(), slot.slot())) {
                    return ProgressState.DRIFT;
                }
                escrowedPre = Math.addExact(escrowedPre, slot.beforeUnits());
            } else if (index == journal.destinationEscrowSlots()
                    && MinecraftCustodyTransferLineage.isOwnSentinel(
                            live, journal.destinationReceiptId(), slot.slot())) {
                nextMutated = true;
                escrowedPre = Math.addExact(escrowedPre, slot.beforeUnits());
            } else if (MinecraftCustodyTransferLineage.lineage(
                    live, journal.destinationReceiptId(), slot.slot())
                    != MinecraftCustodyTransferLineage.Lineage.UNMARKED
                    || !matches(world, live, slot, slot.beforeUnits())) {
                return ProgressState.DRIFT;
            }
        }
        long expected;
        try {
            expected = Math.subtractExact(journal.preDestinationResourceUnits(), escrowedPre);
        } catch (ArithmeticException invalid) {
            return ProgressState.DRIFT;
        }
        if (resourceCount(inventory, journal.resource()) != expected) return ProgressState.DRIFT;
        if (nextMutated) return ProgressState.NEXT_MUTATED;
        return journal.destinationEscrowSlots() == journal.destinationSlots().size()
                ? ProgressState.COMPLETE : ProgressState.READY;
    }

    private boolean installNextDestinationEscrow(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        int index = journal.destinationEscrowSlots();
        if (index < 0 || index >= journal.destinationSlots().size()) return false;
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
        if (slot.slot() < 0 || slot.slot() >= inventory.main.size()) return false;
        ItemStack live = inventory.main.get(slot.slot());
        if (MinecraftCustodyTransferLineage.lineage(
                live, journal.destinationReceiptId(), slot.slot())
                != MinecraftCustodyTransferLineage.Lineage.UNMARKED
                || !matches(world, live, slot, slot.beforeUnits())) {
            return false;
        }
        inventory.setItem(slot.slot(), MinecraftCustodyTransferLineage.sentinel(
                journal.destinationReceiptId(), slot.slot()));
        inventory.setChanged();
        return destinationEscrow(world, inventory, journal) == ProgressState.NEXT_MUTATED;
    }

    private boolean installNextAuthorizedDestination(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        int index = journal.destinationInstalledSlots();
        if (index < 0 || index >= journal.destinationSlots().size()) return false;
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
        if (slot.slot() < 0 || slot.slot() >= inventory.main.size()) return false;
        ItemStack live = inventory.main.get(slot.slot());
        boolean currentLock = hasOutputLock(furnace, journal, index);
        boolean nextLock = hasOutputLock(furnace, journal, index + 1);
        if (currentLock) {
            if (!MinecraftCustodyTransferLineage.isOwnSentinel(
                    live, journal.destinationReceiptId(), slot.slot())) {
                return false;
            }
            furnace.setItem(OUTPUT_SLOT, MinecraftCustodyTransferLineage.furnaceOutputLock(
                    journal.furnaceOutputLock().receiptId(), index + 1));
            furnace.setChanged();
            nextLock = true;
        }
        if (!nextLock) return false;
        long post = slot.beforeUnits() + slot.transferUnits();
        if (MinecraftCustodyTransferLineage.isOwnSentinel(
                live, journal.destinationReceiptId(), slot.slot())) {
            ItemStack payload;
            try {
                payload = MinecraftCustodyTransferPayload.decode(
                        world, journal.payloadBase64(), journal.payloadSha256());
            } catch (RuntimeException invalidPayload) {
                return false;
            }
            inventory.setItem(slot.slot(), payload.copyWithCount((int) post));
            inventory.setChanged();
        } else if (!matches(world, live, slot, post)) {
            return false;
        }
        return hasOutputLock(furnace, journal, index + 1)
                && matches(world, inventory.main.get(slot.slot()), slot, post);
    }

    private boolean hasOutputLock(
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal,
            int installedSlots
    ) {
        return MinecraftCustodyTransferLineage.isOwnFurnaceOutputLock(
                furnace.getItem(OUTPUT_SLOT), journal.furnaceOutputLock().receiptId(), installedSlots);
    }

    private boolean matches(
            ServerLevel world,
            ItemStack live,
            CustodyTransferJournal.SlotPlan slot,
            long units
    ) {
        if (units == 0L) return live.isEmpty();
        return !live.isEmpty() && live.getCount() == units
                && resourceKeys.key(world.registryAccess(), live).equals(slot.resource())
                && MinecraftCustodyTransferPayload.componentSha256(world, live)
                        .equals(slot.componentSha256());
    }

    private long resourceCount(LivingEntityInventory inventory, ResourceKey resource) {
        long total = 0L;
        for (ItemStack stack : inventory.main) {
            if (!stack.isEmpty() && resourceKeys.key(controller.getWorld().registryAccess(), stack).equals(resource)) {
                total = Math.addExact(total, stack.getCount());
            }
        }
        return total;
    }

    private enum ProgressState { READY, NEXT_MUTATED, COMPLETE, DRIFT }

    private static ClaimBackedReservationService.CreditMutationResult result(
            ClaimBackedReservationService.CreditMutationStatus status,
            String reason
    ) {
        return new ClaimBackedReservationService.CreditMutationResult(status, reason);
    }
}
