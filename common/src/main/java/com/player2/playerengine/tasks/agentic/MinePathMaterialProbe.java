package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.pathing.goals.GoalBlock;
import com.player2.playerengine.automaton.api.utils.PathCalculationResult;
import com.player2.playerengine.automaton.pathing.calc.AStarPathFinder;
import com.player2.playerengine.automaton.pathing.movement.CalculationContext;
import com.player2.playerengine.automaton.pathing.movement.Movement;
import com.player2.playerengine.automaton.process.BuilderProcess;
import com.player2.playerengine.automaton.utils.pathing.Favoring;
import com.player2.playerengine.automaton.utils.BlockStateInterface;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import net.minecraft.world.level.Level;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Server-thread, read-only, complete-route demand. No inventory, settings, inputs, or world writes. */
public final class MinePathMaterialProbe {
    public static final int RESERVE = 10;
    public static final int MAX_SUPPORTS = 256;
    public static final int SEARCH_NODES = 8192;
    public static final long SEARCH_MILLIS = 10L;
    public static final int RETRY_TICKS = 20;

    private MinePathMaterialProbe() {}

    public record Result(String reason, BlockPos start, BlockPos target, BlockPos destination, int generation,
            List<BlockPos> supports, Set<BlockPos> routeFooting) {
        public Result {
            start = immutableCoordinate(start);
            target = immutableCoordinate(target);
            destination = immutableCoordinate(destination);
            supports = immutableCoordinates(supports);
            routeFooting = immutableCoordinateSet(routeFooting);
        }
        public boolean complete() { return reason == null; }
        public int required() { return supports.size(); }
    }

    public record Stock(int units, String reason) {
        public boolean available() { return reason == null; }
    }

    public static int acquisitionRequired(int required, int usable) {
        if (required < 0 || required > MAX_SUPPORTS || usable < 0) {
            throw new IllegalArgumentException("invalid mine path material quantity");
        }
        return usable >= required ? 0 : Math.subtractExact(Math.addExact(required, RESERVE), usable);
    }

    public static Result probe(PlayerEngineController controller, BlockPos target,
            double radius, int generation, boolean permitSupports, Set<BlockPos> forbidden) {
        return probe(controller, controller.getPlayer().blockPosition(), target,
                radius, generation, permitSupports, forbidden);
    }

    /** Explicit start is used to certify the no-placement return leg before a source is touched. */
    public static Result probe(PlayerEngineController controller, BlockPos start, BlockPos target,
            double radius, int generation, boolean permitSupports, Set<BlockPos> forbidden) {
        CalculationContext context = context(controller.getBaritone(), start, target,
                radius, permitSupports, forbidden);
        Goal goal = BuilderProcess.singleBlockBreakGoal(target, context);
        return calculate(controller, context, start, target, goal, generation);
    }

    public static Result returnProbe(PlayerEngineController controller, BlockPos start,
            BlockPos destination, double radius, Set<BlockPos> forbidden) {
        CalculationContext context = context(controller.getBaritone(), start, destination,
                radius, false, forbidden);
        return calculate(controller, context, start, destination, new GoalBlock(destination), 0);
    }

    private static Result calculate(PlayerEngineController controller, CalculationContext context,
            BlockPos start, BlockPos target, Goal goal, int generation) {
        if (!loaded(controller.getWorld(), start) || !loaded(controller.getWorld(), target)) {
            return unknown("path_material_chunk_unavailable", start, target, generation);
        }
        if (goal.isInGoal(start)) {
            return new Result(null, start, target, start, generation, List.of(), Set.of(start.below()));
        }
        PathCalculationResult calculation = new AStarPathFinder(start.getX(), start.getY(), start.getZ(),
                goal, new Favoring(controller.getBaritone().getEntityContext(), null, context), context)
                .calculate(SEARCH_MILLIS, SEARCH_MILLIS);
        if (calculation.getType() != PathCalculationResult.Type.SUCCESS_TO_GOAL
                || calculation.getPath().isEmpty()) {
            return unknown("path_material_route_unknown", start, target, generation);
        }
        IPath path = calculation.getPath().get();
        if (!goal.isInGoal(path.getDest())) {
            return unknown("path_material_route_unknown", start, target, generation);
        }
        return count(path, context, target, generation);
    }

    public static CalculationContext context(IBaritone baritone, BlockPos start, BlockPos target,
            double radius, boolean permitSupports, Set<BlockPos> forbidden) {
        return new CalculationContext(baritone, false, permitSupports, SEARCH_NODES, SEARCH_MILLIS) {
            { jumpPenalty += 10.0; backtrackCostFavoringCoefficient = 1.0; }
            @Override public boolean maySearchAt(int x, int y, int z) {
                return start.distSqr(new BlockPos(x, y, z)) <= radius * radius
                        && bsi.worldContainsLoadedChunk(x, z);
            }
            @Override public double breakCostMultiplierAt(int x, int y, int z, BlockState current) {
                BlockPos pos = new BlockPos(x, y, z);
                if (forbidden.contains(pos) || !permitSupports && !current.isAir()) return 1000000.0;
                // Mirrors the builder's one-block air schematic exemption.
                if (pos.equals(target)) return allowBreak ? 1.0 : 1000000.0;
                return super.breakCostMultiplierAt(x, y, z, current);
            }
            @Override public double costOfPlacingAt(int x, int y, int z, BlockState current) {
                if (!hasThrowaway || forbidden.contains(new BlockPos(x, y, z))) return 1000000.0;
                if (new BlockPos(x, y, z).equals(target)) return placeBlockCost * 2.0;
                return super.costOfPlacingAt(x, y, z, current);
            }
        };
    }

