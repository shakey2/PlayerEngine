package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.MaterialReservationServiceSelfTest;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.ClaimMutationSink;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ChainResumeCoordinatorSelfTest;
import com.player2.playerengine.agentic.resume.ChainResumeRuntimePort;
import com.player2.playerengine.agentic.resume.ChainTicketStoreSelfTest;
import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutorSelfTest;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Executable traceability gate for all 23 schematic-hardening acceptance rows. */
public final class SchematicHardeningAcceptanceMatrixSelfTest {
    private SchematicHardeningAcceptanceMatrixSelfTest() {}

    @FunctionalInterface
    private interface CheckedAssertion { void run() throws Exception; }

    private record Row(int id, String contract, CheckedAssertion assertion) {
        Row {
            if (id < 1 || id > 23 || contract == null || contract.isBlank() || assertion == null) {
                throw new IllegalArgumentException("invalid executable acceptance row");
            }
        }
    }

    private static final List<Row> ROWS = List.of(
            row(1, "flat grass selects", () -> selectionAt(64, Blocks.AIR.defaultBlockState(), true)),
            row(2, "vegetation does not trigger site inspection", () ->
                    selectionAt(64, Blocks.SHORT_GRASS.defaultBlockState(), true)),
            row(3, "grade snow is ordered before support", SchematicHardeningAcceptanceMatrixSelfTest::snowSupportEdge),
            row(4, "compound removals run through admitted execution and exact receipts",
                    SchematicRemovalClosureSelfTest::runProductionCompoundAcceptance),
            row(5, "attachment is ordered before support", SchematicHardeningAcceptanceMatrixSelfTest::attachmentEdge),
            row(6, "saved-repair propagation classification remains available", SchematicHardeningAcceptanceMatrixSelfTest::unsafePhysicsFamilies),
            row(7, "intended elevation is deterministic", SchematicHardeningAcceptanceMatrixSelfTest::intendedElevation),
            row(8, "soft and hard protection stay distinct", SchematicProtectionSelfTest::runAll),
            row(9, "admission precedes mutation", SchematicHardeningAcceptanceMatrixSelfTest::admissionOrdering),
            row(10, "custody failure invents no effect", SchematicHardeningAcceptanceMatrixSelfTest::custodyFailureHasNoTruth),
            row(11, "post-effect crash resumes from receipt intent", SchematicBuildResumeSelfTest::runAll),
            row(12, "support paths are bottom-up and typed", SchematicScaffoldLifetimeSelfTest::runAll),
            row(13, "placement-only cleanup authenticates effect recovery and drift",
                    SchematicScaffoldLifetimeSelfTest::runCleanupAuthorityAcceptance),
            row(14, "required final support cannot be removed", SchematicHardeningAcceptanceMatrixSelfTest::temporaryAttachmentRejected),
            row(15, "staged lower final receipt settles before upper", SchematicHardeningAcceptanceMatrixSelfTest::dependencyOrder),
            row(16, "repair classifications remain exact", SchematicRepairPlanSelfTest::runAll),
            row(17, "effect fences settle exactly once", SchematicBuildKeyedStepExecutorSelfTest::runAll),
            row(18, "transient resume keeps root and deadline", SchematicBuildResumeSelfTest::runAll),
            row(19, "terminal truth is fenced and published exactly once",
                    ChainResumeCoordinatorSelfTest::runTerminalTruthFenceAcceptance),
            row(20, "unloaded deadline remains typed", SchematicHardeningAcceptanceMatrixSelfTest::unloadDeadlineTruth),
            row(21, "terminal truth and outbox survive persistence", ChainTicketStoreSelfTest::runAll),
            row(22, "exact new-build site is retained without terrain approval", SchematicHardeningAcceptanceMatrixSelfTest::uninspectedSite),
            row(23, "player and model feedback stay bounded and typed", SchematicFeedbackSelfTest::runAll));

    public static void runAll() throws Exception {
        require(ROWS.size() == 23, "schematic acceptance matrix row count changed");
        Set<Integer> ids = new HashSet<>();
        for (int expected = 1; expected <= ROWS.size(); expected++) {
            Row row = ROWS.get(expected - 1);
            require(row.id() == expected && ids.add(row.id()),
                    "schematic acceptance matrix row identity drift: " + expected);
            try {
                row.assertion().run();
            } catch (Exception | AssertionError failure) {
                throw new AssertionError("acceptance row " + row.id() + " failed: "
                        + row.contract(), failure);
            }
        }
    }

