package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.MaterialAcquisition;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.SourceReceipt;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.automaton.api.entity.IInteractionManagerProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.automaton.api.pathing.goals.GoalBlock;
import com.player2.playerengine.automaton.api.pathing.goals.GoalNear;
import com.player2.playerengine.automaton.pathing.movement.CalculationContext;
import com.player2.playerengine.automaton.pathing.movement.Movement;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.construction.DestroyBlockTask;
import com.player2.playerengine.util.helpers.WorldHelper;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/** One bounded real-world support excursion. Its root owns transient/durable restart and reporting. */
public final class MinePathMaterialTask extends Task {
    public static final long SOURCE_BUDGET_MS = 8_000L;
    public static final long EXCURSION_BUDGET_MS = 60_000L;
    public static final int MAX_CANDIDATES = MineBlockRecoveryAdapter.MAX_PATH_MATERIAL_MUTATIONS;
    private static final List<Block> SOURCES = List.of(
            Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.COARSE_DIRT, Blocks.ROOTED_DIRT, Blocks.MUD, Blocks.MOSS_BLOCK);

    /** Same-root transient facts only. Never serialized or inferred from nearby matching items. */
    public static final class Evidence {
        private final BlockPos position;
        private final LivingEntityInteractionManager interactions;
        private final LivingEntityInventory inventory;
        private LivingEntityInteractionManager.BlockBreakWitness mutation;
        private LivingEntityInventory.InsertionWitness insertion;
        private ItemEntity drop;
        private ItemStack dropStack;

        private Evidence(BlockPos position, LivingEntityInteractionManager interactions,
                LivingEntityInventory inventory) {
            this.position = position.immutable();
            this.interactions = interactions;
            this.inventory = inventory;
        }
        private void pauseBreaking() { interactions.clearBlockBreakWitness(this); }
        public void close() {
            try { pauseBreaking(); }
            finally { inventory.clearInsertionWitness(this); }
        }
    }

    enum AcquisitionDecision { GATHER, RETURN, SHORT }
    enum CreditDecision { WAIT, CREDIT, REJECT }

    /** These live decision seams are shared by mutation/credit paths and fault fixtures. */
    static AcquisitionDecision acquisitionDecision(int stock, int target, int acquired,
            int quota, boolean returning) {
        if (stock >= target) return AcquisitionDecision.RETURN;
        return returning || acquired >= quota ? AcquisitionDecision.SHORT : AcquisitionDecision.GATHER;
    }

    static boolean mutationAllowed(boolean armed, boolean sameSource, boolean alreadyBroken,
            AcquisitionDecision stock, long now, long deadline, long started) {
        return armed && sameSource && !alreadyBroken && stock == AcquisitionDecision.GATHER
                && now < deadline && now - started < EXCURSION_BUDGET_MS;
    }

    static CreditDecision creditDecision(boolean ownedBreak, LivingEntityInventory.InsertionWitness pickup,
            boolean exactDropStillPresent, int liveFree) {
        if (!ownedBreak || pickup == null) return CreditDecision.REJECT;
        if (pickup.attempts() == 0) return exactDropStillPresent ? CreditDecision.WAIT : CreditDecision.REJECT;
        return pickup.verifiedUnit() && liveFree >= pickup.afterFree()
                ? CreditDecision.CREDIT : CreditDecision.REJECT;
    }

    static Item expectedSourceItem(Block block) {
        String output = MineBlockRecoveryAdapter.pathMaterialYield(BuiltInRegistries.BLOCK.getKey(block).toString());
        return output == null ? null : BuiltInRegistries.ITEM.get(ResourceLocation.parse(output));
    }

    static boolean expectedDrop(Item expected, ItemStack actual) {
        return expected != null && actual.getCount() == 1
                && ItemStack.isSameItemSameComponents(actual, expected.getDefaultInstance());
    }

    /** The one route check a server tick has for everybody. Without it this task waits and uses nothing up. */
    private final BooleanSupplier claimCheck;
    private final MaterialReservationService ledger;
    private final BlockPos primary;
    private final BlockPos origin;
    private final double radius;
    private final long deadline;
    private final int mutationAllowance;
    private final Set<BlockPos> protectedRoute;
    private final Set<BlockPos> considered = new HashSet<>();
    private MaterialAcquisition state;
    private Evidence evidence;
    private DestroyBlockTask breaking;
    private BlockPos candidate;
    private MinePathMaterialProbe.Result outbound;
    private BlockPos walkGoal;
    private boolean sourceArmed;
    private boolean done;
    private String failure;

