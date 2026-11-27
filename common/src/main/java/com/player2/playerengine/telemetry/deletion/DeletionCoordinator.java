package com.player2.playerengine.telemetry.deletion;

import com.player2.playerengine.telemetry.TelemetryClientApi;
import com.player2.playerengine.telemetry.TelemetryEndpointResolver;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.consent.TelemetryConsentStore;
import com.player2.playerengine.telemetry.outbox.Outbox;
import com.player2.playerengine.telemetry.upload.Uploader;
import org.jetbrains.annotations.Nullable;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The client side of a deletion (plan 13.2, owner changes 1.1-1.9 and 3.1), run on the telemetry thread for the
 * signed-in account: (1) the note is written first (tmp + force + rename; a failure changes nothing and shows
 * {@code deletion.note_failed}, section 27 Q16), (2) the account's telemetry-only files are wiped
 * ({@link LocalTelemetryWiper}), (3) every category Off with {@code iid}, {@code prior_iids} and {@code opt_in_at}
 * cleared (plus the account-file date for All instances), then the note gets {@code local_done_at}, (4) the request is
 * sent at once, and (5) it is replayed at each start of this instance and each world exit until the receiver answers
 * {@code 202}, with no attempt or age limit. A replay first redoes steps 2-3 when {@code local_done_at} is null.
 * "Received" is shown only after the {@code 202}. No status request is ever made (section 27 Q17).
 */
public final class DeletionCoordinator {
    /** The steps a self-test can stop at to prove crash safety (P15). */
    public enum Step { NOTE_WRITTEN, WIPED, TURNED_OFF, LOCAL_DONE, SENT }

    /** Test seam: called after each step; a self-test throws here to simulate a crash. Production: no-op. */
    public interface StepHook {
        void reached(Step step, DeletionNote note);
    }

    /** What the coordinator needs from the runtime. */
    public interface Hooks {
        /** Disarm the recorder, cancel uploads, discard the account's open session and in-memory queues. */
        void stopCollection(String account);

        /** Re-check consent-dependent runtime state after the account was turned Off. */
        void consentChanged(String account);

        TelemetryEndpointResolver.Endpoint endpoint();

        boolean modTooOld();

        void markModTooOld();

        /** Called after any note change (the UI state is republished). */
        void changed();
    }

    private final Outbox layout;
    private final LocalTelemetryWiper wiper;
    private final TelemetryConsentStore consent;
    private final TelemetryAccountFiles accountFiles;
    private final Uploader uploader;
    private final Clock clock;
    private final Hooks hooks;
    private StepHook stepHook = (step, note) -> { };
    /** Q16: the last press for an account whose note could not be saved (transient; nothing else happened). */
    private final Map<String, TelemetryClientApi.DeletionScope> noteFailed = new HashMap<>();
    private int rejected;

    public DeletionCoordinator(Outbox layout, LocalTelemetryWiper wiper, TelemetryConsentStore consent,
                               TelemetryAccountFiles accountFiles, Uploader uploader, Clock clock, Hooks hooks) {
        this.layout = layout;
        this.wiper = wiper;
        this.consent = consent;
        this.accountFiles = accountFiles;
        this.uploader = uploader;
        this.clock = clock;
        this.hooks = hooks;
    }

    void setStepHook(StepHook hook) {
        this.stepHook = hook;
    }

    /** Self-tests in other packages install the crash seam through this. */
    public static void installStepHookForSelfTest(DeletionCoordinator c, StepHook hook) {
        c.setStepHook(hook);
    }

    public List<DeletionNote> notes() {
        return DeletionNote.loadAll(layout.deletionDir());
    }

