package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.ClaimAllocation;
import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.EffectIntentReconciler;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.InventoryDigest;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.List;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;

/** Classifies a PREPARED exact owner-to-furnace debit after process loss. */
public final class MinecraftFurnaceTransferIntentReconciler implements EffectIntentReconciler {

    private final PlayerEngineController controller;
    private final String furnaceDimensionId;
    private final BlockPos furnacePos;
    private final int furnaceSlot;
    private final CustodyIdentity ownerCustody;
    private final MinecraftResourceKeyAdapter resourceKeys;
    private final MinecraftLiveCustodyObserver observer;

    public MinecraftFurnaceTransferIntentReconciler(
            PlayerEngineController controller,
            String furnaceDimensionId,
            BlockPos furnacePos,
            int furnaceSlot,
            CustodyIdentity ownerCustody
    ) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.furnaceDimensionId = Objects.requireNonNull(
                furnaceDimensionId, "furnaceDimensionId");
        this.furnacePos = Objects.requireNonNull(furnacePos, "furnacePos").immutable();
        if (furnaceSlot < 0 || furnaceSlot > 1) {
            throw new IllegalArgumentException("furnace input/fuel slot out of bounds");
        }
        this.furnaceSlot = furnaceSlot;
        this.ownerCustody = Objects.requireNonNull(ownerCustody, "ownerCustody");
        this.resourceKeys = new MinecraftResourceKeyAdapter();
        this.observer = new MinecraftLiveCustodyObserver(controller, resourceKeys);
    }

    @Override
    public Decision reconcile(EffectIntent intent) {
        Objects.requireNonNull(intent, "intent");
        ServerLevel world = controller.getWorld();
        if (world == null) {
            return decision(Outcome.WAITING_CONTEXT, List.of(), "furnace_custody_unavailable");
        }
        FrozenFurnaceCustodyGate.Result<?> destination = FrozenFurnaceCustodyGate.resolve(
                furnaceDimensionId,
                world.dimension().location().toString(),
                () -> ChunkReadiness.isReady(world, furnacePos),
                () -> world.getBlockEntity(furnacePos));
        if (!destination.available()) {
            String reason = switch (destination.status()) {
                case WRONG_DIMENSION -> "furnace_dimension_unavailable";
                case CHUNK_UNLOADED -> "furnace_chunk_unloaded";
                case DESTINATION_UNAVAILABLE -> "furnace_custody_unavailable";
                case AVAILABLE -> throw new IllegalStateException(
                        "available furnace custody cannot be unavailable");
            };
            return decision(Outcome.WAITING_CONTEXT, List.of(), reason);
        }
        if (!(destination.destination() instanceof AbstractFurnaceBlockEntity furnace)) {
            return decision(Outcome.WAITING_CONTEXT, List.of(), "furnace_custody_unavailable");
        }
        if (!observer.ownerInventoryIdentity().equals(ownerCustody)) {
            return decision(Outcome.AMBIGUOUS, List.of(), "owner_custody_mismatch");
        }
        CustodyTransferJournal journal = intent.transferJournal();
        if (journal.protocol() == CustodyTransferJournal.Protocol.NONE) {
            return reconcileLegacyObservation(intent, furnace);
        }
        if (journal.protocol() != CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER
                || journal.units() != intent.requestedUnits()
                || journal.destinationSlots().size() != 1
                || journal.destinationSlots().get(0).slot() != furnaceSlot
                || !journal.furnaceOutputLock().active()) {
            return decision(Outcome.AMBIGUOUS, List.of(), "transfer_journal_mismatch");
        }
        if (intent.state() == EffectIntent.State.APPLIED) {
            return reconcileAppliedCleanup(world, furnace, intent, journal);
        }
        if (journal.furnaceOutputLock().state()
                == CustodyTransferJournal.FurnaceOutputLock.State.PLANNED) {
            ItemStack output = furnace.getItem(2);
            if (MinecraftCustodyTransferLineage.isOwnFurnaceOutputLock(
                    output, journal.furnaceOutputLock().receiptId(), 0)
                    && destinationPre(world, furnace, journal)) {
                return new Decision(Outcome.PROGRESS, List.of(),
                        "furnace_output_lock_observed", journal.acknowledgeFurnaceOutputLock());
            }
            if (!MinecraftCustodyTransferPayload.exactPayloadMatches(
                    world, output,
                    journal.furnaceOutputLock().expectedOutputPayloadBase64(),
                    journal.furnaceOutputLock().expectedOutputPayloadSha256())
                    || !destinationPre(world, furnace, journal)) {
                return decision(Outcome.AMBIGUOUS, List.of(),
                        "furnace_output_lock_prestate_drift");
            }
            return decision(Outcome.NOT_APPLIED, List.of(), "transfer_prestate_unchanged");
        }
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.HELD) {
            return decision(Outcome.AMBIGUOUS, List.of(), "furnace_output_lock_state_invalid");
        }
        boolean exactLock = hasOutputLock(furnace, journal, journal.destinationInstalledSlots());
        boolean nextLock = journal.destinationInstalledSlots() < journal.destinationSlots().size()
                && hasOutputLock(furnace, journal, journal.destinationInstalledSlots() + 1);
        if (!exactLock && !nextLock && journal.destinationInstalledSlots() < journal.destinationSlots().size()) {
            return decision(Outcome.AMBIGUOUS, List.of(), "furnace_output_lock_missing");
        }
        if (journal.destinationInstalledSlots() == journal.destinationSlots().size()) {
            // The installed-slot receipt was persisted while the output lock was still present.
            // Input may now be empty, consumed, substituted, or otherwise advanced; lineage wins.
            return decision(Outcome.APPLIED,
                    List.of(new ClaimAllocation.ResourceAmount(journal.resource(), journal.units())),
                    "owner_to_furnace_transfer_receipt_verified");
        }
        LivingEntityInventory inventory = controller.getInventory();
        ProgressState source = sourceProgress(world, inventory, journal);
        if (source == ProgressState.DRIFT) {
            return decision(Outcome.AMBIGUOUS, List.of(), "transfer_source_receipt_drift");
        }
        if (journal.phase() == CustodyTransferJournal.Phase.PLANNED) {
            if (!destinationPre(world, furnace, journal)) {
                return decision(Outcome.AMBIGUOUS, List.of(),
                        "destination_precedes_durable_source_receipt");
            }
            if (source == ProgressState.NEXT_MUTATED) {
                return new Decision(Outcome.PROGRESS, List.of(),
                        "transfer_source_slot_observed", journal.acknowledgeNextSourceSlot());
            }
            if (source == ProgressState.COMPLETE) {
                return new Decision(Outcome.PROGRESS, List.of(),
                        "transfer_source_phase_observed",
                        journal.advance(CustodyTransferJournal.Phase.SOURCE_REMOVED));
            }
            return decision(Outcome.WAITING_CONTEXT, List.of(),
                    "transfer_source_progress_recoverable");
        }
        if (journal.phase() == CustodyTransferJournal.Phase.SOURCE_REMOVED) {
            if (source != ProgressState.COMPLETE) {
                return decision(Outcome.AMBIGUOUS, List.of(), "transfer_source_receipt_drift");
            }
            ProgressState escrow = destinationEscrow(world, furnace, journal);
            if (escrow == ProgressState.NEXT_MUTATED || escrow == ProgressState.READY) {
                return new Decision(Outcome.PROGRESS, List.of(),
                        "transfer_destination_lock_observed",
                        journal.acknowledgeNextDestinationEscrow());
            }
            if (escrow == ProgressState.COMPLETE) {
                return new Decision(Outcome.PROGRESS, List.of(),
                        "transfer_destination_phase_observed",
                        journal.advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED));
            }
            return decision(Outcome.AMBIGUOUS, List.of(), "transfer_destination_lock_drift");
        }
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(0);
        ItemStack live = furnace.getItem(furnaceSlot);
        if (journal.destinationProgressSlots() == journal.destinationInstalledSlots()) {
            if (!exactLock || !matchesSlot(world, live, slot, slot.beforeUnits())) {
                return decision(Outcome.AMBIGUOUS, List.of(),
                        "transfer_destination_install_prestate_drift");
            }
            return new Decision(Outcome.PROGRESS, List.of(),
                    "transfer_destination_install_authorized",
                    journal.authorizeNextDestinationInstall());
        }
        if (journal.destinationProgressSlots() != journal.destinationInstalledSlots() + 1) {
            return decision(Outcome.AMBIGUOUS, List.of(), "transfer_install_receipt_order_invalid");
        }
        long installed = slot.beforeUnits() + slot.transferUnits();
        if (installNextAuthorizedDestination(world, furnace, journal)) {
            return new Decision(Outcome.PROGRESS, List.of(),
                    "transfer_destination_install_observed",
                    journal.acknowledgeNextDestinationInstall());
        }
        if (exactLock && matchesSlot(world, live, slot, installed)) {
            return decision(Outcome.AMBIGUOUS, List.of(),
                    "transfer_identical_external_without_lineage");
        }
        return decision(nextLock && matchesSlot(world, live, slot, slot.beforeUnits())
                        ? Outcome.WAITING_CONTEXT : Outcome.AMBIGUOUS,
                List.of(), nextLock && matchesSlot(world, live, slot, slot.beforeUnits())
                        ? "transfer_destination_install_recoverable"
                        : "transfer_destination_install_drift");
    }

    private boolean installNextAuthorizedDestination(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal
    ) {
        int index = journal.destinationInstalledSlots();
        if (index < 0 || index >= journal.destinationSlots().size()) return false;
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
        ItemStack live = furnace.getItem(furnaceSlot);
        boolean currentLock = hasOutputLock(furnace, journal, index);
        boolean nextLock = hasOutputLock(furnace, journal, index + 1);
        long post = slot.beforeUnits() + slot.transferUnits();
        if (currentLock) {
            if (!matchesSlot(world, live, slot, slot.beforeUnits())) return false;
            ItemStack payload;
            try {
                payload = MinecraftCustodyTransferPayload.decode(
                        world, journal.payloadBase64(), journal.payloadSha256());
            } catch (RuntimeException invalidPayload) {
                return false;
            }
            furnace.setItem(2, MinecraftCustodyTransferLineage.furnaceOutputLock(
                    journal.furnaceOutputLock().receiptId(), index + 1));
            furnace.setChanged();
            nextLock = true;
            furnace.setItem(furnaceSlot, payload.copyWithCount((int) post));
            furnace.setChanged();
        } else if (nextLock && matchesSlot(world, live, slot, slot.beforeUnits())) {
            ItemStack payload;
            try {
                payload = MinecraftCustodyTransferPayload.decode(
                        world, journal.payloadBase64(), journal.payloadSha256());
            } catch (RuntimeException invalidPayload) {
                return false;
            }
            furnace.setItem(furnaceSlot, payload.copyWithCount((int) post));
            furnace.setChanged();
        }
        return nextLock && hasOutputLock(furnace, journal, index + 1)
                && matchesSlot(world, furnace.getItem(furnaceSlot), slot, post);
    }

    private Decision reconcileAppliedCleanup(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            EffectIntent intent,
            CustodyTransferJournal journal
    ) {
        if (!journal.complete()) {
            return decision(Outcome.AMBIGUOUS, List.of(), "applied_transfer_receipt_incomplete");
        }
        CustodyTransferJournal.FurnaceOutputLock.State state = journal.furnaceOutputLock().state();
        if (state == CustodyTransferJournal.FurnaceOutputLock.State.HELD) {
            if (!hasOutputLock(furnace, journal, journal.destinationInstalledSlots())) {
                return decision(Outcome.AMBIGUOUS, List.of(),
                        "furnace_output_lock_missing_before_release");
            }
            return new Decision(Outcome.PROGRESS, List.of(),
                    "furnace_output_release_authorized",
                    journal.authorizeFurnaceOutputRelease());
        }
        if (state == CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED) {
            ItemStack output = furnace.getItem(2);
            ItemStack restore;
            try {
                restore = MinecraftCustodyTransferPayload.decodeOptional(
                        world,
                        journal.furnaceOutputLock().restoreOutputPayloadBase64(),
                        journal.furnaceOutputLock().restoreOutputPayloadSha256());
            } catch (RuntimeException invalidPayload) {
                return decision(Outcome.AMBIGUOUS, List.of(),
                        "furnace_output_restore_payload_invalid");
            }
            return finishAuthorizedOutputRelease(
                    journal,
                    new MinecraftFurnaceOutputReleaseGuard.Attempt<>(
                            hasOutputLock(furnace, journal, journal.destinationInstalledSlots()),
                            MinecraftCustodyTransferLineage.hasAnyMarker(output),
                            restore,
                            () -> furnace.getItem(2),
                            expected -> {
                                furnace.setItem(2, expected.copy());
                                furnace.setChanged();
                            },
                            MinecraftCustodyTransferPayload::exactStackMatches));
        }
        return state == CustodyTransferJournal.FurnaceOutputLock.State.RELEASED
                ? decision(Outcome.APPLIED, intent.appliedResources(),
                "owner_to_furnace_transfer_receipt_verified")
                : decision(Outcome.AMBIGUOUS, List.of(), "furnace_output_lock_state_invalid");
    }

    static Decision finishAuthorizedOutputRelease(
            CustodyTransferJournal journal,
            MinecraftFurnaceOutputReleaseGuard.Attempt<?> attempt
    ) {
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED) {
            return decision(Outcome.AMBIGUOUS, List.of(), "furnace_output_lock_state_invalid");
        }
        MinecraftFurnaceOutputReleaseGuard.Status release = attempt.evaluate();
        if (release == MinecraftFurnaceOutputReleaseGuard.Status.FOREIGN_MARKER) {
            return decision(Outcome.AMBIGUOUS, List.of(),
                    "furnace_output_lock_replaced_by_foreign_marker");
        }
        if (release != MinecraftFurnaceOutputReleaseGuard.Status.EXACT) {
            return decision(Outcome.AMBIGUOUS, List.of(),
                    "furnace_output_restore_not_exact");
        }
        return new Decision(Outcome.PROGRESS, List.of(),
                "furnace_output_release_observed",
                journal.acknowledgeFurnaceOutputReleased());
    }

    private boolean hasOutputLock(
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal,
            int installedSlots
    ) {
        return MinecraftCustodyTransferLineage.isOwnFurnaceOutputLock(
                furnace.getItem(2), journal.furnaceOutputLock().receiptId(), installedSlots);
    }

    private Decision reconcileLegacyObservation(
            EffectIntent intent,
            AbstractFurnaceBlockEntity furnace
    ) {
        InventoryDigest live;
        try {
            LiveClaimObservation observation = observer.observe(
                    new LiveCustodyObserver.ObservationRequest(
                            intent.operationId(), intent.preDebitDigest().observationEpoch(),
                            List.of(ownerCustody)));
            if (observation.contextState(ownerCustody)
                    == LiveClaimObservation.ContextState.UNAVAILABLE) {
                return decision(Outcome.WAITING_CONTEXT, List.of(), "owner_custody_unavailable");
            }
            if (observation.contextState(ownerCustody)
                    != LiveClaimObservation.ContextState.AVAILABLE) {
                return decision(Outcome.AMBIGUOUS, List.of(), "owner_custody_ambiguous");
            }
            live = InventoryDigest.fresh(observation);
        } catch (RuntimeException unavailable) {
            return decision(Outcome.WAITING_CONTEXT, List.of(), "owner_custody_unavailable");
        }
        if (furnace.getItem(furnaceSlot).isEmpty()
                && live.sameBoundedContent(intent.preDebitDigest())) {
            return decision(Outcome.NOT_APPLIED, List.of(), "legacy_transfer_prestate_unchanged");
        }
        return decision(Outcome.AMBIGUOUS, List.of(), "legacy_transfer_lacks_exact_receipts");
    }

    private ProgressState sourceProgress(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        long observedPost = 0L;
        boolean nextMutated = false;
        for (int index = 0; index < journal.sourceSlots().size(); index++) {
            CustodyTransferJournal.SlotPlan slot = journal.sourceSlots().get(index);
            ItemStack live = inventory.getItem(slot.slot());
            long post = slot.beforeUnits() - slot.transferUnits();
            if (index < journal.sourceProgressSlots()) {
                if (!matchesSlot(world, live, slot, post)) return ProgressState.DRIFT;
                observedPost = Math.addExact(observedPost, slot.transferUnits());
            } else if (index == journal.sourceProgressSlots()
                    && matchesSlot(world, live, slot, post)) {
                nextMutated = true;
                observedPost = Math.addExact(observedPost, slot.transferUnits());
            } else if (!matchesSlot(world, live, slot, slot.beforeUnits())) {
                return ProgressState.DRIFT;
            }
        }
        long resourceUnits = resourceCount(inventory, journal.resource());
        long expected;
        try {
            expected = Math.subtractExact(journal.preSourceResourceUnits(), observedPost);
        } catch (ArithmeticException impossible) {
            return ProgressState.DRIFT;
        }
        if (resourceUnits != expected) return ProgressState.DRIFT;
        if (nextMutated) return ProgressState.NEXT_MUTATED;
        return journal.sourceProgressSlots() == journal.sourceSlots().size()
                ? ProgressState.COMPLETE : ProgressState.READY;
    }

    private boolean destinationPre(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal
    ) {
        ItemStack live = furnace.getItem(furnaceSlot);
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(0);
        return MinecraftCustodyTransferLineage.lineage(
                live, journal.destinationReceiptId(), slot.slot())
                == MinecraftCustodyTransferLineage.Lineage.UNMARKED
                && matchesSlot(world, live, slot, slot.beforeUnits());
    }

    private ProgressState destinationEscrow(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal
    ) {
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(0);
        ItemStack live = furnace.getItem(furnaceSlot);
        if (journal.destinationEscrowSlots() > 0) {
            return destinationPre(world, furnace, journal)
                    ? ProgressState.COMPLETE : ProgressState.DRIFT;
        }
        if (destinationPre(world, furnace, journal)) return ProgressState.READY;
        return ProgressState.DRIFT;
    }

    private boolean matchesSlot(
            ServerLevel world,
            ItemStack live,
            CustodyTransferJournal.SlotPlan slot,
            long units
    ) {
        if (units == 0L) return live.isEmpty();
        return !live.isEmpty()
                && live.getCount() == units
                && resourceKeys.key(world.registryAccess(), live).equals(slot.resource())
                && MinecraftCustodyTransferPayload.componentSha256(world, live)
                        .equals(slot.componentSha256());
    }

    private long resourceCount(LivingEntityInventory inventory, ResourceKey resource) {
        long total = 0L;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.isEmpty() && resourceKeys.key(controller.getWorld().registryAccess(), stack).equals(resource)) {
                total = Math.addExact(total, stack.getCount());
            }
        }
        return total;
    }

    private enum ProgressState { READY, NEXT_MUTATED, COMPLETE, DRIFT }

    private static Decision decision(
            Outcome outcome,
            List<ClaimAllocation.ResourceAmount> resources,
            String reason
    ) {
        return new Decision(outcome, resources, reason);
    }
}
