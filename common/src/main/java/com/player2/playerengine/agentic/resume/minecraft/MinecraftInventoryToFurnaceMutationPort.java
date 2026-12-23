package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.ClaimAllocation;
import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.DebitMutationPort;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.InventoryDigest;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;

/** Crash-reconcilable owner-inventory to frozen-furnace-slot custody transfer. */
public final class MinecraftInventoryToFurnaceMutationPort implements DebitMutationPort {

    private final PlayerEngineController controller;
    private final MinecraftResourceKeyAdapter resourceKeys;
    private final MinecraftLiveCustodyObserver observer;
    private final String furnaceDimensionId;
    private final BlockPos furnacePos;
    private final int furnaceSlot;

    public MinecraftInventoryToFurnaceMutationPort(
            PlayerEngineController controller,
            String furnaceDimensionId,
            BlockPos furnacePos,
            int furnaceSlot
    ) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.resourceKeys = new MinecraftResourceKeyAdapter();
        this.observer = new MinecraftLiveCustodyObserver(controller, resourceKeys);
        this.furnaceDimensionId = Objects.requireNonNull(furnaceDimensionId, "furnaceDimensionId");
        this.furnacePos = Objects.requireNonNull(furnacePos, "furnacePos").immutable();
        if (furnaceSlot < 0 || furnaceSlot > 1) {
            throw new IllegalArgumentException("furnace input/fuel slot out of bounds");
        }
        this.furnaceSlot = furnaceSlot;
    }

    @Override
    public EffectIntent prepareIntent(DebitCommand command, EffectIntent prepared) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(prepared, "prepared");
        ServerLevel world = requireWorldAndThread();
        AbstractFurnaceBlockEntity furnace = requireFurnace(world);
        requireOwnerCustody(command);
        requireFreshDigest(command);
        if (!furnace.getItem(furnaceSlot).isEmpty()) {
            throw new IllegalStateException("furnace slot is not empty");
        }
        ItemStack outputPrestate = furnace.getItem(2).copy();
        MinecraftCustodyTransferLineage.requireUnmarked(outputPrestate);

        Map<ResourceKey, Long> requested = requestedResources(command);
        if (requested == null || requested.size() != 1) {
            throw new IllegalArgumentException("furnace transfer requires one exact resource");
        }
        LivingEntityInventory inventory = controller.getInventory();
        List<SlotTransfer> plan = buildPlan(inventory, requested);
        if (plannedUnits(plan) != command.amount()) {
            throw new IllegalStateException("live stock is insufficient for transfer plan");
        }
        ItemStack payload = combinedStack(plan);
        if (payload.isEmpty() || payload.getCount() != command.amount()) {
            throw new IllegalArgumentException("transfer stack components are incompatible");
        }
        MinecraftCustodyTransferLineage.requireUnmarked(payload);
        ResourceKey resource = requested.keySet().iterator().next();
        MinecraftCustodyTransferPayload.Encoded encoded =
                MinecraftCustodyTransferPayload.encode(world, payload);
        String componentSha = MinecraftCustodyTransferPayload.componentSha256(world, payload);
        MinecraftCustodyTransferPayload.Encoded output =
                MinecraftCustodyTransferPayload.encodeOptional(world, outputPrestate);
        CustodyTransferJournal.FurnaceOutputLock outputLock =
                CustodyTransferJournal.FurnaceOutputLock.planned(
                        receiptId(prepared.intentId(), "furnace-output-lock"),
                        output.base64(), output.sha256(), output.base64(), output.sha256());
        List<CustodyTransferJournal.SlotPlan> sourceSlots = plan.stream()
                .map(value -> new CustodyTransferJournal.SlotPlan(
                        value.slot(), value.resource(), inventory.getItem(value.slot()).getCount(),
                        value.units(), componentSha))
                .toList();
        CustodyTransferJournal journal = new CustodyTransferJournal(
                CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER,
                CustodyTransferJournal.Phase.PLANNED,
                receiptId(prepared.intentId(), "source"),
                receiptId(prepared.intentId(), "destination"),
                resource,
                command.amount(),
                MinecraftCustodyTransferPayload.CODEC_ID,
                encoded.base64(),
                encoded.sha256(),
                resourceCount(inventory, resource),
                0L,
                sourceSlots,
                List.of(new CustodyTransferJournal.SlotPlan(
                        furnaceSlot, resource, 0L, command.amount(), componentSha)),
                0, 0, 0, 0, outputLock);
        return prepared.withTransferJournal(journal);
    }

    @Override
    public MutationResult debit(DebitCommand command) {
        Objects.requireNonNull(command, "command");
        ServerLevel world;
        AbstractFurnaceBlockEntity furnace;
        try {
            world = requireWorldAndThread();
            furnace = requireFurnace(world);
            requireOwnerCustody(command);
        } catch (ContextUnavailable unavailable) {
            return rejected(Status.CUSTODY_UNAVAILABLE, unavailable.reason);
        } catch (RuntimeException rejected) {
            return rejected(Status.REJECTED, "transfer_context_rejected");
        }

        CustodyTransferJournal journal = command.transferJournal();
        if (!validJournal(command, journal)) {
            return rejected(Status.REJECTED, "transfer_journal_mismatch");
        }
        ItemStack payload;
        try {
            payload = MinecraftCustodyTransferPayload.decode(
                    world, journal.payloadBase64(), journal.payloadSha256());
        } catch (RuntimeException invalidPayload) {
            return rejected(Status.REJECTED, "transfer_payload_invalid");
        }
        if (!payloadMatches(world, payload, journal)) {
            return rejected(Status.REJECTED, "transfer_payload_mismatch");
        }

        LivingEntityInventory inventory = controller.getInventory();
        if (journal.furnaceOutputLock().state()
                == CustodyTransferJournal.FurnaceOutputLock.State.PLANNED) {
            return acquireFurnaceOutputLock(world, furnace, payload, journal);
        }
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.HELD) {
            return rejected(Status.REJECTED, "transfer_output_lock_state_invalid");
        }
        return switch (journal.phase()) {
            case PLANNED -> debitPlanned(world, inventory, furnace, payload, journal);
            case SOURCE_REMOVED -> debitSourceRemoved(world, inventory, furnace, payload, journal);
            case DESTINATION_COMMITTED -> debitCommitted(world, inventory, furnace, payload, journal);
            case NONE -> rejected(Status.REJECTED, "transfer_plan_required");
        };
    }

    private MutationResult debitPlanned(
            ServerLevel world,
            LivingEntityInventory inventory,
            AbstractFurnaceBlockEntity furnace,
            ItemStack payload,
            CustodyTransferJournal journal
    ) {
        if (!hasExpectedOutputLock(furnace, journal)) {
            return rejected(Status.DIGEST_MISMATCH, "furnace_output_lock_missing");
        }
        if (!destinationPre(world, furnace, payload, journal)) {
            return rejected(Status.DIGEST_MISMATCH,
                    "destination_changed_before_source_receipt");
        }
        ProgressState source = sourceProgressState(world, inventory, journal);
        if (source == ProgressState.DRIFT) {
            return rejected(Status.DIGEST_MISMATCH, "source_changed_before_removal");
        }
        if (source == ProgressState.COMPLETE) {
            return progress(journal.advance(CustodyTransferJournal.Phase.SOURCE_REMOVED),
                    "source_receipt_observed");
        }
        if (source == ProgressState.READY
                && !removeNextSource(world, inventory, journal)) {
            return rejected(Status.DIGEST_MISMATCH, "source_changed_before_removal");
        }
        return progress(journal.acknowledgeNextSourceSlot(), "source_slot_receipt_observed");
    }

    private MutationResult debitSourceRemoved(
            ServerLevel world,
            LivingEntityInventory inventory,
            AbstractFurnaceBlockEntity furnace,
            ItemStack payload,
            CustodyTransferJournal journal
    ) {
        if (!hasExpectedOutputLock(furnace, journal)) {
            return rejected(Status.DIGEST_MISMATCH, "furnace_output_lock_missing");
        }
        if (sourceProgressState(world, inventory, journal) != ProgressState.COMPLETE) {
            return rejected(Status.DIGEST_MISMATCH, "source_receipt_not_observed");
        }
        ProgressState destination = destinationEscrowState(world, furnace, payload, journal);
        if (destination == ProgressState.DRIFT) {
            return rejected(Status.DIGEST_MISMATCH, "destination_lineage_mismatch");
        }
        if (destination == ProgressState.COMPLETE) {
            return progress(journal.advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED),
                    "destination_receipt_observed");
        }
        if (destination == ProgressState.READY) {
            return progress(journal.acknowledgeNextDestinationEscrow(),
                    "destination_lock_receipt_observed");
        }
        return rejected(Status.DIGEST_MISMATCH, "destination_lock_receipt_drift");
    }

    private MutationResult debitCommitted(
            ServerLevel world,
            LivingEntityInventory inventory,
            AbstractFurnaceBlockEntity furnace,
            ItemStack payload,
            CustodyTransferJournal journal
    ) {
        if (sourceProgressState(world, inventory, journal) != ProgressState.COMPLETE) {
            return rejected(Status.DIGEST_MISMATCH, "transfer_receipt_state_drift");
        }
        if (!hasExpectedOutputLock(furnace, journal)
                && !hasNextOutputLock(furnace, journal)) {
            return rejected(Status.DIGEST_MISMATCH, "furnace_output_lock_missing");
        }
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(0);
        if (journal.destinationProgressSlots() == journal.destinationInstalledSlots()) {
            if (journal.destinationProgressSlots() == journal.destinationSlots().size()) {
                return new MutationResult(
                        Status.APPLIED,
                        List.of(new ClaimAllocation.ResourceAmount(journal.resource(), journal.units())),
                        "owner_to_furnace_transfer",
                        journal);
            }
            if (!hasExpectedOutputLock(furnace, journal)
                    || !destinationPre(world, furnace, payload, journal)) {
                return rejected(Status.DIGEST_MISMATCH, "destination_install_prestate_drift");
            }
            return progress(journal.authorizeNextDestinationInstall(),
                    "destination_install_authorized");
        }
        if (journal.destinationProgressSlots() != journal.destinationInstalledSlots() + 1) {
            return rejected(Status.REJECTED, "destination_install_receipt_order_invalid");
        }
        ItemStack live = furnace.getItem(furnaceSlot);
        if (hasExpectedOutputLock(furnace, journal)) {
            if (!matchesSlot(world, live, slot, slot.beforeUnits())) {
                return rejected(Status.DIGEST_MISMATCH,
                        matchesSlot(world, live, slot, slot.beforeUnits() + slot.transferUnits())
                                ? "destination_identical_external_without_lineage"
                                : "destination_changed_before_install");
            }
            furnace.setItem(2, MinecraftCustodyTransferLineage.furnaceOutputLock(
                    journal.furnaceOutputLock().receiptId(), journal.destinationInstalledSlots() + 1));
            furnace.setItem(furnaceSlot, payload.copyWithCount((int) slot.transferUnits()));
            furnace.setChanged();
        } else if (hasNextOutputLock(furnace, journal)
                && matchesSlot(world, live, slot, slot.beforeUnits())) {
            furnace.setItem(furnaceSlot, payload.copyWithCount((int) slot.transferUnits()));
            furnace.setChanged();
        }
        if (!hasNextOutputLock(furnace, journal)
                || !matchesSlot(world, furnace.getItem(furnaceSlot), slot,
                slot.beforeUnits() + slot.transferUnits())) {
            return rejected(Status.DIGEST_MISMATCH, "destination_install_not_exact");
        }
        return progress(journal.acknowledgeNextDestinationInstall(),
                "destination_install_receipt_observed");
    }

    @Override
    public CleanupResult cleanupApplied(DebitCommand command) {
        Objects.requireNonNull(command, "command");
        CustodyTransferJournal journal = command.transferJournal();
        if (!journal.complete() || !validJournal(command, journal)) {
            return CleanupResult.rejected("transfer_cleanup_journal_mismatch", journal);
        }
        if (!journal.furnaceOutputLock().active()
                || journal.furnaceOutputLock().state()
                == CustodyTransferJournal.FurnaceOutputLock.State.RELEASED) {
            return CleanupResult.notRequired(journal);
        }
        ServerLevel world;
        AbstractFurnaceBlockEntity furnace;
        try {
            world = requireWorldAndThread();
            furnace = requireFurnace(world);
        } catch (ContextUnavailable unavailable) {
            return CleanupResult.waiting(unavailable.reason, journal);
        } catch (RuntimeException rejected) {
            return CleanupResult.rejected("transfer_cleanup_context_rejected", journal);
        }
        if (journal.furnaceOutputLock().state()
                == CustodyTransferJournal.FurnaceOutputLock.State.HELD) {
            if (!hasExpectedOutputLock(furnace, journal)) {
                return CleanupResult.rejected("furnace_output_lock_missing_before_release", journal);
            }
            return CleanupResult.progress("furnace_output_release_authorized",
                    journal.authorizeFurnaceOutputRelease());
        }
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED) {
            return CleanupResult.rejected("furnace_output_release_state_invalid", journal);
        }
        ItemStack output = furnace.getItem(2);
        ItemStack restore;
        try {
            restore = MinecraftCustodyTransferPayload.decodeOptional(
                    world,
                    journal.furnaceOutputLock().restoreOutputPayloadBase64(),
                    journal.furnaceOutputLock().restoreOutputPayloadSha256());
        } catch (RuntimeException invalidPayload) {
            return CleanupResult.rejected("furnace_output_restore_payload_invalid", journal);
        }
        return finishAuthorizedOutputRelease(
                journal,
                new MinecraftFurnaceOutputReleaseGuard.Attempt<>(
                        hasExpectedOutputLock(furnace, journal),
                        MinecraftCustodyTransferLineage.hasAnyMarker(output),
                        restore,
                        () -> furnace.getItem(2),
                        expected -> {
                            furnace.setItem(2, expected.copy());
                            furnace.setChanged();
                        },
                        MinecraftCustodyTransferPayload::exactStackMatches));
    }

    static CleanupResult finishAuthorizedOutputRelease(
            CustodyTransferJournal journal,
            MinecraftFurnaceOutputReleaseGuard.Attempt<?> attempt
    ) {
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED) {
            return CleanupResult.rejected("furnace_output_release_state_invalid", journal);
        }
        MinecraftFurnaceOutputReleaseGuard.Status release = attempt.evaluate();
        if (release == MinecraftFurnaceOutputReleaseGuard.Status.FOREIGN_MARKER) {
            return CleanupResult.rejected("furnace_output_lock_replaced_by_foreign_marker", journal);
        }
        if (release != MinecraftFurnaceOutputReleaseGuard.Status.EXACT) {
            return CleanupResult.rejected("furnace_output_restore_not_exact", journal);
        }
        return CleanupResult.progress("furnace_output_release_observed",
                journal.acknowledgeFurnaceOutputReleased());
    }

    private MutationResult acquireFurnaceOutputLock(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            ItemStack payload,
            CustodyTransferJournal journal
    ) {
        if (!destinationPre(world, furnace, payload, journal)) {
            return rejected(Status.DIGEST_MISMATCH, "destination_changed_before_output_lock");
        }
        ItemStack output = furnace.getItem(2);
        if (MinecraftCustodyTransferPayload.exactPayloadMatches(
                world, output,
                journal.furnaceOutputLock().expectedOutputPayloadBase64(),
                journal.furnaceOutputLock().expectedOutputPayloadSha256())) {
            furnace.setItem(2, MinecraftCustodyTransferLineage.furnaceOutputLock(
                    journal.furnaceOutputLock().receiptId(), 0));
            furnace.setChanged();
        } else if (!MinecraftCustodyTransferLineage.isOwnFurnaceOutputLock(
                output, journal.furnaceOutputLock().receiptId(), 0)) {
            return rejected(Status.DIGEST_MISMATCH, "furnace_output_changed_before_lock");
        }
        if (!MinecraftCustodyTransferLineage.isOwnFurnaceOutputLock(
                furnace.getItem(2), journal.furnaceOutputLock().receiptId(), 0)) {
            return rejected(Status.REJECTED, "furnace_output_lock_rejected");
        }
        return progress(journal.acknowledgeFurnaceOutputLock(),
                "furnace_output_lock_receipt_observed");
    }

    private boolean hasExpectedOutputLock(
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal
    ) {
        return MinecraftCustodyTransferLineage.isOwnFurnaceOutputLock(
                furnace.getItem(2), journal.furnaceOutputLock().receiptId(),
                journal.destinationInstalledSlots());
    }

    private boolean hasNextOutputLock(
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal
    ) {
        return journal.destinationInstalledSlots() < journal.destinationSlots().size()
                && MinecraftCustodyTransferLineage.isOwnFurnaceOutputLock(
                furnace.getItem(2), journal.furnaceOutputLock().receiptId(),
                journal.destinationInstalledSlots() + 1);
    }

    private boolean removeNextSource(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        CustodyTransferJournal.SlotPlan slot =
                journal.sourceSlots().get(journal.sourceProgressSlots());
        ItemStack live = inventory.getItem(slot.slot());
        if (!matchesSlot(world, live, slot, slot.beforeUnits())) return false;
        ItemStack removed = inventory.removeItem(slot.slot(), (int) slot.transferUnits());
        if (removed.getCount() != slot.transferUnits()
                || !resourceKeys.key(world.registryAccess(), removed).equals(slot.resource())
                || !MinecraftCustodyTransferPayload.componentSha256(world, removed)
                        .equals(slot.componentSha256())) {
            return false;
        }
        inventory.setChanged();
        return sourceProgressState(world, inventory, journal) == ProgressState.NEXT_MUTATED;
    }

    private ProgressState sourceProgressState(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        long observedPostUnits = 0L;
        boolean nextMutated = false;
        for (int index = 0; index < journal.sourceSlots().size(); index++) {
            CustodyTransferJournal.SlotPlan slot = journal.sourceSlots().get(index);
            ItemStack live = inventory.getItem(slot.slot());
            long post = slot.beforeUnits() - slot.transferUnits();
            if (index < journal.sourceProgressSlots()) {
                if (!matchesSlot(world, live, slot, post)) return ProgressState.DRIFT;
                observedPostUnits += slot.transferUnits();
            } else if (index == journal.sourceProgressSlots()
                    && index < journal.sourceSlots().size()
                    && matchesSlot(world, live, slot, post)) {
                nextMutated = true;
                observedPostUnits += slot.transferUnits();
            } else if (!matchesSlot(world, live, slot, slot.beforeUnits())) {
                return ProgressState.DRIFT;
            }
        }
        long expectedResourceUnits;
        try {
            expectedResourceUnits = Math.subtractExact(
                    journal.preSourceResourceUnits(), observedPostUnits);
        } catch (ArithmeticException impossible) {
            return ProgressState.DRIFT;
        }
        if (resourceCount(inventory, journal.resource()) != expectedResourceUnits) {
            return ProgressState.DRIFT;
        }
        if (nextMutated) return ProgressState.NEXT_MUTATED;
        return journal.sourceProgressSlots() == journal.sourceSlots().size()
                ? ProgressState.COMPLETE : ProgressState.READY;
    }

    private boolean destinationPre(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            ItemStack payload,
            CustodyTransferJournal journal
    ) {
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(0);
        ItemStack live = furnace.getItem(furnaceSlot);
        return MinecraftCustodyTransferLineage.lineage(
                live, journal.destinationReceiptId(), slot.slot())
                == MinecraftCustodyTransferLineage.Lineage.UNMARKED
                && matchesSlot(world, live, slot, slot.beforeUnits());
    }

    private ProgressState destinationEscrowState(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            ItemStack payload,
            CustodyTransferJournal journal
    ) {
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(0);
        ItemStack live = furnace.getItem(furnaceSlot);
        if (journal.destinationEscrowSlots() > 0) {
            return destinationPre(world, furnace, payload, journal)
                    ? ProgressState.COMPLETE : ProgressState.DRIFT;
        }
        if (destinationPre(world, furnace, payload, journal)) return ProgressState.READY;
        return ProgressState.DRIFT;
    }

    private boolean matchesSlot(
            ServerLevel world,
            ItemStack live,
            CustodyTransferJournal.SlotPlan slot,
            long expectedUnits
    ) {
        if (expectedUnits == 0L) return live.isEmpty();
        return !live.isEmpty()
                && live.getCount() == expectedUnits
                && resourceKeys.key(world.registryAccess(), live).equals(slot.resource())
                && MinecraftCustodyTransferPayload.componentSha256(world, live)
                        .equals(slot.componentSha256());
    }

    private boolean validJournal(DebitCommand command, CustodyTransferJournal journal) {
        if (journal.protocol() != CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER
                || journal.units() != command.amount()
                || journal.destinationSlots().size() != 1
                || journal.destinationSlots().get(0).slot() != furnaceSlot
                || !journal.furnaceOutputLock().active()
                || !command.selector().accepts(journal.resource())) {
            return false;
        }
        long authorized = command.authorizedAllocation().stream()
                .filter(value -> value.resource().equals(journal.resource()))
                .mapToLong(ClaimAllocation.ResourceAmount::units)
                .sum();
        return authorized >= journal.units()
                && MinecraftCustodyTransferPayload.CODEC_ID.equals(journal.payloadCodecId());
    }

    private boolean payloadMatches(
            ServerLevel world,
            ItemStack payload,
            CustodyTransferJournal journal
    ) {
        return !payload.isEmpty()
                && !MinecraftCustodyTransferLineage.hasAnyMarker(payload)
                && payload.getCount() == journal.units()
                && resourceKeys.key(world.registryAccess(), payload).equals(journal.resource())
                && MinecraftCustodyTransferPayload.componentSha256(world, payload)
                        .equals(journal.destinationSlots().get(0).componentSha256());
    }

    private Map<ResourceKey, Long> requestedResources(DebitCommand command) {
        long remaining = command.amount();
        Map<ResourceKey, Long> result = new TreeMap<>();
        for (ClaimAllocation.ResourceAmount authorized : command.authorizedAllocation()) {
            if (remaining == 0L) break;
            if (!command.selector().accepts(authorized.resource())) continue;
            long units = Math.min(remaining, authorized.units());
            if (units > 0L) result.put(authorized.resource(), units);
            remaining -= units;
        }
        return remaining == 0L ? result : null;
    }

    private List<SlotTransfer> buildPlan(
            LivingEntityInventory inventory,
            Map<ResourceKey, Long> requested
    ) {
        Map<ResourceKey, Long> remaining = new TreeMap<>(requested);
        List<SlotTransfer> result = new ArrayList<>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            ResourceKey resource = resourceKeys.key(controller.getWorld().registryAccess(), stack);
            long needed = remaining.getOrDefault(resource, 0L);
            if (needed <= 0L) continue;
            int units = (int) Math.min(needed, stack.getCount());
            if (units > 0) {
                result.add(new SlotTransfer(slot, resource, units, stack.copyWithCount(units)));
                remaining.put(resource, needed - units);
            }
        }
        return remaining.values().stream().anyMatch(value -> value != 0L)
                ? List.of() : List.copyOf(result);
    }

    private static ItemStack combinedStack(List<SlotTransfer> plan) {
        if (plan.isEmpty()) return ItemStack.EMPTY;
        ItemStack result = plan.get(0).stack().copy();
        int total = 0;
        for (SlotTransfer transfer : plan) {
            if (!ItemStack.isSameItemSameComponents(result, transfer.stack())) return ItemStack.EMPTY;
            total = Math.addExact(total, transfer.units());
        }
        if (total > result.getMaxStackSize()) return ItemStack.EMPTY;
        result.setCount(total);
        return result;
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

    private void requireFreshDigest(DebitCommand command) {
        LiveClaimObservation observation = observer.observe(new LiveCustodyObserver.ObservationRequest(
                command.operationId(), command.expectedDigest().observationEpoch(),
                List.of(command.custody())));
        InventoryDigest liveDigest = InventoryDigest.fresh(observation);
        if (!liveDigest.sha256().equals(command.expectedDigest().sha256())) {
            throw new IllegalStateException("pre-transfer digest mismatch");
        }
    }

    private void requireOwnerCustody(DebitCommand command) {
        if (!observer.ownerInventoryIdentity().equals(command.custody())) {
            throw new ContextUnavailable("owner_custody_mismatch");
        }
    }

    private ServerLevel requireWorldAndThread() {
        ServerLevel world = controller.getWorld();
        if (world == null) throw new ContextUnavailable("furnace_world_unavailable");
        if (!isServerThread(world)) throw new IllegalStateException("server thread required");
        return world;
    }

    private AbstractFurnaceBlockEntity requireFurnace(ServerLevel world) {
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
                case AVAILABLE -> throw new IllegalStateException("available custody cannot be unavailable");
            };
            throw new ContextUnavailable(reason);
        }
        if (!(destination.destination() instanceof AbstractFurnaceBlockEntity furnace)) {
            throw new ContextUnavailable("furnace_custody_unavailable");
        }
        return furnace;
    }

    private static MutationResult progress(CustodyTransferJournal journal, String token) {
        return new MutationResult(Status.PROGRESS, List.of(), token, journal);
    }

    private static MutationResult rejected(Status status, String evidenceToken) {
        return new MutationResult(status, List.of(), evidenceToken);
    }

    private static long plannedUnits(List<SlotTransfer> plan) {
        long result = 0L;
        for (SlotTransfer transfer : plan) result = Math.addExact(result, transfer.units());
        return result;
    }

    private static UUID receiptId(UUID intentId, String suffix) {
        return UUID.nameUUIDFromBytes((intentId + ":" + suffix).getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isServerThread(ServerLevel world) {
        MinecraftServer server = world.getServer();
        return server != null && server.isSameThread();
    }

    private enum ProgressState { READY, NEXT_MUTATED, COMPLETE, DRIFT }

    private record SlotTransfer(int slot, ResourceKey resource, int units, ItemStack stack) {}

    private static final class ContextUnavailable extends RuntimeException {
        private final String reason;

        private ContextUnavailable(String reason) {
            super(reason);
            this.reason = reason;
        }
    }
}