    /**
     * True while the account has a note the receiver has not confirmed (its bundles wait, plan 13.2), or a local-only
     * obligation whose local steps are not done yet (R4).
     */
    public boolean hasUnconfirmed(String account) {
        for (DeletionNote n : notes()) {
            if (n.account().equals(account) && (n.localOnly() ? n.localDoneAt() == null : !n.received())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The account-file rule found an All-instances request that covers this instance's opt-in (owner change 1.7,
     * ZAR-656 R4): this instance's unsent telemetry of the account is wiped under the same durable owner as a pressed
     * request. A local-only note is written first (or the unfinished one is reused); then the local steps run (stop,
     * verified wipe, every category Off with the identity cleared, local completion saved) and the note is retired.
     * Any failed step keeps the note with {@code local_done_at} null: the steps are redone at each start and world exit,
     * and turning usage data on again is refused until they are durably done. Returns null when the note itself could
     * not be written (nothing was changed on disk; the caller stops collection in memory only).
     */
    public @Nullable DeletionNote accountFileWipe(String account) {
        DeletionNote note = null;
        for (DeletionNote n : notes()) {
            if (n.localOnly() && n.account().equals(account) && n.localDoneAt() == null) {
                note = n;
                break;
            }
        }
        if (note == null) {
            note = new DeletionNote(TelemetryIds.newUuid4(), DeletionNote.SCOPE_ACCOUNT, account, List.of(),
                    clock.instant(), null, false, 0, null, null, null, true);
            if (!note.write(layout.deletionDir())) {
                return null;
            }
        }
        note = runLocalSteps(note);
        retireIfDone(note);
        hooks.changed();
        return note;
    }

    /** A local-only note whose local steps are durably done has nothing left to own: it is removed (a failed delete
     *  leaves it done; it is never run again and the next replay retires it). */
    private void retireIfDone(DeletionNote note) {
        if (note.localOnly() && note.localDoneAt() != null) {
            layout.deleteNote(DeletionNote.file(layout.deletionDir(), note.requestId()));
        }
    }

    public int rejectedCount() {
        return rejected;
    }

    /** "Request deletion" pressed: steps 1-4. Completes after the first attempt. */
    public TelemetryClientApi.DeletionView request(String account, TelemetryClientApi.DeletionScope scope) {
        String scopeKey = scope == TelemetryClientApi.DeletionScope.ALL_INSTANCES
                ? DeletionNote.SCOPE_ACCOUNT : DeletionNote.SCOPE_INSTANCE;
        DeletionNote note = null;
        for (DeletionNote n : notes()) {
            if (!n.localOnly() && n.account().equals(account) && n.scope().equals(scopeKey) && !n.received()) {
                note = n; // reuse: same request_id, steps 2-5 run again
                break;
            }
        }
        Instant now = clock.instant();
        if (note == null) {
            List<String> iids = new ArrayList<>();
            if (DeletionNote.SCOPE_INSTANCE.equals(scopeKey)) {
                TelemetryConsentStore.Entry e = consent.entry(account);
                if (e.iid != null) {
                    iids.add(e.iid);
                }
                for (String p : e.priorIids) {
                    if (!iids.contains(p) && iids.size() < 9) {
                        iids.add(p);
                    }
                }
            }
            note = new DeletionNote(TelemetryIds.newUuid4(), scopeKey, account, iids, now, null, false, 0, null,
                    null, null);
        } else {
            note = note.withLocalDone(null, note.accountFilePending());
        }
        // (1) the note first; nothing else happens if it cannot be saved (Q16)
        if (!note.write(layout.deletionDir())) {
            noteFailed.put(account, scope);
            hooks.changed();
            return view(account);
        }
        noteFailed.remove(account);
        stepHook.reached(Step.NOTE_WRITTEN, note);
        note = runLocalSteps(note);
        hooks.changed();
        // (4) send at once (allowed in a world: the player's own action)
        if (note.localDoneAt() != null) {
            note = send(note);
        }
        hooks.changed();
        return view(account);
    }

    /**
     * Steps 2-3 for one note; returns the note as it is on disk. The phase advances (local_done_at set) only after
     * every local obligation is durable (ZAR-641 T03/T04): a verified, complete wipe; every category Off with the
     * identity cleared and saved; then the note rewrite itself. Any failed phase leaves local_done_at null on disk, so
     * the next start or world exit redoes steps 2-3 and the request is not sent yet (the tab shows B3), and turning
     * usage data on again stays refused until then.
     */
    private DeletionNote runLocalSteps(DeletionNote note) {
        String account = note.account();
        // (2) wipe this account's telemetry-only files; stop recording and uploads first
        hooks.stopCollection(account);
        LocalTelemetryWiper.WipeResult wiped = wiper.wipe(account);
        stepHook.reached(Step.WIPED, note);
        // (3) every category Off, iid/prior_iids/opt_in_at cleared
        TelemetryConsentStore.Entry e = consent.entry(account);
        e.allOff(clock.instant(), true);
        boolean saved = consent.commit(account, e);
        if (!saved) {
            consent.forceInMemory(account, e); // collection stays stopped; local_done_at stays null, a replay redoes 2-3
        }
        hooks.consentChanged(account);
        boolean pending = false;
        if (DeletionNote.SCOPE_ACCOUNT.equals(note.scope()) && !note.localOnly()) { // a local-only note's date is there already
            pending = accountFiles.writeAllInstancesAt(account, note.requestedAt()).state()
                    != TelemetryAccountFiles.State.OK;
        }
        stepHook.reached(Step.TURNED_OFF, note);
        if (!saved || !wiped.complete()) {
            DeletionNote kept = note.withLocalDone(null, pending);
            kept.write(layout.deletionDir()); // a failed rewrite keeps the earlier note: local_done_at is null either way
            return kept;
        }
        DeletionNote done = note.withLocalDone(clock.instant(), pending);
        if (!done.write(layout.deletionDir())) {
            return note.withLocalDone(null, note.accountFilePending()); // the phase did not become durable
        }
        stepHook.reached(Step.LOCAL_DONE, done);
        return done;
    }

    /** True while a note of the account has unfinished local steps on disk (re-enabling waits for them, T04). */
    public boolean localStepsPending(String account) {
        for (DeletionNote n : notes()) {
            if (n.account().equals(account) && n.localDoneAt() == null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Replay part 1 (runtime start, before anything else): finish steps 2-3 of every note whose {@code local_done_at}
     * is null, retry pending account-file writes, and delete notes already received whose account-file write is done.
     */
    public void finishLocalSteps() {
        for (DeletionNote n : notes()) {
            DeletionNote note = n;
            if (note.localOnly()) {
                if (note.localDoneAt() == null) {
                    note = runLocalSteps(note); // a done local-only note is never run again: newer data is never wiped
                }
                retireIfDone(note);
                continue;
            }
            if (note.localDoneAt() == null) {
                note = runLocalSteps(note);
            } else if (note.accountFilePending()) {
                boolean ok = accountFiles.writeAllInstancesAt(note.account(), note.requestedAt()).state()
                        == TelemetryAccountFiles.State.OK;
                if (ok) {
                    note = note.withAccountFilePending(false);
                    note.write(layout.deletionDir());
                }
            }
            if (note.received() && !note.accountFilePending() && note.localDoneAt() != null) {
                recordReceived(note);
            }
        }
        hooks.changed();
    }

    /**
     * Replay part 2 (start pass and each world exit): send every unconfirmed note that is due. No attempt or age
     * limit; with no receiver address the note waits (B3).
     */
    public void sendDue() {
        Instant now = clock.instant();
        for (DeletionNote n : notes()) {
            if (n.localOnly() || n.received() || n.localDoneAt() == null) {
                continue; // a local-only note is never sent (the other instance sent the request)
            }
            if (n.nextAttemptAt() != null && now.isBefore(n.nextAttemptAt())) {
                continue;
            }
            if ("426".equals(n.lastStatus()) && hooks.modTooOld()) {
                continue;
            }
            send(n);
        }
        hooks.changed();
    }

    private DeletionNote send(DeletionNote note) {
        TelemetryEndpointResolver.Endpoint endpoint = hooks.endpoint();
        if (!endpoint.valid()) {
            return note;
        }
        Uploader.DeletionAnswer a = uploader.sendDeletion(endpoint, note, () -> false);
        DeletionNote next;
        switch (a.outcome()) {
            case RECEIVED -> {
                next = note.withReceived(clock.instant());
                if (!next.write(layout.deletionDir())) {
                    // the receipt is not durable: keep the pending phase; the next replay asks again (idempotent
                    // request_id), and "Received" is never shown from memory alone
                    return note;
                }
                stepHook.reached(Step.SENT, next);
                recordReceived(next);
                return next;
            }
            case NOT_ELIGIBLE -> {
                // an offline UUID: nothing can exist for it; never shown as B1/B2
                layout.deleteNote(DeletionNote.file(layout.deletionDir(), note.requestId()));
                return note;
            }
            case REJECTED -> {
                rejected++;
                next = note.afterAttempt(Integer.toString(a.status()), a.retryAt());
            }
            case DEFERRED -> next = note.afterAttempt(Integer.toString(a.status()), a.retryAt());
            case MOD_TOO_OLD -> {
                hooks.markModTooOld();
                next = note.afterAttempt("426", null);
            }
            default -> next = note.afterAttempt(a.status() < 0 ? "no_answer" : Integer.toString(a.status()), null);
        }
        next.write(layout.deletionDir());
        stepHook.reached(Step.SENT, next);
        return next;
    }

    /** After {@code 202}: record {@code last_deletion}; delete the note once the account-file date is saved too. */
    private void recordReceived(DeletionNote note) {
        TelemetryConsentStore.Entry e = consent.entry(note.account());
        boolean ok = true;
        if (!e.anyOn()) {
            e.lastDeletion = new TelemetryConsentStore.LastDeletion(note.scope(), note.requestedAt(),
                    note.receivedLocalAt() == null ? clock.instant() : note.receivedLocalAt());
            ok = consent.commit(note.account(), e);
        }
        if (ok && !note.accountFilePending()) {
            // retired only now; a failed delete leaves a received note that the next replay retires
            layout.deleteNote(DeletionNote.file(layout.deletionDir(), note.requestId()));
        }
    }

    /** The latest deletion of the account in this instance, for the Telemetry tab (B1/B2/B3/note_failed). */
    public TelemetryClientApi.DeletionView view(String account) {
        DeletionNote latest = null;
        for (DeletionNote n : notes()) {
            if (!n.localOnly() && n.account().equals(account)
                    && (latest == null || !n.requestedAt().isBefore(latest.requestedAt()))) {
                latest = n;
            }
        }
        if (latest != null) {
            TelemetryClientApi.DeletionScope scope = scopeOf(latest.scope());
            return latest.received()
                    ? new TelemetryClientApi.DeletionView(TelemetryClientApi.DeletionState.RECEIVED, scope,
                            latest.requestedAt(), latest.receivedLocalAt(), latest.accountFilePending())
                    : new TelemetryClientApi.DeletionView(TelemetryClientApi.DeletionState.PENDING, scope,
                            latest.requestedAt(), null, latest.accountFilePending());
        }
        TelemetryClientApi.DeletionScope failed = noteFailed.get(account);
        if (failed != null) {
            return new TelemetryClientApi.DeletionView(TelemetryClientApi.DeletionState.NOTE_FAILED, failed, null, null,
                    false);
        }
        TelemetryConsentStore.LastDeletion last = consent.entry(account).lastDeletion;
        if (last != null) {
            return new TelemetryClientApi.DeletionView(TelemetryClientApi.DeletionState.RECEIVED, scopeOf(last.scope()),
                    last.requestedAt(), last.receivedLocalAt(), false);
        }
        return new TelemetryClientApi.DeletionView(TelemetryClientApi.DeletionState.NONE, null, null, null, false);
    }

    private static TelemetryClientApi.DeletionScope scopeOf(String scope) {
        return DeletionNote.SCOPE_ACCOUNT.equals(scope)
                ? TelemetryClientApi.DeletionScope.ALL_INSTANCES : TelemetryClientApi.DeletionScope.THIS_INSTANCE;
    }

    /** Clears the transient note-failed state (e.g. when the tab is reopened after a successful retry). */
    public void clearNoteFailed(@Nullable String account) {
        if (account != null) {
            noteFailed.remove(account);
        }
    }
}