    private static void selectionAt(int y, BlockState surface, boolean selectedExpected) {
        SchematicBuildSiteSelector.Selection selection = SchematicBuildSiteSelector.inspectBuildCandidate(
                layeredWorld(y, surface), SchematicBuildSiteSelectorSelfTest.entry(),
                new BlockPos(0, y, 0), "NORTH");
        require(selection.selected() == selectedExpected, "selector result did not match contract");
        require(selection.candidatesInspected() == 0 && selection.prestateClearPlan().isEmpty(),
                "new-build selection must not snapshot terrain or vegetation as admission authority");
    }

    private static SchematicBuildSiteSelector.WorldView layeredWorld(int y, BlockState surface) {
        return new SchematicBuildSiteSelector.WorldView() {
            @Override public void assertServerThread() {}
            @Override public boolean contextAvailable() { return true; }

            @Override
            public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
                BlockState state = position.getY() < y - 1
                        ? Blocks.STONE.defaultBlockState()
                        : position.getY() == y - 1
                        ? Blocks.GRASS_BLOCK.defaultBlockState()
                        : position.getY() == y ? surface : Blocks.AIR.defaultBlockState();
                boolean sturdy = position.getY() < y;
                return new SchematicBuildSiteSelector.CellObservation(
                        true, true, true, state, null, false, sturdy,
                        sturdy ? Set.of(Direction.UP) : Set.of(),
                        state.isAir() ? 0.0F : state.is(Blocks.BEDROCK) ? -1.0F : 1.0F);
            }

            @Override
            public boolean finalStateSurvivesSupportRemoval(
                    BlockPos dependent, BlockState desired, BlockPos support) { return true; }
        };
    }

    private static void snowSupportEdge() {
        BlockPos snow = new BlockPos(2, 5, 2);
        require(VanillaPlacementRecipeResolver.removalDependencyHints(
                        snow, Blocks.SNOW.defaultBlockState())
                        .equals(List.of(new VanillaPlacementRecipeResolver.RemovalDependencyHint(
                                snow, snow.below(),
                                SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT))),
                "snow did not name its lower support edge");
    }

    private static void attachmentEdge() {
        BlockPos target = new BlockPos(4, 4, 4);
        BlockState ladder = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.EAST);
        require(VanillaPlacementRecipeResolver.removalDependencyHints(target, ladder)
                        .equals(List.of(new VanillaPlacementRecipeResolver.RemovalDependencyHint(
                                target, target.west(),
                                SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT))),
                "attachment removal edge lost dependent-before-support order");
    }

    private static void unsafePhysicsFamilies() {
        BlockState waterloggedStairs = Blocks.OAK_STAIRS.defaultBlockState().setValue(
                BlockStateProperties.WATERLOGGED, true);
        require(VanillaPlacementRecipeResolver.isUnboundedLivePropagation(
                        Blocks.WATER.defaultBlockState())
                        && VanillaPlacementRecipeResolver.isUnboundedLivePropagation(
                        waterloggedStairs)
                        && VanillaPlacementRecipeResolver.isUnboundedLivePropagation(
                        Blocks.OAK_LEAVES.defaultBlockState())
                        && VanillaPlacementRecipeResolver.isUnboundedLivePropagation(
                        Blocks.REDSTONE_WIRE.defaultBlockState())
                        && VanillaPlacementRecipeResolver.isUnboundedLivePropagation(
                        Blocks.SAND.defaultBlockState())
                        && !VanillaPlacementRecipeResolver.isUnboundedPlacementPropagation(
                        waterloggedStairs),
                "saved-repair propagation classification changed");
    }

    private static void intendedElevation() {
        int y = -24;
        SchematicBuildSiteSelector.Selection selection = SchematicBuildSiteSelector.inspectBuildCandidate(
                layeredWorld(y, Blocks.AIR.defaultBlockState()),
                SchematicBuildSiteSelectorSelfTest.entry(), new BlockPos(0, y, 0), "NORTH");
        require(selection.selected() && selection.origin().getY() == y,
                "selector replaced intended elevation with a heightmap value");
    }

    private static void admissionOrdering() throws Exception {
        require(SchematicBuildTask.initialMutationPhase() == SchematicBuildTask.Phase.RECONCILE,
                "fresh task can mutate before reconciliation");
        require(SchematicBuildTask.postAdmissionPhase(
                        SchematicBuildTask.OperationMode.NEW_BUILD, true, false)
                        == SchematicBuildTask.Phase.PRESTATE_CLEAR
                        && SchematicBuildTask.postAdmissionPhase(
                        SchematicBuildTask.OperationMode.MANUAL_REPAIR, true, false)
                        == SchematicBuildTask.Phase.BUILD_LAYER,
                "durable admission routing changed");
        require(SchematicBuildTask.postAdmissionPhase(
                        SchematicBuildTask.OperationMode.NEW_BUILD, true, true)
                        == SchematicBuildTask.Phase.BUILD_LAYER
                        && SchematicBuildTask.postAdmissionPhase(
                        SchematicBuildTask.OperationMode.NEW_BUILD, false, false)
                        == SchematicBuildTask.Phase.BUILD_LAYER
                        && SchematicBuildTask.phaseAfterNotAppliedChild("break_prestate")
                        == SchematicBuildTask.Phase.PRESTATE_CLEAR,
                "material replenishment restarted clearing or skipped a recovered clear child");
        pendingMaterialReadRetainsPlacementState();

        BlockPos target = new BlockPos(0, 64, 0);
        BlockState grass = Blocks.SHORT_GRASS.defaultBlockState();
        SchematicPrestateClearPlan.Entry frozenClear = new SchematicPrestateClearPlan.Entry(
                target, grass, "",
                com.player2.playerengine.tasks.farming.FarmBreakToolRequirement.resolve(grass),
                SchematicPrestateClearPlan.Reason.FINAL_CONFLICT);
        SchematicRepairPlan.DesiredUnit desired = new SchematicRepairPlan.DesiredUnit(
                "bookshelf", target, Blocks.BOOKSHELF.defaultBlockState(),
                "minecraft:bookshelf", false, false);
        SchematicRepairPlan.Observation live = new SchematicRepairPlan.Observation(
                grass, true, false, false, true, true);
        require(SchematicRepairPlan.classify(desired,
                        SchematicBuildTask.projectPrestateForInitialReconcile(
                                SchematicBuildTask.OperationMode.NEW_BUILD, false,
                                frozenClear, live, true))
                        == SchematicRepairPlan.Classification.REPAIRABLE_MISSING,
                "authenticated frozen vegetation blocked pre-admission material planning");
        require(SchematicRepairPlan.classify(desired,
                        SchematicBuildTask.projectPrestateForInitialReconcile(
                                SchematicBuildTask.OperationMode.NEW_BUILD, false,
                                frozenClear, live, false))
                        == SchematicRepairPlan.Classification.FOREIGN_CONFLICT
                        && SchematicRepairPlan.classify(desired,
                        SchematicBuildTask.projectPrestateForInitialReconcile(
                                SchematicBuildTask.OperationMode.MANUAL_REPAIR, false,
                                frozenClear, live, true))
                        == SchematicRepairPlan.Classification.FOREIGN_CONFLICT,
                "drift or manual repair borrowed fresh-build clear authority");
        require(SchematicRepairPlan.classify(desired,
                        SchematicBuildTask.projectPrestateForInitialReconcile(
                                SchematicBuildTask.OperationMode.NEW_BUILD, true,
                                frozenClear, live, true))
                        == SchematicRepairPlan.Classification.FOREIGN_CONFLICT,
                "post-admission foreign drift borrowed initial clear authority");
        SchematicRepairPlan.Observation protectedLive = new SchematicRepairPlan.Observation(
                grass, true, false, true, false, true);
        require(SchematicRepairPlan.classify(desired,
                        SchematicBuildTask.projectPrestateForInitialReconcile(
                                SchematicBuildTask.OperationMode.NEW_BUILD, false,
                                frozenClear, protectedLive, true))
                        == SchematicRepairPlan.Classification.FOREIGN_CONFLICT,
                "a foreign hard protection was hidden by initial clear projection");
        String digest = "0".repeat(64);
        require(SchematicBuildTask.prestateBlockEntityContentMatches(digest, () -> digest)
                        && !SchematicBuildTask.prestateBlockEntityContentMatches(digest,
                        () -> { throw new IllegalStateException("fixture digest failure"); }),
                "block-entity digest failure escaped frozen-prestate drift classification");
        pendingDurableMaterialReadWaitsInItsPhase(frozenClear);
    }

    private static void pendingMaterialReadRetainsPlacementState() throws Exception {
        SchematicBuildTask task = SchematicBuildTask.newBuild(
                SchematicBuildSiteSelectorSelfTest.entry(), BlockPos.ZERO, "NORTH",
                SchematicBuildTask.BuildPolicy.survival(), ignored -> {});
        java.lang.reflect.Field phase = SchematicBuildTask.class.getDeclaredField("phase");
        java.lang.reflect.Field repeats = SchematicBuildTask.class.getDeclaredField("noProgressRepeats");
        java.lang.reflect.Field deficits = SchematicBuildTask.class.getDeclaredField("deficits");
        phase.setAccessible(true);
        repeats.setAccessible(true);
        deficits.setAccessible(true);
        phase.set(task, SchematicBuildTask.Phase.BUILD_LAYER);
        repeats.setInt(task, 2);

        // Exercise the same transition used before and after the placement reservation read.
        for (String reason : List.of("carried_stock_disappeared", "material_reservation_unavailable")) {
            require(!task.materialReadyForPlacement(Items.BOOKSHELF, 1, 0, true, reason),
                    "pending material authority admitted a placement");
            require(phase.get(task) == SchematicBuildTask.Phase.BUILD_LAYER
                            && repeats.getInt(task) == 2 && ((List<?>) deficits.get(task)).isEmpty(),
                    "pending material authority became a deficit or restarted admission");
            require(task.materialReadyForPlacement(Items.BOOKSHELF, 1, 12, false, reason)
                            && phase.get(task) == SchematicBuildTask.Phase.BUILD_LAYER
                            && repeats.getInt(task) == 2 && ((List<?>) deficits.get(task)).isEmpty(),
                    "available material after a pending read changed build progress");
        }

        require(!task.materialReadyForPlacement(
                        Items.BOOKSHELF, 1, 0, false, "carried_stock_disappeared")
                        && phase.get(task) == SchematicBuildTask.Phase.DEFICIT
                        && repeats.getInt(task) == 3,
                "a real carried-material shortage stopped producing a deficit");
        List<?> recorded = (List<?>) deficits.get(task);
        require(recorded.size() == 1
                        && recorded.get(0) instanceof SchematicBuildOutcome.Deficit deficit
                        && deficit.resourceId().equals("minecraft:bookshelf") && deficit.units() == 1,
                "real material deficit lost its exact item and units");
        require(!task.materialReadyForPlacement(
                        Items.BOOKSHELF, 1, 0, true, "material_reservation_unavailable")
                        && phase.get(task) == SchematicBuildTask.Phase.DEFICIT
                        && repeats.getInt(task) == 3 && ((List<?>) deficits.get(task)).size() == 1,
                "a pending refresh duplicated an existing material deficit");
    }

    @SuppressWarnings("unchecked")
    private static void pendingDurableMaterialReadWaitsInItsPhase(
            SchematicPrestateClearPlan.Entry frozenClear) throws Exception {
        MaterialReservationService ledger = new MaterialReservationService();
        SchematicBuildTask task = SchematicBuildTask.newBuild(
                SchematicBuildSiteSelectorSelfTest.entry(), BlockPos.ZERO, "NORTH",
                SchematicBuildTask.BuildPolicy.survival().withMaterialReservations(ledger),
                ignored -> {});
        UUID operationId = (UUID) taskField("operationId").get(task);
        ResourceKey key = ResourceKey.simple("minecraft:item", "minecraft:bookshelf");
        CustodyContract contract = new CustodyContract(
                "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
                CustodyContract.Ownership.CONSUMED, false);
        CustodyIdentity custody = CustodyIdentity.of(contract, "schematic-pending-owner");

        // Reuse the existing real durable authority and controllable persistence fixture.
        Class<?> fixtures = MaterialReservationServiceSelfTest.class;
        DesiredClaim claim = (DesiredClaim) invokePrivate(fixtures, null, "consumptiveClaim",
                new Class<?>[] {String.class, ResourceKey.class, long.class, CustodyContract.class,
                        CustodyIdentity.class, String.class, int.class},
                "schematic-pending-demand", key, 1L, contract, custody, "build_schematic", 0);
        LiveCustodyObserver observation = (LiveCustodyObserver) invokePrivate(
                fixtures, null, "availableObservation",
                new Class<?>[] {CustodyIdentity.class, ResourceKey.class, long.class},
                custody, key, 1L);
        Class<?> sinkClass = Class.forName(fixtures.getName() + "$PendingRecountSink");
        var sinkConstructor = sinkClass.getDeclaredConstructor();
        sinkConstructor.setAccessible(true);
        ClaimMutationSink sink = (ClaimMutationSink) sinkConstructor.newInstance();
        ClaimBackedReservationService authority = (ClaimBackedReservationService) invokePrivate(
                fixtures, null, "openClaims",
                new Class<?>[] {UUID.class, List.class, LiveCustodyObserver.class, ClaimMutationSink.class},
                operationId, List.of(claim), observation, sink);
        ledger.installDurableAuthority(operationId, authority);
        ledger.enterDurableStep(operationId, "build_schematic", UUID.randomUUID());

        Class<?> lineClass = Class.forName(SchematicBuildTask.class.getName() + "$MaterialLine");
        var lineConstructor = lineClass.getDeclaredConstructor(ItemStack.class, ResourceKey.class, int.class);
        lineConstructor.setAccessible(true);
        Object line = lineConstructor.newInstance(new ItemStack(Items.BOOKSHELF), key, 1);
        ((List<Object>) taskField("shoppingList").get(task)).add(line);
        var phase = taskField("phase");
        var repeats = taskField("noProgressRepeats");
        var pending = taskField("materialReadPending");
        var deficits = taskField("deficits");
        repeats.setInt(task, 2);
        phase.set(task, SchematicBuildTask.Phase.BUILD_LAYER);

        require(Boolean.FALSE.equals(invokePrivate(SchematicBuildTask.class, task,
                        "ensureMaterialForPlacement", new Class<?>[] {lineClass,
                                net.minecraft.world.item.Item.class, int.class}, line, Items.BOOKSHELF, 1))
                        && pending.getBoolean(task)
                        && phase.get(task) == SchematicBuildTask.Phase.BUILD_LAYER
                        && repeats.getInt(task) == 2 && ((List<?>) deficits.get(task)).isEmpty(),
                "a real pending durable claim read changed placement progress or admission");

        phase.set(task, SchematicBuildTask.Phase.GATHER);
        require(Boolean.FALSE.equals(invokePrivate(SchematicBuildTask.class, task,
                        "startMaterialGather", new Class<?>[0]))
                        && pending.getBoolean(task)
                        && phase.get(task) == SchematicBuildTask.Phase.GATHER
                        && taskField("activeChild").get(task) == null,
                "pending durable authority started a gather child");
        phase.set(task, SchematicBuildTask.Phase.DEFICIT);
        require(Boolean.FALSE.equals(invokePrivate(SchematicBuildTask.class, task,
                        "reconcileMaterialDeficit", new Class<?>[0]))
                        && pending.getBoolean(task)
                        && phase.get(task) == SchematicBuildTask.Phase.DEFICIT
                        && repeats.getInt(task) == 2 && ((List<?>) deficits.get(task)).isEmpty(),
                "pending durable authority restarted claims or manufactured a deficit");

        var recount = sinkClass.getDeclaredField("recount");
        recount.setAccessible(true);
        ((CompletableFuture<ClaimMutationSink.WriteResult>) recount.get(sink))
                .complete(ClaimMutationSink.WriteResult.stored());
        require(ledger.readCurrentConsumptiveClaim(key).status()
                        == MaterialReservationService.ReadStatus.DURABLE_AVAILABLE,
                "acknowledged recount did not expose available durable authority");
        require(Integer.valueOf(0).equals(invokePrivate(SchematicBuildTask.class, task,
                        "availableMaterialUnits", new Class<?>[] {lineClass}, line))
                        && !pending.getBoolean(task),
                "available authority retained the stale pending flag");

        // The headless fixture carries no physical stack: available authority is not carried stock.
        phase.set(task, SchematicBuildTask.Phase.BUILD_LAYER);
        require(Boolean.FALSE.equals(invokePrivate(SchematicBuildTask.class, task,
                        "ensureMaterialForPlacement", new Class<?>[] {lineClass,
                                net.minecraft.world.item.Item.class, int.class}, line, Items.BOOKSHELF, 1))
                        && !pending.getBoolean(task)
                        && phase.get(task) == SchematicBuildTask.Phase.DEFICIT
                        && repeats.getInt(task) == 3 && ((List<?>) deficits.get(task)).size() == 1,
                "available authority with missing carried stock did not produce one real deficit");

        taskField("prestateClearPlan").set(task, new SchematicPrestateClearPlan(List.of(frozenClear)));
        taskField("admissionComplete").setBoolean(task, false);
        require(invokePrivate(SchematicBuildTask.class, task,
                        "postAdmissionPhase", new Class<?>[0]) == SchematicBuildTask.Phase.PRESTATE_CLEAR,
                "first admission skipped the frozen clear stage");
        taskField("admissionComplete").setBoolean(task, true);
        require(invokePrivate(SchematicBuildTask.class, task,
                        "postAdmissionPhase", new Class<?>[0]) == SchematicBuildTask.Phase.BUILD_LAYER,
                "later material admission restarted the settled clear stage");
    }

    private static java.lang.reflect.Field taskField(String name) throws Exception {
        var field = SchematicBuildTask.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Object invokePrivate(
            Class<?> owner, Object target, String name, Class<?>[] signature, Object... arguments)
            throws Exception {
        var method = owner.getDeclaredMethod(name, signature);
        method.setAccessible(true);
        return method.invoke(target, arguments);
    }

    private static void custodyFailureHasNoTruth() {
        SchematicBuildFaultMatrixSelfTest.runAll();
        ChainResumeRuntimePort.TerminalTruthCapture capture =
                ChainResumeRuntimePort.TerminalTruthCapture.retry(
                        "terminal_truth_reconciliation_pending");
        require(capture.status() == ChainResumeRuntimePort.TerminalTruthStatus.RETRY
                        && capture.truth() == null,
                "unreconciled effect invented terminal truth");
    }

    private static void temporaryAttachmentRejected() {
        BlockPos target = new BlockPos(0, 3, 0);
        BlockPos support = target.west();
        BlockState ladder = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.EAST);
        SchematicScaffoldFeasibility.ObservationSource source =
                new SchematicScaffoldFeasibility.ObservationSource() {
            @Override
            public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
                boolean foundation = position.equals(support.below());
                BlockState state = foundation ? Blocks.STONE.defaultBlockState()
                        : Blocks.AIR.defaultBlockState();
                return new SchematicBuildSiteSelector.CellObservation(
                        true, true, true, state, null, false, foundation,
                        foundation ? Set.of(Direction.UP) : Set.of(),
                        state.isAir() ? 0.0F : 1.0F);
            }
        };
        SchematicScaffoldFeasibility.Plan plan = SchematicScaffoldFeasibility.plan(
                source, Set.of(target), Set.of(), Set.of(),
                List.of(new SchematicScaffoldFeasibility.ActionRequest(target, ladder, true)));
        require(plan.status() == SchematicScaffoldFeasibility.Status.REJECTED,
                "temporary support was admitted for a persistent attachment");
    }

    private static void dependencyOrder() {
        BlockPos lower = new BlockPos(3, 4, 3);
        BlockPos upper = lower.above();
        require(SchematicBuildTask.compareFinalPlacementOrder(lower, upper) < 0,
                "staged lower final was not scheduled before its upper dependent");
        require(!SchematicBuildTask.finalSupportDependencyAdmitted(true, false, true, true)
                        && SchematicBuildTask.finalSupportDependencyAdmitted(true, true, true, true),
                "upper final was not fenced on the lower final's exact settled receipt");
    }

    private static void unloadDeadlineTruth() {
        require(SchematicBuildTask.deadlineStatus(true) == SchematicBuildOutcome.Status.UNLOADED
                        && SchematicBuildTask.deadlineStatus(false) == SchematicBuildOutcome.Status.TIMEOUT,
                "unload-through-deadline collapsed into generic timeout");
        SchematicBuildTruth.WaitContext wait = SchematicBuildTruth.waitFor(
                SchematicBuildTruth.Status.UNLOADED, "chunk_unloaded_deadline", 20L, 0L, false);
        require(wait.kind() == SchematicBuildTruth.WaitContext.Kind.UNLOADED
                        && !wait.footprintLoaded(),
                "typed terminal truth lost unloaded footprint context");
    }

    private static void uninspectedSite() {
        SchematicBuildSiteSelector.Selection selection = SchematicBuildSiteSelector.inspectBuildCandidate(
                layeredWorld(64, Blocks.BEDROCK.defaultBlockState()),
                SchematicBuildSiteSelectorSelfTest.entry(),
                new BlockPos(0, 64, 0), "NORTH");
        require(selection.selected() && selection.origin().equals(new BlockPos(0, 64, 0))
                        && selection.candidatesInspected() == 0
                        && selection.prestateClearPlan().isEmpty()
                        && selection.scaffoldPlan().positions().isEmpty(),
                "bedrock must not veto an AI-selected site before execution attempts it");
    }

    private static Row row(int id, String contract, CheckedAssertion assertion) {
        return new Row(id, contract, assertion);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