    /** Recount actual admitted paths from live blocks, rejecting unsupported/overlapping movements. */
    public static Result count(IPath path, CalculationContext context, BlockPos target, int generation) {
        // These accumulators stay canonical because appendPlacements normalizes every inserted coordinate.
        Set<BlockPos> placements = new LinkedHashSet<>();
        Set<BlockPos> breaks = new LinkedHashSet<>();
        Set<BlockPos> footing = new LinkedHashSet<>();
        for (var step : path.movements()) {
            if (!(step instanceof Movement movement) || !step.calculatedWhileLoaded()
                    || !loaded(context.world, step.getSrc())
                    || !loaded(context.world, step.getDest())) {
                return unknown("path_material_route_uncountable", path.getSrc(), target, generation);
            }
            movement.resetBlockCache();
            List<BlockPos> removed = movement.toBreak(context.bsi);
            List<BlockPos> placed = movement.toPlace(context.bsi);
            if (removed.stream().anyMatch(pos -> !loaded(context.world, pos))
                    || placed.stream().anyMatch(pos -> !loaded(context.world, pos))) {
                return unknown("path_material_chunk_unavailable", path.getSrc(), target, generation);
            }
            // A changing support cannot be counted by distinct coordinates. Refuse that route.
            if (!appendPlacements(placements, breaks, removed, placed)) {
                return unknown("path_material_route_uncountable", path.getSrc(), target, generation);
            }
            footing.add(immutableCoordinate(step.getSrc().below()));
            footing.add(immutableCoordinate(step.getDest().below()));
            if (placements.size() > MAX_SUPPORTS) {
                return unknown("path_material_route_too_large", path.getSrc(), target, generation);
            }
        }
        footing.addAll(placements);
        return new Result(null, path.getSrc(), target, path.getDest(), generation, List.copyOf(placements), footing);
    }

    static boolean appendPlacements(Set<BlockPos> placements, Set<BlockPos> breaks,
            List<BlockPos> removed, List<BlockPos> placed) {
        List<BlockPos> normalizedRemoved = immutableCoordinates(removed);
        List<BlockPos> normalizedPlaced = immutableCoordinates(placed);
        if (normalizedRemoved.stream().anyMatch(placements::contains)
                || normalizedPlaced.stream().anyMatch(breaks::contains)
                || normalizedPlaced.stream().anyMatch(normalizedRemoved::contains)) return false;
        breaks.addAll(normalizedRemoved);
        placements.addAll(normalizedPlaced);
        return true;
    }

    private static BlockPos immutableCoordinate(BlockPos pos) {
        return new BlockPos(pos.getX(), pos.getY(), pos.getZ()).immutable();
    }

    private static List<BlockPos> immutableCoordinates(Iterable<BlockPos> positions) {
        List<BlockPos> normalized = new java.util.ArrayList<>();
        for (BlockPos pos : positions) normalized.add(immutableCoordinate(pos));
        return List.copyOf(normalized);
    }

    private static Set<BlockPos> immutableCoordinateSet(Iterable<BlockPos> positions) {
        Set<BlockPos> normalized = new LinkedHashSet<>();
        for (BlockPos pos : positions) normalized.add(immutableCoordinate(pos));
        return Collections.unmodifiableSet(normalized);
    }

    private static Result unknown(String reason, BlockPos start, BlockPos target, int generation) {
        return new Result(reason, start, target, start, generation, List.of(), Set.of());
    }

    /** Ready chunks inside the build height only; this check cannot wait, load, or generate. */
    public static boolean loaded(Level world, BlockPos pos) {
        return ChunkReadiness.isReady(world, pos);
    }

    public static BlockState liveState(PlayerEngineController controller, BlockPos pos) {
        BlockStateInterface view = new BlockStateInterface(controller.getWorld());
        if (!view.worldContainsLoadedChunk(pos.getX(), pos.getZ())) {
            throw new IllegalArgumentException("path material chunk unavailable");
        }
        return view.get0(pos);
    }

