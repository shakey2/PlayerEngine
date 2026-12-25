package com.player2.playerengine.agentic;

import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardFeedback;
import com.player2.playerengine.telemetry.record.TaskOutcomeTelemetry;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory per-bot agentic run snapshots (not persisted). */
public final class AgenticRunRegistry {

    private static final ConcurrentHashMap<UUID, AgenticRunState> RUNS = new ConcurrentHashMap<>();

    private AgenticRunRegistry() {}

    public static void register(UUID botUuid, AgenticRunState state) {
        if (botUuid != null && state != null) {
            RUNS.put(botUuid, state);
            // the run belongs to the captured command whose dispatch registers it (plan 3 F2, ZAR-669 S5)
            TaskOutcomeTelemetry.runStarted(botUuid, state);
        }
    }

    public static Optional<AgenticRunState> get(UUID botUuid) {
        return Optional.ofNullable(RUNS.get(botUuid));
    }

    public static Optional<AgenticRunSnapshot> snapshot(UUID botUuid) {
        return get(botUuid).map(AgenticRunState::toSnapshot);
    }

    public static void clear(UUID botUuid) {
        if (botUuid != null) {
            AgenticRunState ended = RUNS.remove(botUuid);
            if (ended != null) {
                // every terminal path clears the run: its typed degradation levels are handed to the telemetry outcome
                // of the command that started this run, exactly once (plan 3 F2, ZAR-669 S5)
                TaskOutcomeTelemetry.runEnded(botUuid, ended, AgenticDegradationSummary.degradationCodes(ended));
            }
        }
    }

    /**
     * Structured per-step degradation level recorded ONLY on warning/partial branches.
     * CLEAN means no degradation occurred (the default). Reading this (never the *Progress
     * strings) is the correct signal for determining whether a run had a clean success.
     */
    public enum DegradationLevel { CLEAN, PARTIAL, SKIPPED }

    public static final class AgenticRunState {
        private final String runId;
        private final String goalSummary;
        private final String planningSource;
        /** The run of the command that began this, for a step that a recovery ticket installs later. Never saved. */
        private final AutonomyRun autonomyRun = AutonomyRun.current();
        private int activeStepIndex = -1;
        private String activeStepKind = "";
        private String state = "planning";
        private String lastMessage = "";
        private String gatherProgress = "";
        private String storageProgress = "";
        private String depositProgress = "";
        private String labelProgress = "";
        private String smeltProgress = "";
        private String smithProgress = "";
        private String mineProgress = "";
        /** How many she had of the drop she goes for, or -1. For the task that goes on after a pause; never saved. */
        private volatile int mineDropBaseline = -1;
        private volatile boolean failureToldToPlayer;
        private String farmProgress = "";
        private String storageTargetSummary = "";
        // Set true once the run reaches a terminal outcome (see terminal(...)). The post-terminal
        // guard (C4) reads this off the run-state object the tasks hold, NOT via an
        // AgenticRunRegistry lookup, because AgenticPlanExecutor.finishOnServer() calls
        // AgenticRunRegistry.clear() on the terminal path — a registry lookup would find nothing.
        // The run-state object survives clear() because tasks keep their own reference to it.
        private volatile boolean terminal = false;

        // Structured degraded signals — separate from the *Progress strings, which are
        // rewritten on every run (including clean success) and MUST NOT be used as a
        // clean-vs-degraded signal. These fields are set ONLY on partial/warning branches.
        private DegradationLevel gatherDegradation = DegradationLevel.CLEAN;
        private String gatherDegradationReason = "";
        private DegradationLevel depositDegradation = DegradationLevel.CLEAN;
        private String depositDegradationReason = "";
        private DegradationLevel labelDegradation = DegradationLevel.CLEAN;
        private String labelDegradationReason = "";
        private DegradationLevel waypointDegradation = DegradationLevel.CLEAN;
        private String waypointDegradationReason = "";
        private DegradationLevel smeltDegradation = DegradationLevel.CLEAN;
        private String smeltDegradationReason = "";
        private final EnumSet<CompanionExperienceRewardFeedback> smeltExperienceDegradations =
                EnumSet.noneOf(CompanionExperienceRewardFeedback.class);
        private DegradationLevel smithDegradation = DegradationLevel.CLEAN;
        private String smithDegradationReason = "";
        private DegradationLevel mineDegradation = DegradationLevel.CLEAN;
        private String mineDegradationReason = "";
        private DegradationLevel farmDegradation = DegradationLevel.CLEAN;
        private String farmDegradationReason = "";

