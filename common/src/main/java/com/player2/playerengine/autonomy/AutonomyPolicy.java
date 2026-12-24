package com.player2.playerengine.autonomy;

import java.util.Optional;

/** Which value and which order count for a companion. Unsure means off. */
public final class AutonomyPolicy {
   public static final String INITIAL_FLIP_ID = "initial";

   private AutonomyPolicy() {
   }

   /**
    * Read from top to bottom: a damaged or newer {@code autonomy.json} or a damaged override is off; an own value of
    * the current flip counts; then the saved override; then the world's starting value.
    */
   public static boolean effective(OwnerOverride owner, CompanionAutonomy own, boolean worldStart) {
      if (!usable(owner, own)) {
         return false;
      }
      if (own.enabled() != null && owner.flipId().equals(own.enabledFlipId())) {
         return own.enabled();
      }
      return owner.value() != null ? owner.value() : worldStart;
   }

   /** The order of the current flip. Whether autonomy is on at all is {@link #effective}'s question. */
   public static Optional<AutonomyOrder> activeOrder(OwnerOverride owner, CompanionAutonomy own) {
      if (!usable(owner, own)) {
         return Optional.empty();
      }
      AutonomyOrder order = own.order();
      return order != null && owner.flipId().equals(order.flipId()) ? Optional.of(order) : Optional.empty();
   }

   private static boolean usable(OwnerOverride owner, CompanionAutonomy own) {
      return owner != null && !owner.unreadable() && own != null
            && own.state() != CompanionAutonomy.State.UNREADABLE && own.state() != CompanionAutonomy.State.NEWER;
   }
}
