package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.pathing.goals.GoalBlock;
import com.player2.playerengine.automaton.api.utils.PathCalculationResult;
import com.player2.playerengine.automaton.pathing.calc.AStarPathFinder;
import com.player2.playerengine.automaton.pathing.calc.AbstractNodeCostSearch;
import com.player2.playerengine.automaton.pathing.movement.CalculationContext;
import com.player2.playerengine.automaton.pathing.movement.Movement;
import com.player2.playerengine.automaton.process.BuilderProcess;
import com.player2.playerengine.automaton.utils.pathing.Favoring;
import com.player2.playerengine.automaton.utils.BlockStateInterface;
import com.player2.playerengine.structureprotection.MadeBlocks;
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
    /** Both limits are for one whole check on the server thread, however many searches it makes. */
    public static final int SEARCH_NODES = 8192;
    public static final long SEARCH_MILLIS = 10L;
    public static final int RETRY_TICKS = 20;
    static final long EXACT_MILLIS = 4L;
    static final long DIRECTED_MILLIS = 3L;
    /**
     * The exact search spreads out over open ground: for a block 9 below the surface it needs about 5,500 positions,
     * for one 70 blocks away about 54,000. With the remaining distance weighted by 5 the same routes take 30 to 230.
     */
    static final double DIRECTED_WEIGHT = 5.0;

    /** The route goes through something that is protected. */
    static final String ROUTE_PROTECTED = "path_material_route_protected";

    private MinePathMaterialProbe() {}

    /** How a check ended. Only {@link #EXHAUSTED} means there is no route; at a limit or a missing chunk nobody knows. */
    public enum SearchEnd { NOT_SEARCHED, FOUND, EXHAUSTED, MISSING_CHUNK, NODE_LIMIT, TIME_LIMIT }

    /**
     * What a check cost. {@code nodes} counts the positions looked at in all its searches. {@code end} is the last one's,
     * which is always the one that was allowed the most.
     */
    public record Search(SearchEnd end, int nodes, long micros, int searches) {
        static final Search NONE = new Search(SearchEnd.NOT_SEARCHED, 0, 0L, 0);

        public Search(SearchEnd end, int nodes, long micros) { this(end, nodes, micros, 1); }

        public boolean stoppedAtLimit() { return end == SearchEnd.NODE_LIMIT || end == SearchEnd.TIME_LIMIT; }

        /** For the log only. */
        public String describe() {
            return switch (end) {
                case NOT_SEARCHED -> "unknown, not searched";
                case FOUND -> "route found";
                case EXHAUSTED -> "no route, everything within reach was searched";
                case MISSING_CHUNK -> "unknown, stopped at a chunk that isn't loaded";
                case NODE_LIMIT -> "unknown, stopped at the node limit";
                case TIME_LIMIT -> "unknown, stopped at the time limit";
            } + " (" + searches + (searches == 1 ? " search, " : " searches, ") + nodes + " nodes, "
                    + micros / 1000L + "." + micros / 100L % 10L + " ms)";
        }
    }

    public record Result(String reason, BlockPos start, BlockPos target, BlockPos destination, int generation,
            List<BlockPos> supports, Set<BlockPos> routeFooting, Search search) {
        public Result(String reason, BlockPos start, BlockPos target, BlockPos destination, int generation,
                List<BlockPos> supports, Set<BlockPos> routeFooting) {
            this(reason, start, target, destination, generation, supports, routeFooting, Search.NONE);
        }

        public Result {
            start = immutableCoordinate(start);
            target = immutableCoordinate(target);
            destination = immutableCoordinate(destination);
            supports = immutableCoordinates(supports);
            routeFooting = immutableCoordinateSet(routeFooting);
        }
        public boolean complete() { return reason == null; }
        /** Only this is a "no". Every other check without a route has no answer. */
        public boolean noRoute() {
            return "path_material_route_unknown".equals(reason) && search.end() == SearchEnd.EXHAUSTED;
        }
        public int required() { return supports.size(); }

        Result withSearch(Search done) {
            return new Result(reason, start, target, destination, generation, supports, routeFooting, done);
        }
    }

    /**
     * @param pending a saved plan writes its ticket after every change of the inventory; until that is done, a tick or
     *                more, there is no count. Whoever can wait does so, everyone else sees an unavailable stock.
     */
    public record Stock(int units, String reason, boolean pending) {
        public Stock(int units, String reason) { this(units, reason, false); }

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
        return probe(controller, start, target, radius, generation, permitSupports, forbidden, SEARCH_NODES);
    }

    /** @param nodeLimit for all searches together: three quarters for the exact one, the rest for the two directed ones */
    static Result probe(PlayerEngineController controller, BlockPos start, BlockPos target, double radius,
            int generation, boolean permitSupports, Set<BlockPos> forbidden, int nodeLimit) {
        long started = System.nanoTime();
        Result result = searchToBreak(controller, start, target, radius, generation, permitSupports, permitSupports,
                forbidden, permitSupports ? nodeLimit / 4 * 3 : nodeLimit,
                permitSupports ? EXACT_MILLIS : SEARCH_MILLIS, 1.0);
        int nodes = result.search().nodes();
        int searches = 1;
        if (permitSupports && result.search().stoppedAtLimit()) {
            // Unknown so far. First without placing, so that the weight can't ask for supports nobody needs.
            for (boolean placing : new boolean[]{false, true}) {
                int left = nodeLimit - nodes;
                result = searchToBreak(controller, start, target, radius, generation, true, placing,
                        forbidden, placing ? left : left / 2, DIRECTED_MILLIS, DIRECTED_WEIGHT);
                nodes += result.search().nodes();
                searches++;
                if (result.complete()) break;
            }
        }
        return result.withSearch(new Search(result.search().end(), nodes, (System.nanoTime() - started) / 1000L, searches));
    }

    private static Result searchToBreak(PlayerEngineController controller, BlockPos start, BlockPos target,
            double radius, int generation, boolean permitSupports, boolean placing, Set<BlockPos> forbidden,
            int nodes, long millis, double weight) {
        CheckContext context = new CheckContext(controller.getBaritone(), start, target,
                radius, permitSupports, placing, forbidden, nodes, millis);
        return calculate(controller, context, start, target,
                BuilderProcess.singleBlockBreakGoal(target, context), generation, millis, weight);
    }

    public static Result returnProbe(PlayerEngineController controller, BlockPos start,
            BlockPos destination, double radius, Set<BlockPos> forbidden) {
        CheckContext context = new CheckContext(controller.getBaritone(), start, destination,
                radius, false, false, forbidden, SEARCH_NODES, SEARCH_MILLIS);
        return calculate(controller, context, start, destination, new GoalBlock(destination), 0, SEARCH_MILLIS, 1.0);
    }

    private static Result calculate(PlayerEngineController controller, CheckContext context,
            BlockPos start, BlockPos target, Goal goal, int generation, long millis, double weight) {
        if (!loaded(controller.getWorld(), start) || !loaded(controller.getWorld(), target)) {
            return unknown("path_material_chunk_unavailable", start, target, generation);
        }
        if (goal.isInGoal(start)) {
            return new Result(null, start, target, start, generation, List.of(), Set.of(start.below()));
        }
        long started = System.nanoTime();
        AStarPathFinder finder = new AStarPathFinder(start.getX(), start.getY(), start.getZ(), new WeightedGoal(goal, weight),
                new Favoring(controller.getBaritone().getEntityContext(), null, context), context);
        // The context's own limit ends the search. This second clock counts in whole milliseconds and would end it early.
        PathCalculationResult calculation = finder.calculate(millis + 1L, millis + 1L);
        long micros = (System.nanoTime() - started) / 1000L;
        IPath path = calculation.getType() == PathCalculationResult.Type.SUCCESS_TO_GOAL
                ? calculation.getPath().orElse(null) : null;
        if (path == null || !goal.isInGoal(path.getDest())) {
            return unknown("path_material_route_unknown", start, target, generation).withSearch(new Search(
                    endOf(finder.stopCause(), context.missingChunk), finder.nodesConsidered(), micros));
        }
        return count(path, context, target, generation)
                .withSearch(new Search(SearchEnd.FOUND, finder.nodesConsidered(), micros));
    }

    /**
     * Why a search without a usable route ended.
     *
     * @param cause        the pathfinder's own answer, or null when it threw
     * @param missingChunk it left positions out because their chunk isn't loaded
     */
    static SearchEnd endOf(AbstractNodeCostSearch.Stop cause, boolean missingChunk) {
        if (cause == null) return SearchEnd.NOT_SEARCHED;
        return switch (cause) {
            case NODE_LIMIT -> SearchEnd.NODE_LIMIT;
            case TIME_LIMIT, CANCELLED -> SearchEnd.TIME_LIMIT;
            // A path to the goal is only cut off where the loaded chunks end.
            case GOAL, CHUNK_BORDER -> SearchEnd.MISSING_CHUNK;
            case EXHAUSTED -> missingChunk ? SearchEnd.MISSING_CHUNK : SearchEnd.EXHAUSTED;
        };
    }

    /** A weight above 1 sends the search towards the goal first. */
    private record WeightedGoal(Goal goal, double weight) implements Goal {
        @Override public boolean isInGoal(int x, int y, int z) { return goal.isInGoal(x, y, z); }

        @Override public double heuristic(int x, int y, int z) { return weight * goal.heuristic(x, y, z); }

        @Override public double heuristic() { return weight * goal.heuristic(); }
    }

    /** What a route check may use. Like the walk, it finds no way through anything that is protected. */
    private static final class CheckContext extends CalculationContext {
        private final BlockPos start;
        private final BlockPos target;
        private final double radius;
        private final boolean permitSupports;
        private final boolean placing;
        private final Set<BlockPos> forbidden;
        private boolean missingChunk;

        /** @param placing false keeps every other permission but finds only routes without a placed block */
        CheckContext(IBaritone baritone, BlockPos start, BlockPos target, double radius, boolean permitSupports,
                boolean placing, Set<BlockPos> forbidden, int nodes, long millis) {
            super(baritone, false, permitSupports, nodes, millis);
            this.start = start;
            this.target = target;
            this.radius = radius;
            this.permitSupports = permitSupports;
            this.placing = placing;
            this.forbidden = forbidden;
            jumpPenalty += 10.0;
            backtrackCostFavoringCoefficient = 1.0;
        }

        @Override public boolean maySearchAt(int x, int y, int z) {
            if (start.distSqr(new BlockPos(x, y, z)) > radius * radius) return false;
            if (bsi.worldContainsLoadedChunk(x, z)) return true;
            missingChunk = true;
            return false;
        }

        @Override public double breakCostMultiplierAt(int x, int y, int z, BlockState current) {
            BlockPos pos = new BlockPos(x, y, z);
            if (!allowBreak || forbidden.contains(pos) || !permitSupports && !current.isAir()) return 1000000.0;
            // Mirrors the builder's one-block air schematic exemption.
            return pos.equals(target) || !isProtected(x, y, z) ? 1.0 : 1000000.0;
        }

        @Override public boolean isOrdered(int x, int y, int z, BlockState state) {
            return target.equals(new BlockPos(x, y, z));
        }

        @Override public double costOfPlacingAt(int x, int y, int z, BlockState current) {
            BlockPos pos = new BlockPos(x, y, z);
            if (!hasThrowaway || !placing || forbidden.contains(pos)) return 1000000.0;
            if (pos.equals(target)) return placeBlockCost * 2.0;
            return isProtected(x, y, z) ? 1000000.0 : placeBlockCost;
        }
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
            if (removed.stream().anyMatch(pos -> !target.equals(pos) && context.mustStay(pos))
                    || placed.stream().anyMatch(pos -> !target.equals(pos)
                            && context.isProtected(pos.getX(), pos.getY(), pos.getZ()))) {
                return unknown(ROUTE_PROTECTED, path.getSrc(), target, generation);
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
                || !controller.getBaritoneSettings().acceptableThrowawayItems.get().contains(item)
                || MadeBlocks.isMadeItem(controller.getBaritoneSettings(), controller.getWorld(), stack)) return false;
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
        return free(controller, ledger, item, usableUnits(controller, item));
    }

    /** What the companion can place of this item, reserved or not: read from the inventory at once. */
    public static int usableUnits(PlayerEngineController controller, Item item) {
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
        return count;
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
            case DURABLE_PENDING -> new Stock(0, "path_material_reservation_unavailable", true);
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
