package com.player2.playerengine.telemetry.collect;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The ordered name boundary of this game run (user telemetry plan 6.5, ZAR-673 T2, orchestrator decision 2026-11-23).
 * One per JVM, never sent. The runtime keeps the names in the open session's spool folder while Diagnostics is Send
 * (owner decision, 2026-12-04), so a crash report can be cleaned of them at the next start.
 *
 * <p>One sequence orders two kinds of step: a <b>name source</b> recorded by a hook that runs <b>before</b> the game
 * handles the name (the integrated server's login and player-list hooks, the client's player-info hook), and a
 * <b>captured line</b> (the appender takes a number when the line is logged). A line can name only a player whose source
 * was recorded before it, so the names recorded so far scrub it completely: its text is <b>covered</b>. Two sticky
 * steps end coverage for every later line, because from then on a name can reach a line without a recorded source:
 * <ul>
 *   <li>{@link #uncoverable()}: a remote server (it can name a player in any message before, or without, a player-info
 *       update, and its names stay in memory after the session) or a name source whose hook is not proven to run;</li>
 *   <li>a name the ledger cannot hold (more than {@value #MAX_NAMES} names, or too short to be scrubbed).</li>
 * </ul>
 * A line that is not covered keeps only its header, exception class and frames ({@link NameGuard#withheld}). Elapsed
 * time never covers anything.
 */
public final class NameLedger {
    public static final int MAX_NAMES = 256;
    private static final NameLedger JVM = new NameLedger();

    private final AtomicLong seq = new AtomicLong();
    private final Set<String> names = ConcurrentHashMap.newKeySet();
    /** Sequence number of the first step after which no line is covered; {@code Long.MAX_VALUE}: none yet. */
    private volatile long uncoveredFrom = Long.MAX_VALUE;
    private volatile boolean serverLoginSeen;
    private volatile boolean playerListSeen;
    /** Told after a new name or the end of coverage; must only enqueue work (it runs on the game's threads). */
    private volatile Runnable changed = () -> { };

    NameLedger() {
    }

    /** The ledger of this game run (the hooks and the runtime share it). */
    public static NameLedger jvm() {
        return JVM;
    }

    /** Sets who is told about a change; null for nobody. */
    public void onChange(Runnable listener) {
        changed = listener == null ? () -> { } : listener;
    }

    /** A name source, recorded before the game handles it. */
    public synchronized void record(Collection<String> seen) {
        boolean lost = false;
        boolean added = false;
        if (seen != null) {
            for (String n : seen) {
                if (n == null || names.contains(n)) {
                    continue;
                }
                if (n.length() < NameGuard.MIN_NAME_LENGTH || names.size() >= MAX_NAMES) {
                    lost = true; // a name that cannot be scrubbed: from here on no text is covered
                } else {
                    names.add(n);
                    added = true;
                }
            }
        }
        long s = seq.incrementAndGet(); // after the names: a line numbered later finds them in the set
        if (lost && s < uncoveredFrom) {
            uncoveredFrom = s;
            added = true;
        }
        if (added) {
            changed.run();
        }
    }

    /** The integrated server's login hook: the server learns a connecting player's name now. */
    public void recordServerLogin(String name) {
        serverLoginSeen = true;
        record(name == null ? List.of() : List.of(name));
    }

    /** The integrated server's player-list hook: a player (also one added without a login) is placed now. */
    public void recordPlayerPlaced(String name) {
        playerListSeen = true;
        record(name == null ? List.of() : List.of(name));
    }

    /** Both integrated-server hooks have run in this game (the host's own login passes them before its join). */
    public boolean serverHooksSeen() {
        return serverLoginSeen && playerListSeen;
    }

    /** From now on names can reach lines without a recorded source: no later line is covered (sticky). */
    public synchronized void uncoverable() {
        long s = seq.incrementAndGet();
        if (s < uncoveredFrom) {
            uncoveredFrom = s;
            changed.run();
        }
    }

    /** The number of a line captured now (the appender, on the logging thread; O(1), never blocks). */
    public long lineSeq() {
        return seq.incrementAndGet();
    }

    /** Whether the names recorded so far cover a line with that number (read after the line was logged). */
    public boolean covers(long lineSeq) {
        return lineSeq < uncoveredFrom;
    }

    /**
     * Whether everything logged until now is covered: true only while no step has ended coverage (both steps are
     * sticky, so this also holds for every earlier moment). Text read from the log file uses it.
     */
    public boolean complete() {
        return uncoveredFrom == Long.MAX_VALUE;
    }

    /** Every name recorded so far (read after the lines it scrubs were logged). */
    public Collection<String> names() {
        return names;
    }

    /** Self-tests: a new game run starts with an empty ledger (the sequence keeps counting). */
    public synchronized void resetForSelfTest() {
        names.clear();
        uncoveredFrom = Long.MAX_VALUE;
        serverLoginSeen = false;
        playerListSeen = false;
    }
}
