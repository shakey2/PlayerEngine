package com.player2.playerengine.tasks.state;

import com.player2.playerengine.automaton.api.pathing.goals.HeroAnchorRadiusGoal;
import com.player2.playerengine.state.DefaultStateRuntimeEvent;
import com.player2.playerengine.state.HeroGuardTether;
import com.player2.playerengine.state.HeroGuardView;
import com.player2.playerengine.state.HeroGuardStatusProjection;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.trackers.LiveEntityQueryResult;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/** Pure HERO boundary, cadence, return, and diagnostic vocabulary checks. */
public final class HeroStateExecutorSelfTest {
    private HeroStateExecutorSelfTest() { }

    public static void runAll() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        OVERWORLD = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.tryParse("minecraft:overworld"));
        OTHER_DIMENSION = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.tryParse("minecraft:the_nether"));
        testClosedQueryCadenceAndFreshVisibility();
        testSoftHardPursuitAndReturnAcquisitionFence();
        testExactAnchorReturnGeometry();
        testDedicatedReturnBlockedBackoffAndCleanup();
        testScanThroughBackoffAndRetryBoundary();
        testDimensionMismatchRecoveryAndDiagnostics();
    }

    public static void testClosedQueryCadenceAndFreshVisibility() {
        FakeRuntime runtime = new FakeRuntime();
        AtomicInteger queries = new AtomicInteger();
        HeroStateExecutor executor = newExecutor(runtime, (center, radius, predicate) -> {
            int call = queries.incrementAndGet();
            return call == 2
                    ? LiveEntityQueryResult.failure(LiveEntityQueryResult.QueryStatus.WRONG_THREAD)
                    : LiveEntityQueryResult.ok(Optional.empty());
        }, (target, anchorDimension, pursuitAnchor, radius) -> new FakePursuit(false, false, false),
                returnAnchor -> blockedReturnTask(returnAnchor, new AtomicInteger()));
        executor.start();
        executor.tick();
        require(queries.get() == 1 && executor.runtimeDiagnosticsForSelfTest().scanCount() == 1,
                "HERO executor did not perform its first live query");
        executor.tick();
        executor.tick();
        executor.tick();
        require(queries.get() == 1, "HERO query cadence scanned before four ticks elapsed");
        executor.tick();
        require(queries.get() == 2
                        && executor.controlledReasonToken().orElseThrow().equals("HERO_SCAN_WRONG_THREAD"),
                "HERO wrong-thread query did not surface its bounded reason");
        executor.tick();
        executor.tick();
        executor.tick();
        executor.tick();
        require(queries.get() == 3 && executor.controlledReasonToken().isEmpty(),
                "a later successful empty query did not clear the scan reason");
        require(LiveEntityQueryResult.ok(Optional.empty()).status() == LiveEntityQueryResult.QueryStatus.OK
                        && LiveEntityQueryResult.failure(LiveEntityQueryResult.QueryStatus.UNAVAILABLE).cannotTarget(),
                "closed live-query result contract drifted");

        FakeRuntime pursuitRuntime = new FakeRuntime();
        AtomicInteger pursuitQueries = new AtomicInteger();
        FakePursuit pursuit = new FakePursuit(false, false, false);
        List<DefaultStateRuntimeEvent> pursuitEvents = new ArrayList<>();
        HeroStateExecutor pursuitExecutor = newExecutor(pursuitRuntime, (center, radius, predicate) -> {
            return pursuitQueries.incrementAndGet() == 1
                    ? LiveEntityQueryResult.ok(Optional.of(fakeTarget()))
                    : LiveEntityQueryResult.ok(Optional.empty());
        }, (target, anchorDimension, pursuitAnchor, radius) -> pursuit,
                returnAnchor -> blockedReturnTask(returnAnchor, new AtomicInteger()), pursuitEvents::add);
        pursuitExecutor.start();
        Task pursuitTask = pursuitExecutor.tick();
        require(pursuitTask == pursuit.task() && pursuitExecutor.runtimeDiagnosticsForSelfTest().retainedTarget(),
                "HERO target acquisition did not retain the exact pursuit task");
        for (int i = 0; i < HeroGuardRuntimePolicy.SOFT_SCAN_INTERVAL_TICKS + 1; i++) {
            pursuitExecutor.tick();
        }
        require(pursuitQueries.get() == 1, "active pursuit allowed a fresh scan before completion");
        pursuit.finished = true;
        pursuitExecutor.tick();
        require(pursuitEvents.contains(DefaultStateRuntimeEvent.HERO_TARGET_LOST),
                "completed pursuit did not report target loss");
    }

    public static void testSoftHardPursuitAndReturnAcquisitionFence() {
        HeroGuardTether.AnchorPosition anchor = new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D);
        require(HeroGuardRuntimePolicy.insideSoft(anchor, new Vec3(16.0D, 64.0D, 0.0D)),
                "soft boundary excluded its exact radius");
        require(!HeroGuardRuntimePolicy.insideSoft(anchor, new Vec3(16.01D, 64.0D, 0.0D)),
                "soft boundary admitted an outside point");
        require(HeroGuardRuntimePolicy.insideHard(anchor, new Vec3(24.0D, 64.0D, 0.0D)),
                "hard pursuit boundary excluded its exact radius");
        require(!HeroGuardRuntimePolicy.insideHard(anchor, new Vec3(24.01D, 64.0D, 0.0D)),
                "hard pursuit boundary admitted an outside point");
        require(HeroGuardGeometry.beginReturn(anchor, new BlockPos(26, 64, 0)),
                "return acquisition did not begin beyond five blocks");

        FakeRuntime runtime = new FakeRuntime();
        runtime.blockPosition = new BlockPos(26, 64, 0);
        runtime.position = new Vec3(6.0D, 64.0D, 0.0D);
        List<DefaultStateRuntimeEvent> ordinaryReturnEvents = new ArrayList<>();
        HeroStateExecutor executor = newExecutor(runtime,
                (center, radius, predicate) -> LiveEntityQueryResult.ok(Optional.empty()),
                (target, anchorDimension, pursuitAnchor, radius) -> new FakePursuit(false, false, false),
                returnAnchor -> blockedReturnTask(returnAnchor, new AtomicInteger()), ordinaryReturnEvents::add);
        executor.start();
        Task returnTask = executor.tick();
        require(returnTask instanceof HeroReturnToAnchorTask
                        && executor.runtimeDiagnosticsForSelfTest().activity()
                        == HeroGuardView.HeroGuardActivity.RETURNING,
                "HERO did not acquire the dedicated return task outside the hard boundary");
        require(!ordinaryReturnEvents.contains(DefaultStateRuntimeEvent.HERO_HARD_TETHER_RETURN),
                "ordinary five-block return emitted a hard-tether event");

        FakeRuntime hardRuntime = new FakeRuntime();
        hardRuntime.position = new Vec3(25.0D, 64.0D, 0.0D);
        hardRuntime.blockPosition = new BlockPos(26, 64, 0);
        List<DefaultStateRuntimeEvent> hardReturnEvents = new ArrayList<>();
        HeroStateExecutor hardExecutor = newExecutor(hardRuntime,
                (center, radius, predicate) -> LiveEntityQueryResult.ok(Optional.empty()),
                (target, anchorDimension, pursuitAnchor, radius) -> new FakePursuit(false, false, false),
                returnAnchor -> blockedReturnTask(returnAnchor, new AtomicInteger()), hardReturnEvents::add);
        hardExecutor.start();
        hardExecutor.tick();
        require(hardReturnEvents.contains(DefaultStateRuntimeEvent.HERO_HARD_TETHER_RETURN),
                "crossing the 24-block hard boundary did not emit the hard-tether event");
    }

    public static void testExactAnchorReturnGeometry() {
        HeroGuardTether.AnchorPosition anchor = new HeroGuardTether.AnchorPosition(0.5D, 64.0D, 0.5D);
        BlockPos exactNode = new BlockPos(0, 64, 0);
        require(HeroGuardGeometry.returnDistanceSq(anchor, exactNode) == 0.0D,
                "anchor/node geometry did not use the bottom center");
        require(HeroGuardGeometry.arrived(anchor, exactNode),
                "arrival threshold rejected an exact anchor node");
        require(!HeroGuardGeometry.beginReturn(anchor, exactNode),
                "return threshold started at the exact anchor");
        require(HeroGuardGeometry.arrived(anchor, new BlockPos(3, 64, 0)),
                "arrival threshold rejected its exact three-block boundary");
        require(!HeroGuardGeometry.arrived(anchor, new BlockPos(4, 64, 0)),
                "arrival threshold admitted a point beyond three blocks");
        require(!HeroGuardGeometry.beginReturn(anchor, new BlockPos(5, 64, 0)),
                "return threshold started at its exact five-block boundary");
        require(HeroGuardGeometry.beginReturn(anchor, new BlockPos(6, 64, 0)),
                "return threshold rejected a point beyond five blocks");
        require(HeroGuardGeometry.returnDistanceSq(anchor, new Vec3(3.0D, 64.0D, 0.0D)) == 6.5D,
                "anchor geometry lost its full 3D distance");
        HeroAnchorRadiusGoal goal = new HeroAnchorRadiusGoal(anchor, 3.0D);
        require(goal.isInGoal(exactNode.getX(), exactNode.getY(), exactNode.getZ()),
                "dedicated return goal disagrees with arrival geometry");
    }

    public static void testDedicatedReturnBlockedBackoffAndCleanup() {
        require(HeroReturnToAnchorTask.RETURN_PROGRESS_WINDOW_SECONDS == 6.0D,
                "return progress window drifted");
        require(HeroReturnToAnchorTask.RETURN_MIN_PROGRESS_BLOCKS == 0.1D,
                "return progress minimum drifted");
        require(HeroReturnToAnchorTask.RETURN_FAILED_WINDOW_LIMIT == 4,
                "return blocked limit drifted");
        require(HeroReturnToAnchorTask.RETURN_RETRY_BACKOFF_TICKS == 100L,
                "return backoff drifted");
        HeroGuardTether.AnchorPosition anchor = new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D);
        AtomicInteger cancels = new AtomicInteger();
        HeroReturnToAnchorTask task = blockedReturnTask(anchor, cancels);
        PassiveChain chain = new PassiveChain();
        for (int i = 0; i < HeroReturnToAnchorTask.RETURN_FAILED_WINDOW_LIMIT; i++) task.tick(chain);
        require(task.outcome() == HeroReturnToAnchorTask.Outcome.BLOCKED
                        && task.failedWindowCount() == HeroReturnToAnchorTask.RETURN_FAILED_WINDOW_LIMIT
                        && cancels.get() == 1,
                "dedicated return task did not enter blocked state and cancel its path exactly once");

        FakeRuntime runtime = new FakeRuntime();
        runtime.blockPosition = new BlockPos(26, 64, 0);
        HeroReturnToAnchorTask[] created = new HeroReturnToAnchorTask[1];
        HeroStateExecutor executor = newExecutor(runtime,
                (center, radius, predicate) -> LiveEntityQueryResult.ok(Optional.empty()),
                (target, anchorDimension, pursuitAnchor, radius) -> new FakePursuit(false, false, false),
                ignored -> {
                    created[0] = blockedReturnTask(ignored, new AtomicInteger());
                    return created[0];
                });
        executor.start();
        require(executor.tick() == created[0], "executor return factory seam was not exercised");
        created[0].restoreFailedWindowCount(2);
        executor.suspend();
        require(executor.runtimeDiagnosticsForSelfTest().failedReturnWindows() == 2
                        && executor.runtimeDiagnosticsForSelfTest().activity()
                        != HeroGuardView.HeroGuardActivity.INACTIVE,
                "safety suspend dropped the completed return failure window");
        executor.resume();
        Task resumed = executor.tick();
        require(resumed instanceof HeroReturnToAnchorTask
                        && ((HeroReturnToAnchorTask) resumed).failedWindowCount() == 2,
                "safety resume did not recreate the return task with its checkpointed window count");

        FakeRuntime blockedRuntime = new FakeRuntime();
        blockedRuntime.blockPosition = new BlockPos(26, 64, 0);
        HeroReturnToAnchorTask[] blockedCreated = new HeroReturnToAnchorTask[1];
        HeroStateExecutor blockedExecutor = newExecutor(blockedRuntime,
                (center, radius, predicate) -> LiveEntityQueryResult.ok(Optional.empty()),
                (target, anchorDimension, pursuitAnchor, radius) -> new FakePursuit(false, false, false),
                ignored -> blockedCreated[0] = blockedReturnTask(ignored, new AtomicInteger()));
        blockedExecutor.start();
        blockedExecutor.tick();
        PassiveChain blockedChain = new PassiveChain();
        for (int i = 0; i < HeroReturnToAnchorTask.RETURN_FAILED_WINDOW_LIMIT; i++) {
            blockedCreated[0].tick(blockedChain);
        }
        blockedExecutor.suspend();
        blockedExecutor.resume();
        blockedExecutor.tick();
        require(blockedExecutor.runtimeDiagnosticsForSelfTest().activity()
                        == HeroGuardView.HeroGuardActivity.RETURN_BACKOFF,
                "safety resume retried an already-exhausted return task instead of entering backoff");

        FakeRuntime arrivalRuntime = new FakeRuntime();
        arrivalRuntime.blockPosition = new BlockPos(26, 64, 0);
        HeroReturnToAnchorTask[] arrivalCreated = new HeroReturnToAnchorTask[1];
        HeroStateExecutor arrivalExecutor = newExecutor(arrivalRuntime,
                (center, radius, predicate) -> LiveEntityQueryResult.ok(Optional.empty()),
                (target, anchorDimension, pursuitAnchor, radius) -> new FakePursuit(false, false, false),
                ignored -> arrivalCreated[0] = blockedReturnTask(ignored, new AtomicInteger()));
        arrivalExecutor.start();
        arrivalExecutor.tick();
        PassiveChain arrivalChain = new PassiveChain();
        for (int i = 0; i < HeroReturnToAnchorTask.RETURN_FAILED_WINDOW_LIMIT; i++) {
            arrivalCreated[0].tick(arrivalChain);
        }
        arrivalExecutor.tick();
        require(arrivalExecutor.runtimeDiagnosticsForSelfTest().activity()
                        == HeroGuardView.HeroGuardActivity.RETURN_BACKOFF,
                "blocked return did not establish a production backoff fence");
        arrivalRuntime.blockPosition = new BlockPos(0, 64, 0);
        arrivalExecutor.tick();
        require(arrivalExecutor.runtimeDiagnosticsForSelfTest().activity()
                        == HeroGuardView.HeroGuardActivity.WATCHING
                        && arrivalExecutor.controlledReasonToken().isEmpty(),
                "arrival during backoff did not clear the timer and HERO_RETURN_BLOCKED immediately");
    }

    /**
     * Drives the production executor over the complete 100-tick retry fence. Scans continue at the
     * normal cadence; an inside-hard target may preempt during backoff, while an outside-hard target
     * cannot and the dedicated return task is acquired exactly at tick 100.
     */
    public static void testScanThroughBackoffAndRetryBoundary() {
        driveRetryBoundaryCase(true);
        driveRetryBoundaryCase(false);
    }

    private static void driveRetryBoundaryCase(boolean insideHardRadius) {
        FakeRuntime runtime = new FakeRuntime();
        runtime.blockPosition = new BlockPos(26, 64, 0);
        runtime.position = new Vec3(insideHardRadius ? 6.0D : 25.0D, 64.0D, 0.0D);
        AtomicInteger scans = new AtomicInteger();
        HeroReturnToAnchorTask[] created = new HeroReturnToAnchorTask[1];
        FakePursuit[] pursuit = new FakePursuit[1];
        HeroStateExecutor executor = newExecutor(runtime,
                (center, radius, predicate) -> {
                    scans.incrementAndGet();
                    long targetTick = insideHardRadius ? 3L
                            : HeroReturnToAnchorTask.RETURN_RETRY_BACKOFF_TICKS - 1L;
                    return runtime.gameTick == targetTick
                            ? LiveEntityQueryResult.ok(Optional.of(fakeTarget()))
                            : LiveEntityQueryResult.ok(Optional.empty());
                },
                (target, anchorDimension, pursuitAnchor, radius) -> {
                    pursuit[0] = new FakePursuit(false, false, false);
                    return pursuit[0];
                },
                ignored -> {
                    created[0] = blockedReturnTask(ignored, new AtomicInteger());
                    return created[0];
                },
                () -> runtime.gameTick,
                ignored -> { });
        executor.start();
        require(executor.tick() == created[0], "retry-boundary fixture did not acquire its initial return task");
        PassiveChain chain = new PassiveChain();
        for (int i = 0; i < HeroReturnToAnchorTask.RETURN_FAILED_WINDOW_LIMIT; i++) {
            created[0].tick(chain);
        }
        runtime.gameTick = 0L;
        require(executor.tick() == null
                        && executor.runtimeDiagnosticsForSelfTest().activity()
                        == HeroGuardView.HeroGuardActivity.RETURN_BACKOFF,
                "blocked return did not establish the complete retry fence");
        if (insideHardRadius) {
            runtime.gameTick = 1L;
            require(executor.tick() == null, "inside-hard retry fixture scanned too early");
            runtime.gameTick = 2L;
            require(executor.tick() == null, "inside-hard retry fixture scanned before cadence");
            runtime.gameTick = 3L;
            Task pursuing = executor.tick();
            require(pursuing == pursuit[0].task()
                            && executor.runtimeDiagnosticsForSelfTest().activity()
                            == HeroGuardView.HeroGuardActivity.PURSUING
                            && executor.runtimeDiagnosticsForSelfTest().retainedTarget(),
                    "inside-hard target did not preempt return backoff during its live scan");
            return;
        }
        for (long tick = 1L; tick < HeroReturnToAnchorTask.RETURN_RETRY_BACKOFF_TICKS; tick++) {
            runtime.gameTick = tick;
            require(executor.tick() == null,
                    "return backoff reacquired movement before its exact 100-tick boundary");
        }
        require(scans.get() >= 25,
                "HERO stopped its four-tick live scan cadence during the 100-tick return backoff");
        runtime.gameTick = HeroReturnToAnchorTask.RETURN_RETRY_BACKOFF_TICKS;
        Task retryBoundaryTask = executor.tick();
        require(retryBoundaryTask == created[0]
                        && executor.runtimeDiagnosticsForSelfTest().activity()
                        == HeroGuardView.HeroGuardActivity.RETURNING
                        && !executor.runtimeDiagnosticsForSelfTest().retainedTarget()
                        && !HeroGuardRuntimePolicy.insideHard(
                        new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D), runtime.position),
                "outside-hard target preempted the dedicated return at the retry boundary");
        require(scans.get() >= 26,
                "HERO did not perform the retry-boundary live scan before reacquiring return movement");
    }

    public static void testDimensionMismatchRecoveryAndDiagnostics() {
        HeroGuardTether tether = HeroGuardTether.resolved("minecraft:overworld",
                new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D));
        FakeRuntime runtime = new FakeRuntime();
        runtime.dimension = OTHER_DIMENSION;
        AtomicInteger scans = new AtomicInteger();
        HeroStateExecutor executor = newExecutor(runtime,
                (center, radius, predicate) -> {
                    scans.incrementAndGet();
                    return LiveEntityQueryResult.ok(Optional.empty());
                }, (target, anchorDimension, pursuitAnchor, radius) -> new FakePursuit(false, false, false),
                returnAnchor -> blockedReturnTask(returnAnchor, new AtomicInteger()));
        executor.start();
        executor.tick();
        HeroGuardView mismatch = executor.heroGuardView().orElseThrow();
        require(mismatch.tether().equals(tether)
                        && mismatch.activity() == HeroGuardView.HeroGuardActivity.DIMENSION_MISMATCH,
                "dimension mismatch diagnostics lost persisted tether identity");
        runtime.dimension = OVERWORLD;
        executor.tick();
        require(scans.get() == 1 && executor.controlledReasonToken().isEmpty(),
                "matching dimension did not clear mismatch and trigger an immediate scan");
        require(!HeroGuardStatusProjection.isAllowedReason("raw-log-line"),
                "diagnostic text escaped the bounded HERO reason vocabulary");
    }

    private static HeroStateExecutor newExecutor(HeroStateExecutor.RuntimeAccess runtime,
                                                  HeroStateExecutor.HeroLiveEntityQuery query,
                                                  HeroStateExecutor.PursuitFactory pursuitFactory,
                                                  HeroStateExecutor.ReturnTaskFactory returnFactory) {
        return newExecutor(runtime, query, pursuitFactory, returnFactory, ignored -> { });
    }

    private static HeroStateExecutor newExecutor(HeroStateExecutor.RuntimeAccess runtime,
                                                  HeroStateExecutor.HeroLiveEntityQuery query,
                                                  HeroStateExecutor.PursuitFactory pursuitFactory,
                                                  HeroStateExecutor.ReturnTaskFactory returnFactory,
                                                  java.util.function.Consumer<DefaultStateRuntimeEvent> eventSink) {
        return newExecutor(runtime, query, pursuitFactory, returnFactory, () -> 0L, eventSink);
    }

    private static HeroStateExecutor newExecutor(HeroStateExecutor.RuntimeAccess runtime,
                                                  HeroStateExecutor.HeroLiveEntityQuery query,
                                                  HeroStateExecutor.PursuitFactory pursuitFactory,
                                                  HeroStateExecutor.ReturnTaskFactory returnFactory,
                                                  LongSupplier gameTickSource,
                                                  java.util.function.Consumer<DefaultStateRuntimeEvent> eventSink) {
        HeroGuardTether tether = HeroGuardTether.resolved("minecraft:overworld",
                new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D));
        return new HeroStateExecutor(null, tether, query, gameTickSource, returnFactory, runtime,
                pursuitFactory, eventSink);
    }

    private static Entity fakeTarget() {
        return new ArmorStand(EntityType.ARMOR_STAND, null);
    }

    private static HeroReturnToAnchorTask blockedReturnTask(HeroGuardTether.AnchorPosition anchor,
                                                              AtomicInteger cancels) {
        HeroReturnToAnchorTask.ReturnPathDriver driver = new HeroReturnToAnchorTask.ReturnPathDriver() {
            private boolean active;
            @Override public void setGoalAndPath(HeroAnchorRadiusGoal goal) { this.active = true; }
            @Override public void cancel() { this.active = false; cancels.incrementAndGet(); }
            @Override public boolean active() { return this.active; }
        };
        HeroReturnToAnchorTask.ProgressWindow progress = new HeroReturnToAnchorTask.ProgressWindow() {
            @Override public boolean hasProgress(com.player2.playerengine.PlayerEngineController controller) {
                return false;
            }
            @Override public void reset() { }
        };
        HeroReturnToAnchorTask.ReturnBodyAccess body = new HeroReturnToAnchorTask.ReturnBodyAccess() {
            @Override public boolean available() { return true; }
            @Override public BlockPos blockPosition() { return new BlockPos(26, 64, 0); }
        };
        return new HeroReturnToAnchorTask(anchor, driver, () -> progress, body);
    }

    private static ResourceKey<Level> OVERWORLD;
    private static ResourceKey<Level> OTHER_DIMENSION;

    private static final class FakeRuntime implements HeroStateExecutor.RuntimeAccess {
        private ResourceKey<Level> dimension = OVERWORLD;
        private Vec3 position = new Vec3(0.0D, 64.0D, 0.0D);
        private BlockPos blockPosition = new BlockPos(0, 64, 0);
        private long gameTick;
        private boolean available = true;
        private boolean suppressed;
        @Override public boolean available() { return this.available; }
        @Override public Vec3 position() { return this.position; }
        @Override public BlockPos blockPosition() { return this.blockPosition; }
        @Override public ResourceKey<Level> dimension() { return this.dimension; }
        @Override public void suppressDigging() { this.suppressed = true; }
        @Override public void restoreDigging() { this.suppressed = false; }
        @Override public void forceCancelPath() { }
    }

    private static final class FakePursuit implements HeroStateExecutor.PursuitHandle {
        private final Task task = new PassiveTask();
        private final boolean hardBoundary;
        private final boolean targetUnreachable;
        private final boolean hardValid;
        private boolean finished;
        private FakePursuit(boolean finished, boolean hardBoundary, boolean targetUnreachable) {
            this.finished = finished;
            this.hardBoundary = hardBoundary;
            this.targetUnreachable = targetUnreachable;
            this.hardValid = true;
        }
        @Override public Task task() { return this.task; }
        @Override public boolean isFinished() { return this.finished; }
        @Override public boolean hardBoundary() { return this.hardBoundary; }
        @Override public boolean targetUnreachable() { return this.targetUnreachable; }
        @Override public boolean isHardValid() { return this.hardValid; }
        @Override public void resetProgressWindow() { }
    }

    private static final class PassiveTask extends Task {
        @Override protected void onStart() { }
        @Override protected Task onTick() { return null; }
        @Override protected void onStop(Task interruptTask) { }
        @Override protected boolean isEqual(Task other) { return other == this; }
        @Override protected String toDebugString() { return "HERO self-test"; }
    }

    private static final class PassiveChain extends TaskChain {
        private PassiveChain() { super(new TaskRunner(null)); }
        @Override protected void onStop() { }
        @Override public void onInterrupt(TaskChain other) { }
        @Override protected void onTick() { }
        @Override public float getPriority() { return 0.0F; }
        @Override public boolean isActive() { return true; }
        @Override public String getName() { return "hero-self-test"; }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
