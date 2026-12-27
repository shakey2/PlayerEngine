package com.player2.playerengine.memory;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.gate.CompanionWorkGate;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * Ownership of a companion's auxiliary memory work (extraction, reflection, embedding, mood events), so an optional
 * feature that holds a companion's work (staging builds only, mod backlog M12) can see it. The memory services admit each unit of work here before they queue it and finish it after its
 * server-thread apply, so a unit is visible while it is queued, running or awaiting its apply.
 *
 * <p>Admission follows the in-flight fence ({@link CompanionWorkGate#allowsInFlightWork(PlayerEngineController)}):
 * while the companion is unreserved or ARMING the work is admitted and tracked, so the arm audit sees it as busy and
 * refuses READY instead of cancelling it; under any later reserved state new work is fenced (refused before it is
 * queued). Unrelated companions are never affected. A ticket holds only the controller reference (never an entity);
 * identities are resolved on the server thread when the probe runs. Thread-safe.
 */
public final class AuxiliaryWork {
    private static final Logger LOGGER = LogManager.getLogger();

    /** The kinds of auxiliary work. */
    public enum Kind {
        EXTRACTION, REFLECTION, EMBEDDING, MOOD_EVENT
    }

    /** Where a unit of work is. */
    public enum Phase {
        QUEUED, RUNNING, AWAITING_APPLY, FINISHED
    }

    /** One tracked unit of work; finished exactly once. */
    public static final class Ticket {
        private final PlayerEngineController companion;
        private final Kind kind;
        private final AtomicBoolean finished = new AtomicBoolean();
        private volatile Phase phase = Phase.QUEUED;
        private volatile boolean handedOff;

        private Ticket(PlayerEngineController companion, Kind kind) {
            this.companion = companion;
            this.kind = kind;
        }

        public Kind kind() {
            return kind;
        }

        public Phase phase() {
            return phase;
        }

        public PlayerEngineController companion() {
            return companion;
        }

        /** Worker: the job body starts. */
        public void running() {
            if (!finished.get()) {
                phase = Phase.RUNNING;
            }
        }

        /**
         * Worker: hand the store mutation to the server thread. The ticket stays open until the apply ran (or was
         * refused); if the handoff itself fails the ticket is finished here.
         */
        public void handOff(Executor serverThread, Runnable apply) {
            if (finished.get()) {
                return;
            }
            phase = Phase.AWAITING_APPLY;
            handedOff = true;
            try {
                serverThread.execute(() -> apply(apply));
            } catch (RuntimeException e) {
                handedOff = false;
                finish();
                throw e;
            }
        }

        /**
         * Server thread: run the apply while the companion still admits in-flight work (unreserved or ARMING), then
         * finish. Under a later reserved state the apply is refused (no memory write); the work was already proven
         * absent at arm, so this is only a defense.
         */
        public void apply(Runnable apply) {
            try {
                if (CompanionWorkGate.allowsInFlightWork(companion)) {
                    apply.run();
                } else {
                    LOGGER.info("Auxiliary {} apply refused: companion held by the work gate", kind);
                }
            } finally {
                finish();
            }
        }

        /** True once the work was handed to the server thread (its apply finishes the ticket). */
        public boolean handedOff() {
            return handedOff;
        }

        public void finish() {
            if (finished.compareAndSet(false, true)) {
                phase = Phase.FINISHED;
                OPEN.remove(this);
            }
        }
    }

    private static final Set<Ticket> OPEN = ConcurrentHashMap.newKeySet();

    private AuxiliaryWork() {
    }

    /**
     * Admit one unit of auxiliary work for a companion before it is queued. Returns null when the work is fenced
     * (the companion is held by the work gate past ARMING): the caller must schedule nothing. The ticket is registered
     * before the fence is read, so a concurrent arm audit either sees it or the work is fenced.
     */
    public static Ticket admit(PlayerEngineController companion, Kind kind) {
        if (companion == null || kind == null) {
            return null;
        }
        Ticket ticket = new Ticket(companion, kind);
        OPEN.add(ticket);
        if (!CompanionWorkGate.allowsInFlightWork(companion)) {
            ticket.finish();
            LOGGER.info("Auxiliary {} not admitted: companion held by the work gate", kind);
            return null;
        }
        return ticket;
    }

    /** True when new auxiliary work for this companion would be fenced (nothing may be scheduled or written). */
    public static boolean fenced(PlayerEngineController companion) {
        return companion != null && !CompanionWorkGate.allowsInFlightWork(companion);
    }

    /** Null-safe {@link Ticket#running()}. */
    public static void running(Ticket ticket) {
        if (ticket != null) {
            ticket.running();
        }
    }

    /** Null-safe handoff: without a ticket the apply is simply executed on the server thread. */
    public static void handOff(Ticket ticket, Executor serverThread, Runnable apply) {
        if (ticket == null) {
            serverThread.execute(apply);
        } else {
            ticket.handOff(serverThread, apply);
        }
    }

    /** Null-safe end of a job body: finishes the ticket unless its apply was handed to the server thread. */
    public static void finishUnlessHandedOff(Ticket ticket) {
        if (ticket != null && !ticket.handedOff()) {
            ticket.finish();
        }
    }

    /** Null-safe {@link Ticket#finish()}. */
    public static void finish(Ticket ticket) {
        if (ticket != null) {
            ticket.finish();
        }
    }

    /** Server thread (arm audit): true while an open unit of work belongs to a companion matching the predicate. */
    public static boolean hasOpenWork(Predicate<PlayerEngineController> belongs) {
        for (Ticket ticket : OPEN) {
            if (belongs.test(ticket.companion())) {
                return true;
            }
        }
        return false;
    }

    /** Open units of work (all companions), oldest first not guaranteed. */
    public static List<Ticket> openWork() {
        return new ArrayList<>(OPEN);
    }

    /** Server stopped: work of the old server can no longer be applied. */
    public static void clear() {
        OPEN.clear();
    }
}
