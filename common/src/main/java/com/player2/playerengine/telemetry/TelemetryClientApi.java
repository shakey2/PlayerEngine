package com.player2.playerengine.telemetry;

import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryConsentStore;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * The only telemetry API Player2NPC calls (plan section 19 WS1, frozen; {@link #API_VERSION} 3). Client-only. Every
 * method is safe to call from the client thread and never blocks: reads return the last in-memory snapshot, writes
 * return a future completed on the telemetry thread (the UI hops back with {@code Minecraft.getInstance().execute}).
 * No method returns or accepts a {@code player_id}, an {@code ikey}, an {@code iid}, a token, a log line or a file's
 * contents.
 *
 * <p>Until the runtime exists on this client (dedicated servers, or before client init), every read returns a safe
 * default: nothing available, every category Off. Otherwise every call delegates to {@link TelemetryRuntime}.
 *
 * <p>The method name {@link #isAvailableV3()} is the real version handshake: {@link #API_VERSION} is a compile-time
 * constant that callers inline and never compare. A Player2NPC built against another API version fails to link on
 * that call (a {@code LinkageError} its UI catches) instead of reaching a removed enum constant later.
 */
public final class TelemetryClientApi {
    public static final int API_VERSION = 3;

    private TelemetryClientApi() {
    }

    /** Runtime present on this client (false on servers). The name carries the API version (handshake). */
    public static boolean isAvailableV3() {
        return TelemetryRuntime.current() != null;
    }

    /** The signed-in account. */
    public static AccountView account() {
        TelemetryRuntime r = TelemetryRuntime.current();
        TelemetryRuntime.AccountInfo a = r == null ? null : r.account();
        if (a == null) {
            return new AccountView(false, false, false, "", "");
        }
        String n = a.normalized();
        return new AccountView(true, a.eligible(), a.offline() || !TelemetryIds.isEligible(n),
                n == null ? "" : n, a.name());
    }

    /** Current {@code consent_version} (plan section 4.5). */
    public static int disclosureVersion() {
        return TelemetryConsentStore.CONSENT_VERSION;
    }

    /** This instance's choices for the signed-in account. */
    public static Map<TelemetryCategory, TelemetryMode> choices() {
        TelemetryRuntime r = TelemetryRuntime.current();
        String n = signedIn(r);
        if (n != null) {
            return r.consent().choices(n);
        }
        Map<TelemetryCategory, TelemetryMode> off = new EnumMap<>(TelemetryCategory.class);
        for (TelemetryCategory c : TelemetryCategory.values()) {
            off.put(c, TelemetryMode.OFF);
        }
        return off;
    }

    /** Categories that need a new choice after a {@code consent_version} bump. */
    public static Set<TelemetryCategory> categoriesNeedingNewChoice() {
        TelemetryRuntime r = TelemetryRuntime.current();
        String n = signedIn(r);
        return n == null ? Set.of() : r.consent().needingNewChoice(n);
    }

    public static CompletableFuture<SaveResult> setChoice(TelemetryCategory category, TelemetryMode mode,
                                                          int shownDisclosureVersion) {
        TelemetryRuntime r = TelemetryRuntime.current();
        return r == null ? CompletableFuture.completedFuture(SaveResult.NOT_ELIGIBLE)
                : r.setChoice(category, mode, shownDisclosureVersion);
    }

    /** A valid receiver address exists (plan section 16.1). */
    public static boolean sendAvailable() {
        TelemetryRuntime r = TelemetryRuntime.current();
        return r != null && r.endpoint().valid();
    }

    public static StatusView status() {
        TelemetryRuntime r = TelemetryRuntime.current();
        return r == null ? new StatusView(0, null, 0, 0, null, false, false, false, false) : r.statusView();
    }

    /** Text D / E / C inputs (plan section 5.2). */
    public static AccountFileView accountFile() {
        TelemetryRuntime r = TelemetryRuntime.current();
        if (r == null) {
            return new AccountFileView(AccountFileState.ABSENT, Path.of(""), null, false);
        }
        r.refreshAccountFile(); // re-read in the background; listeners hear when it changes
        return r.accountFileView();
    }

    /** Outbox, sent and pending deletion notes of the signed-in account. */
    public static List<DataItemView> listCollectedData() {
        TelemetryRuntime r = TelemetryRuntime.current();
        return r == null ? List.of() : r.dataView();
    }

    public static CompletableFuture<ExportResult> exportReadableCopy() {
        TelemetryRuntime r = TelemetryRuntime.current();
        return r == null ? CompletableFuture.completedFuture(new ExportResult(false, null, false))
                : r.exportReadableCopy();
    }

    /** For "Open folder". */
    public static Path dataFolder() {
        TelemetryRuntime r = TelemetryRuntime.current();
        return r == null ? Path.of("") : r.layout().root();
    }

    /** Plan section 13.2; completes after the first attempt. */
    public static CompletableFuture<DeletionView> requestDeletion(DeletionScope scope) {
        TelemetryRuntime r = TelemetryRuntime.current();
        return r == null
                ? CompletableFuture.completedFuture(new DeletionView(DeletionState.NOTE_FAILED, scope, null, null, false))
                : r.requestDeletion(scope);
    }

    /** Latest deletion of the signed-in account in this instance. */
    public static DeletionView deletionState() {
        TelemetryRuntime r = TelemetryRuntime.current();
        return r == null ? new DeletionView(DeletionState.NONE, null, null, null, false) : r.deletionView();
    }

    /** Called on the client thread after any change. */
    public static void addChangeListener(Runnable listener) {
        TelemetryRuntime r = TelemetryRuntime.current();
        if (r != null && listener != null) {
            r.addListener(listener);
        }
    }

    public static void removeChangeListener(Runnable listener) {
        TelemetryRuntime r = TelemetryRuntime.current();
        if (r != null) {
            r.removeListener(listener);
        }
    }

    private static @Nullable String signedIn(@Nullable TelemetryRuntime r) {
        TelemetryRuntime.AccountInfo a = r == null ? null : r.account();
        return a == null ? null : a.normalized();
    }

    /** accountUuid: the player's own Minecraft UUID, lower-case with hyphens, for text E and its Copy button;
     *  accountName: User.getName(), for &lt;name&gt; in texts A, B1, B2, C (shown locally only, never sent). */
    public record AccountView(boolean signedIn, boolean eligible, boolean offlineAccount,
                              String accountUuid, String accountName) {}

    public enum SaveResult { OK, WRITE_FAILED, STALE_DISCLOSURE, NOT_ELIGIBLE,
                             ACCOUNT_FILE_READ_FAILED, ACCOUNT_FILE_SAVE_FAILED }

    public enum AccountFileState { OK, ABSENT, READ_FAILED, SAVE_FAILED }

    /** folder: the account file's folder (&lt;folder&gt; in texts D and E); allInstancesAt: the file's date, if any;
     *  showReenableNotice: true when text C must precede turning usage data on (plan section 14.2). */
    public record AccountFileView(AccountFileState state, Path folder, @Nullable Instant allInstancesAt,
                                  boolean showReenableNotice) {}

    public record StatusView(int waiting, @Nullable Instant lastSent, int dropped, int rejected,
                             @Nullable String lastRejectCode, boolean receiverInvalid, boolean modTooOld,
                             boolean logCaptureUnavailable, boolean consentWriteFailed) {}

    public enum ItemKind { SESSION, RECOVERED, CRASH, DELETION }

    public enum ItemState { WAITING, SENT }

    public record DataItemView(Instant createdAt, ItemKind kind, long bytes, Set<TelemetryCategory> categories,
                               ItemState state) {}

    public record ExportResult(boolean ok, @Nullable Path folder, boolean truncated) {}

    public enum DeletionScope { THIS_INSTANCE, ALL_INSTANCES }

    /** NONE: no deletion to show; NOTE_FAILED: step 1 failed, nothing changed (deletion.note_failed);
     *  PENDING: saved, not yet received (text B3); RECEIVED: the receiver answered 202 (text B1 or B2 by scope). */
    public enum DeletionState { NONE, NOTE_FAILED, PENDING, RECEIVED }

    public record DeletionView(DeletionState state, @Nullable DeletionScope scope, @Nullable Instant requestedAt,
                               @Nullable Instant receivedAt, boolean accountFileSaveFailed) {}
}
