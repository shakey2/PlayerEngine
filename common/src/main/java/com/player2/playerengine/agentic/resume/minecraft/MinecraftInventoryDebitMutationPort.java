package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.ClaimAllocation;
import com.player2.playerengine.agentic.resume.DebitMutationPort;
import com.player2.playerengine.agentic.resume.InventoryDigest;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;

/** Atomic compare-and-debit adapter for owner-inventory consumptive claims. */
public final class MinecraftInventoryDebitMutationPort implements DebitMutationPort {

    private final PlayerEngineController controller;
    private final MinecraftResourceKeyAdapter resourceKeys;
    private final MinecraftLiveCustodyObserver observer;

    public MinecraftInventoryDebitMutationPort(PlayerEngineController controller) {
        this(controller, new MinecraftResourceKeyAdapter());
    }

    public MinecraftInventoryDebitMutationPort(
            PlayerEngineController controller,
            MinecraftResourceKeyAdapter resourceKeys
    ) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.resourceKeys = Objects.requireNonNull(resourceKeys, "resourceKeys");
        this.observer = new MinecraftLiveCustodyObserver(controller, resourceKeys);
    }

    @Override
    public MutationResult debit(DebitCommand command) {
        Objects.requireNonNull(command, "command");
        if (!isServerThread()) return rejected(Status.REJECTED, "server_thread_required");
        if (!observer.ownerInventoryIdentity().equals(command.custody())) {
            return rejected(Status.CUSTODY_UNAVAILABLE, "owner_custody_mismatch");
        }

        LiveClaimObservation observation;
        InventoryDigest digest;
        try {
            observation = observer.observe(new LiveCustodyObserver.ObservationRequest(
                    command.operationId(),
                    command.expectedDigest().observationEpoch(),
                    List.of(command.custody())));
            digest = InventoryDigest.fresh(observation);
        } catch (RuntimeException rejected) {
            return rejected(Status.REJECTED, "pre_debit_observation_rejected");
        }
        if (!digest.sha256().equals(command.expectedDigest().sha256())) {
            return rejected(Status.DIGEST_MISMATCH, "pre_debit_digest_mismatch");
        }

        Map<ResourceKey, Long> requestedByResource = requestedResources(command);
        if (requestedByResource == null) {
            return rejected(Status.INSUFFICIENT_STOCK, "authorized_stock_insufficient");
        }
        List<SlotDebit> plan = buildPlan(controller.getInventory(), requestedByResource);
        long planned = plan.stream().mapToLong(SlotDebit::units).sum();
        if (planned != command.amount()) {
            return rejected(Status.INSUFFICIENT_STOCK, "live_stock_insufficient");
        }
        return applyPlan(controller.getInventory(), plan);
    }

    private Map<ResourceKey, Long> requestedResources(DebitCommand command) {
        long remaining = command.amount();
        Map<ResourceKey, Long> requested = new TreeMap<>();
        for (ClaimAllocation.ResourceAmount authorized : command.authorizedAllocation()) {
            if (remaining == 0L) break;
            if (!command.selector().accepts(authorized.resource())) continue;
            long take = Math.min(remaining, authorized.units());
            if (take > 0L) requested.put(authorized.resource(), take);
            remaining -= take;
        }
        return remaining == 0L ? requested : null;
    }

    private List<SlotDebit> buildPlan(
            LivingEntityInventory inventory,
            Map<ResourceKey, Long> requestedByResource
    ) {
        Map<ResourceKey, Long> remaining = new TreeMap<>(requestedByResource);
        List<SlotDebit> plan = new ArrayList<>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            ResourceKey resource = resourceKeys.key(controller.getWorld().registryAccess(), stack);
            long needed = remaining.getOrDefault(resource, 0L);
            if (needed <= 0L) continue;
            int take = (int) Math.min(needed, stack.getCount());
            if (take > 0) {
                plan.add(new SlotDebit(slot, resource, take));
                remaining.put(resource, needed - take);
            }
        }
        if (remaining.values().stream().anyMatch(value -> value != 0L)) return List.of();
        return List.copyOf(plan);
    }

    private MutationResult applyPlan(LivingEntityInventory inventory, List<SlotDebit> plan) {
        Map<ResourceKey, Long> applied = new TreeMap<>();
        for (SlotDebit debit : plan) {
            ItemStack live = inventory.getItem(debit.slot());
            if (live.isEmpty() || !resourceKeys.key(controller.getWorld().registryAccess(), live).equals(debit.resource())
                    || live.getCount() < debit.units()) {
                if (applied.isEmpty()) return rejected(Status.DIGEST_MISMATCH, "slot_changed_before_debit");
                inventory.setChanged();
                return applied(applied, "partial_owner_inventory_debit");
            }
            ItemStack removed = inventory.removeItem(debit.slot(), debit.units());
            if (removed.isEmpty() || !resourceKeys.key(controller.getWorld().registryAccess(), removed).equals(debit.resource())) {
                if (applied.isEmpty()) return rejected(Status.REJECTED, "inventory_remove_rejected");
                inventory.setChanged();
                return applied(applied, "partial_owner_inventory_debit");
            }
            applied.merge(debit.resource(), (long) removed.getCount(), Math::addExact);
            if (removed.getCount() != debit.units()) {
                inventory.setChanged();
                return applied(applied, "partial_owner_inventory_debit");
            }
        }
        inventory.setChanged();
        return applied(applied, "owner_inventory_debit");
    }

    private MutationResult applied(Map<ResourceKey, Long> resources, String evidenceToken) {
        List<ClaimAllocation.ResourceAmount> amounts = resources.entrySet().stream()
                .filter(entry -> entry.getValue() > 0L)
                .map(entry -> new ClaimAllocation.ResourceAmount(entry.getKey(), entry.getValue()))
                .toList();
        return new MutationResult(Status.APPLIED, amounts, evidenceToken);
    }

    private static MutationResult rejected(Status status, String evidenceToken) {
        return new MutationResult(status, List.of(), evidenceToken);
    }

    private boolean isServerThread() {
        MinecraftServer server = controller.getWorld().getServer();
        return server != null && server.isSameThread();
    }

    private record SlotDebit(int slot, ResourceKey resource, int units) {}
}