    public MinePathMaterialTask(MaterialReservationService ledger, BlockPos primary, BlockPos origin,
            double radius, long deadline, int mutationAllowance, Set<BlockPos> protectedRoute,
            MaterialAcquisition checkpoint, Evidence transientEvidence, BooleanSupplier claimCheck) {
        this.claimCheck = claimCheck;
        this.ledger = ledger;
        this.primary = primary.immutable();
        this.origin = origin.immutable();
        this.radius = radius;
        this.deadline = deadline;
        this.mutationAllowance = mutationAllowance;
        this.protectedRoute = Set.copyOf(protectedRoute);
        this.state = java.util.Objects.requireNonNull(checkpoint);
        this.evidence = transientEvidence;
        if (evidence != null && (checkpoint.pending() == null
                || !evidence.position.equals(position(checkpoint.pending().position())))) {
            throw new IllegalArgumentException("support witness identity mismatch");
        }
    }

    public String failure() { return failure; }
    public int acquired() { return state.acquired(); }
    public int excavated() { return state.excavated(); }
    public Evidence transientEvidence() { return evidence; }

    /** Reconcile before child cleanup; the root retains passive insertion evidence during a pause. */
    public MaterialAcquisition checkpoint() {
        if (controller != null && state.pending() != null && failure == null) {
            try { reconcileSource(false); }
            catch (RuntimeException uncertain) { failGathering("path_material_pickup_unverified"); }
        }
        return state;
    }

    @Override protected void onStart() {}

    @Override protected Task onTick() {
        try { return tickMaterial(); }
        catch (RuntimeException uncertain) { return failGathering("path_material_pickup_unverified"); }
    }

    private Task tickMaterial() {
        if (done) return null;
        long now = System.currentTimeMillis();
        if (now >= deadline || now - state.startedEpochMs() >= EXCURSION_BUDGET_MS) {
            return failGathering("path_material_timeout");
        }
        if (state.pending() != null) {
            reconcileSource(true);
            if (done) return null;
            if (state.pending() == null) { breaking = null; return null; }
            SourceReceipt receipt = state.pending();
            if (receipt.broken()) {
                if (now >= receipt.deadlineEpochMs()) return failGathering("path_material_pickup_unverified");
                return null;
            }
            MinePathMaterialProbe.Stock stock = MinePathMaterialProbe.stock(controller, ledger);
            if (stock.pending() && now < receipt.deadlineEpochMs()) return breaking;
            if (!stock.available()) return failGathering(stock.reason());
            AcquisitionDecision decision = decision(stock.units());
            if (decision == AcquisitionDecision.SHORT) return failGathering("path_material_stock_short");
            if (decision == AcquisitionDecision.RETURN) {
                abandonUnmutatedSource();
                return returnToOrigin();
            }
            if (now >= receipt.deadlineEpochMs()) {
                considered.add(position(receipt.position()));
                abandonUnmutatedSource();
                return null;
            }
            if (evidence == null || evidence.mutation == null || !sourceArmed) armSource();
            if (done) return null;
            if (breaking == null) breaking = new DestroyBlockTask(position(receipt.position()));
            return breaking;
        }
        MinePathMaterialProbe.Stock stock = MinePathMaterialProbe.stock(controller, ledger);
        if (stock.pending()) return null; // The excursion's own time limit ends the wait.
        if (!stock.available()) return failGathering(stock.reason());
        AcquisitionDecision decision = decision(stock.units());
        if (decision == AcquisitionDecision.SHORT) return failGathering("path_material_stock_short");
        if (decision == AcquisitionDecision.RETURN) return returnToOrigin();
        if (state.excavated() >= mutationAllowance || state.candidates() >= MAX_CANDIDATES) {
            return failGathering("path_material_source_exhausted");
        }
        if (!claimCheck.getAsBoolean()) return null;
        if (candidate == null) {
            candidate = chooseSource();
            if (candidate == null) return failGathering("path_material_source_exhausted");
            considered.add(candidate);
            state = copy(state.acquired(), state.excavated(), state.candidates() + 1, false, null);
            outbound = MinePathMaterialProbe.probe(controller, candidate, radius, 0, false, Set.of(primary));
            if (!outbound.complete() || outbound.required() != 0 || outbound.routeFooting().contains(candidate)) {
                candidate = null;
                outbound = null;
            }
            return null; // At most one bounded search per root tick.
        }
        var back = MinePathMaterialProbe.returnProbe(controller, outbound.destination(),
                origin, radius, Set.of(primary, candidate));
        if (!back.complete() || back.required() != 0 || back.routeFooting().contains(candidate)
                || !safeSource(candidate)) {
            candidate = null;
            outbound = null;
            return null;
        }
        Block block = MinePathMaterialProbe.liveState(controller, candidate).getBlock();
        Item item = expectedSourceItem(block);
        int remaining = Math.min(state.quota() - state.acquired(), state.targetStock() - stock.units());
        if (MinePathMaterialProbe.capacityFor(controller, item) < remaining
                || !MinePathMaterialProbe.nextPickupAccessible(controller, item)) {
            return failGathering("path_material_inventory_full");
        }
        var authority = MinePathMaterialProbe.usableItem(controller, ledger, item);
        if (authority.pending()) return null;
        if (!authority.available()) return failGathering(authority.reason());
        SourceReceipt receipt = new SourceReceipt(coordinate(candidate),
                BuiltInRegistries.BLOCK.getKey(block).toString(),
                BuiltInRegistries.ITEM.getKey(item).toString(),
                MinePathMaterialProbe.inventoryUnits(controller, item), false,
                Math.min(deadline, now + SOURCE_BUDGET_MS));
        setPending(receipt); // Publish identity before installing any world mutation authority.
        candidate = null;
        outbound = null;
        return null;
    }