        public AgenticRunState(String runId, String goalSummary, String planningSource) {
            this.runId = runId;
            this.goalSummary = goalSummary;
            this.planningSource = planningSource;
        }

        public AutonomyRun autonomyRun() {
            return autonomyRun;
        }

        public void setActiveStep(int index, String kind) {
            this.activeStepIndex = index;
            this.activeStepKind = kind != null ? kind : "";
            this.state = "running";
        }

        public void setGatherProgress(String progress) {
            this.gatherProgress = progress != null ? progress : "";
        }

        public void setStorageProgress(String progress) {
            this.storageProgress = progress != null ? progress : "";
        }

        public void setDepositProgress(String progress) {
            this.depositProgress = progress != null ? progress : "";
        }

        public void setLabelProgress(String progress) {
            this.labelProgress = progress != null ? progress : "";
        }

        public void setSmeltProgress(String progress) {
            this.smeltProgress = progress != null ? progress : "";
        }

        public void setSmithProgress(String progress) {
            this.smithProgress = progress != null ? progress : "";
        }

        public void setMineProgress(String progress) {
            this.mineProgress = progress != null ? progress : "";
        }

        public void setFarmProgress(String progress) {
            this.farmProgress = progress != null ? progress : "";
        }

        public void setStorageTargetSummary(String summary) {
            this.storageTargetSummary = summary != null ? summary : "";
        }

        // -----------------------------------------------------------------------------------------
        // Structured degraded-signal setters (called ONLY on partial/warning branches, never on
        // clean success or failure paths). Separate from the *Progress fields.
        // -----------------------------------------------------------------------------------------

        public void setGatherDegraded(DegradationLevel level, String reason) {
            this.gatherDegradation = level != null ? level : DegradationLevel.CLEAN;
            this.gatherDegradationReason = reason != null ? reason : "";
        }

        public void setDepositDegraded(DegradationLevel level, String reason) {
            this.depositDegradation = level != null ? level : DegradationLevel.CLEAN;
            this.depositDegradationReason = reason != null ? reason : "";
        }

        public void setLabelDegraded(DegradationLevel level, String reason) {
            this.labelDegradation = level != null ? level : DegradationLevel.CLEAN;
            this.labelDegradationReason = reason != null ? reason : "";
        }

        /**
         * Records a waypoint-registration degradation (SKIPPED or PARTIAL) in the run state.
         * Called by {@code WaypointAutoRegistrar} when auto-registration is skipped or fails.
         * Never called on clean auto-registration success (the milestone player line is sufficient).
         */
        public void setWaypointDegraded(DegradationLevel level, String reason) {
            this.waypointDegradation = level != null ? level : DegradationLevel.CLEAN;
            this.waypointDegradationReason = reason != null ? reason : "";
        }

        /**
         * Records a deferred-smelt degradation in the run state. Called by the agentic
         * {@code smelt_items} step (via {@code SmeltStepFactory}) on any non-clean terminal
         * outcome (partial yield, out-of-fuel, tampered, furnace gone, stalled). Never called on
         * a clean success — that path records only {@link #setSmeltProgress(String)} for the
         * factual clause so {@code AgenticDegradationSummary} can surface the real count to the
         * model (DESIGN.md §3, dual-audience truthfulness).
         */
        public void setSmeltDegraded(DegradationLevel level, String reason) {
            this.smeltDegradation = level != null ? level : DegradationLevel.CLEAN;
            this.smeltDegradationReason = reason != null ? reason : "";
        }

