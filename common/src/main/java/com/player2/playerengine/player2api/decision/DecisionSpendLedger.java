package com.player2.playerengine.player2api.decision;

import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * In-memory, per-billing-key, per-session decision spend ledger. All figures are estimates: a possibly-sent attempt
 * reserves {@code bodyBytes x 0.1 J / 1000} (the per-byte conditional upper estimate, valid only if Player2 never
 * bills more than one input token per UTF-8 byte), and usage reconciles it to {@code input_tokens x 0.1 J / 1000}.
 * An attempt without usage stays unreconciled and visible for the rest of the session; it is never dropped silently.
 * Reconciled and unreconciled amounts are reported separately and never summed.
 *
 * <p>Each attempt is reconciled at most once, whichever evidence arrives first (on-time answer, late direct answer
 * or an authenticated late relay reply through {@link #reconcile}); later evidence is a no-op. The ledger never
 * resumes a turn or touches a prompt. Amounts are micro-joules so sums are exact.
 */
public final class DecisionSpendLedger implements DecisionLateReplySink {
    /** 0.1 J per 1,000 input tokens = 100 micro-joules per token (and per byte under the per-byte estimate). */
    public static final long MICRO_J_PER_UNIT = 100L;
    /** Lookup records kept for unreconciled attempts; evicted ones stay charged in the totals. */
    public static final int MAX_OPEN_RECORDS = 4096;

    private enum Phase { OPEN, COMMITTED }

    private static final class Attempt {
        final String billingKey;
        /** The model id the request asked for; null when the caller did not register one (no mismatch is marked). */
        final @Nullable String requestedModel;
        Phase phase = Phase.OPEN;
        long reservedMicroJ;

        Attempt(String billingKey, @Nullable String requestedModel) {
            this.billingKey = billingKey;
            this.requestedModel = requestedModel;
        }
    }

    private static final class Totals {
        int reconciledAttempts;
        long reconciledMicroJ;
        int unreconciledAttempts;
        long unreconciledReservedMicroJ;
        int confirmedNotSent;
        int modelMismatchAttempts;
        long modelMismatchMicroJ;
    }

    /**
     * Status view. {@code unreconciled*} are possibly-sent attempts with no usage: an unknown charge whose
     * conditional estimate is at most {@code unreconciledReservedMicroJ}.
     */
    public record Snapshot(int reconciledAttempts, long reconciledMicroJ, int unreconciledAttempts,
                           long unreconciledReservedMicroJ, int confirmedNotSent, int modelMismatchAttempts,
                           long modelMismatchMicroJ) {
        public double reconciledJ() {
            return reconciledMicroJ / 1_000_000.0;
        }

        public double unreconciledReservedJ() {
            return unreconciledReservedMicroJ / 1_000_000.0;
        }
    }

    private final LinkedHashMap<String, Attempt> attempts = new LinkedHashMap<>();
    private final Map<String, Totals> totals = new HashMap<>();

    /** Estimate reserved for a possibly-sent body of {@code bodyBytes} bytes, in micro-joules. */
    public static long reservationMicroJ(int bodyBytes) {
        return Math.max(0L, bodyBytes) * MICRO_J_PER_UNIT;
    }

    public static long usageMicroJ(int inputTokens) {
        return Math.max(0L, inputTokens) * MICRO_J_PER_UNIT;
    }

    /** Register an attempt before its send starts; nothing is charged until {@link #committed}. */
    public void open(String attemptId, String billingKey) {
        open(attemptId, billingKey, null);
    }

    /**
     * As {@link #open(String, String)}, with the requested model id so usage evidence echoing another model is
     * marked as a model mismatch ({@link #reconcile}), whichever evidence settles the attempt first.
     */
    public synchronized void open(String attemptId, String billingKey, @Nullable String requestedModel) {
        if (attemptId == null || billingKey == null || attempts.containsKey(attemptId)) return;
        attempts.put(attemptId, new Attempt(billingKey, requestedModel));
        // Evict the oldest committed record only: it stays charged in the totals, and a late reply for it then
        // stays unknown. Open records are at most one per key (one lease) and are never evicted.
        Iterator<Attempt> it = attempts.values().iterator();
        while (attempts.size() > MAX_OPEN_RECORDS && it.hasNext()) {
            if (it.next().phase == Phase.COMMITTED) {
                it.remove();
            }
        }
    }

    /** The send fence committed: reserve the per-byte conditional estimate as unreconciled. */
    public synchronized boolean committed(String attemptId, int bodyBytes) {
        Attempt a = attempts.get(attemptId);
        if (a == null || a.phase != Phase.OPEN) return false;
        a.phase = Phase.COMMITTED;
        a.reservedMicroJ = reservationMicroJ(bodyBytes);
        Totals t = totals(a.billingKey);
        t.unreconciledAttempts++;
        t.unreconciledReservedMicroJ += a.reservedMicroJ;
        return true;
    }

    /** A fence check failed before commit: nothing was sent, nothing is charged. Ignored once committed. */
    public synchronized boolean notSent(String attemptId) {
        Attempt a = attempts.get(attemptId);
        if (a == null || a.phase != Phase.OPEN) return false;
        attempts.remove(attemptId);
        return true;
    }

    /** Usage parsed from a 200 (valid, invalid or model mismatch), on time or late. Exactly once per attempt. */
    public boolean reconcileUsage(String attemptId, int inputTokens) {
        return reconcileUsage(attemptId, inputTokens, false);
    }

    public synchronized boolean reconcileUsage(String attemptId, int inputTokens, boolean modelMismatch) {
        Attempt a = settle(attemptId);
        if (a == null) return false;
        addUsage(a, inputTokens, modelMismatch);
        return true;
    }

    private void addUsage(Attempt a, int inputTokens, boolean modelMismatch) {
        Totals t = totals(a.billingKey);
        long micro = usageMicroJ(inputTokens);
        t.reconciledAttempts++;
        t.reconciledMicroJ += micro;
        if (modelMismatch) {
            t.modelMismatchAttempts++;
            t.modelMismatchMicroJ += micro;
        }
    }

    /** The relay client confirmed it never sent: reconciled at 0 J; the decision window slot stays counted. */
    public synchronized boolean reconcileConfirmedNotSent(String attemptId) {
        Attempt a = settle(attemptId);
        if (a == null) return false;
        totals(a.billingKey).confirmedNotSent++;
        return true;
    }

    /**
     * Reply evidence: an authenticated relay reply (on time or late) or the validator's evidence of the original
     * reply bytes. Usage settles once; it is a model mismatch when the echoed model string differs from the model
     * registered at {@link #open(String, String, String)}. Evidence without usage or a code leaves the attempt unknown.
     */
    @Override
    public synchronized void reconcile(String attemptId, LateRelayReply reply) {
        if (attemptId == null || reply == null) return;
        if (reply.inputTokens() != null) {
            Attempt a = settle(attemptId);
            if (a != null) {
                addUsage(a, reply.inputTokens(), a.requestedModel != null && reply.echoedModel() != null
                        && !a.requestedModel.equals(reply.echoedModel()));
            }
        } else if (reply.notSentCode() != null) {
            reconcileConfirmedNotSent(attemptId);
        }
    }

    private @Nullable Attempt settle(String attemptId) {
        if (attemptId == null) return null;
        Attempt a = attempts.remove(attemptId);
        if (a == null) return null;
        if (a.phase == Phase.COMMITTED) {
            Totals t = totals(a.billingKey);
            t.unreconciledAttempts--;
            t.unreconciledReservedMicroJ -= a.reservedMicroJ;
        }
        return a;
    }

    /** True while the attempt is registered and not yet reconciled or dropped as not sent. */
    public synchronized boolean isPending(String attemptId) {
        return attempts.containsKey(attemptId);
    }

    public synchronized Snapshot snapshot(String billingKey) {
        Totals t = totals.get(billingKey);
        if (t == null) return new Snapshot(0, 0L, 0, 0L, 0, 0, 0L);
        return new Snapshot(t.reconciledAttempts, t.reconciledMicroJ, t.unreconciledAttempts,
                t.unreconciledReservedMicroJ, t.confirmedNotSent, t.modelMismatchAttempts, t.modelMismatchMicroJ);
    }

    /** Server stop: the session's ledger ends with it. */
    public synchronized void clearSession() {
        attempts.clear();
        totals.clear();
    }

    private Totals totals(String billingKey) {
        return totals.computeIfAbsent(billingKey, k -> new Totals());
    }
}
