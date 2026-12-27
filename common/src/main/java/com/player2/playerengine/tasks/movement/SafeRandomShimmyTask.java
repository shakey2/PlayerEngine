package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.util.Debug;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.util.helpers.LookHelper;
import com.player2.playerengine.util.time.TimerGame;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.automaton.utils.InputOverrideHandler;

public class SafeRandomShimmyTask extends Task {
   private static final double BRIEF_SECONDS = 3.0;
   private final TimerGame lookTimer;
   /** Null: whoever started it ends it. */
   private TimerGame end = null;

   public SafeRandomShimmyTask(float randomLookInterval) {
      this.lookTimer = new TimerGame(randomLookInterval);
   }

   /** For a task that has something else to try when it doesn't help: beside a closed door it never would. */
   public static SafeRandomShimmyTask brief() {
      SafeRandomShimmyTask task = new SafeRandomShimmyTask();
      task.end = new TimerGame(BRIEF_SECONDS);
      return task;
   }

   /** The time of a brief one is up, and she is still where she was. */
   public static boolean isOver(Task task) {
      return task != null && task.isActive() && task.isFinished();
   }

   public SafeRandomShimmyTask() {
      this(5.0F);
   }

   @Override
   protected void onStart() {
      this.lookTimer.reset();
      if (this.end != null) this.end.reset();
   }

   @Override
   public boolean isFinished() {
      return this.end != null && this.end.elapsed();
   }

   @Override
   protected Task onTick() {
      if (this.lookTimer.elapsed()) {
         Debug.logMessage("Random Orientation");
         this.lookTimer.reset();
         LookHelper.randomOrientation(this.controller);
      }

      IBaritone baritone = this.controller.getBaritone();
      baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
      baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
      ((InputOverrideHandler)baritone.getInputOverrideHandler()).clickOnTheWay(pos -> false);
      return null;
   }

   @Override
   protected void onStop(Task interruptTask) {
      IBaritone baritone = this.controller.getBaritone();
      baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
      baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, false);
      baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, false);
   }

   @Override
   protected boolean isEqual(Task other) {
      return other instanceof SafeRandomShimmyTask;
   }

   @Override
   protected String toDebugString() {
      return "Shimmying";
   }
}