        /** Adds one smelt-experience feedback category; EnumSet order is the declaration order. */
        public void addSmeltExperienceDegradation(CompanionExperienceRewardFeedback feedback) {
            if (feedback != null) {
                smeltExperienceDegradations.add(feedback);
            }
        }

        /**
         * Records a deferred-smith degradation in the run state. Called by the agentic
         * {@code smith_items} step (via {@code SmithStepFactory}) on any non-clean terminal
         * outcome (partial yield, missing inputs, no table, no recipe). Never called on a clean
         * success — that path records only {@link #setSmithProgress(String)} for the factual
         * clause so {@code AgenticDegradationSummary} can surface the real count to the model
         * (DESIGN.md §3, dual-audience truthfulness).
         */
        public void setSmithDegraded(DegradationLevel level, String reason) {
            this.smithDegradation = level != null ? level : DegradationLevel.CLEAN;
            this.smithDegradationReason = reason != null ? reason : "";
        }

        /**
         * Records a mine_block degradation in the run state. Called by the agentic {@code mine_block}
         * step (via {@code MineBlockStepFactory} -> {@code MineBlockTask}) when a block is broken with
         * an insufficient tool and yields no drops (PARTIAL). Never called on a clean success — that
         * path records only {@link #setMineProgress(String)} for the factual clause so
         * {@code AgenticDegradationSummary} can surface the real count to the model (DESIGN.md §3,
         * dual-audience truthfulness). Hard failures (no tool / unknown block / no target) do NOT use a
         * degradation level — they write the reason via {@link #setMineProgress(String)} and the
         * executor surfaces it through {@link #progressForKind(String)}.
         */
        public void setMineDegraded(DegradationLevel level, String reason) {
            this.mineDegradation = level != null ? level : DegradationLevel.CLEAN;
            this.mineDegradationReason = reason != null ? reason : "";
        }

        public void setFarmDegraded(DegradationLevel level, String reason) {
            this.farmDegradation = level != null ? level : DegradationLevel.CLEAN;
            this.farmDegradationReason = reason != null ? reason : "";
        }

        public DegradationLevel getGatherDegradation() { return gatherDegradation; }
        public String getGatherDegradationReason() { return gatherDegradationReason; }
        public DegradationLevel getDepositDegradation() { return depositDegradation; }
        public String getDepositDegradationReason() { return depositDegradationReason; }
        public DegradationLevel getLabelDegradation() { return labelDegradation; }
        public String getLabelDegradationReason() { return labelDegradationReason; }
        public DegradationLevel getWaypointDegradation() { return waypointDegradation; }
        public String getWaypointDegradationReason() { return waypointDegradationReason; }
        public DegradationLevel getSmeltDegradation() { return smeltDegradation; }
        public String getSmeltDegradationReason() { return smeltDegradationReason; }
        public List<CompanionExperienceRewardFeedback> getSmeltExperienceDegradations() {
            return List.copyOf(smeltExperienceDegradations);
        }
        public DegradationLevel getSmithDegradation() { return smithDegradation; }
        public String getSmithDegradationReason() { return smithDegradationReason; }
        public DegradationLevel getMineDegradation() { return mineDegradation; }
        public String getMineDegradationReason() { return mineDegradationReason; }
        public DegradationLevel getFarmDegradation() { return farmDegradation; }
        public String getFarmDegradationReason() { return farmDegradationReason; }

        // Progress/target readers used by AgenticDegradationSummary to emit FACTUAL success notes on
        // a clean run (deposited N, gathered N, chest at x y z). The *Progress strings are rewritten
        // unconditionally — read them ONLY for success facts, never as a clean-vs-degraded signal
        // (the DegradationLevel fields above are the signal). storageTargetSummary is set by
        // ResolveStorageChestTask when a chest is selected.
        public String getDepositProgress() { return depositProgress; }
        public String getGatherProgress() { return gatherProgress; }
        public String getSmeltProgress() { return smeltProgress; }
        public String getSmithProgress() { return smithProgress; }
        public String getMineProgress() { return mineProgress; }
        public int getMineDropBaseline() { return mineDropBaseline; }
        public void setMineDropBaseline(int count) { mineDropBaseline = count; }
        public String getFarmProgress() { return farmProgress; }
        public String getStorageTargetSummary() { return storageTargetSummary; }

