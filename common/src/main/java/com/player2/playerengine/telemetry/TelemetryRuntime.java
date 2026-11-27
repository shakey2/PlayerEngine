package com.player2.playerengine.telemetry;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.bundle.BundleWriter;
import com.player2.playerengine.telemetry.bundle.Envelope;
import com.player2.playerengine.telemetry.bundle.EventBuilder;
import com.player2.playerengine.telemetry.collect.DiagnosticsCollector;
import com.player2.playerengine.telemetry.collect.CrashFinding;
import com.player2.playerengine.telemetry.collect.DiagnosticsMembers;
import com.player2.playerengine.telemetry.collect.LogCaptureState;
import com.player2.playerengine.telemetry.collect.NameGuard;
import com.player2.playerengine.telemetry.collect.NameLedger;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryConsentStore;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.deletion.DeletionCoordinator;
import com.player2.playerengine.telemetry.deletion.DeletionNote;
import com.player2.playerengine.telemetry.deletion.LocalTelemetryWiper;
import com.player2.playerengine.telemetry.outbox.Outbox;
import com.player2.playerengine.telemetry.outbox.OutboxItem;
import com.player2.playerengine.telemetry.record.CandidateEvent;
import com.player2.playerengine.telemetry.record.SessionAggregator;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.record.TelemetrySessionSink;
import com.player2.playerengine.telemetry.upload.Uploader;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * The client telemetry runtime (plan 6.1, 8.2, 13.2, 18; WS1 and WS4). One daemon thread {@code playerengine-telemetry}
 * (MIN_PRIORITY, single-thread, owned here, created only on demand) does every write, finalisation and upload.
 * With every category Off and no deletion note, {@link #start()} only reads the settings file: no thread, no appender,
 * no file, no request (P3). Game threads only flip flags and enqueue; save-and-quit never waits on telemetry.
 *
 * <p>Pass order (plan 8.2): replay deletion notes, read the account file and apply the All-instances rule, then send
 * bundles, never one of an account with an unconfirmed note. Passes run at next start (after {@link Env#startPassDelay()})
 * while no world is open, and after each save-and-quit; never during play.
 *
 * <p>State contract (ZAR-641 consolidated revision):
 * <ul>
 *   <li><b>Authority.</b> The committed per-category consent generation ({@link TelemetryConsentStore.Entry}) is the
 *       only collection authority. Each record, spool partition and diagnostics segment carries the mode and
 *       generation it was captured under; Send data stays sendable only while its category keeps that generation,
 *       Local data only while no Off happened since. Nothing captured as Local ever becomes Send.</li>
 *   <li><b>Session.</b> none &rarr; spool + durable {@code open_session} marker &rarr; armed &rarr; quiesced &rarr;
 *       committed destinations (outbox bundle, local artifact, pending local diagnostics segments) &rarr; marker and
 *       spool removed. A failed commit keeps the marker, the spool and an in-memory pending close; the next join
 *       retries it first and opens no new session while it still fails. Recovery rebuilds both partitions.</li>
 *   <li><b>Upload.</b> A bundle's handled-error fingerprints stay pending until stored:true; an item uploads only
 *       under its account's current or prior iid (a deleted generation never uploads).</li>
 * </ul>
 *
 * <p>Minecraft-free: the client glue in {@code PlayerEngineClient} supplies an {@link Env}; self-tests supply their own.
 */
public final class TelemetryRuntime {
    public static final Duration DRAIN_INTERVAL = Duration.ofSeconds(2);
    public static final Duration ALIVE_INTERVAL = Duration.ofMinutes(5);
    /** Delay tolerated for the alive mark of a busy run (crash window, R1). */
    static final Duration CRASH_WINDOW_SLACK = Duration.ofMinutes(2);
    static final Duration RUN_END_SLACK = Duration.ofSeconds(5);
    public static final int QUEUE_CAP = 2048;
    public static final long SPOOL_RECORDS_CAP = 1L << 20;
    public static final int LOCAL_SESSION_CAP = 2 * 1024 * 1024;
    /** Other players' names known to the scrubber (bounded; never written to disk). */
    public static final int MAX_PLAYER_NAMES = 256;
    static final String DIAG_SEGMENT_PREFIX = "diag-";
    static final String DIAG_GRANT_FILE = "diag.json";

    /** The signed-in account (read on the client thread at session open; never from an entity). */
    public record AccountInfo(UUID uuid, String name, boolean offline) {
        public @Nullable String normalized() {
            return TelemetryIds.normalize(uuid);
        }

        public boolean eligible() {
            return !offline && TelemetryIds.isEligible(normalized());
        }
    }

    /** Session-open language facts (L1 state and the L3 probe), run on the telemetry thread (ZAR-643, T12, T14). */
    @FunctionalInterface
    public interface LanguageProbe {
        List<TelemetryRecord> probe();

        /**
         * The host's current retrieval preference, read on the telemetry thread (ZAR-656 R8); null when the host is
         * elsewhere. A change re-runs {@link #probe()} while Language records, so L1 follows a preference change made
         * without any command.
         */
        default @Nullable Object retrievalPreference() {
            return null;
        }
    }

    /** How often a session checks the host's retrieval preference for a change (R8). */
    static final Duration LANGUAGE_CHECK_INTERVAL = Duration.ofSeconds(10);

    /** What the runtime needs from its host (the client glue, or a self-test). */
    public interface Env {
        Path gameDir();

        @Nullable AccountInfo account();

        /** Runs listener callbacks on the client thread. */
        Executor clientExecutor();

        Envelope.Versions versions();

        TelemetryAccountFiles accountFiles();

        Clock clock();

        Uploader.Transport transport();

        /**
         * May return null when log capture is unavailable on this loader. The game uses this default, so no class
         * outside {@code telemetry/} touches {@code telemetry.collect} (check-log-egress.ps1 Rule D, plan 6.6).
         */
        default @Nullable DiagnosticsCollector diagnostics(Path gameDir, Path spoolRoot) {
            return DiagnosticsCollector.create(gameDir, spoolRoot);
        }

        /** 30 s in the game (plan 8.2); negative = no automatic start pass (self-tests call {@link #runStartPass()}). */
        Duration startPassDelay();

        /** False in self-tests: no periodic drain/alive tasks are scheduled; tests call {@link #flushNow()}. */
        boolean schedulePeriodic();

        /**
         * Whether the Telemetry tab exists (Player2NPC loaded). Without it every category is treated as Off (nothing
         * recorded, bundled or uploaded) but a pending deletion note is still replayed (plan 5.2).
         */
        boolean uiPresent();

        /**
         * This game run's tag ({@link TelemetryRunTag}, ZAR-673 T1): what its log line and its crash reports carry.
         * Self-tests give each simulated run its own.
         */
        default @Nullable String runTag() {
            return TelemetryRunTag.current();
        }
    }

    private static volatile @Nullable TelemetryRuntime current;

    private final Env env;
    private final Clock clock;
    private final Path peRoot;
    private final Outbox layout;
    private final LocalTelemetryWiper wiper;
    private final TelemetryConsentStore consent;
    private final TelemetryAccountFiles accountFiles;
    private final Uploader uploader;
    private final DeletionCoordinator deletion;
    private final @Nullable AccountInfo account;
    private volatile TelemetryEndpointResolver.Endpoint endpoint;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, AtomicBoolean> uploadCancel = new ConcurrentHashMap<>();
    private final AtomicBoolean inWorld = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final Instant runtimeStartedAt;
    /** This run's tag (ZAR-673 T1), recorded with every alive mark; null: nothing of this run is ever authorized. */
    private final @Nullable String runTag;
    /**
     * The ordered name boundary every capture of this run writes under (ZAR-673 T2): this game's {@link NameLedger},
     * fed by hooks that record a name before the game handles it. No timer makes a name known.
     */
    private final DiagnosticsCollector.NameBoundary nameBoundary = DiagnosticsCollector.NameBoundary.of(NameLedger.jvm());

    private volatile @Nullable ScheduledThreadPoolExecutor executor;
    private volatile @Nullable DiagnosticsCollector diagnostics;
    private volatile boolean diagnosticsResolved;
    private volatile LogCaptureState logCapture;
    private @Nullable SessionState session;
    /** A closed session whose destinations are not all committed yet (telemetry thread only, T09). */
    private @Nullable PendingClose pending;
    private volatile @Nullable JoinInfo lastJoin;
    private volatile @Nullable LanguageProbe lastLanguageProbe;
    private @Nullable ScheduledFuture<?> aliveTask;
    private volatile boolean modTooOld;
    /**
     * The committed Diagnostics grant this run started under (ZAR-656 R1). The first attach may read this run's log
     * from its start (6.2) only while the session's Diagnostics grant is still exactly this one: every byte of that
     * prefix was then written under the same mode and generation. Any change before the attach (Local to Send, Off
     * and back) gives a new generation, and the prefix is not read.
     */
    private final @Nullable Grant diagStartGrant;
    private boolean preAttachUsed;
    /**
     * The crash authority an earlier run recorded could neither be bounded nor voided on disk at this start (ZAR-669
     * S1, extra safety): this run never uses it; a later start still uses only data carrying that run's tag (T1).
     */
    private volatile boolean priorAuthorityVoided;

    // UI snapshots (published on the telemetry thread, read on the client thread)
    private volatile TelemetryClientApi.StatusView statusView =
            new TelemetryClientApi.StatusView(0, null, 0, 0, null, false, false, false, false);
    private volatile List<TelemetryClientApi.DataItemView> dataView = List.of();
    private volatile TelemetryClientApi.DeletionView deletionView =
            new TelemetryClientApi.DeletionView(TelemetryClientApi.DeletionState.NONE, null, null, null, false);
    private volatile TelemetryAccountFiles.Result accountFileState =
            new TelemetryAccountFiles.Result(TelemetryAccountFiles.State.ABSENT, null);
    private volatile boolean accountFileSaveFailed;
    private volatile long lastAccountFileRefreshMs = Long.MIN_VALUE / 2;

    public TelemetryRuntime(Env env) {
        this.env = env;
        this.clock = env.clock();
        this.runtimeStartedAt = clock.instant();
        String tag = env.runTag();
        this.runTag = tag != null && tag.matches("[0-9a-f]{32}") ? tag : null;
        this.peRoot = env.gameDir().resolve("playerengine");
        this.layout = new Outbox(peRoot.resolve("data").resolve("telemetry"));
        this.wiper = new LocalTelemetryWiper(layout);
        this.consent = TelemetryConsentStore.load(peRoot, TelemetryIds.instanceCheck(env.gameDir()));
        this.accountFiles = env.accountFiles();
        this.endpoint = TelemetryEndpointResolver.resolve(peRoot);
        this.uploader = new Uploader(env.transport(), Envelope.semver(env.versions().pe()), clock);
        this.account = env.account();
        String n = account == null ? null : account.normalized();
        this.diagStartGrant = n == null ? null : grant(consent.entry(n), TelemetryCategory.DIAGNOSTICS);
        this.deletion = new DeletionCoordinator(layout, wiper, consent, accountFiles, uploader, clock, new Hooks());
    }

    // ---- static holder for TelemetryClientApi -------------------------------------------------------------------

    /**
     * Creates and starts the client runtime on the calling thread, then publishes it and reconciles the client's world
     * state exactly once (ZAR-656 R7): a join reported while the runtime was still being built is applied now (the
     * session opens and the send gate is closed before any pass can run), a join followed by a quit leaves it out of a
     * world. Every hook after the publication is forwarded directly; publication and forwarding share one lock, so no
     * event is lost or applied twice.
     */
    public static TelemetryRuntime startClient(Env env) {
        TelemetryRuntime r = new TelemetryRuntime(env);
        ClientWorld before;
        synchronized (LIFECYCLE) {
            before = clientWorld;
        }
        r.inWorld.set(before.inWorld()); // the send gate holds before the start can schedule a pass
        r.start();
        synchronized (LIFECYCLE) {
            current = r;
            ClientWorld now = clientWorld;
            if (now.inWorld()) {
                r.onJoin(now.serverKind(), now.gameLang(), now.probe(), List.of());
            } else {
                r.inWorld.set(false);
            }
        }
        return r;
    }

    // ---- client world hooks (client thread), kept across the asynchronous start (ZAR-656 R7) ---------------------

    /** What the client's world hooks last reported; kept while no runtime is published. Memory only. */
    private record ClientWorld(boolean inWorld, String serverKind, @Nullable String gameLang,
                               @Nullable LanguageProbe probe) {
    }

    private static final Object LIFECYCLE = new Object();
    private static ClientWorld clientWorld = new ClientWorld(false, "none", null, null);

    /**
     * {@code CLIENT_PLAYER_JOIN}: recorded, and forwarded to the published runtime if there is one. Only flags and
     * in-memory facts are touched here (no file is read on the client thread). The join settles the name boundary
     * first ({@link #joinBoundary}), before any capture of the session can exist.
     */
    public static void clientJoined(String serverKind, @Nullable String gameLang, @Nullable LanguageProbe probe,
                                    Collection<String> playersSeen) {
        joinBoundary(serverKind, playersSeen);
        synchronized (LIFECYCLE) {
            clientWorld = new ClientWorld(true, serverKind, gameLang, probe);
            TelemetryRuntime r = current;
            if (r != null) {
                r.onJoin(serverKind, gameLang, probe, List.of());
            }
        }
    }

    /** {@code CLIENT_PLAYER_QUIT}: recorded, and forwarded to the published runtime if there is one. */
    public static void clientQuit(String endedBy) {
        synchronized (LIFECYCLE) {
            clientWorld = new ClientWorld(false, "none", null, null);
            TelemetryRuntime r = current;
            if (r != null) {
                r.onQuit(endedBy);
            }
        }
    }

    /**
     * The client's player-info hook ({@code ClientPlayerInfoTelemetryMixin}, before the packet is handled): the names
     * of the players the client starts to see. A name source for scrubbing (ZAR-673 T2); on a remote server it can
     * arrive after another message already named the player, so it never makes a remote session covered. Names only.
     */
    public static void clientPlayersSeen(Collection<String> seen) {
        if (seen != null) {
            NameLedger.jvm().record(seen);
        }
    }

    /**
     * The integrated server's login hook ({@code ServerLoginNameTelemetryMixin}, at the start of
     * {@code handleHello}): the server learns a connecting player's name now, before any line can name them
     * (ZAR-673 T2). Memory only.
     */
    public static void serverPlayerLogin(String name) {
        NameLedger.jvm().recordServerLogin(name);
    }

    /**
     * The integrated server's player-list hook ({@code PlayerListTelemetryMixin}, at the start of
     * {@code placeNewPlayer}): a player is placed now, also one a mod adds without a login (ZAR-673 T2). Memory only.
     */
    public static void serverPlayerPlaced(String name) {
        NameLedger.jvm().recordPlayerPlaced(name);
    }

    /**
     * The name boundary at a join (ZAR-673 T2), before the session's capture exists: the players listed are recorded;
     * a remote server ends coverage for the rest of this game (it can name a player in any message before, or
     * without, a player-info update, and those names stay in memory); so does an integrated-server session whose two
     * server hooks never ran in this game (the host's own login passes both before its join), because the ordering is
     * then not proven. Idempotent.
     */
    static void joinBoundary(String serverKind, @Nullable Collection<String> playersSeen) {
        NameLedger ledger = NameLedger.jvm();
        ledger.record(playersSeen == null ? List.of() : playersSeen);
        boolean integrated = "singleplayer".equals(serverKind) || "lan_host".equals(serverKind);
        if (!integrated || !ledger.serverHooksSeen()) {
            ledger.uncoverable();
        }
    }

    /** {@code CLIENT_STOPPING}: recorded, and forwarded to the published runtime if there is one; never waits. */
    public static void clientStopping() {
        synchronized (LIFECYCLE) {
            clientWorld = new ClientWorld(false, "none", null, null);
            TelemetryRuntime r = current;
            if (r != null) {
                r.onClientStopping();
            }
        }
    }

    /**
     * Creates and starts the client runtime on {@code background} (the game's background executor): reading the
     * settings file, resolving the game folder and listing the telemetry folders never run on a game tick (T12).
     * Until it is published, {@link TelemetryClientApi} answers with its safe defaults and the world hooks are kept
     * ({@link #clientJoined}); a failed start leaves telemetry unavailable and the hooks harmless.
     */
    public static void startClientAsync(Supplier<Env> env, Executor background) {
        background.execute(() -> {
            try {
                startClient(env.get());
            } catch (RuntimeException | LinkageError ignored) {
                // telemetry stays unavailable; the game is never affected
            }
        });
    }

    public static @Nullable TelemetryRuntime current() {
        return current;
    }

    // ---- lifecycle ----------------------------------------------------------------------------------------------

    /**
     * Runtime start. Reads only the settings file (done in the constructor) and lists the deletion and outbox
     * folders. With every category Off, no note and no waiting item, nothing else happens.
     */
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        endPriorAuthority(); // first, also for a start that collects nothing (no Telemetry tab, all Off, another account)
        String n = signedIn();
        boolean anyOn = n != null && collecting(n);
        boolean notes = !DeletionNote.loadAll(layout.deletionDir()).isEmpty();
        boolean waiting = env.uiPresent() && Files.isDirectory(layout.outboxDir()) && !layout.items().isEmpty();
        boolean recovery = anyOn && Files.exists(layout.stateFile());
        if (!anyOn && !notes && !waiting && !recovery) {
            return; // P3: nothing runs or is written while everything is Off
        }
        submit(() -> {
            deletion.finishLocalSteps();
            if (n != null && collecting(n)) {
                applyAccountFileRule(n);
            }
            if (layout.stateExists() && uploader.modVersion().equals(layout.state().modTooOldVersion)) {
                modTooOld = true; // 426 earlier with this same mod version: no uploads until a mod update
            }
            startupWork();
            publish();
        });
        Duration delay = env.startPassDelay();
        if (!delay.isNegative()) {
            ScheduledThreadPoolExecutor ex = ensureExecutor();
            ex.schedule(() -> guard(() -> pass(false)), delay.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Extra safety only (ZAR-669 S1, kept by ZAR-673 T1): this start ends the crash authority the last recorded run
     * left in {@code state.json}, so a crash report written after this start is not even read for it. Ownership never
     * depends on it: a report is that run's only when a scan of the whole file finds that run's recorded tag alone, and
     * no earlier run's log file is read at all (ZAR-676 R4-T1). Runs before
     * anything else of this run exists, also when everything is Off; it only rewrites an existing {@code state.json}
     * whose authority is still in force (a fresh game writes nothing, P3). When the boundary cannot be saved the
     * authority is voided by a marker; when that fails too, this run drops it in memory. Only ever narrows.
     */
    private void endPriorAuthority() {
        try {
            if (!layout.stateExists()) {
                return;
            }
            Outbox.State s = layout.state();
            Grant g = Grant.fromJson(s.diagGrant);
            String acct = s.lastAliveAccount;
            if (s.lastAliveAt == null || s.authorityUntil != null || g == null || !g.mode().records() || acct == null
                    || !valid(consent.entry(acct), TelemetryCategory.DIAGNOSTICS, g)) {
                return; // no authority in force: already bounded, or ended by a consent change
            }
            s.authorityUntil = runtimeStartedAt;
            if (layout.saveState()) {
                return;
            }
            s.authorityUntil = null; // not on disk: memory keeps matching it
            if (!layout.voidAuthority(s.lastAliveAt)) {
                priorAuthorityVoided = true;
            }
        } catch (RuntimeException e) {
            priorAuthorityVoided = true;
        }
    }

    /** The start pass (plan 8.2): only while no world is open. Self-tests call it directly. */
    public void runStartPass() {
        submit(() -> pass(false));
    }

    private void startupWork() {
        String n = signedIn();
        Instant now = clock.instant();
        boolean anyOn = n != null && collecting(n);
        if (Files.isDirectory(layout.root())) {
            layout.startupCleanup(now);
        }
        if (!anyOn && !env.uiPresent()) {
            return; // no UI: treated as Off, but nothing is discarded either (the player made no choice here)
        }
        if (!anyOn) {
            // an open session of a turned-off account is discarded, never finalised
            Outbox.State s = layout.stateExists() ? layout.state() : null;
            if (s != null && s.openSession != null) {
                String sid = str(s.openSession, "session_id");
                s.openSession = null;
                layout.saveState();
                if (sid != null) {
                    layout.deleteSpool(sid);
                }
            }
            return;
        }
        Outbox.State s = layout.state();
        Instant prevAlive = s.lastAliveAt;
        String prevAccount = s.lastAliveAccount;
        // crash data carries the Diagnostics authority of the run that crashed, never the current one (R1), and only
        // data that carries that run's recorded tag is that run's (ZAR-673 T1); before this run records its own tag
        // (markAlive below). A voided authority (extra safety) covers nothing.
        boolean voided = priorAuthorityVoided || (prevAlive != null && layout.authorityVoided(prevAlive));
        CrashAuthority auth = voided ? new CrashAuthority(false, false, false)
                : crashAuthority(consent.entry(n), Grant.fromJson(s.diagGrant), Grant.fromJson(s.runDiagGrant));
        // crash scan first, so a recovered bundle carries unclean_exit only when no crash report exists
        List<CrashFinding> crashes = List.of();
        if ((auth.send() || auth.local()) && prevAlive != null && n.equals(prevAccount) && s.runTag != null) {
            DiagnosticsCollector dc = diagnostics();
            if (dc != null) {
                Instant nextStart = s.authorityUntil != null && s.authorityUntil.isBefore(runtimeStartedAt)
                        ? s.authorityUntil : runtimeStartedAt;
                try {
                    crashes = new ArrayList<>(dc.scanCrashes(prevAlive, crashWindowEnd(prevAlive, s.runEndedAt, nextStart),
                            auth.slice(), s.runTag));
                } catch (RuntimeException e) {
                    crashes = List.of();
                }
                crashes.removeIf(c -> s.crashHashes.contains(c.contentHash()));
            }
        }
        String crashedSession = null;
        if (s.openSession != null) {
            crashedSession = str(s.openSession, "session_id");
            recoverOpenSession(s.openSession, prevAlive, !crashes.isEmpty());
        }
        if (!crashes.isEmpty()) {
            writeCrashBundles(n, crashes, crashedSession, s.gameStartedAt != null ? s.gameStartedAt : prevAlive,
                    auth.send());
        }
        // orphan spool folders (no marker) are leftovers of a finished or discarded session
        Outbox.State fresh = layout.state();
        String keep = fresh.openSession == null ? null : str(fresh.openSession, "session_id");
        for (String sid : layout.spoolSessions()) {
            if (!sid.equals(keep)) {
                layout.deleteSpool(sid);
            }
        }
        fresh.gameStartedAt = now;
        fresh.runEndedAt = null; // this run's grants and end replace the crashed run's from here on
        if (markAlive(n)) {
            layout.clearAuthorityVoids(layout.state().lastAliveAt); // the voided authorities are no longer recorded
        }
        scheduleAlive();
    }

    /**
     * What crash data found at this start may become: sent, kept on this computer, and with a log member (since
     * ZAR-676 R4-T1 only the {@code prev_log_unavailable} marker: no earlier run's log file is read).
     */
    record CrashAuthority(boolean send, boolean local, boolean slice) {}

    /**
     * The authority of crash data found now (ZAR-656 R1): the Diagnostics grant the crashed run last recorded. A crash
     * report is sent only while Diagnostics is still Send under that same generation, kept locally only while no Off
     * happened since; the crash bundle's log member stands for the whole crashed run, so it is added only when that
     * run's grant never changed during it. Missing grant evidence (an older state file, a failed write) fails closed.
     */
    CrashAuthority crashAuthority(TelemetryConsentStore.Entry e, @Nullable Grant latest, @Nullable Grant runStart) {
        if (latest == null || !latest.mode().records()) {
            return new CrashAuthority(false, false, false);
        }
        boolean send = latest.mode() == TelemetryMode.SEND && sendValid(e, TelemetryCategory.DIAGNOSTICS, latest.gen())
                && endpoint.valid() && e.consentId != null && e.consentAt != null;
        boolean local = !send && localValid(e, TelemetryCategory.DIAGNOSTICS, latest.off());
        boolean slice = runStart != null && (send ? runStart.equals(latest)
                : runStart.mode().records() && runStart.off() == latest.off());
        return new CrashAuthority(send, local, slice && (send || local));
    }

    /**
     * The end of the crash window: the crashed run marked itself alive at least every {@link #ALIVE_INTERVAL}, so a
     * crash of that run is no later than its last mark plus that interval (and a little slack), or its recorded end,
     * and never after the first later start ({@code nextStart}: this run's, or an earlier one's recorded boundary).
     * This only selects which reports are read; a report is that run's own only when it carries that run's recorded
     * tag (ZAR-673 T1). Time and order prove nothing.
     */
    private static Instant crashWindowEnd(Instant lastAlive, @Nullable Instant runEnded, Instant nextStart) {
        Instant end = lastAlive.plus(ALIVE_INTERVAL).plus(CRASH_WINDOW_SLACK);
        if (runEnded != null && !runEnded.isBefore(lastAlive) && runEnded.isBefore(end)) {
            end = runEnded.plus(RUN_END_SLACK);
        }
        return end.isAfter(nextStart) ? nextStart : end;
    }

    /**
     * Join (client thread): {@code inWorld} set; a session opens only for an eligible account with a category on.
     * The language probe (resource reads and parsing) runs on the telemetry thread, never on the client thread.
     */
    public void onJoin(String serverKind, @Nullable String gameLang, @Nullable LanguageProbe languageProbe) {
        onJoin(serverKind, gameLang, languageProbe, List.of());
    }

    /**
     * As above with the players the client sees at the join (ZAR-656 R3): they are recorded before the session can
     * attach its capture, and the join settles the name boundary (ZAR-673 T2, {@link #joinBoundary}).
     */
    public void onJoin(String serverKind, @Nullable String gameLang, @Nullable LanguageProbe languageProbe,
                       Collection<String> playersSeen) {
        joinBoundary(serverKind, playersSeen);
        inWorld.set(true);
        JoinInfo join = new JoinInfo(serverKind, gameLang);
        lastLanguageProbe = languageProbe;
        String n = signedIn();
        if (n == null || account == null || !account.eligible() || !collecting(n)) {
            lastJoin = join;
            return;
        }
        submit(() -> {
            lastJoin = join;
            openSession(n, join);
        });
    }

    /** Save-and-quit or disconnect (client thread): never waits; finalises, then one upload pass. */
    public void onQuit(String endedBy) {
        inWorld.set(false);
        if (executor == null) {
            return;
        }
        submit(() -> {
            closeSession(endedBy);
            lastJoin = null;
            pass(true);
        });
    }

    /** Client stopping: enqueue the close of an open session and do not wait. */
    public void onClientStopping() {
        inWorld.set(false);
        if (executor == null) {
            return;
        }
        submit(() -> {
            closeSession("client_stop");
            String n = signedIn();
            if (n != null && consent.anyOn(n) && layout.stateExists()) {
                layout.state().runEndedAt = clock.instant(); // best effort: narrows the next start's crash window (R1)
                layout.saveState();
            }
        });
    }

    /** A single-player world was opened to LAN after the join (ZAR-643): the session's {@code server_kind} follows. */
    public void onServerKindChanged(String serverKind) {
        JoinInfo j = lastJoin;
        if (j != null) {
            lastJoin = new JoinInfo(serverKind, j.gameLang());
        }
        if (executor == null) {
            return;
        }
        submit(() -> {
            JoinInfo cur = lastJoin;
            if (cur != null && !cur.serverKind().equals(serverKind)) {
                lastJoin = new JoinInfo(serverKind, cur.gameLang());
            }
            SessionState s = session;
            if (s != null && !s.serverKind.equals(serverKind)) {
                s.serverKind = serverKind;
                writeSessionJson(s);
            }
        });
    }

    /**
     * The game language changed during play (client thread). The new language state (and its L3 probe) is recorded
     * on the telemetry thread while Language is Local or Send.
     */
    public void onLanguageChanged(@Nullable String gameLang, @Nullable LanguageProbe languageProbe) {
        lastLanguageProbe = languageProbe;
        JoinInfo j = lastJoin;
        if (j != null) {
            lastJoin = new JoinInfo(j.serverKind(), gameLang);
        }
        if (executor == null) {
            return;
        }
        submit(() -> {
            SessionState s = session;
            if (s == null) {
                return;
            }
            if (gameLang != null && !gameLang.equals(s.gameLang)) {
                s.gameLang = gameLang; // the envelope's game_lang follows (still sent only while Language is Send)
                writeSessionJson(s);
            }
            if (s.accepts(TelemetryCategory.LANGUAGE)) {
                offerLanguage(s, languageProbe);
            }
        });
    }

    /** The extraction boundary for text captured in this run: every name recorded so far, applied once more (R3). */
    private NameGuard namesOfThisRun() {
        return NameGuard.known(List.copyOf(NameLedger.jvm().names()));
    }

    public boolean inWorld() {
        return inWorld.get();
    }

    /** Drains the record queue into the session now (the 2 s tick); self-tests call it. */
    public void flushNow() {
        submit(this::drain);
    }

    /** Waits until every task queued so far has run (self-tests). */
    public void awaitIdle() {
        ScheduledThreadPoolExecutor ex = executor;
        if (ex == null) {
            return;
        }
        try {
            ex.submit(() -> { }).get(120, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("telemetry thread did not become idle", e);
        }
    }

    /** Stops the thread without any further work (self-tests simulating a JVM exit). */
    public void haltForSelfTest() {
        ScheduledThreadPoolExecutor ex = executor;
        if (ex != null) {
            ex.shutdownNow();
        }
        TelemetryRecorder.disarm();
        synchronized (LIFECYCLE) {
            if (current == this) {
                current = null;
            }
        }
    }

    /** Self-tests: forget the client world state and this game's name ledger (a fresh game, a new JVM). */
    public static void resetClientWorldForSelfTest() {
        synchronized (LIFECYCLE) {
            clientWorld = new ClientWorld(false, "none", null, null);
        }
        NameLedger.jvm().resetForSelfTest();
    }

    public boolean threadStarted() {
        return executor != null;
    }

    // ---- accessors used by TelemetryClientApi -------------------------------------------------------------------

    public @Nullable AccountInfo account() {
        return account;
    }

    public TelemetryConsentStore consent() {
        return consent;
    }

    public Outbox layout() {
        return layout;
    }

    public DeletionCoordinator deletion() {
        return deletion;
    }

    public TelemetryEndpointResolver.Endpoint endpoint() {
        return endpoint;
    }

    public TelemetryClientApi.StatusView statusView() {
        return statusView;
    }

    public List<TelemetryClientApi.DataItemView> dataView() {
        return dataView;
    }

    public TelemetryClientApi.DeletionView deletionView() {
        return deletionView;
    }

    public TelemetryClientApi.AccountFileView accountFileView() {
        TelemetryAccountFiles.Result r = accountFileState;
        TelemetryClientApi.AccountFileState st = switch (r.state()) {
            case OK -> TelemetryClientApi.AccountFileState.OK;
            case ABSENT -> TelemetryClientApi.AccountFileState.ABSENT;
            case READ_FAILED -> TelemetryClientApi.AccountFileState.READ_FAILED;
            case SAVE_FAILED -> TelemetryClientApi.AccountFileState.SAVE_FAILED;
        };
        String n = signedIn();
        boolean notice = r.allInstancesAt() != null && n != null && !consent.anyOn(n)
                && !r.allInstancesAt().isBefore(clock.instant().minus(Duration.ofDays(TelemetryConsentStore.REENABLE_NOTICE_DAYS)));
        Path folder = accountFiles.folder();
        return new TelemetryClientApi.AccountFileView(st, folder == null ? Path.of("") : folder, r.allInstancesAt(), notice);
    }

    /**
     * Re-reads the account file in the background (the Telemetry tab opened; text C). A read failure found here is
     * applied at once by the fail-closed rule (T07): collection stops, choices go Off, unsent data is discarded.
     */
    public void refreshAccountFile() {
        String n = signedIn();
        long nowMs = System.nanoTime() / 1_000_000L;
        if (n == null || nowMs - lastAccountFileRefreshMs < 2000L) {
            return; // the tab may ask every frame; one read per 2 s is enough
        }
        lastAccountFileRefreshMs = nowMs;
        submit(() -> {
            TelemetryAccountFiles.Result r = accountFiles.read(n);
            if (r.state() == TelemetryAccountFiles.State.READ_FAILED && consent.anyOn(n)) {
                applyAccountFileResult(n, r);
            } else if (!(accountFileSaveFailed && r.state() != TelemetryAccountFiles.State.READ_FAILED)) {
                accountFileState = r;
            }
            publish();
        });
    }

    public void addListener(Runnable r) {
        listeners.add(r);
    }

    public void removeListener(Runnable r) {
        listeners.remove(r);
    }

    // ---- consent changes ----------------------------------------------------------------------------------------

    /** {@code TelemetryClientApi.setChoice}: applied on the telemetry thread (plan 5.3). */
    public CompletableFuture<TelemetryClientApi.SaveResult> setChoice(TelemetryCategory category, TelemetryMode mode,
                                                                      int shownDisclosureVersion) {
        CompletableFuture<TelemetryClientApi.SaveResult> f = new CompletableFuture<>();
        String n = signedIn();
        if (n == null || account == null || !account.eligible()) {
            f.complete(TelemetryClientApi.SaveResult.NOT_ELIGIBLE);
            return f;
        }
        if (shownDisclosureVersion < TelemetryConsentStore.CONSENT_VERSION) {
            f.complete(TelemetryClientApi.SaveResult.STALE_DISCLOSURE);
            return f;
        }
        submit(() -> {
            TelemetryClientApi.SaveResult r;
            try {
                r = applyChoice(n, category, mode);
            } catch (RuntimeException e) {
                r = TelemetryClientApi.SaveResult.WRITE_FAILED;
            }
            publish();
            f.complete(r);
        });
        return f;
    }

    private TelemetryClientApi.SaveResult applyChoice(String n, TelemetryCategory category, TelemetryMode mode) {
        TelemetryConsentStore.Entry before = consent.entry(n);
        TelemetryMode old = before.mode(category);
        if (old == mode) {
            return TelemetryClientApi.SaveResult.OK;
        }
        // an enabling change: a category leaves Off, or a category becomes Send (consent widens)
        boolean enabling = mode != TelemetryMode.OFF && (old == TelemetryMode.OFF || mode == TelemetryMode.SEND);
        if (enabling) {
            // a deletion's local steps must be durably complete before usage data can be turned on again (T04)
            if (deletion.localStepsPending(n)) {
                deletion.finishLocalSteps();
                if (deletion.localStepsPending(n)) {
                    return TelemetryClientApi.SaveResult.WRITE_FAILED;
                }
                before = consent.entry(n);
                old = before.mode(category);
                if (old == mode) {
                    return TelemetryClientApi.SaveResult.OK;
                }
            }
            if (mode == TelemetryMode.SEND && !endpoint.valid()) {
                return TelemetryClientApi.SaveResult.WRITE_FAILED; // "Keep and send" is disabled without a receiver (16.1)
            }
            // the account file is read (and, if absent, created) before every enabling change (plan 5.2, text D, T07)
            TelemetryAccountFiles.Result r = accountFiles.readOrCreate(n);
            if (r.failed()) {
                if (r.state() == TelemetryAccountFiles.State.READ_FAILED) {
                    applyAccountFileResult(n, r); // known read failure: Off now, unsent data discarded (Q19)
                } else {
                    accountFileState = r;
                }
                accountFileSaveFailed = r.state() == TelemetryAccountFiles.State.SAVE_FAILED;
                return r.state() == TelemetryAccountFiles.State.READ_FAILED
                        ? TelemetryClientApi.SaveResult.ACCOUNT_FILE_READ_FAILED
                        : TelemetryClientApi.SaveResult.ACCOUNT_FILE_SAVE_FAILED;
            }
            accountFileState = r;
            accountFileSaveFailed = false;
            if (ruleCovers(before, r)) {
                // an All-instances request covers this opt-in (also when everything is Off already): its local wipe
                // runs first and must be durably done; then this change is a new opt-in (R4)
                applyAccountFileResult(n, r);
                if (deletion.localStepsPending(n) || ruleCovers(consent.entry(n), r)) {
                    return TelemetryClientApi.SaveResult.WRITE_FAILED;
                }
                before = consent.entry(n);
                old = before.mode(category);
                if (old == mode) {
                    return TelemetryClientApi.SaveResult.OK;
                }
            }
        }
        Instant now = clock.instant();
        TelemetryConsentStore.Entry e = before.copy();
        boolean turningOn = !before.anyOn() && mode != TelemetryMode.OFF;
        if (turningOn) {
            e.optInAt = now;
            e.lastDeletion = null;
        }
        if (mode == TelemetryMode.SEND && !before.anySend()) {
            e.consentId = TelemetryIds.newUuid4();
            e.consentAt = now;
        }
        if (mode == TelemetryMode.SEND && e.iid == null) {
            e.iid = TelemetryIds.newUuid4();
        }
        e.set(category, mode, now);
        e.consentVersion = TelemetryConsentStore.CONSENT_VERSION;
        if (!consent.commit(n, e)) {
            return TelemetryClientApi.SaveResult.WRITE_FAILED; // nothing published: the old generation stays in force
        }
        onChoiceCommitted(n, category, old, mode, before.anyOn(), e.anyOn());
        return TelemetryClientApi.SaveResult.OK;
    }

    /** Effects of a committed change (plan 5.3); the new generation is published to the session at once. */
    private void onChoiceCommitted(String n, TelemetryCategory c, TelemetryMode old, TelemetryMode mode,
                                   boolean wasAnyOn, boolean nowAnyOn) {
        SessionState s = session != null && session.account.equals(n) ? session : null;
        if (!nowAnyOn) {
            // all categories Off: spool and outbox deleted; local-only data kept
            stopCollectionFor(n);
            layout.removeIf(i -> i.account().equals(n));
            cancelAliveIfIdle();
            return;
        }
        if (old == TelemetryMode.SEND && mode != TelemetryMode.SEND) {
            // sharing revoked: outbox bundles containing it are deleted; this session's Send records of it dropped
            layout.removeIf(i -> i.account().equals(n) && i.categories().contains(c));
            if (s != null) {
                s.resetSend(c);
            }
        }
        if (mode == TelemetryMode.OFF && s != null) {
            s.resetLocal(c);
        }
        if (mode == TelemetryMode.SEND && old != TelemetryMode.SEND && s != null) {
            s.consentChangedMidSession = true;
        }
        if (s != null) {
            s.publishGrants(grants(n));
            if (c == TelemetryCategory.DIAGNOSTICS) {
                diagnosticsChanged(s, mode);
            }
            if (c == TelemetryCategory.LANGUAGE && old == TelemetryMode.OFF) {
                offerLanguage(s, lastLanguageProbe); // Language enabled mid-session: its state is recorded now (T14)
            }
            writeSpoolSnapshot(s); // the spool mirrors the new generations at once (a crash cannot revive old data)
        }
        markAlive(n); // the latest Diagnostics grant is what this run's crash data is judged by at the next start (R1)
        if (!wasAnyOn) {
            scheduleAlive();
            if (s == null && session == null && inWorld.get() && lastJoin != null) {
                openSession(n, lastJoin); // takes effect immediately for new records
            }
        }
    }

    /**
     * The All-instances rule (plan 5.2, 13.3): if this instance's {@code opt_in_at <= all_instances_at}, wipe the
     * account's unsent data and turn it Off before anything is sent. A read failure turns usage data off (text D;
     * Q19 default discards unsent data). Returns true when the account may keep sending.
     */
    private boolean applyAccountFileRule(String n) {
        return applyAccountFileResult(n, accountFiles.read(n));
    }

    private boolean applyAccountFileResult(String n, TelemetryAccountFiles.Result r) {
        if (n.equals(signedIn())) {
            accountFileState = r;
        }
        TelemetryConsentStore.Entry e = consent.entry(n);
        if (r.state() == TelemetryAccountFiles.State.READ_FAILED) {
            if (e.anyOn()) {
                stopCollectionFor(n);
                if (TelemetryConsentStore.DISCARD_UNSENT_ON_ACCOUNT_FILE_READ_FAILURE) {
                    layout.removeIf(i -> i.account().equals(n));
                }
                e.allOff(clock.instant(), false);
                if (!consent.commit(n, e)) {
                    consent.forceInMemory(n, e);
                }
                cancelAliveIfIdle();
            }
            return false;
        }
        if (ruleCovers(e, r)) {
            // another instance's All-instances request covers this opt-in: this instance discards its unsent files
            // under the same durable local-completion owner as a pressed request (owner change 1.7, ZAR-656 R4)
            if (deletion.accountFileWipe(n) == null) {
                // the obligation could not be written: collection stops in memory only. The settings file keeps the
                // covered opt-in, so the rule fires again at the next read, and turning on again is refused meanwhile.
                stopCollectionFor(n);
                TelemetryConsentStore.Entry off = consent.entry(n);
                off.allOff(clock.instant(), false);
                consent.forceInMemory(n, off);
            }
            cancelAliveIfIdle();
            return false;
        }
        return true;
    }

    /** The account file's All-instances date covers this instance's opt-in (plan 5.2, 13.3). */
    private static boolean ruleCovers(TelemetryConsentStore.Entry e, TelemetryAccountFiles.Result r) {
        return r.allInstancesAt() != null && e.optInAt != null && !e.optInAt.isAfter(r.allInstancesAt());
    }

    // ---- passes -------------------------------------------------------------------------------------------------

    private void pass(boolean quitPass) {
        if (!quitPass && inWorld.get()) {
            return; // the start pass runs only while no world is open; the next save-and-quit pass covers it
        }
        if (pending != null) {
            commitPending(); // a failed finalisation is retried before anything new is sent
        }
        deletion.finishLocalSteps();
        deletion.sendDue();
        Set<String> accounts = new LinkedHashSet<>();
        String n = signedIn();
        if (n != null && consent.anyOn(n)) {
            accounts.add(n);
        }
        for (OutboxItem i : layout.items()) {
            accounts.add(i.account());
        }
        Set<String> blocked = new HashSet<>();
        for (String a : accounts) {
            if (!applyAccountFileRule(a)) {
                blocked.add(a);
            }
        }
        // an item whose authority is gone (revoked, all Off, a deleted identity) is removed whenever it can be, also
        // before it is due; its own generations already keep it from ever being sent while a delete fails (R2)
        for (OutboxItem i : layout.items()) {
            if (!authorized(i, consent.entry(i.account()))) {
                layout.removeItem(i);
            }
        }
        if (!modTooOld && endpoint.valid() && env.uiPresent()) {
            uploader.uploadPass(endpoint, layout, item -> mayUpload(item, blocked), inWorld::get,
                    a -> cancelFlag(a)::get, new UploadListener());
        }
        publish();
    }

    /**
     * The admission check before every dispatch (ZAR-656 R2). The item's own authority decides, never a successful
     * delete: an item whose authority is gone is refused here on every pass and its removal is only retried.
     */
    private boolean mayUpload(OutboxItem item, Set<String> blocked) {
        if (blocked.contains(item.account()) || deletion.hasUnconfirmed(item.account())) {
            return false;
        }
        if (!authorized(item, consent.entry(item.account()))) {
            layout.removeItem(item); // best effort; a failed removal changes nothing about the refusal
            return false;
        }
        return true;
    }

    /**
     * True while the item may be sent: it was made under this instance's current or prior iid (a deleted generation
     * never uploads, T03), and every one of its categories is still Send under the generation it was finalised with
     * (a revocation, an all-Off, a deletion or a re-opt-in since then fences it, R2). Missing evidence fails closed.
     */
    static boolean authorized(OutboxItem item, TelemetryConsentStore.Entry e) {
        if (item.iid() == null || !(item.iid().equals(e.iid) || e.priorIids.contains(item.iid()))) {
            return false;
        }
        if (item.categories().isEmpty()) {
            return false;
        }
        for (TelemetryCategory c : item.categories()) {
            Long gen = item.gens().get(c);
            if (gen == null || !sendValid(e, c, gen)) {
                return false;
            }
        }
        return true;
    }

    // ---- grants -------------------------------------------------------------------------------------------------

    /** One category's authority at a moment: its mode, generation and off generation. */
    record Grant(TelemetryMode mode, long gen, long off) {
        JsonObject toJson() {
            JsonObject j = new JsonObject();
            j.addProperty("mode", mode.key());
            j.addProperty("gen", gen);
            j.addProperty("off", off);
            return j;
        }

        static @Nullable Grant fromJson(@Nullable JsonObject j) {
            if (j == null) {
                return null;
            }
            try {
                TelemetryMode m = TelemetryMode.fromKey(j.get("mode").getAsString());
                return m == null ? null : new Grant(m, j.get("gen").getAsLong(), j.get("off").getAsLong());
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    private Map<TelemetryCategory, Grant> grants(String n) {
        TelemetryConsentStore.Entry e = consent.entry(n);
        Map<TelemetryCategory, Grant> out = new EnumMap<>(TelemetryCategory.class);
        for (TelemetryCategory c : TelemetryCategory.values()) {
            out.put(c, grant(e, c));
        }
        return out;
    }

    private static Grant grant(TelemetryConsentStore.Entry e, TelemetryCategory c) {
        return new Grant(e.mode(c), e.generation(c), e.offGeneration(c));
    }

    /** Send data of generation {@code gen} is still sendable: same generation, still Send. */
    private static boolean sendValid(TelemetryConsentStore.Entry e, TelemetryCategory c, long gen) {
        return e.mode(c) == TelemetryMode.SEND && e.generation(c) == gen;
    }

    /** Local data captured after off generation {@code off} is still kept: no Off since, still recording. */
    private static boolean localValid(TelemetryConsentStore.Entry e, TelemetryCategory c, long off) {
        return e.mode(c).records() && e.offGeneration(c) == off;
    }

    private static boolean valid(TelemetryConsentStore.Entry e, TelemetryCategory c, Grant g) {
        return g.mode() == TelemetryMode.SEND ? sendValid(e, c, g.gen())
                : g.mode() == TelemetryMode.LOCAL && localValid(e, c, g.off());
    }

    // ---- sessions -----------------------------------------------------------------------------------------------

    private record JoinInfo(String serverKind, @Nullable String gameLang) {}

    private record Tagged(TelemetryRecord record, Grant grant) {}

    /** One diagnostics capture segment: one Diagnostics mode and generation (T01). */
    private record Segment(String dirName, UUID captureId, Grant grant) {}

    /** One open session: per-category aggregators for Send and Local records, line buffers, the bounded queue. */
    private final class SessionState implements TelemetrySessionSink {
        final String sessionId;
        final String account;
        final UUID accountUuid;
        final @Nullable String iid;
        final Instant startAt;
        final long monoStart;
        volatile String serverKind;
        volatile @Nullable String gameLang;
        boolean consentChangedMidSession;
        volatile Map<TelemetryCategory, Grant> grants;
        final ConcurrentLinkedQueue<Tagged> queue = new ConcurrentLinkedQueue<>();
        final AtomicInteger queued = new AtomicInteger();
        final AtomicInteger dropped = new AtomicInteger();
        final Map<TelemetryCategory, SessionAggregator> sendAgg = new EnumMap<>(TelemetryCategory.class);
        final Map<TelemetryCategory, SessionAggregator> localAgg = new EnumMap<>(TelemetryCategory.class);
        final Map<TelemetryCategory, List<JsonObject>> sendLines = new EnumMap<>(TelemetryCategory.class);
        final Map<TelemetryCategory, List<JsonObject>> localLines = new EnumMap<>(TelemetryCategory.class);
        boolean dirty;
        @Nullable Segment segment;
        int nextSegment = 1;
        /** The host retrieval preference L1 was last recorded with (telemetry thread, R8). */
        @Nullable Object lastPreference;

        SessionState(String sessionId, String account, UUID accountUuid, @Nullable String iid, Instant startAt,
                     JoinInfo join, Map<TelemetryCategory, Grant> grants) {
            this.sessionId = sessionId;
            this.account = account;
            this.accountUuid = accountUuid;
            this.iid = iid;
            this.startAt = startAt;
            this.monoStart = System.nanoTime();
            this.serverKind = join.serverKind();
            this.gameLang = join.gameLang();
            this.grants = Collections.unmodifiableMap(new EnumMap<>(grants));
        }

        void publishGrants(Map<TelemetryCategory, Grant> g) {
            grants = Collections.unmodifiableMap(new EnumMap<>(g));
        }

        TelemetryMode mode(TelemetryCategory c) {
            Grant g = grants.get(c);
            return g == null ? TelemetryMode.OFF : g.mode();
        }

        @Override
        public boolean accepts(TelemetryCategory category) {
            return category != null && mode(category).records();
        }

        @Override
        public void offer(TelemetryRecord r) {
            Grant g = r.category() == null ? null : grants.get(r.category());
            if (g == null || !g.mode().records()) {
                return;
            }
            if (queued.incrementAndGet() > QUEUE_CAP) {
                queued.decrementAndGet();
                dropped.incrementAndGet();
                return;
            }
            queue.add(new Tagged(r, g)); // mode and generation captured at observation
        }

        SessionAggregator agg(Map<TelemetryCategory, SessionAggregator> map, TelemetryCategory c) {
            return map.computeIfAbsent(c, k -> new SessionAggregator(UUID.fromString(sessionId)));
        }

        void resetSend(TelemetryCategory c) {
            sendAgg.remove(c);
            sendLines.remove(c);
            dirty = true;
        }

        void resetLocal(TelemetryCategory c) {
            resetSend(c);
            localAgg.remove(c);
            localLines.remove(c);
        }
    }

    /** A closed session whose finalisation still has destinations to commit (T09). */
    private record PendingClose(SessionState state, String endedBy, Instant endAt, long monoMs,
                                Map<TelemetryCategory, Grant> grants, @Nullable DiagnosticsMembers diag,
                                @Nullable Segment diagSegment) {}

    private void openSession(String n, JoinInfo join) {
        if (session != null) {
            closeSession("disconnect");
        }
        if (account == null || !consent.anyOn(n)) {
            return;
        }
        // an earlier session that still owns the marker is finished first; while it cannot be, nothing new opens
        if (pending != null && !commitPending()) {
            return;
        }
        Outbox.State prior = layout.state();
        if (prior.openSession != null) {
            recoverOpenSession(prior.openSession, prior.lastAliveAt, false);
            if (layout.state().openSession != null) {
                return;
            }
        }
        Instant now = clock.instant();
        String sid = TelemetryIds.newUuid4();
        TelemetryConsentStore.Entry e = consent.entry(n);
        if (!layout.createSpool(sid, sessionJson(sid, n, e.iid, now, join.serverKind(), join.gameLang()), null)) {
            return;
        }
        Outbox.State st = layout.state();
        JsonObject marker = new JsonObject();
        marker.addProperty("session_id", sid);
        marker.addProperty("account", n);
        marker.addProperty("start_at", TelemetryIds.formatInstant(now));
        st.openSession = marker;
        stampAlive(st, n, now);
        if (!layout.saveState()) {
            st.openSession = null;
            layout.deleteSpool(sid);
            return; // stay "none": nothing is recorded without a marker on disk
        }
        SessionState s = new SessionState(sid, n, account.uuid(), e.iid, now, join, grants(n));
        session = s;
        TelemetryRecorder.armHost(account.uuid(), s);
        if (s.accepts(TelemetryCategory.DIAGNOSTICS)) {
            attachDiagnostics(s);
        }
        if (s.accepts(TelemetryCategory.LANGUAGE)) {
            offerLanguage(s, lastLanguageProbe);
        }
        ScheduledThreadPoolExecutor ex = executor;
        if (ex != null && env.schedulePeriodic()) {
            ex.scheduleWithFixedDelay(() -> guard(() -> {
                if (session == s) {
                    drain();
                } else {
                    throw new CancelledTask();
                }
            }), DRAIN_INTERVAL.toMillis(), DRAIN_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
            ex.scheduleWithFixedDelay(() -> guard(() -> {
                if (session == s) {
                    checkRetrievalPreference();
                } else {
                    throw new CancelledTask();
                }
            }), LANGUAGE_CHECK_INTERVAL.toMillis(), LANGUAGE_CHECK_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    private static JsonObject sessionJson(String sid, String n, @Nullable String iid, Instant start, String serverKind,
                                          @Nullable String gameLang) {
        JsonObject sj = new JsonObject();
        sj.addProperty("schema", 1);
        sj.addProperty("session_id", sid);
        sj.addProperty("account", n);
        sj.addProperty("iid", iid);
        sj.addProperty("start_at", TelemetryIds.formatInstant(start));
        sj.addProperty("server_kind", serverKind);
        sj.addProperty("game_lang", gameLang);
        return sj;
    }

    private void writeSessionJson(SessionState s) {
        layout.writeSpoolFile(s.sessionId, "session.json", sessionJson(s.sessionId, s.account, s.iid, s.startAt,
                s.serverKind, s.gameLang).toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The host's retrieval preference changed without a command (R8): L1 is recorded again (telemetry thread). Also
     * run every {@link #LANGUAGE_CHECK_INTERVAL} while a session is open; self-tests call {@link #checkLanguageNow()}.
     */
    private void checkRetrievalPreference() {
        SessionState s = session;
        LanguageProbe p = lastLanguageProbe;
        if (s == null || p == null || !s.accepts(TelemetryCategory.LANGUAGE)) {
            return;
        }
        Object pref;
        try {
            pref = p.retrievalPreference();
        } catch (RuntimeException | LinkageError e) {
            return;
        }
        if (pref != null && !pref.equals(s.lastPreference)) {
            offerLanguage(s, p);
        }
    }

    /** Self-tests: check the host's retrieval preference now (the game checks every 10 s). */
    public void checkLanguageNow() {
        submit(this::checkRetrievalPreference);
    }

    /** Runs the language probe (resource reads) here on the telemetry thread and offers its records. */
    private void offerLanguage(SessionState s, @Nullable LanguageProbe probe) {
        if (probe == null) {
            return;
        }
        try {
            s.lastPreference = probe.retrievalPreference();
        } catch (RuntimeException | LinkageError e) {
            s.lastPreference = null;
        }
        List<TelemetryRecord> records;
        try {
            records = probe.probe();
        } catch (RuntimeException | LinkageError e) {
            return;
        }
        if (records != null) {
            for (TelemetryRecord r : records) {
                if (r != null) {
                    s.offer(r);
                }
            }
        }
    }

    /** Thrown to end a periodic task whose session is gone. */
    private static final class CancelledTask extends RuntimeException {
        CancelledTask() {
            super(null, null, false, false);
        }
    }

    private void drain() {
        SessionState s = session;
        if (s == null) {
            return;
        }
        Tagged t;
        while ((t = s.queue.poll()) != null) {
            s.queued.decrementAndGet();
            TelemetryRecord r = t.record();
            TelemetryCategory c = r.category();
            Grant now = s.grants.get(c);
            if (now == null || !now.mode().records()) {
                continue; // turned Off after it was queued
            }
            Grant was = t.grant();
            boolean send;
            if (was.mode() == TelemetryMode.SEND) {
                if (was.gen() != now.gen()) {
                    continue; // sharing changed after it was queued: a revoked Send record is never admitted (T02)
                }
                send = true;
            } else {
                if (was.off() != now.off()) {
                    continue; // an Off since it was queued discarded it
                }
                send = false; // captured as Local: stays Local, even if the category is Send now
            }
            try {
                s.agg(send ? s.sendAgg : s.localAgg, c).add(r);
                String member = r.member();
                if ("ai_calls".equals(member) || "failures".equals(member)) {
                    JsonObject line = r.toJson();
                    line.addProperty("$member", member);
                    List<JsonObject> lines = (send ? s.sendLines : s.localLines).computeIfAbsent(c, k -> new ArrayList<>());
                    lines.add(line);
                    trimLines(lines);
                }
            } catch (RuntimeException ignored) {
                s.dropped.incrementAndGet();
            }
            s.dirty = true;
        }
        if (s.dirty) {
            writeSpoolSnapshot(s);
            s.dirty = false;
        }
    }

    /** Keeps line buffers bounded while recording: oldest successful lines go first (plan 7.2). */
    private static void trimLines(List<JsonObject> lines) {
        int cap = BundleWriter.AI_CALLS.lines() + BundleWriter.FAILURES.lines();
        if (lines.size() <= cap) {
            return;
        }
        for (int i = 0; i < lines.size() && lines.size() > cap; ) {
            if (isSuccess(lines.get(i))) {
                lines.remove(i);
            } else {
                i++;
            }
        }
        while (lines.size() > cap) {
            lines.remove(0);
        }
    }

    private static boolean isSuccess(JsonObject o) {
        JsonElement e = o.get("outcome");
        return e != null && e.isJsonPrimitive() && ("ok".equals(e.getAsString()) || "finished".equals(e.getAsString()));
    }

    /**
     * {@code spool/<sid>/records.jsonl}: line 1 the aggregate snapshot (each partition with the generation it is
     * valid under), then the record lines (rewritten atomically).
     */
    private void writeSpoolSnapshot(SessionState s) {
        JsonObject head = new JsonObject();
        head.addProperty("schema", "tel-spool/2");
        head.add("send", snapshotSections(s.sendAgg, s.sendLines, s.grants));
        head.add("local", snapshotSections(s.localAgg, s.localLines, s.grants));
        head.addProperty("dropped_records", s.dropped.get());
        head.addProperty("consent_changed_mid_session", s.consentChangedMidSession);
        StringBuilder b = new StringBuilder(head.toString()).append('\n');
        appendLines(b, s.sendLines, "send");
        appendLines(b, s.localLines, "local");
        byte[] bytes = b.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= SPOOL_RECORDS_CAP) {
            layout.writeSpoolFile(s.sessionId, "records.jsonl", bytes);
        }
    }

    private static void appendLines(StringBuilder b, Map<TelemetryCategory, List<JsonObject>> lines, String mode) {
        for (Map.Entry<TelemetryCategory, List<JsonObject>> e : lines.entrySet()) {
            for (JsonObject l : e.getValue()) {
                JsonObject w = new JsonObject();
                w.addProperty("c", e.getKey().key());
                w.addProperty("mode", mode);
                w.add("j", l);
                b.append(w).append('\n');
            }
        }
    }

    private static JsonObject snapshotSections(Map<TelemetryCategory, SessionAggregator> aggs,
                                               Map<TelemetryCategory, List<JsonObject>> lines,
                                               Map<TelemetryCategory, Grant> grants) {
        JsonObject out = new JsonObject();
        Set<TelemetryCategory> cats = EnumSet.noneOf(TelemetryCategory.class);
        cats.addAll(aggs.keySet());
        cats.addAll(lines.keySet());
        for (TelemetryCategory c : cats) {
            JsonObject per = new JsonObject();
            SessionAggregator a = aggs.get(c);
            per.add("summary", a == null ? new JsonObject() : a.summarySection());
            JsonArray evs = new JsonArray();
            if (a != null) {
                for (CandidateEvent ce : a.candidateEvents()) {
                    JsonObject ej = new JsonObject();
                    ej.addProperty("event", ce.event());
                    ej.addProperty("t", TelemetryIds.formatInstant(ce.t()));
                    ej.addProperty("priority", ce.priority());
                    ej.add("properties", ce.properties());
                    evs.add(ej);
                }
            }
            per.add("events", evs);
            Grant g = grants.get(c);
            per.addProperty("gen", g == null ? -1 : g.gen());
            per.addProperty("off", g == null ? -1 : g.off());
            out.add(c.key(), per);
        }
        return out;
    }

    // ---- finalisation (shared by save-and-quit, retries and next-start recovery) -----------------------------------

    /** One category's data of one partition, with the generation it is valid under. */
    private record CatData(JsonObject summary, List<CandidateEvent> events, List<JsonObject> lines, long gen, long off) {}

    /** Everything a session's destinations are built from; from memory (close, retry) or from disk (recovery). */
    private static final class Finalisation {
        String account;
        String sessionId;
        String kind;
        String endedBy;
        @Nullable String iid;
        Instant startAt;
        @Nullable Instant endAt;
        long monoMs;
        boolean consentChanged;
        String serverKind;
        @Nullable String gameLang;
        int dropped;
        boolean uncleanExit;
        final Map<TelemetryCategory, CatData> send = new EnumMap<>(TelemetryCategory.class);
        final Map<TelemetryCategory, CatData> local = new EnumMap<>(TelemetryCategory.class);
        @Nullable DiagnosticsMembers diag;
        @Nullable Grant diagGrant;
        @Nullable String diagDir;
        /** The name boundary of this session's extractions: this run's names, or unavailable for an earlier run's (R3). */
        NameGuard names = NameGuard.unavailable();
    }

    private void closeSession(String endedBy) {
        SessionState s = session;
        if (s == null) {
            return;
        }
        TelemetryRecorder.disarm();
        drain();
        session = null;
        Instant now = clock.instant();
        // the account file is re-read before the save-and-quit send (owner 1.4)
        if (!applyAccountFileRule(s.account) || !consent.anyOn(s.account)) {
            detachAllSegments(s);
            clearMarker(s.sessionId);
            layout.deleteSpool(s.sessionId);
            return;
        }
        DiagnosticsMembers diag = null;
        Segment seg = s.segment;
        if (seg != null) {
            DiagnosticsCollector dc = diagnostics();
            s.segment = null;
            if (dc != null) {
                try {
                    dc.detach();
                    diag = dc.finishSession(seg.captureId(), segmentDir(s.sessionId, seg.dirName()),
                            BundleWriter.LOG_EXTRACT.compressed(), namesOfThisRun());
                } catch (RuntimeException e) {
                    diag = null;
                }
            }
        }
        PendingClose p = new PendingClose(s, endedBy, now, (System.nanoTime() - s.monoStart) / 1_000_000L,
                s.grants, diag, seg);
        markClosed(s.sessionId, endedBy, now);
        pending = p;
        commitPending();
    }

    /** Retries (or does) the commit of the pending close. True when it is fully committed. */
    private boolean commitPending() {
        PendingClose p = pending;
        if (p == null) {
            return true;
        }
        SessionState s = p.state();
        if (!consent.anyOn(s.account)) {
            pending = null;
            clearMarker(s.sessionId);
            layout.deleteSpool(s.sessionId);
            return true;
        }
        Finalisation f = new Finalisation();
        f.account = s.account;
        f.sessionId = s.sessionId;
        f.kind = OutboxItem.KIND_SESSION;
        f.endedBy = p.endedBy();
        f.iid = s.iid;
        f.startAt = s.startAt;
        f.endAt = p.endAt();
        f.monoMs = p.monoMs();
        f.consentChanged = s.consentChangedMidSession;
        f.serverKind = s.serverKind;
        f.gameLang = s.gameLang;
        f.dropped = s.dropped.get();
        f.uncleanExit = false;
        fill(f.send, s.sendAgg, s.sendLines, p.grants());
        fill(f.local, s.localAgg, s.localLines, p.grants());
        f.diag = p.diag();
        f.diagGrant = p.diagSegment() == null ? null : p.diagSegment().grant();
        f.diagDir = p.diagSegment() == null ? null : p.diagSegment().dirName();
        f.names = namesOfThisRun(); // captured in this run: every name seen so far is applied again
        if (!commit(f)) {
            return false; // marker, spool and this pending close stay: retried at the next join, pass or start
        }
        pending = null;
        markAlive(s.account);
        return true;
    }

    private static void fill(Map<TelemetryCategory, CatData> into, Map<TelemetryCategory, SessionAggregator> aggs,
                             Map<TelemetryCategory, List<JsonObject>> lines, Map<TelemetryCategory, Grant> grants) {
        Set<TelemetryCategory> cats = EnumSet.noneOf(TelemetryCategory.class);
        cats.addAll(aggs.keySet());
        cats.addAll(lines.keySet());
        for (TelemetryCategory c : cats) {
            Grant g = grants.get(c);
            if (g == null) {
                continue;
            }
            SessionAggregator a = aggs.get(c);
            JsonObject sections = new JsonObject();
            List<CandidateEvent> events = new ArrayList<>();
            if (a != null) {
                mergeSections(sections, c, a.summarySection());
                events.addAll(a.candidateEvents());
            }
            List<JsonObject> l = lines.get(c);
            into.put(c, new CatData(sections, events, l == null ? List.of() : new ArrayList<>(l), g.gen(), g.off()));
        }
    }

    /**
     * Commits a session's destinations, idempotently: the outbox bundle (unless already stored), the local artifact
     * (unless already written), every pending Local diagnostics segment; then the marker and the spool are removed.
     * Every partition is re-checked against the current consent generations first. False when any destination
     * failed: nothing is removed then, so the source stays owned and recoverable.
     */
    private boolean commit(Finalisation f) {
        TelemetryConsentStore.Entry e = consent.entry(f.account);
        Map<TelemetryCategory, TelemetryMode> modes = new EnumMap<>(e.categories);
        boolean receiver = endpoint.valid();
        // admit only partitions still authorized by the current generations (T01, T02, T08)
        Map<TelemetryCategory, CatData> send = new EnumMap<>(TelemetryCategory.class);
        Map<TelemetryCategory, CatData> local = new EnumMap<>(TelemetryCategory.class);
        f.send.forEach((c, d) -> {
            if (sendValid(e, c, d.gen())) {
                send.put(c, d);
            }
        });
        f.local.forEach((c, d) -> {
            if (localValid(e, c, d.off())) {
                local.put(c, d);
            }
        });
        DiagnosticsMembers diag = f.diag != null && f.diagGrant != null
                && valid(e, TelemetryCategory.DIAGNOSTICS, f.diagGrant) ? f.diag : null;
        boolean diagSend = diag != null && f.diagGrant.mode() == TelemetryMode.SEND && receiver;
        // 1. the outbox bundle
        if (hasSend(modes) && receiver && !layout.sessionStored(f.sessionId)) {
            if (!storeBundle(f, e, modes, send, diagSend ? diag : null)) {
                return false;
            }
        }
        // 2. the local artifact (Local categories, Send ones without a receiver, Local records of Send categories)
        if (!writeLocalArtifact(f, modes, send, local, diag != null && !diagSend ? diag : null, receiver)) {
            return false;
        }
        // 3. earlier Local diagnostics segments whose own local commit failed at their split
        if (!commitPendingSegments(f.account, f.sessionId, f.diagDir, e, f.names)) {
            return false;
        }
        // 4. retire the marker, then the spool
        if (!clearMarker(f.sessionId)) {
            return false;
        }
        layout.deleteSpool(f.sessionId);
        return true;
    }

    /** Builds and stores the Send bundle. False when it could not be stored (refused, full disk, iid not saved). */
    private boolean storeBundle(Finalisation f, TelemetryConsentStore.Entry entry,
                                Map<TelemetryCategory, TelemetryMode> modes, Map<TelemetryCategory, CatData> send,
                                @Nullable DiagnosticsMembers diag) {
        if (entry.consentId == null || entry.consentAt == null) {
            return true; // no consent record to send under: nothing is bundled
        }
        String sendIid = f.iid != null && (f.iid.equals(entry.iid) || entry.priorIids.contains(f.iid))
                ? f.iid : ensureIid(f.account);
        if (sendIid == null) {
            return false; // a new iid could not be saved: a visible, retryable finalisation failure (T06)
        }
        entry = consent.entry(f.account);
        Instant now = clock.instant();
        Envelope.Versions v = env.versions();
        JsonObject summary = new JsonObject();
        summary.addProperty("schema", "tel-summary/1");
        summary.addProperty("session_id", f.sessionId);
        summary.addProperty("duration_s", f.endAt == null ? Math.max(0, f.monoMs / 1000)
                : Math.max(0, Duration.between(f.startAt, f.endAt).getSeconds()));
        summary.addProperty("ended_by", f.endedBy);
        summary.addProperty("mod_count", Math.max(0, Math.min(100000, v.modCount())));
        summary.addProperty("java_major", Math.max(8, Math.min(99, v.javaMajor())));
        summary.addProperty("os_family", v.osFamily());
        summary.addProperty("max_memory_bucket", v.maxMemoryBucket());
        summary.addProperty("dropped_records", Math.max(0, f.dropped));
        summary.addProperty("consent_changed_mid_session", f.consentChanged);
        List<EventBuilder.Candidate> candidates = new ArrayList<>();
        List<JsonObject> lines = new ArrayList<>();
        for (Map.Entry<TelemetryCategory, CatData> ce : send.entrySet()) {
            TelemetryCategory c = ce.getKey();
            for (Map.Entry<String, JsonElement> sec : ce.getValue().summary().entrySet()) {
                if (sectionCategory(sec.getKey()) == c) {
                    summary.add(sec.getKey(), sec.getValue());
                }
            }
            for (CandidateEvent ev : ce.getValue().events()) {
                EventBuilder.Candidate cand = EventBuilder.fromCandidate(ev, modes, f.kind); // null unless its category is Send
                if (cand != null) {
                    candidates.add(cand);
                }
            }
            lines.addAll(ce.getValue().lines());
        }
        byte[] logExtract = null;
        if (diag != null) {
            summary.add("diagnostics", diagnosticsSection(diag.counts()));
            logExtract = diag.logExtractMember();
            for (CandidateEvent ce : diag.events()) {
                EventBuilder.Candidate cand = EventBuilder.fromCandidate(ce, modes, f.kind);
                if (cand != null && !(cand.fingerprint() != null && suppressed(f.account, cand.fingerprint(), now))) {
                    candidates.add(cand);
                }
            }
        }
        if (f.uncleanExit) {
            EventBuilder.Candidate ue = EventBuilder.uncleanExit(summary.get("duration_s").getAsLong(), now, modes);
            if (ue != null) {
                candidates.add(ue);
            }
        }
        summary.addProperty("truncated", false);
        EventBuilder.Candidate ss = EventBuilder.sessionSummary(summary, modes, f.endAt == null ? now : f.endAt, f.kind);
        if (ss != null) {
            candidates.add(ss);
        }
        List<BundleWriter.Member> members = new ArrayList<>();
        BundleWriter.Member summaryMember = BundleWriter.jsonMember("summary.json", "tel-summary/1", summary,
                BundleWriter.SUMMARY);
        members.add(summaryMember);
        List<JsonObject> aiCalls = new ArrayList<>();
        List<JsonObject> failures = new ArrayList<>();
        for (JsonObject l : lines) {
            JsonObject copy = l.deepCopy();
            JsonElement m = copy.remove("$member");
            (m != null && "ai_calls".equals(m.getAsString()) ? aiCalls : failures).add(copy);
        }
        if (!aiCalls.isEmpty() && modes.get(TelemetryCategory.AI_USAGE) == TelemetryMode.SEND) {
            members.add(BundleWriter.recordsMember("ai_calls.jsonl", "tel-ai-call/1", aiCalls, BundleWriter.AI_CALLS,
                    TelemetryRuntime::isSuccess));
        }
        if (!failures.isEmpty()) {
            int left = Math.max(BundleWriter.FAILURES.compressed() - summaryMember.compressedBytes(), 4096 + 1024);
            members.add(BundleWriter.recordsMember("failures.jsonl", "tel-failure/1", failures,
                    new BundleWriter.Caps(BundleWriter.FAILURES.expanded(), left, BundleWriter.FAILURES.lines()),
                    TelemetryRuntime::isSuccess));
        }
        if (logExtract != null && logExtract.length > 0) {
            members.add(BundleWriter.textMember("log_extract.txt", "tel-log/1", logExtract, BundleWriter.LOG_EXTRACT));
        }
        Envelope env = baseEnvelope(entry, modes, f.sessionId, f.kind, now);
        env.session = new Envelope.Session(f.startAt, f.endAt, f.monoMs,
                OutboxItem.KIND_RECOVERED.equals(f.kind) ? "recovered" : f.endedBy, f.consentChanged);
        env.serverKind = f.serverKind;
        env.gameLang = f.gameLang;
        BundleWriter.Built built = BundleWriter.build(env, members, candidates);
        Set<TelemetryCategory> cats = EnumSet.noneOf(TelemetryCategory.class);
        Map<TelemetryCategory, Long> gens = new EnumMap<>(TelemetryCategory.class);
        for (TelemetryCategory c : TelemetryCategory.values()) {
            if (modes.get(c) == TelemetryMode.SEND) {
                cats.add(c);
                gens.put(c, entry.generation(c)); // the item's upload authority (R2)
            }
        }
        Set<String> fps = new LinkedHashSet<>();
        for (EventBuilder.Candidate c : built.events()) {
            if (c.fingerprint() != null) {
                fps.add(c.fingerprint()); // pending until stored:true (T16)
            }
        }
        OutboxItem item = new OutboxItem(env.bundleId, f.sessionId, f.account, sendIid, f.kind, 0, null, now, null,
                cats, built.envelopeBytes(), built.body().length, endpoint.testMarker(), fps, gens);
        return layout.add(item, built.body(), now).stored();
    }

    /** The account's iid, made (and saved with the bounded prior list and choices) when missing (T06). Null on failure. */
    private @Nullable String ensureIid(String n) {
        TelemetryConsentStore.Entry e = consent.entry(n);
        if (e.iid != null) {
            return e.iid;
        }
        e.iid = TelemetryIds.newUuid4();
        return consent.commit(n, e) ? e.iid : null;
    }

    private Envelope baseEnvelope(TelemetryConsentStore.Entry entry, Map<TelemetryCategory, TelemetryMode> modes,
                                  String sessionId, String kind, Instant now) {
        Envelope e = new Envelope();
        e.consentVersion = TelemetryConsentStore.CONSENT_VERSION;
        e.consentId = entry.consentId;
        e.consentAt = entry.consentAt;
        e.categories.putAll(modes);
        e.sessionId = TelemetryIds.isUuid4(sessionId) ? sessionId : TelemetryIds.newUuid4();
        e.bundleId = TelemetryIds.newUuid4();
        e.kind = kind;
        e.finalisedAt = now;
        e.versions = env.versions();
        e.test = endpoint.testMarker();
        return e;
    }

    /** Suppressed for 7 days after a stored:true, or while a waiting bundle already carries it (T16). */
    private boolean suppressed(String n, String fingerprint, Instant now) {
        Instant at = layout.state().account(n).sentFingerprints.get(fingerprint);
        return (at != null && at.isAfter(now.minus(Duration.ofDays(7)))) || layout.fingerprintPending(n, fingerprint);
    }

    private static @Nullable TelemetryCategory sectionCategory(String key) {
        return switch (key) {
            case "ai" -> TelemetryCategory.AI_USAGE;
            case "language" -> TelemetryCategory.LANGUAGE;
            case "features" -> TelemetryCategory.FEATURE_OUTCOMES;
            case "diagnostics" -> TelemetryCategory.DIAGNOSTICS;
            case "jev" -> TelemetryCategory.JEV_ROUTING;
            default -> null;
        };
    }

    /** Takes from one category's aggregator only the section that belongs to that category. */
    private static void mergeSections(JsonObject into, TelemetryCategory c, JsonObject sections) {
        for (Map.Entry<String, JsonElement> e : sections.entrySet()) {
            if (sectionCategory(e.getKey()) == c) {
                into.add(e.getKey(), e.getValue());
            }
        }
    }

    private JsonObject diagnosticsSection(@Nullable JsonObject counts) {
        JsonObject src = counts == null ? new JsonObject()
                : counts.has("diagnostics") && counts.get("diagnostics").isJsonObject()
                ? counts.getAsJsonObject("diagnostics") : counts;
        JsonObject out = new JsonObject();
        for (String k : List.of("log_lines_selected", "log_cut", "mod_warn_n", "mod_error_n", "unrelated_error_n",
                "crash_n", "crash_dupes_n", "redacted_n", "top_fingerprints")) {
            if (src.has(k)) {
                out.add(k, src.get(k).deepCopy());
            }
        }
        out.addProperty("log_capture", logCapture == null ? "unavailable"
                : logCapture.name().toLowerCase(java.util.Locale.ROOT));
        for (String k : List.of("log_lines_selected", "mod_warn_n", "mod_error_n", "unrelated_error_n", "crash_n",
                "crash_dupes_n", "redacted_n")) {
            if (!out.has(k)) {
                out.addProperty(k, 0);
            }
        }
        if (!out.has("log_cut")) {
            out.addProperty("log_cut", false);
        }
        return out;
    }

    private static boolean hasSend(Map<TelemetryCategory, TelemetryMode> modes) {
        return modes.containsValue(TelemetryMode.SEND);
    }

    /**
     * "Keep on this computer" data of the session: whole categories that are Local now (or Send with no receiver),
     * plus the Local-tagged records of a category switched to Send mid-session (consent never expands backwards, so
     * they stay on this computer). Written once: an existing artifact for the session means it is already committed.
     */
    private boolean writeLocalArtifact(Finalisation f, Map<TelemetryCategory, TelemetryMode> modes,
                                       Map<TelemetryCategory, CatData> send, Map<TelemetryCategory, CatData> local,
                                       @Nullable DiagnosticsMembers diag, boolean receiver) {
        Set<TelemetryCategory> whole = EnumSet.noneOf(TelemetryCategory.class);
        Set<TelemetryCategory> localTaggedOnly = EnumSet.noneOf(TelemetryCategory.class);
        for (TelemetryCategory c : TelemetryCategory.values()) {
            TelemetryMode m = modes.get(c);
            if (m == TelemetryMode.LOCAL || (m == TelemetryMode.SEND && !receiver)) {
                whole.add(c);
            } else if (m == TelemetryMode.SEND && local.containsKey(c)) {
                localTaggedOnly.add(c);
            }
        }
        if (diag != null && !whole.contains(TelemetryCategory.DIAGNOSTICS)) {
            localTaggedOnly.add(TelemetryCategory.DIAGNOSTICS); // a Local segment of a category that is Send now
        }
        if (whole.isEmpty() && localTaggedOnly.isEmpty()) {
            return true;
        }
        if (Files.exists(layout.localFile(f.account, f.sessionId))) {
            return true; // already committed by an earlier attempt
        }
        JsonObject j = new JsonObject();
        j.addProperty("schema", "tel-local/1");
        j.addProperty("session_id", f.sessionId);
        j.addProperty("start_at", TelemetryIds.formatInstant(f.startAt));
        j.addProperty("end_at", TelemetryIds.formatInstant(f.endAt == null ? clock.instant() : f.endAt));
        j.addProperty("ended_by", f.endedBy);
        JsonObject cats = new JsonObject();
        whole.forEach(c -> cats.addProperty(c.key(), modes.get(c).key()));
        localTaggedOnly.forEach(c -> cats.addProperty(c.key(), TelemetryMode.LOCAL.key()));
        j.add("categories", cats);
        JsonObject sections = new JsonObject();
        JsonArray events = new JsonArray();
        JsonArray lines = new JsonArray();
        Set<TelemetryCategory> all = EnumSet.noneOf(TelemetryCategory.class);
        all.addAll(whole);
        all.addAll(localTaggedOnly);
        for (TelemetryCategory c : all) {
            List<CatData> parts = new ArrayList<>(2);
            if (local.containsKey(c)) {
                parts.add(local.get(c));
            }
            if (whole.contains(c) && send.containsKey(c)) {
                parts.add(send.get(c));
            }
            for (CatData d : parts) {
                for (Map.Entry<String, JsonElement> sec : d.summary().entrySet()) {
                    sections.add(sec.getKey(), sec.getValue());
                }
                for (CandidateEvent ce : d.events()) {
                    JsonObject ej = new JsonObject();
                    ej.addProperty("event", ce.event());
                    ej.addProperty("t", TelemetryIds.formatInstant(ce.t()));
                    ej.add("properties", ce.properties());
                    events.add(ej);
                }
                d.lines().forEach(lines::add);
            }
        }
        j.add("summary", sections);
        j.add("events", events);
        j.add("records", lines);
        if (diag != null) {
            addDiagnostics(j, diag); // only a segment still authorized for this computer reaches here
        }
        return layout.writeLocal(f.account, f.sessionId, BundleWriter.gzip(j.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private void addDiagnostics(JsonObject j, DiagnosticsMembers diag) {
        j.add("diagnostics", diagnosticsSection(diag.counts()));
        byte[] text = diag.logExtractMember();
        if (text != null && text.length > 0) {
            byte[] plain = text.length > 1 && (text[0] & 0xff) == 0x1f && (text[1] & 0xff) == 0x8b
                    ? BundleWriter.inflate(text, LOCAL_SESSION_CAP) : text;
            j.addProperty("log_extract", new String(plain, 0, Math.min(plain.length, LOCAL_SESSION_CAP),
                    StandardCharsets.UTF_8));
        }
    }

    // ---- diagnostics segments (T01) ------------------------------------------------------------------------------

    private Path segmentDir(String sid, String dirName) {
        return layout.spool(sid).resolve(dirName);
    }

    /** A Diagnostics change during a session: the current segment closes; a new one opens unless Off. */
    private void diagnosticsChanged(SessionState s, TelemetryMode mode) {
        if (mode == TelemetryMode.OFF) {
            detachAllSegments(s); // Off discards this session's diagnostics, including segments kept for a local commit
            return;
        }
        closeSegment(s);
        attachDiagnostics(s);
    }

    /**
     * Closes the current segment at a consent boundary. A Local segment is committed to its own local artifact now
     * (a failed write keeps its folder, retried at the session's commit); a Send segment is discarded (revoked).
     */
    private void closeSegment(SessionState s) {
        Segment seg = s.segment;
        if (seg == null) {
            return;
        }
        s.segment = null;
        DiagnosticsCollector dc = diagnostics();
        if (dc == null) {
            layout.deleteSpoolSubdir(s.sessionId, seg.dirName());
            return;
        }
        try {
            dc.detach();
            if (seg.grant().mode() == TelemetryMode.LOCAL) {
                DiagnosticsMembers m = dc.finishSession(seg.captureId(), segmentDir(s.sessionId, seg.dirName()),
                        BundleWriter.LOG_EXTRACT.compressed(), namesOfThisRun());
                if (writeSegmentLocal(s.account, s.sessionId, seg.dirName(), m)) {
                    layout.deleteSpoolSubdir(s.sessionId, seg.dirName());
                }
            } else {
                dc.discardSession(seg.captureId(), segmentDir(s.sessionId, seg.dirName()));
                layout.deleteSpoolSubdir(s.sessionId, seg.dirName());
            }
        } catch (RuntimeException e) {
            // a segment that could not be finished keeps its folder; its grant decides at the commit
        }
    }

    private boolean writeSegmentLocal(String account, String sid, String dirName, DiagnosticsMembers m) {
        if (Files.exists(layout.localFile(account, sid + "-" + dirName))) {
            return true;
        }
        JsonObject j = new JsonObject();
        j.addProperty("schema", "tel-local/1");
        j.addProperty("session_id", sid);
        JsonObject cats = new JsonObject();
        cats.addProperty(TelemetryCategory.DIAGNOSTICS.key(), TelemetryMode.LOCAL.key());
        j.add("categories", cats);
        addDiagnostics(j, m);
        return layout.writeLocal(account, sid + "-" + dirName, BundleWriter.gzip(j.toString().getBytes(StandardCharsets.UTF_8)));
    }

    /** Segment folders other than {@code current}: committed locally when still authorized, else discarded. */
    private boolean commitPendingSegments(String account, String sid, @Nullable String current,
                                          TelemetryConsentStore.Entry e, NameGuard names) {
        DiagnosticsCollector dc = diagnostics();
        boolean ok = true;
        for (String name : layout.spoolSubdirs(sid, DIAG_SEGMENT_PREFIX)) {
            if (name.equals(current)) {
                continue;
            }
            Grant g = Grant.fromJson(layout.readSpoolJson(sid, name + "/" + DIAG_GRANT_FILE));
            boolean keep = g != null && g.mode() == TelemetryMode.LOCAL
                    && localValid(e, TelemetryCategory.DIAGNOSTICS, g.off()) && dc != null;
            if (keep) {
                try {
                    DiagnosticsMembers m = dc.finishSession(UUID.randomUUID(), segmentDir(sid, name),
                            BundleWriter.LOG_EXTRACT.compressed(), names);
                    if (!writeSegmentLocal(account, sid, name, m)) {
                        ok = false;
                        continue;
                    }
                } catch (RuntimeException ex) {
                    ok = false;
                    continue;
                }
            }
            layout.deleteSpoolSubdir(sid, name);
        }
        return ok;
    }

    private @Nullable DiagnosticsCollector diagnostics() {
        if (!diagnosticsResolved) {
            diagnosticsResolved = true;
            try {
                diagnostics = env.diagnostics(env.gameDir(), layout.spoolDir());
            } catch (RuntimeException | LinkageError e) {
                diagnostics = null;
            }
        }
        return diagnostics;
    }

    /** Opens a capture segment for the session's current Diagnostics grant (folder + grant file written first). */
    private void attachDiagnostics(SessionState s) {
        DiagnosticsCollector dc = diagnostics();
        if (dc == null) {
            logCapture = LogCaptureState.UNAVAILABLE;
            return;
        }
        Grant g = s.grants.get(TelemetryCategory.DIAGNOSTICS);
        if (g == null || !g.mode().records()) {
            return;
        }
        String name = DIAG_SEGMENT_PREFIX + s.nextSegment++;
        if (!layout.createSpoolSubdir(s.sessionId, name) || !layout.writeSpoolFile(s.sessionId,
                name + "/" + DIAG_GRANT_FILE, g.toJson().toString().getBytes(StandardCharsets.UTF_8))) {
            layout.deleteSpoolSubdir(s.sessionId, name);
            logCapture = LogCaptureState.UNAVAILABLE; // no capture without its grant on disk
            return;
        }
        UUID captureId = UUID.randomUUID();
        try {
            // the run's log prefix is read only under the grant it was written under (R1): unchanged since the start
            boolean preAttach = !preAttachUsed && diagStartGrant != null && diagStartGrant.mode().records()
                    && diagStartGrant.equals(g);
            preAttachUsed = true;
            // the run's name boundary: the capture writes only what a name update covers (R3, ZAR-669 S2)
            // the pre-attach read starts at this run's own tag line (ZAR-676 R4-T1); without a tag there is none
            logCapture = dc.attach(captureId, segmentDir(s.sessionId, name), preAttach, runTag, nameBoundary);
            s.segment = new Segment(name, captureId, g);
        } catch (RuntimeException | LinkageError e) {
            logCapture = LogCaptureState.UNAVAILABLE;
            layout.deleteSpoolSubdir(s.sessionId, name);
        }
    }

    /** Detaches and discards every diagnostics segment of the session (Off, deletion, account-file rule). */
    private void detachAllSegments(SessionState s) {
        DiagnosticsCollector dc = diagnostics;
        Segment seg = s.segment;
        s.segment = null;
        if (dc != null && seg != null) {
            try {
                dc.detach();
                dc.discardSession(seg.captureId(), segmentDir(s.sessionId, seg.dirName()));
            } catch (RuntimeException ignored) {
                // best effort; the folders are deleted below
            }
        }
        for (String name : layout.spoolSubdirs(s.sessionId, DIAG_SEGMENT_PREFIX)) {
            layout.deleteSpoolSubdir(s.sessionId, name);
        }
    }

    private void discardSession(SessionState s) {
        TelemetryRecorder.disarm();
        s.queue.clear();
        s.queued.set(0);
        detachAllSegments(s);
        session = null;
        clearMarker(s.sessionId);
        layout.deleteSpool(s.sessionId);
    }

    /** Removes the marker of this session; true when it is gone (or was never this session's). */
    private boolean clearMarker(String sessionId) {
        Outbox.State st = layout.state();
        if (st.openSession != null && sessionId.equals(str(st.openSession, "session_id"))) {
            JsonObject was = st.openSession;
            st.openSession = null;
            if (!layout.saveState()) {
                st.openSession = was; // still on disk: memory keeps matching it
                return false;
            }
        }
        return true;
    }

    /** Records on the marker that the session closed cleanly (recovery then reports no unclean exit). */
    private void markClosed(String sessionId, String endedBy, Instant at) {
        Outbox.State st = layout.state();
        if (st.openSession != null && sessionId.equals(str(st.openSession, "session_id"))) {
            st.openSession.addProperty("closed", true);
            st.openSession.addProperty("ended_by", endedBy);
            st.openSession.addProperty("end_at", TelemetryIds.formatInstant(at));
            layout.saveState();
        }
    }

    // ---- recovery and crashes (next start) ----------------------------------------------------------------------

    /**
     * {@code open_session} present: the session's destinations are rebuilt from its spool (both partitions, each
     * re-checked against the current consent generations) and committed; the marker is cleared only after that.
     */
    private void recoverOpenSession(JsonObject marker, @Nullable Instant lastAlive, boolean crashFound) {
        String sid = str(marker, "session_id");
        String n = TelemetryIds.normalize(str(marker, "account"));
        if (sid == null || n == null) {
            Outbox.State st = layout.state();
            st.openSession = null;
            layout.saveState();
            return;
        }
        if (pending != null && pending.state().sessionId.equals(sid)) {
            commitPending(); // the same session, still in memory: the exact data is used
            return;
        }
        if (!consent.anyOn(n)) {
            if (clearMarker(sid)) {
                layout.deleteSpool(sid);
            }
            return;
        }
        boolean closed = marker.has("closed") && marker.get("closed").getAsBoolean();
        Finalisation f = new Finalisation();
        f.account = n;
        f.sessionId = sid;
        f.kind = OutboxItem.KIND_RECOVERED;
        f.endedBy = "recovered";
        JsonObject sj = layout.readSpoolJson(sid, "session.json");
        Instant startAt = sj == null ? null : TelemetryIds.parseInstant(str(sj, "start_at"));
        if (startAt == null) {
            startAt = TelemetryIds.parseInstant(str(marker, "start_at"));
        }
        if (startAt == null) {
            startAt = lastAlive != null ? lastAlive : clock.instant();
        }
        f.startAt = startAt;
        f.endAt = null;
        Instant endAt = closed ? TelemetryIds.parseInstant(str(marker, "end_at")) : null;
        Instant until = endAt != null ? endAt : lastAlive;
        f.monoMs = until == null ? 0 : Math.max(0, Duration.between(startAt, until).toMillis());
        String iid = sj == null ? null : str(sj, "iid");
        f.iid = TelemetryIds.isUuid4(iid) ? iid : null;
        f.serverKind = sj == null ? "none" : String.valueOf(str(sj, "server_kind"));
        f.gameLang = sj == null ? null : str(sj, "game_lang");
        f.uncleanExit = !crashFound && !closed;
        // the spool was left by a run whose player names are gone: its text passes the conservative exclusion (R3)
        f.names = NameGuard.unavailable();
        readSnapshot(sid, f);
        // the newest valid segment travels with the session; older Local ones get their own local artifact
        TelemetryConsentStore.Entry e = consent.entry(n);
        DiagnosticsCollector dc = diagnostics();
        List<String> segs = layout.spoolSubdirs(sid, DIAG_SEGMENT_PREFIX);
        segs.sort((a, b) -> Integer.compare(segmentIndex(a), segmentIndex(b)));
        for (int i = segs.size() - 1; i >= 0 && dc != null; i--) {
            Grant g = Grant.fromJson(layout.readSpoolJson(sid, segs.get(i) + "/" + DIAG_GRANT_FILE));
            if (g != null && valid(e, TelemetryCategory.DIAGNOSTICS, g)) {
                try {
                    f.diag = dc.finishSession(UUID.randomUUID(), segmentDir(sid, segs.get(i)),
                            BundleWriter.LOG_EXTRACT.compressed(), f.names);
                    f.diagGrant = g;
                    f.diagDir = segs.get(i);
                } catch (RuntimeException ex) {
                    f.diag = null;
                }
                break;
            }
        }
        commit(f); // on failure the marker and spool stay; retried at the next start or join
    }

    private static int segmentIndex(String dirName) {
        try {
            return Integer.parseInt(dirName.substring(DIAG_SEGMENT_PREFIX.length()));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private void readSnapshot(String sid, Finalisation f) {
        byte[] snapshot = readSpoolBytes(sid, "records.jsonl");
        if (snapshot == null) {
            return;
        }
        String[] all = new String(snapshot, StandardCharsets.UTF_8).split("\n");
        Map<TelemetryCategory, List<JsonObject>> sendLines = new EnumMap<>(TelemetryCategory.class);
        Map<TelemetryCategory, List<JsonObject>> localLines = new EnumMap<>(TelemetryCategory.class);
        JsonObject head;
        try {
            head = JsonParser.parseString(all[0]).getAsJsonObject();
            f.dropped = head.has("dropped_records") ? head.get("dropped_records").getAsInt() : 0;
            f.consentChanged = head.has("consent_changed_mid_session")
                    && head.get("consent_changed_mid_session").getAsBoolean();
            for (int i = 1; i < all.length; i++) {
                if (all[i].isBlank()) {
                    continue;
                }
                JsonObject w = JsonParser.parseString(all[i]).getAsJsonObject();
                TelemetryCategory c = TelemetryCategory.fromKey(str(w, "c"));
                if (c == null) {
                    continue;
                }
                ("send".equals(str(w, "mode")) ? sendLines : localLines).computeIfAbsent(c, k -> new ArrayList<>())
                        .add(w.getAsJsonObject("j"));
            }
        } catch (RuntimeException ignored) {
            return; // a damaged snapshot carries nothing (no generation can be proven)
        }
        readPartition(head, "send", sendLines, f.send);
        readPartition(head, "local", localLines, f.local);
    }

    private static void readPartition(JsonObject head, String key, Map<TelemetryCategory, List<JsonObject>> lines,
                                      Map<TelemetryCategory, CatData> into) {
        JsonObject part = head.has(key) && head.get(key).isJsonObject() ? head.getAsJsonObject(key) : null;
        if (part == null) {
            return;
        }
        for (Map.Entry<String, JsonElement> e : part.entrySet()) {
            TelemetryCategory c = TelemetryCategory.fromKey(e.getKey());
            if (c == null || !e.getValue().isJsonObject()) {
                continue;
            }
            try {
                JsonObject per = e.getValue().getAsJsonObject();
                if (!per.has("gen") || !per.has("off")) {
                    continue; // no generation on disk: never admitted
                }
                JsonObject sections = new JsonObject();
                mergeSections(sections, c, per.has("summary") ? per.getAsJsonObject("summary") : new JsonObject());
                List<CandidateEvent> events = new ArrayList<>();
                if (per.has("events")) {
                    for (JsonElement ev : per.getAsJsonArray("events")) {
                        JsonObject o = ev.getAsJsonObject();
                        Instant t = TelemetryIds.parseInstant(str(o, "t"));
                        try {
                            if (t != null) {
                                events.add(new CandidateEvent(str(o, "event"), t, o.get("priority").getAsInt(),
                                        o.getAsJsonObject("properties")));
                            }
                        } catch (RuntimeException ignored) {
                            // an event the current schema no longer accepts is left out
                        }
                    }
                }
                List<JsonObject> l = lines.get(c);
                into.put(c, new CatData(sections, events, l == null ? List.of() : l, per.get("gen").getAsLong(),
                        per.get("off").getAsLong()));
            } catch (RuntimeException ignored) {
                // this category's part is damaged: left out
            }
        }
    }

    private @Nullable byte[] readSpoolBytes(String sid, String name) {
        Path p = layout.spool(sid).resolve(name);
        try {
            return Files.isRegularFile(p) && Files.size(p) <= SPOOL_RECORDS_CAP ? Files.readAllBytes(p) : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /**
     * One crash bundle per two distinct crashes (plan 6.3); hashes recorded only after the outbox item exists.
     * {@code send} is the crashed run's own authority ({@link #crashAuthority}); otherwise the crashes are kept locally.
     */
    private void writeCrashBundles(String n, List<CrashFinding> crashes, @Nullable String crashedSession,
                                   @Nullable Instant startAt, boolean send) {
        Map<TelemetryCategory, TelemetryMode> modes = consent.choices(n);
        Instant now = clock.instant();
        String sendIid = send ? ensureIid(n) : null;
        if (send && sendIid == null) {
            return; // the new iid could not be saved: the crashes stay unrecorded and are found again next start
        }
        TelemetryConsentStore.Entry entry = consent.entry(n);
        for (int i = 0; i < crashes.size(); i += 2) {
            List<CrashFinding> group = crashes.subList(i, Math.min(crashes.size(), i + 2));
            boolean ok;
            if (send) {
                List<BundleWriter.Member> members = new ArrayList<>();
                members.add(BundleWriter.textMember("crash_1.txt", "tel-crash/1", group.get(0).crashMember(), BundleWriter.CRASH));
                if (group.size() > 1) {
                    members.add(BundleWriter.textMember("crash_2.txt", "tel-crash/1", group.get(1).crashMember(), BundleWriter.CRASH));
                }
                byte[] slice = group.get(0).logSliceMember();
                if (slice != null && slice.length > 0) {
                    members.add(BundleWriter.textMember("log_extract.txt", "tel-log/1", slice, BundleWriter.LOG_EXTRACT));
                }
                List<EventBuilder.Candidate> events = new ArrayList<>();
                CandidateEvent ex = group.get(0).exceptionEvent();
                if (ex != null) {
                    EventBuilder.Candidate c = EventBuilder.fromCandidate(ex, modes, OutboxItem.KIND_CRASH);
                    if (c != null) {
                        events.add(c);
                    }
                }
                String sid = crashedSession != null && TelemetryIds.isUuid4(crashedSession) ? crashedSession
                        : TelemetryIds.newUuid4();
                Envelope env = baseEnvelope(entry, modes, sid, OutboxItem.KIND_CRASH, now);
                env.session = new Envelope.Session(startAt == null ? now : startAt, null, 0, null, false);
                BundleWriter.Built built = BundleWriter.build(env, members, events);
                OutboxItem item = new OutboxItem(env.bundleId, sid, n, sendIid, OutboxItem.KIND_CRASH, 0, null, now,
                        null, EnumSet.of(TelemetryCategory.DIAGNOSTICS), built.envelopeBytes(), built.body().length,
                        endpoint.testMarker(), Set.of(),
                        Map.of(TelemetryCategory.DIAGNOSTICS, entry.generation(TelemetryCategory.DIAGNOSTICS)));
                ok = layout.add(item, built.body(), now).stored();
            } else {
                JsonObject j = new JsonObject();
                j.addProperty("schema", "tel-local/1");
                j.addProperty("kind", "crash");
                JsonArray reports = new JsonArray();
                for (CrashFinding f : group) {
                    byte[] text = f.crashMember();
                    byte[] plain = text.length > 1 && (text[0] & 0xff) == 0x1f && (text[1] & 0xff) == 0x8b
                            ? BundleWriter.inflate(text, BundleWriter.CRASH.expanded()) : text;
                    reports.add(new String(plain, StandardCharsets.UTF_8));
                }
                j.add("crashes", reports);
                ok = layout.writeLocal(n, TelemetryIds.newUuid4(), BundleWriter.gzip(j.toString().getBytes(StandardCharsets.UTF_8)));
            }
            if (ok) {
                Outbox.State st = layout.state();
                group.forEach(f -> st.addCrashHash(f.contentHash()));
                layout.saveState();
            }
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    /**
     * Disarms the recorder and discards the account's open session (its spool, queue and log capture) and any
     * pending close of it (deletion, account-file rule, all Off).
     */
    private void stopCollectionFor(String n) {
        SessionState s = session;
        if (s != null && s.account.equals(n)) {
            discardSession(s);
        }
        PendingClose p = pending;
        if (p != null && p.state().account.equals(n)) {
            pending = null;
            clearMarker(p.state().sessionId);
            layout.deleteSpool(p.state().sessionId);
        }
    }

    private AtomicBoolean cancelFlag(String n) {
        return uploadCancel.computeIfAbsent(n, k -> new AtomicBoolean());
    }

    /** The alive mark (R1); true when it is on disk. */
    private boolean markAlive(String n) {
        if (!consent.anyOn(n)) {
            return false;
        }
        Outbox.State st = layout.state();
        stampAlive(st, n, clock.instant());
        if (st.gameStartedAt == null) {
            st.gameStartedAt = runtimeStartedAt;
        }
        return layout.saveState();
    }

    /**
     * The alive mark, with the Diagnostics grants crash data found at the next start is judged by (R1), and this run's
     * tag (ZAR-673 T1): the authorized record. It is written at the start, at every session open (with the open
     * marker, before the session records anything), at consent changes and every {@link #ALIVE_INTERVAL}; while it is
     * not on disk, no report or log of this run can carry the recorded tag (fail closed). A later Off or revoke voids
     * it through the consent generation, as for every other datum.
     */
    private void stampAlive(Outbox.State st, String n, Instant now) {
        st.lastAliveAt = now;
        st.lastAliveAccount = n;
        st.diagnosticsOnAtLastAlive = consent.mode(n, TelemetryCategory.DIAGNOSTICS).records();
        st.diagGrant = grant(consent.entry(n), TelemetryCategory.DIAGNOSTICS).toJson();
        st.runDiagGrant = diagStartGrant == null ? null : diagStartGrant.toJson();
        st.runTag = runTag;
        st.authorityUntil = null;
    }

    private void scheduleAlive() {
        ScheduledThreadPoolExecutor ex = executor;
        if (ex == null || !env.schedulePeriodic() || aliveTask != null) {
            return;
        }
        aliveTask = ex.scheduleWithFixedDelay(() -> guard(() -> {
            String n = signedIn();
            if (n != null) {
                markAlive(n);
            }
        }), ALIVE_INTERVAL.toMillis(), ALIVE_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void cancelAliveIfIdle() {
        if (aliveTask != null) {
            aliveTask.cancel(false);
            aliveTask = null;
        }
    }

    private @Nullable String signedIn() {
        return account == null ? null : account.normalized();
    }

    /** Any category on for the account and the Telemetry tab present (without it everything counts as Off). */
    private boolean collecting(String n) {
        return env.uiPresent() && consent.anyOn(n);
    }

    private ScheduledThreadPoolExecutor ensureExecutor() {
        ScheduledThreadPoolExecutor ex = executor;
        if (ex == null) {
            synchronized (this) {
                ex = executor;
                if (ex == null) {
                    ex = new ScheduledThreadPoolExecutor(1, r -> {
                        Thread t = new Thread(r, "playerengine-telemetry");
                        t.setDaemon(true);
                        t.setPriority(Thread.MIN_PRIORITY);
                        return t;
                    });
                    ex.setRemoveOnCancelPolicy(true);
                    ex.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                    executor = ex;
                }
            }
        }
        return ex;
    }

    /** Queues work on the telemetry thread (created on demand). */
    void submit(Runnable task) {
        ScheduledThreadPoolExecutor ex = ensureExecutor();
        try {
            ex.execute(() -> guard(task));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // halted (self-test JVM-exit simulation)
        }
    }

    /** Runs a task; a failure is contained (telemetry never affects the game). A periodic task ends by throwing. */
    private static void guard(Runnable task) {
        try {
            task.run();
        } catch (CancelledTask end) {
            throw end;
        } catch (RuntimeException | LinkageError ignored) {
            // contained; nothing from telemetry may reach the game or a model surface
        }
    }

    /** Recomputes the UI snapshots on the telemetry thread and notifies listeners on the client thread. */
    private void publish() {
        String n = signedIn();
        if (n != null) {
            int waiting = 0;
            for (OutboxItem i : layout.items()) {
                if (i.account().equals(n)) {
                    waiting++;
                }
            }
            Outbox.AccountState as = layout.stateExists() ? layout.state().accounts.get(n) : null;
            statusView = new TelemetryClientApi.StatusView(waiting, as == null ? null : as.lastSentAt,
                    as == null ? 0 : as.droppedUnsent + as.droppedRecords,
                    (as == null ? 0 : as.rejected) + deletion.rejectedCount(), as == null ? null : as.lastRejectCode,
                    endpoint.state() == TelemetryEndpointResolver.State.INVALID, modTooOld,
                    logCapture == LogCaptureState.UNAVAILABLE, consent.writeFailed());
            dataView = collectDataView(n);
            deletionView = deletion.view(n);
        }
        for (Runnable l : listeners) {
            try {
                env.clientExecutor().execute(l);
            } catch (RuntimeException ignored) {
                // a listener problem never affects telemetry
            }
        }
    }

    private List<TelemetryClientApi.DataItemView> collectDataView(String n) {
        List<TelemetryClientApi.DataItemView> out = new ArrayList<>();
        for (OutboxItem i : layout.items()) {
            if (i.account().equals(n)) {
                out.add(new TelemetryClientApi.DataItemView(i.createdAt(), itemKind(i.kind()), i.bytes(),
                        i.categories(), TelemetryClientApi.ItemState.WAITING));
            }
        }
        for (JsonObject l : layout.sentIndex()) {
            if (n.equals(str(l, "account"))) {
                Instant at = TelemetryIds.parseInstant(str(l, "created_at"));
                out.add(new TelemetryClientApi.DataItemView(at == null ? Instant.EPOCH : at,
                        itemKind(String.valueOf(str(l, "kind"))), l.has("bytes") ? l.get("bytes").getAsLong() : 0,
                        Outbox.categoriesOf(l), TelemetryClientApi.ItemState.SENT));
            }
        }
        for (Path p : layout.localFiles(n)) {
            try {
                out.add(new TelemetryClientApi.DataItemView(Files.getLastModifiedTime(p).toInstant(),
                        TelemetryClientApi.ItemKind.SESSION, Files.size(p), Set.of(), TelemetryClientApi.ItemState.LOCAL));
            } catch (java.io.IOException ignored) {
                // gone meanwhile
            }
        }
        for (DeletionNote note : deletion.notes()) {
            if (note.account().equals(n) && !note.received() && !note.localOnly()) {
                out.add(new TelemetryClientApi.DataItemView(note.requestedAt(), TelemetryClientApi.ItemKind.DELETION, 0,
                        Set.of(), TelemetryClientApi.ItemState.WAITING));
            }
        }
        return List.copyOf(out);
    }

    private static TelemetryClientApi.ItemKind itemKind(String kind) {
        return switch (kind) {
            case OutboxItem.KIND_RECOVERED -> TelemetryClientApi.ItemKind.RECOVERED;
            case OutboxItem.KIND_CRASH -> TelemetryClientApi.ItemKind.CRASH;
            default -> TelemetryClientApi.ItemKind.SESSION;
        };
    }

    private static @Nullable String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    // ---- API operations -----------------------------------------------------------------------------------------

    public CompletableFuture<TelemetryClientApi.DeletionView> requestDeletion(TelemetryClientApi.DeletionScope scope) {
        CompletableFuture<TelemetryClientApi.DeletionView> f = new CompletableFuture<>();
        String n = signedIn();
        if (n == null || account == null || !account.eligible()) {
            f.complete(new TelemetryClientApi.DeletionView(TelemetryClientApi.DeletionState.NOTE_FAILED, scope, null,
                    null, false));
            return f;
        }
        // an upload of this account in progress is cancelled at once (checked between writes; connection closed)
        cancelFlag(n).set(true);
        submit(() -> {
            TelemetryClientApi.DeletionView v;
            try {
                v = deletion.request(n, scope);
            } catch (RuntimeException e) {
                v = deletion.view(n);
            } finally {
                cancelFlag(n).set(false);
            }
            publish();
            f.complete(v);
        });
        return f;
    }

    public CompletableFuture<TelemetryClientApi.ExportResult> exportReadableCopy() {
        CompletableFuture<TelemetryClientApi.ExportResult> f = new CompletableFuture<>();
        String n = signedIn();
        if (n == null) {
            f.complete(new TelemetryClientApi.ExportResult(false, null, false));
            return f;
        }
        submit(() -> {
            Outbox.Export e = layout.export(n, clock.instant());
            f.complete(new TelemetryClientApi.ExportResult(e.ok(), e.folder(), e.truncated()));
        });
        return f;
    }

    /** Deletion hooks into the runtime. */
    private final class Hooks implements DeletionCoordinator.Hooks {
        @Override
        public void stopCollection(String acct) {
            stopCollectionFor(acct);
        }

        @Override
        public void consentChanged(String acct) {
            if (!consent.anyOn(acct)) {
                cancelAliveIfIdle();
            }
        }

        @Override
        public TelemetryEndpointResolver.Endpoint endpoint() {
            return endpoint;
        }

        @Override
        public boolean modTooOld() {
            return modTooOld;
        }

        @Override
        public void markModTooOld() {
            modTooOld = true;
            if (layout.stateExists()) {
                layout.state().modTooOldVersion = uploader.modVersion();
                layout.saveState();
            }
        }

        @Override
        public void changed() {
            // published by the caller once the whole operation is done
        }
    }

    /** Uploader answers that change runtime state. */
    private final class UploadListener implements Uploader.Listener {
        @Override
        public void rejected(String acct, String code) {
            Outbox.AccountState a = layout.state().account(acct);
            a.rejected++;
            a.lastRejectCode = code;
            layout.saveState();
        }

        @Override
        public void notEligible(String acct) {
            TelemetryConsentStore.Entry e = consent.entry(acct);
            e.allOff(clock.instant(), false);
            if (!consent.commit(acct, e)) {
                consent.forceInMemory(acct, e);
            }
            stopCollectionFor(acct);
            layout.removeIf(i -> i.account().equals(acct));
        }

        @Override
        public void modTooOld() {
            modTooOld = true; // keep nothing new; stop uploading until a mod update
            layout.removeIf(i -> true);
            layout.state().modTooOldVersion = uploader.modVersion();
            layout.saveState();
        }
    }

    /** Self-test view of internal state. */
    public Map<String, Object> debugStateForSelfTest() {
        Map<String, Object> m = new HashMap<>();
        m.put("session_open", session != null);
        m.put("armed", TelemetryRecorder.isArmed());
        m.put("thread", executor != null);
        m.put("pending_close", pending != null);
        return m;
    }
}