    private AcquisitionDecision decision(int stock) {
        return acquisitionDecision(stock, state.targetStock(), state.acquired(), state.quota(), state.returning());
    }

    private Task returnToOrigin() {
        if (!state.returning()) {
            state = copy(state.acquired(), state.excavated(), state.candidates(), true, null);
            walkGoal = null;
        }
        if (controller.getPlayer().blockPosition().equals(origin)) {
            done = true;
            quiesce();
            return null;
        }
        if (walkGoal == null) {
            if (!claimCheck.getAsBoolean()) return null;
            var back = MinePathMaterialProbe.returnProbe(controller,
                    controller.getPlayer().blockPosition(), origin, radius, Set.of(primary));
            if (!back.complete() || back.required() != 0) return failGathering("path_material_return_blocked");
            controller.getBaritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(origin));
            walkGoal = origin;
        }
        return null;
    }

    private void armSource() {
        SourceReceipt receipt = state.pending();
        if (!(controller.getEntity() instanceof IInteractionManagerProvider provider)) {
            failGathering("path_material_pickup_unverified");
            return;
        }
        if (evidence == null) evidence = new Evidence(position(receipt.position()),
                provider.getInteractionManager(), controller.getInventory());
        Evidence owned = evidence;
        Item item = BuiltInRegistries.ITEM.get(ResourceLocation.parse(receipt.itemId()));
        sourceArmed = true;
        owned.mutation = owned.interactions.watchBlockBreak(owned, owned.position, this::mayMutateSource, created -> {
            if (created.size() != 1 || !expectedDrop(item, created.get(0).getItem())) {
                throw new IllegalStateException("support drop is not a unique ordinary unit");
            }
            owned.drop = created.get(0);
            owned.dropStack = owned.drop.getItem();
            // Counted in the inventory itself: the ledger of a saved plan has no answer right after a pickup. What is
            // reserved for others is still left out of the stock that decides whether the companion has enough.
            owned.insertion = owned.inventory.watchInsertion(owned, owned.dropStack,
                    () -> MinePathMaterialProbe.usableUnits(controller, item));
        });
    }

    /** Called immediately before tryBreakBlock can remove anything, including after approach ticks. */
    private boolean mayMutateSource() {
        SourceReceipt receipt = state.pending();
        if (receipt == null || done || failure != null) return false;
        var stock = MinePathMaterialProbe.stock(controller, ledger);
        if (stock.pending()) return false; // Asked again when the dig goes on.
        if (!stock.available()) { failure = stock.reason(); return false; }
        BlockPos pos = position(receipt.position());
        boolean same = MinePathMaterialProbe.loaded(controller.getWorld(), pos)
                && BuiltInRegistries.BLOCK.getKey(MinePathMaterialProbe.liveState(controller, pos).getBlock())
                        .toString().equals(receipt.blockId());
        if (!mutationAllowed(sourceArmed, same, receipt.broken(), decision(stock.units()),
                System.currentTimeMillis(), Math.min(deadline, receipt.deadlineEpochMs()), state.startedEpochMs())) {
            return false;
        }
        Item item = BuiltInRegistries.ITEM.get(ResourceLocation.parse(receipt.itemId()));
        if (!safeSource(pos)) { failure = "path_material_source_changed"; return false; }
        int remaining = Math.min(state.quota() - state.acquired(), state.targetStock() - stock.units());
        if (!MinePathMaterialProbe.nextPickupAccessible(controller, item)
                || MinePathMaterialProbe.capacityFor(controller, item) < remaining) {
            failure = "path_material_inventory_full";
            return false;
        }
        return true;
    }

    private void snapshotOwnedMutation() {
        if (state.pending() != null && !state.pending().broken() && evidence != null
                && evidence.mutation != null && evidence.mutation.removed()) state = state.recordBroken();
    }

    private void reconcileSource(boolean chase) {
        SourceReceipt receipt = state.pending();
        if (receipt == null) return;
        snapshotOwnedMutation();
        receipt = state.pending();
        if (failure != null || evidence != null && evidence.mutation != null && evidence.mutation.uncertain()) {
            failGathering(failure != null ? failure : "path_material_pickup_unverified");
            return;
        }
        BlockPos pos = position(receipt.position());
        if (!controller.getWorld().dimension().location().toString().equals(receipt.position().dimensionId())
                || !MinePathMaterialProbe.loaded(controller.getWorld(), pos)) {
            failGathering("path_material_chunk_unavailable");
            return;
        }
        var live = MinePathMaterialProbe.liveState(controller, pos);
        if (!receipt.broken()) {
            if (!BuiltInRegistries.BLOCK.getKey(live.getBlock()).toString().equals(receipt.blockId())) {
                failGathering("path_material_source_changed"); // An unstarted or foreign break is never ours.
            }
            return;
        }
        if (!live.isAir()) { failGathering("path_material_source_changed"); return; }
        Item item = BuiltInRegistries.ITEM.get(ResourceLocation.parse(receipt.itemId()));
        boolean owned = evidence != null && evidence.mutation != null && evidence.mutation.removed();
        boolean present = owned && evidence.drop != null && !evidence.drop.isRemoved()
                && evidence.drop.getItem() == evidence.dropStack && evidence.dropStack.getCount() == 1;
        CreditDecision credit = creditDecision(owned, evidence == null ? null : evidence.insertion,
                present, MinePathMaterialProbe.usableUnits(controller, item));
        if (credit == CreditDecision.REJECT) { failGathering("path_material_pickup_unverified"); return; }
        if (credit == CreditDecision.CREDIT) {
            state = state.credit();
            Evidence committed = evidence;
            evidence = null;
            sourceArmed = false;
            committed.close();
            walkGoal = null;
            controller.getBaritone().getCustomGoalProcess().onLostControl();
            return;
        }
        if (evidence.drop.blockPosition().distSqr(pos) > 16.0) {
            failGathering("path_material_pickup_unverified");
            return;
        }
        if (chase && (walkGoal == null || !walkGoal.equals(evidence.drop.blockPosition()))) {
            walkGoal = evidence.drop.blockPosition();
            controller.getBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(walkGoal, 1));
        }
    }

    private void abandonUnmutatedSource() {
        if (state.pending().broken()) throw new IllegalStateException("cannot abandon a mutated support receipt");
        quiesce();
        if (evidence != null) evidence.close();
        evidence = null;
        setPending(null);
        breaking = null;
    }

    private BlockPos chooseSource() {
        int horizontal = Math.min(8, (int) Math.ceil(radius));
        var positions = new java.util.ArrayList<BlockPos>();
        for (BlockPos pos : BlockPos.betweenClosed(origin.offset(-horizontal, -4, -horizontal),
                origin.offset(horizontal, 4, horizontal))) {
            if (!considered.contains(pos) && pos.distSqr(origin) <= radius * radius && safeSource(pos)) {
                positions.add(pos.immutable());
            }
        }
        positions.sort(Comparator.comparingInt((BlockPos p) ->
                    SOURCES.indexOf(MinePathMaterialProbe.liveState(controller, p).getBlock()))
                .thenComparingDouble(p -> p.distSqr(controller.getPlayer().blockPosition()))
                .thenComparingLong(BlockPos::asLong));
        return positions.isEmpty() ? null : positions.get(0);
    }

    private boolean safeSource(BlockPos pos) {
        if (pos.equals(primary) || protectedRoute.contains(pos) || pos.equals(origin.below())
                || pos.equals(controller.getPlayer().blockPosition().below())
                || !MinePathMaterialProbe.loaded(controller.getWorld(), pos)) return false;
        var state = MinePathMaterialProbe.liveState(controller, pos);
        if (!SOURCES.contains(state.getBlock()) || state.requiresCorrectToolForDrops()
                || state.getDestroySpeed(controller.getWorld(), pos) > 0.65F
                || state.hasBlockEntity() || !state.getFluidState().isEmpty()
                || !MinePathMaterialProbe.eligible(controller, expectedSourceItem(state.getBlock()).getDefaultInstance())) return false;
        CalculationContext context = new CalculationContext(controller.getBaritone());
        if (context.isProtected(pos.getX(), pos.getY(), pos.getZ())) return false;
        var neighbors = new java.util.ArrayList<net.minecraft.world.level.block.state.BlockState>(6);
        for (var direction : net.minecraft.core.Direction.values()) {
            BlockPos neighbor = pos.relative(direction);
            if (!MinePathMaterialProbe.loaded(controller.getWorld(), neighbor)) return false;
            var adjacent = MinePathMaterialProbe.liveState(controller, neighbor);
            if (!adjacent.getFluidState().isEmpty()) return false;
            neighbors.add(adjacent);
        }
        return hasExposedFace(neighbors) && WorldHelper.canBreak(controller, pos);
    }

    /** Reject buried sources before they consume the bounded source-probe candidate budget. */
    static boolean hasExposedFace(List<net.minecraft.world.level.block.state.BlockState> neighbors) {
        return neighbors.stream().anyMatch(net.minecraft.world.level.block.state.BlockState::isAir);
    }

    /** Sources, pickup and return may walk only; they never place or excavate an unrelated block. */
    public boolean admits(IPath path) {
        CalculationContext context = new CalculationContext(controller.getBaritone());
        for (var step : path.movements()) {
            if (!(step instanceof Movement move) || !step.calculatedWhileLoaded()
                    || !MinePathMaterialProbe.loaded(controller.getWorld(), step.getDest())) return false;
            move.resetBlockCache();
            if (!move.toPlace(context.bsi).isEmpty() || !move.toBreak(context.bsi).isEmpty()) return false;
        }
        return true;
    }

    private MaterialAcquisition copy(int acquired, int excavated, int candidates,
            boolean returning, SourceReceipt pending) {
        return new MaterialAcquisition(state.targetStock(), state.quota(), acquired, excavated,
                candidates, state.startedEpochMs(), returning, pending);
    }
    private void setPending(SourceReceipt pending) {
        state = copy(state.acquired(), state.excavated(), state.candidates(), state.returning(), pending);
    }
    private TypedValue.CoordinateValue coordinate(BlockPos pos) {
        return new TypedValue.CoordinateValue(controller.getWorld().dimension().location().toString(),
                pos.getX(), pos.getY(), pos.getZ());
    }
    private static BlockPos position(TypedValue.CoordinateValue pos) {
        return new BlockPos(pos.x(), pos.y(), pos.z());
    }
    private Task failGathering(String reason) {
        snapshotOwnedMutation();
        boolean owned = evidence != null && evidence.mutation != null
                && evidence.mutation.removed() && !evidence.mutation.uncertain();
        int liveFree = -1;
        if (owned && state.pending() != null && evidence.insertion != null && evidence.insertion.verifiedUnit()) {
            try {
                liveFree = MinePathMaterialProbe.usableUnits(controller,
                        BuiltInRegistries.ITEM.get(ResourceLocation.parse(state.pending().itemId())));
            } catch (RuntimeException unavailable) {
                // Keep the original terminal reason and the unresolved receipt; never infer a credit.
            }
        }
        completeFailure(reason, owned, evidence == null ? null : evidence.insertion, liveFree);
        return null;
    }

    /** Terminal receipt commit: no chase, source mutation, retry, or replacement of the original reason. */
    void completeFailure(String reason, boolean ownedBreak,
            LivingEntityInventory.InsertionWitness pickup, int liveFree) {
        if (!done) {
            if (state.pending() != null && state.pending().broken()
                    && creditDecision(ownedBreak, pickup, false, liveFree) == CreditDecision.CREDIT) {
                state = state.credit();
            }
            failure = reason;
            done = true;
        }
        try { quiesce(); }
        finally {
            Evidence terminal = evidence;
            evidence = null;
            if (terminal != null) terminal.close();
        }
    }
    private void quiesce() {
        sourceArmed = false;
        if (evidence != null) evidence.pauseBreaking();
        if (controller == null) return;
        if (breaking != null && !breaking.stopped()) breaking.stop(this);
        controller.getBaritone().getCustomGoalProcess().onLostControl();
        controller.getBaritone().getPathingBehavior().forceCancel();
        controller.getBaritone().getInputOverrideHandler().clearAllKeys();
    }
    // Passive exact-stack evidence remains with the logical root through temporary preemption.
    @Override protected void onStop(Task interruptTask) { quiesce(); }
    @Override public boolean isFinished() { return done; }
    @Override protected boolean isEqual(Task other) { return this == other; }
    @Override protected String toDebugString() { return "Mine path material " + state.acquired() + "/" + state.quota(); }
}
