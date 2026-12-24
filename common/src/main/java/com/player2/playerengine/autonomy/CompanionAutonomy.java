package com.player2.playerengine.autonomy;

/** A companion's own autonomy values as read from its {@code autonomy.json}. */
public record CompanionAutonomy(Boolean enabled, String enabledFlipId, AutonomyOrder order, State state) {
   public enum State { MISSING, CURRENT, UNREADABLE, NEWER }
}
