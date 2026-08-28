package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;

/** Server-thread observer for the owner's carried inventory custody. */
public final class MinecraftLiveCustodyObserver implements LiveCustodyObserver {

    private final PlayerEngineController controller;
    private final MinecraftResourceKeyAdapter resourceKeys;
    private final MinecraftContainerCustodyObserver containerObserver;

    public MinecraftLiveCustodyObserver(PlayerEngineController controller) {
        this(controller, new MinecraftResourceKeyAdapter());
    }

    public MinecraftLiveCustodyObserver(
            PlayerEngineController controller,
            MinecraftResourceKeyAdapter resourceKeys
    ) {
        this(controller, resourceKeys, new MinecraftContainerCustodyObserver(controller, resourceKeys));
    }

    public MinecraftLiveCustodyObserver(
            PlayerEngineController controller,
            MinecraftResourceKeyAdapter resourceKeys,
            MinecraftContainerCustodyObserver containerObserver
    ) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.resourceKeys = Objects.requireNonNull(resourceKeys, "resourceKeys");
        this.containerObserver = Objects.requireNonNull(containerObserver, "containerObserver");
    }

    public CustodyIdentity ownerInventoryIdentity() {
        return new CustodyIdentity(
                InventoryCustodyRecoveryProtocol.ID,
                CustodyContract.Scope.OWNER_INVENTORY,
                controller.getEntity().getUUID().toString());
    }

    public CustodyIdentity containerIdentity(
            String dimensionId,
            net.minecraft.core.BlockPos canonicalPos,
            com.player2.playerengine.containeraccess.ContainerKind kind,
            net.minecraft.core.BlockPos secondaryPos) {
        return containerObserver.identity(dimensionId, canonicalPos, kind, secondaryPos);
    }

    public MinecraftContainerCustodyObserver containerObserver() {
        return containerObserver;
    }

    @Override
    public LiveClaimObservation observe(ObservationRequest request) {
        Objects.requireNonNull(request, "request");
        CustodyIdentity owner = ownerInventoryIdentity();
        boolean serverThread = isServerThread();
        boolean ownerRequested = false;
        LiveClaimObservation containerObservation = containerObserver.observe(request);
        Map<CustodyIdentity, LiveClaimObservation.CustodyContext> containerContexts = new HashMap<>();
        for (LiveClaimObservation.CustodyContext context : containerObservation.custodyContexts()) {
            containerContexts.put(context.identity(), context);
        }
        List<LiveClaimObservation.CustodyContext> contexts = new ArrayList<>();
        for (CustodyIdentity required : request.requiredCustodies()) {
            LiveClaimObservation.ContextState state;
            String reason;
            if (!serverThread) {
                state = LiveClaimObservation.ContextState.UNAVAILABLE;
                reason = "server_thread_required";
            } else if (required.equals(owner)) {
                state = LiveClaimObservation.ContextState.AVAILABLE;
                reason = "owner_inventory_live";
                ownerRequested = true;
            } else if (required.scope() == CustodyContract.Scope.VANILLA_CONTAINER) {
                LiveClaimObservation.CustodyContext container = containerContexts.get(required);
                if (container == null) {
                    state = LiveClaimObservation.ContextState.UNAVAILABLE;
                    reason = "container_identity_unknown";
                } else {
                    state = container.state();
                    reason = container.reasonToken();
                }
            } else if (required.protocolId().equals(owner.protocolId())
                    && required.scope() == owner.scope()) {
                state = LiveClaimObservation.ContextState.IDENTITY_MISMATCH;
                reason = "owner_identity_mismatch";
            } else {
                state = LiveClaimObservation.ContextState.UNAVAILABLE;
                reason = "custody_not_loaded";
            }
            contexts.add(new LiveClaimObservation.CustodyContext(required, state, reason));
        }

        List<LiveClaimObservation.ObservedStock> stock = new ArrayList<>();
        if (ownerRequested) stock.addAll(observeOwnerInventory(owner));
        stock.addAll(containerObservation.stock());
        return new LiveClaimObservation(request.expectedEpoch(), contexts, stock);
    }

    private List<LiveClaimObservation.ObservedStock> observeOwnerInventory(CustodyIdentity owner) {
        LivingEntityInventory inventory = controller.getInventory();
        Map<ResourceKey, StockAggregate> aggregate = new TreeMap<>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.isEmpty() || stack.getCount() <= 0) continue;
            ResourceKey key = resourceKeys.key(controller.getWorld().registryAccess(), stack);
            StockAggregate current = aggregate.computeIfAbsent(key, ignored -> new StockAggregate());
            current.add(stack.getCount(), resourceKeys.carriesDurability(stack),
                    resourceKeys.remainingDurabilityPerUnit(stack));
        }
        List<LiveClaimObservation.ObservedStock> observed = new ArrayList<>(aggregate.size());
        aggregate.forEach((key, value) -> observed.add(new LiveClaimObservation.ObservedStock(
                owner,
                key,
                value.units,
                value.hasDurability ? Math.multiplyExact(value.units, value.minimumDurability) : 0L,
                LiveClaimObservation.Evidence.LIVE_OBSERVED)));
        return List.copyOf(observed);
    }

    private boolean isServerThread() {
        MinecraftServer server = controller.getWorld().getServer();
        return server != null && server.isSameThread();
    }

    private static final class StockAggregate {
        private long units;
        private long minimumDurability = Long.MAX_VALUE;
        private boolean hasDurability;

        private void add(long count, boolean carriesDurability, long durabilityPerUnit) {
            units = Math.addExact(units, count);
            if (carriesDurability) {
                hasDurability = true;
                minimumDurability = Math.min(minimumDurability, durabilityPerUnit);
            }
        }
    }
}
