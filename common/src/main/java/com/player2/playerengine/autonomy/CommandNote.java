package com.player2.playerengine.autonomy;

import java.util.UUID;

/** One command for ActionLog: bounded text, requester or null, ticks it ran, result, bounded note. */
public record CommandNote(String command, UUID requester, long ranTicks, Result result, String note) {
   /** UNMET: no command; what she wanted could not be done with any command (round 5). */
   public enum Result { RUNNING, DONE, FAILED, REFUSED, CANCELLED, REPLACED, NO_REPORT, UNMET }
}
