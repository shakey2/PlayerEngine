package com.player2.playerengine.tasks.base;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.chains.DefaultStateChain;
import com.player2.playerengine.util.Debug;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class TaskRunner {
   private static final Logger LOGGER = LogManager.getLogger();

   private final ArrayList<TaskChain> chains = new ArrayList<>();
   private final PlayerEngineController mod;
   private final Runnable enableEffects;
   private final Runnable disableEffects;
   private boolean active;
   private TaskChain cachedCurrentTaskChain = null;
   /** Null until the first tick, and while the runner is off. */
   private PrioritySelection lastSelection = null;
   public String statusReport = " (no chain running) ";
   /** Tracks last-logged winning chain name so CHAIN-CHANGE fires only on transitions, not every tick. */
   private String lastLoggedChainName = null;

   public TaskRunner(PlayerEngineController mod) {
      this(mod, () -> {
         mod.getBehaviour().push();
         mod.getBehaviour().setPauseOnLostFocus(false);
      }, () -> mod.getBehaviour().pop());
   }

   /** Package-visible game-effect seam; lifecycle and scheduling stay on the production path. */
   TaskRunner(PlayerEngineController mod, Runnable enableEffects, Runnable disableEffects) {
      this.mod = mod;
      this.enableEffects = java.util.Objects.requireNonNull(enableEffects, "enableEffects");
      this.disableEffects = java.util.Objects.requireNonNull(disableEffects, "disableEffects");
      this.active = false;
   }

   public void tick() {
      if (this.active && PlayerEngineController.inGame()) {
         // An active runner runs its bound default state. A default chain stopped while the runner stayed on
         // (enchanting recovery stops only the current chain) starts again here, before the winner is chosen;
         // otherwise Mob Defense at priority 0 wins, the body stands still and autonomy never calls again.
         for (TaskChain chain : this.chains) {
            if (chain instanceof DefaultStateChain defaultStateChain) {
               defaultStateChain.resumeIfStoppedUnderActiveRunner();
            }
         }
         PrioritySelection selection = selectHighestPriority(this.chains);
         this.lastSelection = selection;
         TaskChain maxChain = selection.chain();
         float maxPriority = selection.priority();

         // DefaultStateChain must observe foreground ownership even when a safety chain was the
         // previous cached winner; otherwise safety -> foreground -> default would reuse a stale HERO anchor.
         for (TaskChain chain : this.chains) {
            if (chain instanceof DefaultStateChain defaultStateChain) {
               defaultStateChain.observeSchedulerWinner(maxChain);
            }
         }

         if (this.cachedCurrentTaskChain != null && maxChain != this.cachedCurrentTaskChain) {
            this.cachedCurrentTaskChain.onInterrupt(maxChain);
         }

         String newChainName = (maxChain != null) ? maxChain.getName() : "(none)";
         if (!newChainName.equals(this.lastLoggedChainName)) {
            String oldChainName = (this.lastLoggedChainName != null) ? this.lastLoggedChainName : "(none)";
            // When no chain is active maxPriority retains NEGATIVE_INFINITY; log "N/A" to avoid
            // confusing beta testers who see newPriority=-Infinity and assume something broke.
            String loggedPriority = (maxChain != null) ? String.valueOf(maxPriority) : "N/A";
            LOGGER.info("[FollowDiag] CHAIN-CHANGE controller={}: {} -> {} (newPriority={})",
                  diagnosticControllerIdentity(this.mod), oldChainName, newChainName, loggedPriority);
            this.lastLoggedChainName = newChainName;
         }

         this.cachedCurrentTaskChain = maxChain;
         if (maxChain != null) {
            this.statusReport = "Chain: " + maxChain.getName() + ", priority: " + maxPriority;
            maxChain.tick();
         } else {
            this.statusReport = " (no chain running) ";
         }
      } else {
         this.statusReport = " (no chain running) ";
      }
   }

   public void addTaskChain(TaskChain chain) {
      this.chains.add(chain);
   }

   public void enable() {
      if (!this.active) {
         this.enableEffects.run();
      }

      this.active = true;
      for (TaskChain chain : this.chains) {
         if (chain instanceof DefaultStateChain defaultStateChain) {
            defaultStateChain.resumeBoundPolicy();
         }
      }
   }

   public void disable() {
      if (this.active) {
         this.disableEffects.run();
      }

      TaskChain current = this.cachedCurrentTaskChain;
      if (current != null) current.stop();
      for (TaskChain chain : this.chains) {
         if (chain != current) chain.stop();
      }

      this.active = false;
      this.lastSelection = null;
      this.cachedCurrentTaskChain = null;
      this.lastLoggedChainName = null;
      Debug.logMessage("Stopped");
   }

   public boolean isActive() {
      return this.active;
   }

   public TaskChain getCurrentTaskChain() {
      return this.cachedCurrentTaskChain;
   }

   /**
    * For a job that waits until a fight, a meal or a change of gear is over: true when the runner is on and its last tick
    * chose no chain that goes before {@code chain}. The chains for these are always active and only lower their priority,
    * and asking them for it a second time in a tick would change their state.
    */
   public boolean leavesBodyTo(TaskChain chain) {
      return this.lastSelection != null && this.lastSelection.priority() <= chain.getPriority();
   }

   public boolean isCurrentChain(TaskChain chain) {
      return chain != null && this.cachedCurrentTaskChain == chain;
   }

   /** Read-only registration snapshot used by scheduler-contract self-tests and diagnostics. */
   public List<TaskChain> getTaskChainsSnapshot() {
      return List.copyOf(this.chains);
   }

   /** Strict-greater selection shared with the deterministic scheduler contract self-test. */
   public static PrioritySelection selectHighestPriority(List<TaskChain> chains) {
      TaskChain maxChain = null;
      float maxPriority = Float.NEGATIVE_INFINITY;
      for (TaskChain chain : chains) {
         if (chain.isActive()) {
            float priority = chain.getPriority();
            if (priority > maxPriority) {
               maxPriority = priority;
               maxChain = chain;
            }
         }
      }
      return new PrioritySelection(maxChain, maxPriority);
   }

   public record PrioritySelection(TaskChain chain, float priority) {}

   public PlayerEngineController getMod() {
      return this.mod;
   }

   /** Disk-log-only controller identity; never enters conversation or model feedback surfaces. */
   public static String diagnosticControllerIdentity(PlayerEngineController controller) {
      if (controller == null) {
         return formatDiagnosticIdentity(null, null);
      }

      String displayName = null;
      UUID entityId = null;
      try {
         if (controller.getAIPersistantData() != null
               && controller.getAIPersistantData().getCharacter() != null) {
            displayName = controller.getAIPersistantData().getCharacter().shortName();
         }
      } catch (RuntimeException ignored) {
         // Diagnostics must never destabilize a scheduler tick.
      }
      try {
         if (controller.getEntity() != null) {
            entityId = controller.getEntity().getUUID();
            if (displayName == null || displayName.isBlank()) {
               displayName = controller.getEntity().getName().getString();
            }
         }
      } catch (RuntimeException ignored) {
         // A controller can be between entity lifecycle states while diagnostics are emitted.
      }
      return formatDiagnosticIdentity(displayName, entityId);
   }

   /** Package-visible pure formatter exercised by {@link TaskRunnerSelfTest}. */
   static String formatDiagnosticIdentity(String displayName, UUID entityId) {
      String name = displayName == null
            ? "" : displayName.strip().replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
      if (name.isBlank()) {
         name = "unknown";
      } else if (name.length() > 32) {
         name = name.substring(0, 32);
      }
      String shortId = entityId == null ? "unknown" : entityId.toString().substring(0, 8);
      return name + " (" + shortId + ")";
   }
}