    public static boolean eligible(PlayerEngineController controller, ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem item)
                || !controller.getBaritoneSettings().acceptableThrowawayItems.get().contains(item)) return false;
        BlockState state = item.getBlock().defaultBlockState();
        return !(item.getBlock() instanceof FallingBlock) && !state.hasBlockEntity()
                && state.getFluidState().isEmpty()
                && state.isCollisionShapeFullBlock(new BlockStateInterface(controller.getWorld()).access,
                        controller.getPlayer().blockPosition());
    }

    public static Stock stock(PlayerEngineController controller, MaterialReservationService ledger) {
        Map<Item, Integer> carried = new LinkedHashMap<>();
        var inventory = controller.getInventory();
        boolean move = controller.getBaritoneSettings().allowInventory.get();
        for (int i = 0; i < inventory.main.size(); i++) {
            ItemStack stack = inventory.main.get(i);
            if ((i < 9 || move) && eligible(controller, stack)) {
                carried.merge(stack.getItem(), stack.getCount(), Math::addExact);
            }
        }
        ItemStack offhand = inventory.offHand.get(0);
        boolean offhandAccessible = move || inventory.main.subList(0, 9).stream()
                .anyMatch(stack -> stack.isEmpty() || stack.getItem() instanceof PickaxeItem);
        if (offhandAccessible && eligible(controller, offhand)) {
            carried.merge(offhand.getItem(), offhand.getCount(), Math::addExact);
        }
        int total = 0;
        for (var entry : carried.entrySet()) {
            Stock free = free(controller, ledger, entry.getKey(), entry.getValue());
            if (!free.available()) return free;
            total = Math.addExact(total, free.units());
        }
        return new Stock(total, null);
    }

    /** Counts the actual lists at the mutation callback, never an ItemStorageTracker tick cache. */
    public static int inventoryUnits(PlayerEngineController controller, Item item) {
        int count = 0;
        for (ItemStack stack : controller.getInventory().main) {
            if (stack.is(item)) count = Math.addExact(count, stack.getCount());
        }
        for (ItemStack stack : controller.getInventory().offHand) {
            if (stack.is(item)) count = Math.addExact(count, stack.getCount());
        }
        return count;
    }

    public static Stock usableItem(PlayerEngineController controller, MaterialReservationService ledger, Item item) {
        int count = 0;
        var inventory = controller.getInventory();
        boolean move = controller.getBaritoneSettings().allowInventory.get();
        for (int i = 0; i < inventory.main.size(); i++) {
            ItemStack stack = inventory.main.get(i);
            if ((i < 9 || move) && stack.is(item) && eligible(controller, stack)) {
                count = Math.addExact(count, stack.getCount());
            }
        }
        ItemStack offhand = inventory.offHand.get(0);
        if (pickupSlotAccessible(inventory, 40, move) && offhand.is(item) && eligible(controller, offhand)) {
            count = Math.addExact(count, offhand.getCount());
        }
        return free(controller, ledger, item, count);
    }

    static boolean pickupSlotAccessible(
            com.player2.playerengine.automaton.api.entity.LivingEntityInventory inventory,
            int slot, boolean move) {
        if (slot < 0) return false;
        if (slot < 36) return slot < 9 || move;
        return slot == 40 && (move || inventory.main.subList(0, 9).stream()
                .anyMatch(stack -> stack.isEmpty() || stack.getItem() instanceof PickaxeItem));
    }

    public static boolean nextPickupAccessible(PlayerEngineController controller, Item item) {
        var inventory = controller.getInventory();
        int slot = inventory.getOccupiedSlotWithRoomForStack(item.getDefaultInstance());
        if (slot < 0) slot = inventory.getEmptySlot();
        return pickupSlotAccessible(inventory, slot, controller.getBaritoneSettings().allowInventory.get());
    }

    public static Stock free(PlayerEngineController controller, MaterialReservationService ledger,
            Item item, int accessibleUnits) {
        if (ledger == null) return new Stock(accessibleUnits, null);
        var read = ledger.readInventoryWithLiveHeld(item, inventoryUnits(controller, item));
        return switch (read.status()) {
            case LEGACY_AVAILABLE, DURABLE_AVAILABLE -> new Stock(Math.min(accessibleUnits, read.freeUnits()), null);
            default -> new Stock(0, "path_material_reservation_unavailable");
        };
    }

    public static boolean maySelect(PlayerEngineController controller,
            MaterialReservationService ledger, ItemStack stack) {
        return eligible(controller, stack) && usableItem(controller, ledger, stack.getItem()).units() > 0;
    }

    public static int mergeCapacity(ItemStack existing, ItemStack incoming, int inventoryCap) {
        int maximum = Math.min(incoming.getMaxStackSize(), inventoryCap);
        if (existing.isEmpty()) return maximum;
        return existing.isStackable() && ItemStack.isSameItemSameComponents(existing, incoming)
                ? Math.max(0, Math.min(existing.getMaxStackSize(), inventoryCap) - existing.getCount()) : 0;
    }

    public static int capacityFor(PlayerEngineController controller, Item item) {
        int capacity = 0;
        var inventory = controller.getInventory();
        int slots = controller.getBaritoneSettings().allowInventory.get() ? inventory.main.size() : 9;
        for (int i = 0; i < slots; i++) {
            ItemStack stack = inventory.main.get(i);
            capacity += mergeCapacity(stack, item.getDefaultInstance(), inventory.getMaxStackSize());
        }
        return capacity;
    }
}