        /**
         * Returns the most relevant per-step progress note for the given step kind, used to surface
         * the specific failure reason (e.g. "could_not_obtain_chest_materials") in the terminal
         * outcome message. Falls back to the empty string when nothing was recorded.
         */
        public String progressForKind(String kind) {
            if (kind == null) {
                return "";
            }
            String k = kind.toLowerCase(java.util.Locale.ROOT);
            if (k.contains("gather")) {
                return gatherProgress;
            }
            if (k.contains("deposit")) {
                return depositProgress;
            }
            if (k.contains("label")) {
                return labelProgress;
            }
            if (k.contains("smelt") || k.contains("cook") || k.contains("blast") || k.contains("smoke")) {
                return smeltProgress;
            }
            if (k.contains("smith")) {
                return smithProgress;
            }
            if (k.contains("mine")) {
                return mineProgress;
            }
            if (k.contains("farm")) {
                return farmProgress;
            }
            // resolve_storage_chest and other storage steps report via storageProgress.
            return storageProgress;
        }

        public void terminal(String state, String message) {
            this.state = state;
            this.lastMessage = message != null ? message : "";
            this.activeStepKind = "";
            this.terminal = true;
        }

        /**
         * True once this run has gone terminal. Used by the C4 post-terminal guard so a late step-task
         * progress callback cannot overwrite a failure line. Checked on this run-state object directly
         * (tasks hold a reference) rather than via the registry, which is cleared on the terminal path.
         */
        public boolean isTerminal() {
            return terminal;
        }

        /** The step that failed has told the player why, in its own words; nobody adds a general line. */
        public void setFailureToldToPlayer() {
            this.failureToldToPlayer = true;
        }

        public boolean isFailureToldToPlayer() {
            return failureToldToPlayer;
        }

        public AgenticRunSnapshot toSnapshot() {
            StringBuilder msg = new StringBuilder();
            if (!lastMessage.isBlank()) {
                msg.append(lastMessage);
            }
            if (!gatherProgress.isBlank()) {
                if (msg.length() > 0) {
                    msg.append(" | ");
                }
                msg.append(gatherProgress);
            }
            if (!storageProgress.isBlank()) {
                if (msg.length() > 0) {
                    msg.append(" | ");
                }
                msg.append(storageProgress);
            }
            if (!depositProgress.isBlank()) {
                if (msg.length() > 0) {
                    msg.append(" | ");
                }
                msg.append(depositProgress);
            }
            if (!labelProgress.isBlank()) {
                if (msg.length() > 0) {
                    msg.append(" | ");
                }
                msg.append(labelProgress);
            }
            if (!smeltProgress.isBlank()) {
                if (msg.length() > 0) {
                    msg.append(" | ");
                }
                msg.append(smeltProgress);
            }
            if (!smithProgress.isBlank()) {
                if (msg.length() > 0) {
                    msg.append(" | ");
                }
                msg.append(smithProgress);
            }
            if (!mineProgress.isBlank()) {
                if (msg.length() > 0) {
                    msg.append(" | ");
                }
                msg.append(mineProgress);
            }
            if (!farmProgress.isBlank()) {
                if (msg.length() > 0) {
                    msg.append(" | ");
                }
                msg.append(farmProgress);
            }
            return new AgenticRunSnapshot(
                    runId,
                    goalSummary,
                    activeStepIndex,
                    activeStepKind,
                    state,
                    msg.toString(),
                    planningSource,
                    storageProgress,
                    depositProgress,
                    labelProgress,
                    storageTargetSummary);
        }
    }
}
