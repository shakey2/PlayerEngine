package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutor;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildRecoveryTask;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.EnchantingTableBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Deterministic checks for ordered support paths and cleanup lifetimes. */
public final class SchematicScaffoldLifetimeSelfTest {
    private static final HolderLookup.Provider TEST_REGISTRIES =
            RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);

    private SchematicScaffoldLifetimeSelfTest() {}

    public static void runAll() {
        creditedFinalCellsSupportRemainingActions();
        scaffoldDescentRetainsCreditedFinalDependency();
        admissionSupportRequiresCurrentExactStateAndPayload();
        permanentFoundationGeometry();
        foundationReceiptDrift();
        foundationCleanupAndCheckpoint();
        com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutorSelfTest
                .legacyFoundationCleanupSettlesWithoutBreaking();
        bottomUpPathRetainsLifetimes();
        reversedPathFailsClosed();
        temporarySupportRequiresExactAirPrestate();
        cleanupOwnershipIsPlacementOnly();
        runCleanupAuthorityAcceptance();
    }

    private static void creditedFinalCellsSupportRemainingActions() {
        BlockPos target = new BlockPos(3, 64, 3);
        for (BlockPos support : List.of(target.below(), target.east())) {
            SchematicScaffoldFeasibility.ObservationSource world = position -> {
                boolean present = position.equals(support);
                return new SchematicBuildSiteSelector.CellObservation(
                        true, true, true,
                        present ? Blocks.BOOKSHELF.defaultBlockState() : Blocks.AIR.defaultBlockState(),
                        null, false, present,
                        present ? EnumSet.allOf(Direction.class) : Set.of());
            };
            for (boolean creditedFinal : List.of(false, true)) {
                List<SchematicScaffoldFeasibility.ActionRequest> actions = creditedFinal
                        ? List.of(
                                new SchematicScaffoldFeasibility.ActionRequest(
                                        target, Blocks.BOOKSHELF.defaultBlockState(), true),
                                new SchematicScaffoldFeasibility.ActionRequest(
                                        support, Blocks.BOOKSHELF.defaultBlockState(), false))
                        : List.of(new SchematicScaffoldFeasibility.ActionRequest(
                                target, Blocks.BOOKSHELF.defaultBlockState(), true));
                SchematicScaffoldFeasibility.Plan plan = SchematicScaffoldFeasibility.plan(
                        world, creditedFinal ? Set.of(target, support) : Set.of(target),
                        Set.of(), Set.of(), actions);
                require(plan.feasible() && plan.positions().isEmpty(),
                        "an exact settled support must not need disposable scaffolding");
                SchematicScaffoldFeasibility.ActionPlan action = plan.actionPlans().stream()
                        .filter(candidate -> candidate.target().equals(target)).findFirst().orElseThrow();
                SchematicScaffoldFeasibility.SupportPathStep step = action.supportPath().get(0);
                require(step.position().equals(support) && step.expectedPrestate().is(Blocks.BOOKSHELF)
                                && step.lifetime() == (creditedFinal
                                ? SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY
                                : SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN),
                        "credited final support and external borrowed support must retain distinct lifetimes");
                if (creditedFinal) {
                    require(plan.actionPlans().stream().filter(candidate -> candidate.target().equals(support))
                                    .allMatch(candidate -> !candidate.requiresPlacement()
                                            && candidate.supportPath().isEmpty()),
                            "an already exact support must not become a placement or scaffold action");
                }
            }
        }
    }

    private static void scaffoldDescentRetainsCreditedFinalDependency() {
        BlockPos target = new BlockPos(3, 64, 3);
        BlockPos temporary = target.below();
        BlockPos support = target.below(2);
        SchematicScaffoldFeasibility.ObservationSource world = new SchematicScaffoldFeasibility.ObservationSource() {
            @Override
            public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
                boolean present = position.equals(support);
                return new SchematicBuildSiteSelector.CellObservation(
                        true, true, true,
                        present ? Blocks.BOOKSHELF.defaultBlockState() : Blocks.AIR.defaultBlockState(),
                        null, false, present, present ? EnumSet.allOf(Direction.class) : Set.of());
            }

            @Override
            public boolean finalStateSurvivesSupportRemoval(
                    BlockPos dependent, BlockState desired, BlockPos removedSupport) {
                return dependent.equals(target) && desired.is(Blocks.BOOKSHELF)
                        && removedSupport.equals(temporary);
            }
        };
        for (boolean creditedFinal : List.of(false, true)) {
            List<SchematicScaffoldFeasibility.ActionRequest> actions = creditedFinal
                    ? List.of(
                            new SchematicScaffoldFeasibility.ActionRequest(
                                    target, Blocks.BOOKSHELF.defaultBlockState(), true),
                            new SchematicScaffoldFeasibility.ActionRequest(
                                    support, Blocks.BOOKSHELF.defaultBlockState(), false))
                    : List.of(new SchematicScaffoldFeasibility.ActionRequest(
                            target, Blocks.BOOKSHELF.defaultBlockState(), true));
            SchematicScaffoldFeasibility.Plan plan = SchematicScaffoldFeasibility.plan(
                    world, creditedFinal ? Set.of(target, support) : Set.of(target),
                    Set.of(), Set.of(), actions);
            require(plan.feasible() && plan.positions().equals(List.of(temporary)),
                    "one air gap must authorize exactly its temporary support cell");
            SchematicScaffoldFeasibility.ActionPlan action = plan.actionPlans().stream()
                    .filter(candidate -> candidate.target().equals(target)).findFirst().orElseThrow();
            require(action.supportPath().equals(List.of(
                            new SchematicScaffoldFeasibility.SupportPathStep(
                                    support, Blocks.BOOKSHELF.defaultBlockState(), "", target,
                                    creditedFinal ? SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY
                                            : SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN),
                            new SchematicScaffoldFeasibility.SupportPathStep(
                                    temporary, Blocks.AIR.defaultBlockState(), "", target,
                                    SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY))),
                    "descent through one air gap must retain exact foundation and temporary lifetimes");
        }
    }

    private static void admissionSupportRequiresCurrentExactStateAndPayload() {
        BlockPos support = new BlockPos(7, 64, 7);
        BlockState bookshelf = Blocks.BOOKSHELF.defaultBlockState();
        SchematicScaffoldFeasibility.ActionPlan admitted = creditedAction(support, bookshelf);
        SchematicScaffoldFeasibility.SupportPathStep step = finalStep(support, bookshelf);
        PlaceSchematicUnitTask.PayloadRuntime noPayload = PlaceSchematicUnitTask.PayloadRuntime.NONE;
        boolean credited = SchematicBuildTask.admissionExactSupportVerified(
                admitted, step, true, null, noPayload);
        require(credited && SchematicBuildTask.finalSupportDependencyAdmitted(true, credited, true, true),
                "an immutable exact admission must support repair without a new placement receipt");
        require(!SchematicBuildTask.admissionExactSupportVerified(null, step, true, null, noPayload)
                        && !SchematicBuildTask.admissionExactSupportVerified(
                                admitted, step, false, null, noPayload)
                        && !SchematicBuildTask.admissionExactSupportVerified(
                                admitted, finalStep(support, Blocks.STONE.defaultBlockState()),
                                true, null, noPayload)
                        && !SchematicBuildTask.admissionExactSupportVerified(
                                admitted, finalStep(support.east(), bookshelf), true, null, noPayload),
                "missing admission, changed live state, desired state, or position must reject support");
        SchematicScaffoldFeasibility.ActionPlan uncredited = new SchematicScaffoldFeasibility.ActionPlan(
                support, bookshelf, new VanillaPlacementRecipeResolver.SupportHint(support.below(), Direction.UP),
                null, List.of(support), true, null, List.of());
        require(!SchematicBuildTask.admissionExactSupportVerified(
                        uncredited, step, true, null, noPayload)
                        && !SchematicBuildTask.finalSupportDependencyAdmitted(true, false, true, true)
                        && !SchematicBuildTask.finalSupportDependencyAdmitted(true, true, false, true)
                        && !SchematicBuildTask.finalSupportDependencyAdmitted(true, true, true, false),
                "uncredited, unsettled, changed, or payload-drifted dependencies must stay rejected");

        BlockState enchanting = Blocks.ENCHANTING_TABLE.defaultBlockState();
        SchematicScaffoldFeasibility.ActionPlan admittedTable = creditedAction(support, enchanting);
        SchematicScaffoldFeasibility.SupportPathStep tableStep = finalStep(support, enchanting);
        BlockEntityPayloadBridge.Adapter tableAdapter =
                BlockEntityPayloadBridge.adapterFor("minecraft:enchanting_table").orElseThrow();
        PlaceSchematicUnitTask.PayloadRuntime verifier = new PlaceSchematicUnitTask.PayloadRuntime() {
            @Override
            public boolean matches(BlockEntityPayloadBridge.Payload expected, BlockEntity live) {
                return BlockEntityPayloadBridge.verify(TEST_REGISTRIES, tableAdapter, live, expected);
            }

            @Override
            public boolean applyAndVerify(BlockEntityPayloadBridge.Payload expected, BlockEntity live) {
                if (expected == null || live == null) return false;
                try {
                    BlockEntityPayloadBridge.apply(TEST_REGISTRIES, tableAdapter, live, expected);
                    live.setChanged();
                    return BlockEntityPayloadBridge.verify(TEST_REGISTRIES, tableAdapter, live, expected);
                } catch (RuntimeException unavailable) {
                    return false;
                }
            }
        };
        EnchantingTableBlockEntity emptyTable = new EnchantingTableBlockEntity(support, enchanting);
        require(SchematicBuildTask.admissionExactSupportVerified(
                        admittedTable, tableStep, true, emptyTable, verifier),
                "an omitted table payload must re-prove the reviewed empty default");
        EnchantingTableBlockEntity renamed = new EnchantingTableBlockEntity(support, enchanting);
        renamed.setCustomName(Component.literal("changed after admission"));
        EnchantingTableBlockEntity unsafe = new EnchantingTableBlockEntity(support, enchanting) {
            @Override
            protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
                super.saveAdditional(tag, registries);
                tag.putString("Command", "denied fixture");
            }
        };
        ChestBlockEntity foreign = new ChestBlockEntity(support, Blocks.CHEST.defaultBlockState());
        require(!SchematicBuildTask.admissionExactSupportVerified(
                        admittedTable, tableStep, true, renamed, verifier)
                        && !SchematicBuildTask.admissionExactSupportVerified(
                                admittedTable, tableStep, true, unsafe, verifier)
                        && !SchematicBuildTask.admissionExactSupportVerified(
                                admittedTable, tableStep, true, foreign, verifier)
                        && !SchematicBuildTask.admissionExactSupportVerified(
                                admittedTable, tableStep, true, null, verifier)
                        && !SchematicBuildTask.admissionExactSupportVerified(
                                admitted, step, true, foreign, noPayload)
                        && renamed.hasCustomName(),
                "custom, unsafe, missing, or foreign live data must deny credit without rewriting it");
    }

    private static SchematicScaffoldFeasibility.ActionPlan creditedAction(BlockPos target, BlockState state) {
        return new SchematicScaffoldFeasibility.ActionPlan(
                target, state, null, null, List.of(target), false, null, List.of());
    }

    private static SchematicScaffoldFeasibility.SupportPathStep finalStep(BlockPos support, BlockState state) {
        return new SchematicScaffoldFeasibility.SupportPathStep(support, state, "", support.above(),
                SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY);
    }

    private static void permanentFoundationGeometry() {
        BlockPos target = new BlockPos(3, 64, 3);
        List<BlockPos> finals = List.of(target, target.east());
        Set<BlockPos> generated = Set.of(target.below(), target.below(2),
                target.east().below(), target.west(), target.west().below(), target.below(4));
        List<BlockPos> foundation = SchematicScaffoldFeasibility.permanentFoundationPositions(finals, generated);
        require(Set.copyOf(foundation).equals(Set.of(target.below(), target.below(2), target.east().below())),
                "retain only directly connected under-final columns, regardless of the resolver click face");
        require(SchematicScaffoldFeasibility.permanentFoundationPositions(finals, Set.of()).isEmpty(),
                "natural or foreign live dirt must not become generated foundation");
        require(generated.size() == 6 && finals.size() == 2,
                "foundation classification changed the frozen footprint or catalog unit count");
    }

    private static void foundationReceiptDrift() {
        BlockPos target = new BlockPos(3, 63, 3);
        var identity = new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                "d".repeat(64), "3_64_3", 1, 2,
                SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY);
        String air = SchematicBuildTask.stateFingerprint(Blocks.AIR.defaultBlockState());
        String dirt = SchematicBuildTask.stateFingerprint(Blocks.DIRT.defaultBlockState());
        var placed = new SchematicBuildCheckpoint.UnitReceipt(
                0, identity.unitId(), target, air, dirt, 1, true, false, null, identity);
        var cleaned = SchematicBuildTask.composeScaffoldCleanupReceipt(1, identity, target, dirt, air);
        var pending = new SchematicBuildCheckpoint.UnitReceipt(
                0, identity.unitId(), target, air, dirt, 1, false, false, null, identity);
        require(SchematicBuildTask.permanentFoundationMatches(
                        target, Blocks.DIRT.defaultBlockState(), true, List.of(placed), identity::equals),
                "exact settled generated foundation must verify without becoming a catalog unit");
        for (BlockState foreign : List.of(Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState())) {
            require(!SchematicBuildTask.permanentFoundationMatches(
                            target, foreign, true, List.of(placed), identity::equals),
                    "missing or replaced foundation must block final verification");
        }
        require(!SchematicBuildTask.permanentFoundationMatches(
                        target, Blocks.DIRT.defaultBlockState(), false, List.of(placed), identity::equals)
                        && !SchematicBuildTask.permanentFoundationMatches(
                        target, Blocks.DIRT.defaultBlockState(), true, List.of(), identity::equals)
                        && !SchematicBuildTask.permanentFoundationMatches(
                        target, Blocks.DIRT.defaultBlockState(), true, List.of(pending), identity::equals)
                        && !SchematicBuildTask.permanentFoundationMatches(
                        target, Blocks.DIRT.defaultBlockState(), true, List.of(placed), ignored -> false)
                        && !SchematicBuildTask.permanentFoundationMatches(
                        target, Blocks.DIRT.defaultBlockState(), true, List.of(placed, cleaned), identity::equals),
                "unowned, unreceipted, unsettled, wrong-plan or foreign replacement dirt gained foundation authority");
    }

    @SuppressWarnings("unchecked")
    private static void foundationCleanupAndCheckpoint() {
        try {
            BlockPos target = new BlockPos(3, 64, 3);
            BlockPos lower = target.below(2);
            BlockPos upper = target.below();
            BlockPos temporary = target.west();
            var action = new SchematicScaffoldFeasibility.ActionPlan(
                    target, Blocks.BOOKSHELF.defaultBlockState(),
                    new VanillaPlacementRecipeResolver.SupportHint(upper, Direction.UP),
                    List.of(target), true, null, List.of(
                    new SchematicScaffoldFeasibility.SupportPathStep(target.below(3),
                            Blocks.STONE.defaultBlockState(), "", target,
                            SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN),
                    new SchematicScaffoldFeasibility.SupportPathStep(lower,
                            Blocks.AIR.defaultBlockState(), "", target,
                            SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY),
                    new SchematicScaffoldFeasibility.SupportPathStep(upper,
                            Blocks.AIR.defaultBlockState(), "", target,
                            SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY)));
            var plan = SchematicScaffoldFeasibility.Plan.feasible(
                    List.of(lower, upper, temporary), List.of(action));
            var policy = SchematicBuildTask.BuildPolicy.survival();
            SchematicBuildTask root = SchematicBuildTask.newBuild(
                    SchematicBuildSiteSelectorSelfTest.entry(), target, "NORTH", policy, ignored -> {});
            root.bindFrozenSitePlan(plan);
            ((java.util.Map<BlockPos, SchematicScaffoldFeasibility.ActionPlan>) field(root, "frozenActionPlans"))
                    .put(target, action);
            Set<BlockPos> owned = (Set<BlockPos>) field(root, "ownedScaffold");
            owned.addAll(plan.positions());
            var receipts = (List<SchematicBuildCheckpoint.UnitReceipt>) field(root, "settledReceipts");
            for (int index = 1; index <= 2; index++) {
                var identity = (SchematicBuildCheckpoint.ScaffoldSupportIdentity) invoke(root,
                        "scaffoldSupportIdentity", new Class<?>[]{SchematicScaffoldFeasibility.ActionPlan.class, int.class},
                        action, index);
                receipts.add(new SchematicBuildCheckpoint.UnitReceipt(
                        index - 1, identity.unitId(), action.supportPath().get(index).position(),
                        SchematicBuildTask.stateFingerprint(Blocks.AIR.defaultBlockState()),
                        SchematicBuildTask.stateFingerprint(Blocks.DIRT.defaultBlockState()),
                        1, true, false, null, identity));
            }
            require(invoke(root, "temporaryScaffoldPositions", new Class<?>[]{}).equals(List.of(temporary)),
                    "temporary interaction support must remain cleanup-eligible beside permanent foundation");
            require(Set.copyOf((List<BlockPos>) invoke(root, "finalizedStructurePositions", new Class<?>[]{}))
                            .equals(Set.of(target, lower, upper)),
                    "final protection must include foundation and exclude temporary support");
            var saved = (SchematicBuildCheckpoint) invoke(root, "checkpoint", new Class<?>[]{boolean.class}, false);
            SchematicBuildTask restored = new SchematicBuildTask(null,
                    SchematicBuildSiteSelectorSelfTest.entry(), SchematicBuildTask.OperationMode.NEW_BUILD,
                    target, "NORTH", policy, ignored -> {}, SchematicFaultPoint.Injector.NONE, null, saved);
            restored.bindFrozenSitePlan(plan);
            invoke(restored, "restoreCheckpoint", new Class<?>[]{SchematicBuildCheckpoint.class}, saved);
            require(invoke(restored, "permanentFoundationPositions", new Class<?>[]{})
                            .equals(List.of(lower, upper))
                            && invoke(restored, "temporaryScaffoldPositions", new Class<?>[]{})
                            .equals(List.of(temporary))
                            && field(restored, "operationId").equals(saved.operationId())
                            && field(restored, "settledReceipts").equals(receipts)
                            && ((Set<BlockPos>) field(restored, "ownedPositions")).isEmpty(),
                    "restore changed lifetime/receipts or promoted support receipts into final-cell ownership");
            require((int) invoke(restored, "completedUnitCount", new Class<?>[]{}) == 0,
                    "support receipts fabricated completed catalog units");
            owned.remove(temporary);
            require(!(boolean) invoke(root, "startScaffoldCleanup", new Class<?>[]{})
                            && field(root, "activeChild") == null && owned.equals(Set.of(lower, upper)),
                    "foundation-only closeout scheduled a break child or erased support ownership");
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("foundation root/checkpoint regression fixture failed", failure);
        }
    }

    /** Runs with a real authenticated child binding supplied by the existing keyed-executor harness. */
    @SuppressWarnings("unchecked")
    public static void legacyFoundationCleanupRecovery(
            SchematicBuildKeyedStepExecutor.Bound bound,
            BlockState observed, java.util.function.Consumer<SchematicBuildTask> publishRoot) {
        try {
            BlockPos target = new BlockPos(3, 64, 3);
            BlockPos support = target.below();
            var root = new SchematicBuildTask(null, SchematicBuildSiteSelectorSelfTest.entry(),
                    SchematicBuildTask.OperationMode.NEW_BUILD, target, "NORTH",
                    SchematicBuildTask.BuildPolicy.survival(), ignored -> {}, SchematicFaultPoint.Injector.NONE,
                    null, bound.operationId(), null);
            var action = new SchematicScaffoldFeasibility.ActionPlan(target, Blocks.BOOKSHELF.defaultBlockState(),
                    new VanillaPlacementRecipeResolver.SupportHint(support, Direction.UP), List.of(target), true,
                    null, List.of(
                    new SchematicScaffoldFeasibility.SupportPathStep(support.below(),
                            Blocks.STONE.defaultBlockState(), "", target,
                            SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN),
                    new SchematicScaffoldFeasibility.SupportPathStep(support,
                            Blocks.AIR.defaultBlockState(), "", target,
                            SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY)));
            root.bindFrozenSitePlan(SchematicScaffoldFeasibility.Plan.feasible(List.of(support), List.of(action)));
            ((java.util.Map<BlockPos, SchematicScaffoldFeasibility.ActionPlan>) field(root, "frozenActionPlans"))
                    .put(target, action);
            ((Set<BlockPos>) field(root, "ownedScaffold")).add(support);
            var supportIdentity = (SchematicBuildCheckpoint.ScaffoldSupportIdentity) invoke(root,
                    "scaffoldSupportIdentity", new Class<?>[]{SchematicScaffoldFeasibility.ActionPlan.class, int.class},
                    action, 1);
            var receipt = new SchematicBuildCheckpoint.UnitReceipt(0, supportIdentity.unitId(), support,
                    SchematicBuildTask.stateFingerprint(Blocks.AIR.defaultBlockState()),
                    SchematicBuildTask.stateFingerprint(Blocks.DIRT.defaultBlockState()), 1, true, false,
                    null, supportIdentity);
            ((List<SchematicBuildCheckpoint.UnitReceipt>) field(root, "settledReceipts")).add(receipt);
            field(root, "dimensionId", "minecraft:overworld");
            field(root, "checkpointExecutionId", bound.executionId());
            root.bindSchematicKeyedStepExecutor(bound);
            var descriptor = SchematicBuildRecoveryTask
                    .ChildRecoveryDescriptor.world(
                    new TypedValue.CoordinateValue(
                            "minecraft:overworld", support.getX(), support.getY(), support.getZ()),
                    supportWorldDigest(root, support, Blocks.DIRT.defaultBlockState()),
                    supportWorldDigest(root, support, Blocks.AIR.defaultBlockState()));
            var legacy = new SchematicBuildRecoveryTask
                    .RecoveredChild("clean_scaffold_3_63_3", java.util.UUID.randomUUID(),
                    "clean_scaffold", "retry_effect", descriptor);
            require(root.restoreSchematicChild(legacy), "legacy authenticated cleanup descriptor was not restored");
            publishRoot.accept(root);
            Class<?> kindType = SchematicBuildTask.class.getDeclaredField("activeChildKind").getType();
            require((boolean) invoke(root, "prepareRecoveredWorldChild", new Class<?>[]{
                            legacy.getClass(), kindType, descriptor.getClass(), BlockPos.class, String.class},
                            legacy, field(root, "activeChildKind"), descriptor, support,
                            supportWorldDigest(root, support, observed))
                            && !(field(root, "activeChild") instanceof BreakSchematicBlockTask),
                    "legacy foundation cleanup recreated a physical break task");
            boolean unchanged = observed.equals(Blocks.DIRT.defaultBlockState());
            require(field(root, "recoveredDescriptorState").toString().equals(unchanged ? "BEFORE" : "FOREIGN"),
                    "legacy cleanup failed to distinguish exact prestate from missing/replaced foundation");
            if (!unchanged) {
                require(field(root, "keyedActiveChild") == null,
                        "missing or changed foundation crossed the physical child authorization fence");
                return;
            }
            require((boolean) invoke(root, "settleRecoveredNotAppliedBeforeScheduler", new Class<?>[]{}),
                    "exact pre-effect foundation cleanup probe never settled its keyed NOT_APPLIED receipt");
            var child = (SchematicBuildKeyedStepExecutor.RootOwnedChild)
                    field(root, "keyedActiveChild");
            require(child.key().equals(bound.childKey(legacy.stepId(), legacy.attemptId(), legacy.stepKind()))
                            && child.state() == SchematicBuildKeyedStepExecutor.State.SETTLED
                            && root.childReceiptEvidence(child.key()).kind()
                            == SchematicBuildRecoveryTask.ChildEvidence.Kind.NOT_APPLIED
                            && !(boolean) field(root, "keyedChildReturnedToScheduler")
                            && field(root, "settledReceipts").equals(List.of(receipt)),
                    "retired cleanup changed attempt identity, entered scheduler, or minted a dirt-to-air effect");
            invoke(root, "discardDurablyNotAppliedChild", new Class<?>[]{});
            require(field(root, "activeChild") == null
                            && ((Set<BlockPos>) field(root, "ownedScaffold")).equals(Set.of(support))
                            && invoke(root, "temporaryScaffoldPositions", new Class<?>[]{}).equals(List.of()),
                    "settled legacy cleanup lost foundation ownership or reopened temporary cleanup");
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("legacy foundation cleanup recovery fixture failed", failure);
        }
    }

    private static String supportWorldDigest(SchematicBuildTask root, BlockPos support, BlockState state)
            throws ReflectiveOperationException {
        return (String) invoke(root, "worldEffectDigest", new Class<?>[]{
                List.class, java.util.Map.class, BlockEntityPayloadBridge.Payload.class, boolean.class},
                List.of(support), java.util.Map.of(support, state), null, true);
    }

    private static Object field(SchematicBuildTask root, String name, Object... value)
            throws ReflectiveOperationException {
        var field = SchematicBuildTask.class.getDeclaredField(name);
        field.setAccessible(true);
        if (value.length == 1) field.set(root, value[0]);
        return field.get(root);
    }

    private static Object invoke(SchematicBuildTask root, String name, Class<?>[] signature, Object... args)
            throws ReflectiveOperationException {
        var method = SchematicBuildTask.class.getDeclaredMethod(name, signature);
        method.setAccessible(true);
        return method.invoke(root, args);
    }

    private static void bottomUpPathRetainsLifetimes() {
        BlockPos target = new BlockPos(3, 4, 3);
        BlockPos foundation = target.below(2);
        BlockPos temporary = target.below();
        List<SchematicScaffoldFeasibility.SupportPathStep> path = List.of(
                new SchematicScaffoldFeasibility.SupportPathStep(
                        foundation, Blocks.STONE.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN),
                new SchematicScaffoldFeasibility.SupportPathStep(
                        temporary, Blocks.AIR.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY));
        SchematicScaffoldFeasibility.ActionPlan action =
                new SchematicScaffoldFeasibility.ActionPlan(
                        target, Blocks.STONE.defaultBlockState(),
                        new VanillaPlacementRecipeResolver.SupportHint(temporary, Direction.UP),
                        List.of(target), true, null, path);
        require(action.supportPath().equals(path), "support path was not retained exactly");
        require(action.supportPath().get(0).lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN
                        && action.supportPath().get(1).lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY,
                "support lifetime changed during action-plan construction");
    }

    private static void reversedPathFailsClosed() {
        BlockPos target = new BlockPos(5, 4, 5);
        BlockPos foundation = target.below(2);
        BlockPos temporary = target.below();
        expectFailure(() -> new SchematicScaffoldFeasibility.ActionPlan(
                        target, Blocks.STONE.defaultBlockState(),
                        new VanillaPlacementRecipeResolver.SupportHint(temporary, Direction.UP),
                        List.of(target), true, null, List.of(
                                new SchematicScaffoldFeasibility.SupportPathStep(
                                        temporary, Blocks.AIR.defaultBlockState(), "", target,
                                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY),
                                new SchematicScaffoldFeasibility.SupportPathStep(
                                        foundation, Blocks.STONE.defaultBlockState(), "", target,
                                        SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN))),
                "support path admitted top-down execution order");
    }

    private static void temporarySupportRequiresExactAirPrestate() {
        BlockPos target = new BlockPos(7, 4, 7);
        expectFailure(() -> new SchematicScaffoldFeasibility.SupportPathStep(
                        target.below(), Blocks.DIRT.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY),
                "temporary support admitted a non-air prestate");
    }

    private static void cleanupOwnershipIsPlacementOnly() {
        String digest = "a".repeat(64);
        SchematicBuildCheckpoint.ScaffoldSupportIdentity temporary =
                new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                        digest, "action", 0, 2,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY);
        require(temporary.lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY,
                "placement-only support lost cleanup ownership");
        expectFailure(() -> new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                        digest, "action", 0, 2,
                        SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN),
                "must-remain support minted cleanup ownership");
        expectFailure(() -> new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                        digest, "action", 0, 2,
                        SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY),
                "final dependency minted cleanup ownership");

        BlockPos target = new BlockPos(9, 4, 9);
        SchematicScaffoldFeasibility.SupportPathStep finalDependency =
                new SchematicScaffoldFeasibility.SupportPathStep(
                        target.below(2), Blocks.STONE.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY);
        SchematicScaffoldFeasibility.SupportPathStep temporaryStep =
                new SchematicScaffoldFeasibility.SupportPathStep(
                        target.below(), Blocks.AIR.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY);
        SchematicScaffoldFeasibility.ActionPlan plan = new SchematicScaffoldFeasibility.ActionPlan(
                target, Blocks.STONE.defaultBlockState(),
                new VanillaPlacementRecipeResolver.SupportHint(target.below(), Direction.UP),
                List.of(target), true, null, List.of(finalDependency, temporaryStep));
        require(plan.supportPath().get(0).lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY
                        && plan.supportPath().get(1).lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY,
                "final dependency did not remain ordered before temporary support");
    }

    public static void runCleanupAuthorityAcceptance() {
        BlockPos target = new BlockPos(11, 4, 11);
        SchematicBuildCheckpoint.ScaffoldSupportIdentity identity =
                new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                        "b".repeat(64), "action", 0, 1,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY);
        String dirt = SchematicBuildTask.stateFingerprint(Blocks.DIRT.defaultBlockState());
        String air = SchematicBuildTask.stateFingerprint(Blocks.AIR.defaultBlockState());
        SchematicBuildCheckpoint.PendingReceipt admitted =
                new SchematicBuildCheckpoint.PendingReceipt(
                        7, identity.unitId(), target, air, 0, 0,
                        false, false, null, identity, dirt);

        SchematicBuildTask.ScaffoldCleanupReconciliation recovered =
                SchematicBuildTask.reconcileScaffoldCleanup(
                        admitted, true, identity, target, air);
        SchematicBuildCheckpoint.UnitReceipt receipt = recovered.receipt();
        require(recovered.state()
                        == SchematicBuildTask.ScaffoldCleanupReconciliationState.RECOVERED
                        && receipt != null && receipt.sequence() == admitted.sequence()
                        && receipt.scaffoldSupport().equals(identity)
                        && receipt.target().equals(target)
                        && receipt.beforeFingerprint().equals(dirt)
                        && receipt.afterFingerprint().equals(air)
                        && receipt.worldApplied() && receipt.itemUnits() == 0 && !receipt.itemDebited(),
                "durably admitted cleanup did not recover exactly one exact dirt-to-air receipt");

        SchematicBuildTask.ScaffoldCleanupReconciliation unadmitted =
                SchematicBuildTask.reconcileScaffoldCleanup(
                        admitted, false, identity, target, air);
        SchematicBuildTask.ScaffoldCleanupReconciliation external =
                SchematicBuildTask.reconcileScaffoldCleanup(
                        null, false, identity, target, air);
        require(unadmitted.state()
                        == SchematicBuildTask.ScaffoldCleanupReconciliationState.FOREIGN_DRIFT
                        && unadmitted.receipt() == null
                        && external.state()
                        == SchematicBuildTask.ScaffoldCleanupReconciliationState.FOREIGN_DRIFT
                        && external.receipt() == null,
                "unauthorized external scaffold removal minted receipt or success");
    }

    private static void expectFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new IllegalStateException(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
