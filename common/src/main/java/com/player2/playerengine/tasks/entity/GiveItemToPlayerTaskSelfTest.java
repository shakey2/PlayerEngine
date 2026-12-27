package com.player2.playerengine.tasks.entity;

import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;

/** Deterministic checks for Give's same-root delivery receipt and terminal contract. */
public final class GiveItemToPlayerTaskSelfTest {
   private GiveItemToPlayerTaskSelfTest() {
   }

   public static void main(String[] args) {
      runAll();
      System.out.println("GiveItemToPlayerTaskSelfTest: all checks passed");
   }

   public static void runAll() {
      interfaceOptInIsExplicit();
      partialReceiptSurvivesRepeatedBegin();
      overCreditCannotCreateNegativeOutstanding();
      abandonedResumeIsTerminalAndFirstWriterWins();
   }

   private static void interfaceOptInIsExplicit() {
      require(TransientlyResumableTask.class.isAssignableFrom(GiveItemToPlayerTask.class),
            "give task opts into transient same-root resume");
      require(TrackedTaskOutcomeProvider.class.isAssignableFrom(GiveItemToPlayerTask.class),
            "give task exposes a typed tracked terminal outcome");
   }

   private static void partialReceiptSurvivesRepeatedBegin() {
      GiveItemToPlayerTask.DeliveryLedger ledger =
            new GiveItemToPlayerTask.DeliveryLedger(5, 2);
      ledger.begin();
      require(ledger.confirmDrop(0, 3) == 3, "physical drop confirms three units");
      require(ledger.outstandingAt(0) == 2 && ledger.totalDelivered() == 3,
            "partial receipt records only confirmed units");

      ledger.begin();
      require(ledger.outstandingAt(0) == 2 && ledger.totalDelivered() == 3,
            "resume begin is idempotent and does not restore delivered units");
      require(ledger.confirmDrop(0, 2) == 2 && ledger.confirmDrop(1, 2) == 2,
            "remaining request can be completed exactly");
      require(ledger.isComplete() && ledger.totalDelivered() == ledger.totalRequested(),
            "completion requires every outstanding count to reach zero");
   }

   private static void overCreditCannotCreateNegativeOutstanding() {
      GiveItemToPlayerTask.DeliveryLedger ledger =
            new GiveItemToPlayerTask.DeliveryLedger(2);
      ledger.begin();
      require(ledger.confirmDrop(0, 99) == 2,
            "receipt clamps confirmation to the amount still owed");
      require(ledger.outstandingAt(0) == 0 && ledger.totalDelivered() == 2,
            "over-credit never creates negative outstanding or excess delivery credit");
   }

   private static void abandonedResumeIsTerminalAndFirstWriterWins() {
      GiveItemToPlayerTask task = new GiveItemToPlayerTask("test-player");
      require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
            "running give root accepts a transient checkpoint");
      require(!task.isTerminal(), "checkpoint alone remains non-terminal");
      task.onTransientResumeAbandoned();
      require(task.outcome() == GiveItemToPlayerTask.Outcome.CANCELLED,
            "discarded checkpoint becomes a controlled cancellation");
      task.onTransientResumeAbandoned();
      require(task.outcome() == GiveItemToPlayerTask.Outcome.CANCELLED,
            "repeated abandonment preserves the first terminal outcome");
   }

   private static void require(boolean condition, String message) {
      if (!condition) {
         throw new IllegalStateException(message);
      }
   }
}
