package com.player2.playerengine.player2api;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.time.Instant;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonObject;

import com.player2.playerengine.PlayerEngine;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.commands.SchematicBuildCommand;
import com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedger;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.player2api.BotBlacklistPolicy;
import com.player2.playerengine.player2api.UserBlacklistPolicy;
import com.player2.playerengine.player2api.AgentSideEffects.CommandExecutionStopReason;
import com.player2.playerengine.schematics.SchematicLookupEpisode;
import com.player2.playerengine.player2api.Event.InfoMessage;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.decision.CommandDecisionService;
import com.player2.playerengine.player2api.decision.DecisionCatalogueStamp;
import com.player2.playerengine.player2api.decision.DecisionEligibility;
import com.player2.playerengine.player2api.decision.DecisionFacts;
import com.player2.playerengine.player2api.decision.DecisionFactsCollector;
import com.player2.playerengine.player2api.decision.DecisionOutcome;
import com.player2.playerengine.player2api.decision.DecisionPayerMatrix;
import com.player2.playerengine.player2api.decision.DecisionRanking;
import com.player2.playerengine.player2api.decision.DecisionTurnLease;
import com.player2.playerengine.player2api.manager.ConversationManager;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.status.AgentStatus;
import com.player2.playerengine.player2api.status.StatusUtils;
import com.player2.playerengine.player2api.status.WorldStatus;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import com.player2.playerengine.player2api.utils.Utils;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.executor.ChatSlotReservation;
import com.player2.playerengine.retrieval.ToolMetadataRegistry;
import com.player2.playerengine.retrieval.RagIndex;
import com.player2.playerengine.retrieval.RagPromptBuilder;
import com.player2.playerengine.retrieval.RetrievalConfidenceThresholds;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.RetrievalHit;
import com.player2.playerengine.retrieval.RetrievalPromptCache;
import com.player2.playerengine.retrieval.RetrievalResult;
import com.player2.playerengine.retrieval.RetrievalTraceLogger;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.record.TelemetryRecordSupport;
import com.player2.playerengine.telemetry.record.records.CommandNotUnderstoodRecord;
import com.player2.playerengine.telemetry.record.records.SummaryContributionRecord;
import com.player2.playerengine.telemetry.record.TaskOutcomeTelemetry;
import com.player2.playerengine.chains.UserTaskChain;
import com.player2.playerengine.autonomy.*;
import com.player2.playerengine.retrieval.RetrievalTurnCoordinator;
import com.player2.playerengine.retrieval.RetrievalTurnHandoff;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;
import com.player2.playerengine.retrieval.ToolRetrievalService;
import com.player2.playerengine.retrieval.learning.AliasLearnSuggestion;
import com.player2.playerengine.retrieval.learning.AliasLearningService;
import com.player2.playerengine.retrieval.learning.DeepCheckAttemptResult;
import com.player2.playerengine.retrieval.learning.DeepCheckBudgetGate;
import com.player2.playerengine.retrieval.learning.DeepCheckRephraseService;
import com.player2.playerengine.retrieval.RagDeepSearchCommands;
import com.player2.playerengine.retrieval.learning.DeepCheckPrompt;
import com.player2.playerengine.retrieval.learning.RagDeepCheckPipeline;
import com.player2.playerengine.gate.CompanionWorkGate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

public class AgentConversationData {

    private com.player2.playerengine.autonomy.AutonomyRun acceptedAutonomyRun = com.player2.playerengine.autonomy.AutonomyRun.NONE;
    /** The cancellation mark of the moment this turn's command line was accepted; -1: none was. */
    private long acceptedCommandWatermark = -1L;
    private com.player2.playerengine.autonomy.AutonomyRun pendingFinishRun = com.player2.playerengine.autonomy.AutonomyRun.NONE;
    private DispatchOrigin pendingFinishOrigin;
    private CommandExecutionStopReason pendingFinishReason;
    private long activeTurnAutonomyRevision;
    private com.player2.playerengine.autonomy.AutonomyMessage autonomyMessage;
    private long autonomyTick;
    private long autonomyDueSince = Long.MAX_VALUE;
    private boolean foregroundWasPresent;
    private boolean spawnedBeforeBinding;
    private boolean autonomyFailureReported;
    private final Set<String> autonomyRepeatedFailuresReported = new java.util.HashSet<>();
    private String lastPlayerText;
    private String lastAutonomyLine;
    private int autonomyLookups;
    /** The command decision's ranked commands for this autonomy turn's lookup, detailed first (round 5). */
    private List<String> autonomyLookupIds = List.of();
    /** The billing context of this autonomy turn; its lookup's command decision is billed with it (round 5). */
    private Player2PayerResolution.ApiBillingContext autonomyBilling;
    /** Which call of this autonomy turn is under way, and her want from call 1 (owner decision 2026-12-24, round 5). */
    private AutonomyPhase autonomyPhase = AutonomyPhase.SINGLE;
    private String autonomyWant;
    /** The owner's setup-hold starts when this message began (round 5): a change means the guide held her meanwhile. */
    private long autonomySetupStarts;
    private int outgoingAutonomyHop = -1;
    private boolean periodicAutonomy;
    private Optional<String> autonomyMemory = Optional.empty();
    private Optional<String> autonomyMood = Optional.empty();
    private String autonomyWorldStatus;
    private String autonomyAgentStatus;
    /** The envelope's {@code owner} and {@code time} of the current autonomy message; null owner = field left out. */
    private String autonomyOwnerLine;
    private String autonomyTimeLine;
    /** The owner as seen at the last free-time or continuation decision: distance (-1 = none), game time, dimension. */
    private int ownerSeenDistance = -1;
    private long ownerSeenGameTime;
    private Object ownerSeenDimension;
    /**
     * The spawn greeting or return message, kept back while the owner's setup hold is set; it is queued once the hold
     * ends (owner decision 2026-12-24, heartbeat round 1). spawnGreeting is the one queued for this spawn, so that a
     * hold that begins before its turn is taken can still keep it back.
     */
    private Event heldSpawnGreeting;
    private Event spawnGreeting;
    private boolean heldGreetingResponse;
    /** spawnGreeting was queued at the end of the hold and may still wait behind a busy billing bucket. */
    private boolean releasedSpawnGreeting;
    /**
     * Round 8 (owner request 2026-12-26): while she may act on her own, her first free-time decision says the hello and
     * starts something at once; the hello turns before it took over a minute. The greeting is kept back for that
     * decision. helloTried: that decision began, a player spoke first, or it did not begin in time; the greeting then
     * gets its own turn as before, unless the decision said the hello. helloTurnGreeting: the greeting the free-time
     * turn under way carries. helloWaitSince: the tick the wait for that decision began, -1 for none.
     */
    private boolean helloTried;
    private Event helloTurnGreeting;
    private long helloWaitSince = -1L;
    static final int MAX_HELLO_WAIT_TICKS = 600;
    /** So long a new body looks around before its first decision; after the setup guide that time is over. */
    static final int NEW_BODY_TICKS = 40;
    /**
     * The turn that began while a greeting reply was owed: only its reply becomes the forced greeting gesture. If it
     * ends without a usable reply, the greeting is not owed any more (fix round 2).
     */
    private long greetingTurnTicket = NO_ACTIVE_TURN;
    /** That turn carries this spawn's greeting event (not only the legacy "first reply" flag). */
    private boolean greetingTurnCarriesSpawnGreeting;
    /**
     * That event is a first-meeting greeting, which asks for the greeting gesture; a return message does not (playtest
     * 3). Only then is the turn's reply forced into the gesture.
     */
    private boolean greetingTurnForcesGesture;
    private final java.util.Map<String, UUID> requesterIds = new java.util.HashMap<>();

    private static short MAX_EVENT_QUEUE_SIZE = 10;
    private static final int MAX_DEFERRED_INFO_QUEUE_SIZE = 4;
    private static final int MAX_DEFERRED_INFO_MESSAGE_LENGTH = 512;

    /**
     * Marker prefix for a {@code finishWithNote} note that carries an informational RESULT payload
     * (e.g. {@code locate_storage} coordinates) rather than a degradation. The command-finish prompt
     * strips it and frames the note as a neutral result instead of a "but:" degradation. Commands wrap
     * their payload with {@link com.player2.playerengine.commands.base.Command#finishWithInfo(String)}.
     */
    public static final String INFO_RESULT_NOTE_PREFIX = "[info-result] ";

    public static final Logger LOGGER = LogManager.getLogger();

    private final PlayerEngineController mod;

    private final Deque<Event> eventQueue = new ConcurrentLinkedDeque<>();
    /** Passive context that must never make this conversation dispatchable by itself. */
    private final Deque<Event.InfoMessage> deferredInfoQueue = new ConcurrentLinkedDeque<>();
    private long lastProcessTime = 0L;
    private static final long NO_ACTIVE_TURN = Long.MIN_VALUE;
    private volatile boolean isProcessing = false;
    /**
     * Permanent lifecycle fence (removal, server stop, pruning, discard). Set once under this monitor by
     * {@link #closeForLifecycle}; never cleared, not even by {@link #resetForClear()}.
     */
    private volatile boolean lifecycleClosed = false;
    /** Releasable relocation fence (1d): stops turn admission and old callbacks, but lets {@link #deferInfo} through. */
    private volatile boolean relocationFenced = false;
    private long activeTurnTicket = NO_ACTIVE_TURN;
    /** A returned reply awaits its server commit; new player messages queue behind this reply. */
    private long queuedReplyCommitTicket = NO_ACTIVE_TURN;
    private volatile DispatchOrigin activeTurnOrigin = DispatchOrigin.untagged();
    /** Requester frozen when the latest model command line was dispatched; give/get read it (M1). */
    private volatile String commandRequester;
    private boolean enabled = true;

    // seperating these to be safe:
    private boolean isGreetingResponse = true;
    private boolean shouldIgnoreGreetingDance = true;

    /** Latest prompting username from the current batch (prompter-pays billing). */
    private String chainInitiatorUsername;

    // --- Phase B3: per-turn RAG prompt cache ---
    /** Most recent retrieval hits; reused when the goal text is short or the batch has no user message. */
    private List<RetrievalHit> cachedRetrievalHits = List.of();
    /** Hash of the last injected tool-id set; used to skip redundant system-prompt rewrites. */
    private int cachedPromptIdHash = 0;

    // --- Prefix-cache restructure: per-turn RAG command block relocated to the user tail ---
    /**
     * The RAG command block to inject into THIS turn's latest user message ({@code validCommands} key).
     * Carries either the shortlist or full fallback, including greeting controls. Null only when
     * live RAG is disabled. Cleared per turn in {@link #resetB5TurnState()}.
     */
    private String pendingValidCommandsBlock = null;
    private RagPromptBuilder.FullCommandCatalog pendingFullCommandCatalog;
    private RagPromptBuilder.Guidance activeGuidance = RagPromptBuilder.Guidance.NONE;
    private String activeRagPromptMode = "unselected";
    private String retrievalQuery;
    /**
     * Session-scoped cache of the last built RAG block string (NOT reset per turn). Reused by the
     * churn-gate skip and {@code applyRagPromptFromCache} so those turns can re-supply the same block to
     * the user tail without rebuilding (and without leaving the model with an empty command set).
     */
    private String cachedValidCommandsBlock = null;

    // --- Prefix-cache restructure: status locals captured once per turn for follow-up tail rebuilds ---
    /** World/agent status and reminders captured once for follow-up tail rebuilds. */
    private String turnWorldStatus = "";
    private String turnAgentStatus = "";
    private Optional<String> turnReminderString = Optional.empty();
    /**
     * The per-turn currentMood block (already-bounded {@code toPromptString()}), resolved once per turn
     * gated on {@code enableCompanionMood}, so deep-check / post-decision retry follow-up tail rebuilds
     * reuse the same value. {@link Optional#empty()} when the flag is off (tail byte-identical). Reset in
     * {@link #resetB5TurnState()}. TAIL ONLY — must never enter the static system block (prefix-cache).
     */
    private Optional<String> turnCurrentMood = Optional.empty();
    private String localWaypointLead;
    private String waypointReference = "";
    private Optional<WaypointPromptContext.Snapshot> turnWaypoints = Optional.empty();
    /** Suppress repeated warnings when the RAG index is not yet initialised for this bot. */
    private boolean ragFallbackWarnedOnce = false;
    /** True once live RAG may have replaced the full system prompt during this session. */
    private boolean liveRagManagedSystemPrompt = false;

    // --- Phase B5: per-turn RAG / deep-check state ---
    private List<RetrievalHit> activeRetrievalHits = List.of();
    private Set<String> activePromptToolIds = Set.of();
    private String lastRagGoalText = "";
    private Optional<AliasLearnSuggestion> pendingLearnSuggestion = Optional.empty();
    private int deepCheckAttemptsThisTurn = 0;
    private boolean postDecisionRetryAttempted = false;
    private String lastRagPromptSource = "first_pass";
    /** Audit trigger for alias learning: heuristic_weak, model_requested, post_decision_out_of_top_k. */
    private String lastDeepCheckTriggerReason = "";
    private final RetrievalPromptCache retrievalPromptCache = new RetrievalPromptCache();
    private RetrievalTurnCoordinator retrievalTurn;
    private ToolRetrievalService retrievalService;
    /** Controlled model status for this turn; contains only allowlisted locale IDs and reason codes. */
    private String turnCommandLocaleModelStatus = "";
    /** Session-level player notification dedupe; deliberately not reset on every turn. */
    private String lastPlayerCommandLocaleFallback = "";

    // --- Command decisions (plan W4): advisory ranking of the commands the chat model reads ---
    /**
     * Exchanges and finished actions for the decision request (plan §1.5); recorded only while it may be used. Its
     * context epoch advances at every player/payer/world/task boundary this conversation observes.
     */
    private final CommandDecisionService.ConversationContext decisionContext =
            new CommandDecisionService.ConversationContext();
    /**
     * This turn's context scope; null when the switch is off, a player opted out or no player started the turn. A
     * model command captures it at dispatch, so its finished action is recorded under this turn's scope only.
     */
    private DecisionFactsCollector.Scope turnDecisionScope;
    /** The open decision lease of the turn now processing (closed by the continuation or a cancellation). */
    private volatile DecisionTurnLease activeDecisionLease;
    private TurnContinuation heldRepairTurn;
    /** This turn's prompt was narrowed to a command-decision subset (name-only commands outside the detailed set). */
    private boolean decisionSubsetActive = false;
    private boolean decisionNeedsRepair;
    /** A useful Jev result rules out both automatic and model-requested Deep Check for this turn. */
    private boolean decisionAnswered;
    /** The one guarded full-list recovery of plan §2.3.1 was used this turn. */
    private boolean decisionRecoveryAttempted = false;
    /** Billing key the decision admission captured; recovery requires the same payer. */
    private String decisionTurnBillingKey;
    /**
     * Absolute deadline ({@link System#nanoTime()}) governing a decision turn: the decision bound's deadline plus one
     * chat request's worker bound. A recovery needs one ordinary chat request's time before it; valid only while
     * {@link #decisionSubsetActive} or {@link #decisionRecoveryAttempted} was set by this turn's continuation.
     */
    private long decisionTurnDeadlineNanos;

    /**
     * Command name (normalized, no {@code @}) for which a "finished running" InfoMessage is already
     * queued or awaiting an LLM response. Prevents the same completion from re-triggering API rounds.
     */
    private String commandAwaitingFinishAck = null;
    /** Invalidates queued/in-flight model turns when an authenticated owner stop bypasses the model. */
    private final ConversationTurnGate conversationTurnGate = new ConversationTurnGate();
    /** Matching billing-bucket request, retained so owner stop can retire only this bot's HTTP worker. */
    private LLMCompleter activeLlmCompleter;
    private LLMCompleter.Submission activeLlmSubmission;
    /** Stops unchanged command-error feedback from opening an unbounded chain of billed decision turns. */
    private final RepeatedCommandFailureGuard repeatedCommandFailureGuard = new RepeatedCommandFailureGuard();
    private final SchematicLookupEpisode schematicLookupEpisode = new SchematicLookupEpisode();
    /** Per-bot ownership for model-emitted command receipts; never shared across conversations. */
    private final ModelCommandReceiptLedger modelCommandReceiptLedger = new ModelCommandReceiptLedger();

    /**
     * Consecutive LLM JSON parse failures since the last successful parse. Bounds the
     * "resend valid JSON" retry loop so a model that keeps emitting unparseable output does not
     * spin forever (DESIGN.md §3 reporting must not turn into an infinite re-prompt). Reset to 0 on
     * any successful response in {@link #handleLlmResponse}.
     */
    private int consecutiveParseFailures = 0;

    /** Max consecutive parse-failure re-prompts before giving up this chain and notifying the player only. */
    private static final int MAX_PARSE_RETRY = 2;

    /** Model-facing re-prompt queued after a JSON parse failure (raw English; never keyed). */
    static final String PARSE_RETRY_MESSAGE =
            "Your previous reply could not be read because it was not valid JSON. "
            + "Resend ONLY a single valid JSON object with the \"message\" and \"command\" fields, "
            + "no extra text, no markdown code fences.";

    /**
     * The queued JSON parse-failure retry and the feature of the turn that failed, so the retry turn keeps that
     * feature even when other non-player notes are batched with it. Set by {@link #recordParseRetry}; cleared when
     * the batch holding the retry is taken ({@link #beginTurn}) and by {@link #invalidateProcessingTurn}.
     */
    private ParseRetryCarry pendingParseRetry = null;

    /**
     * Transient (no NBT): how many consecutive non-silent replies this bot has made to peer
     * (CharacterMessage) turns without an intervening human/owner turn. Drives the count-aware
     * peer-talk reminder ({@link #getReminderStringFromLastEvent}). Reset on human activity; credited
     * (reset) when the bot chooses silence. See masterplan/peer-talk-restraint-plan.md.
     */
    private int consecutivePeerReplies = 0;

    /**
     * Per-bot TTS pacing: nanoTime() after which this specific bot is allowed to start a new
     * LLM/conversation round. Replaces the previous server-wide TTS lock so other bots can be
     * processed while this one is still "speaking" client-side.
     */
    private volatile long ttsCooldownUntilNanos = 0L;

    /**
     * Transient peer-talk gate (Option A): {@link #peerTalkNanoTime()} before which this bot's next
     * peer-only turn waits. {@code 0L} = not armed; only the enabled path in
     * {@link #recordPeerTurnOutcome} sets it. See masterplan/companion-conversation-plan.md Workstream 2.
     */
    private volatile long peerReplyCooldownUntilNanos = 0L;

    /** Approx TTS characters/second (matches TTSManager). */
    private static final int TTS_CHARS_PER_SECOND = 25;

    // --- Bodylang TTS-timed gestures: per-message marker state ---
    /**
     * Ordered, VALID-ONLY body-language boundaries for THIS bot's most recent message. Built by
     * {@link MarkerParser} in {@link #handleLlmResponse} and overwritten each message. This is the
     * authoritative server-side list the {@code segment_done} handler indexes into (by the same
     * valid-only numbering used on the wire), and that the fallback timer fires from. Invalid markers
     * are NOT stored here — they are reported to both audiences at parse time and never fire.
     */
    private volatile List<MarkerParser.SegmentBoundary> pendingSegmentActions = List.of();
    /** One both-audience gesture-suppression report per parsed model response. */
    private final TurnOnceGate gestureSuppressionReportGate = new TurnOnceGate();

    static final class TurnOnceGate {
        private boolean claimed;

        synchronized boolean claim() {
            if (claimed) {
                return false;
            }
            claimed = true;
            return true;
        }

        synchronized void reset() {
            claimed = false;
        }
    }
    /**
     * The stripped text split at marker positions for THIS bot's most recent message (the wire chunk
     * list). Read by {@link AgentSideEffects#onEntityMessage} to build the {@code stream_tts} payload.
     */
    private volatile List<String> pendingChunks = List.of();
    /**
     * Raw tokens of INVALID markers from the most recent message (e.g. {@code "wave"}). Reported to
     * the model here at parse time (InfoMessage) and to the player in {@code onEntityMessage}
     * (Workstream 6 player-facing line). Overwritten each message; empty when all markers were valid.
     */
    private volatile List<String> pendingInvalidMarkers = List.of();
    /**
     * Per-bot fallback-timer cancel hook. Set by the WS4 dispatch path (server-side) when the safety
     * timer is scheduled; invoked by {@link #cancelFallbackTimer()} when {@code message_done} arrives so
     * a late prompter ACK does not double-clear / double-fire. {@code null} when no timer is pending.
     */
    private volatile Runnable fallbackTimerCancel = null;

    public AgentConversationData(PlayerEngineController mod) {
        this.mod = mod;
    }

    public String getChainInitiatorUsername() {
        return chainInitiatorUsername;
    }

    /**
     * The player whose turn issued the model command line now running, or {@code null} when no player
     * started that turn (M1). Unlike the chain initiator it never carries an earlier requester into a turn
     * that no player started, so an untargeted {@code give} cannot go to an earlier requester.
     */
    public String getCommandRequester() {
        return commandRequester;
    }

    /** Set by the model command dispatch right before the command line runs. */
    void setCommandRequester(String username) {
        commandRequester = username;
    }

    /**
     * The player who asked in one slice (M1), apart from its relay/billing initiator: a tagged slice carries
     * the requester its event was tagged with (command feedback: the reported command's requester; nobody
     * for a system-only command), an untagged slice its last player message. Never the chain initiator.
     */
    static String turnRequester(DispatchSlice slice) {
        String requester = slice.tagged() ? slice.commandRequester() : slice.lastUserUsername();
        return requester == null || requester.isBlank() ? null : requester;
    }

    /**
     * Immutable runtime-only origin captured for one ordinary queue turn. {@code feature} is the
     * {@code player2-resource} key every model request of this turn carries (initial dispatch, deep-search
     * handoff and post-decision retry alike). {@code username} is the relay/billing origin;
     * {@code requester} is the separate player who asked (M1), null for a system-only turn.
     */
    record DispatchOrigin(boolean tagged, String username, boolean commandFeedback, Player2Feature feature,
            @Nullable String requester, long request) {
        DispatchOrigin {
            Objects.requireNonNull(feature, "feature");
        }

        DispatchOrigin(boolean tagged, String username, boolean commandFeedback, Player2Feature feature,
                @Nullable String requester) {
            this(tagged, username, commandFeedback, feature, requester, 0L);
        }

        DispatchOrigin(boolean tagged, String username, boolean commandFeedback, Player2Feature feature) {
            this(tagged, username, commandFeedback, feature, null);
        }

        /** Derives the feature from {@code commandFeedback}: Doing Tasks for command feedback, else Chat. */
        DispatchOrigin(boolean tagged, String username, boolean commandFeedback) {
            this(tagged, username, commandFeedback, featureForCommandFeedback(commandFeedback));
        }

        static DispatchOrigin untagged() {
            return new DispatchOrigin(false, null, false, Player2Feature.CHAT_AND_PERSONALITY);
        }
    }

    /**
     * One model command line's frozen terminal callback and the requester give/get read while it runs (M1).
     * {@code stopped}: the player has stopped her since the line was accepted, so it must not start any more.
     */
    record ModelCommandDispatch(Consumer<CommandExecutionStopReason> callback, @Nullable String requester,
            com.player2.playerengine.autonomy.AutonomyRun run, java.util.function.BooleanSupplier stopped) {}

    private static Player2Feature featureForCommandFeedback(boolean commandFeedback) {
        return commandFeedback ? Player2Feature.DOING_TASKS : Player2Feature.CHAT_AND_PERSONALITY;
    }

    /**
     * A queued parse-failure retry with the feature and the requester (M1) of the turn whose reply could not be
     * parsed, so the retry turn keeps both.
     */
    record ParseRetryCarry(Event.InfoMessage retryEvent, Player2Feature feature, @Nullable String requester) {
        ParseRetryCarry {
            Objects.requireNonNull(retryEvent, "retryEvent");
            Objects.requireNonNull(feature, "feature");
        }

        ParseRetryCarry(Event.InfoMessage retryEvent, Player2Feature feature) {
            this(retryEvent, feature, null);
        }
    }

    static ParseRetryCarry parseRetryCarry(Event.InfoMessage retry, DispatchOrigin failedTurn) {
        Objects.requireNonNull(failedTurn, "failedTurn");
        return new ParseRetryCarry(retry, failedTurn.feature(), failedTurn.requester());
    }

    /**
     * The feature of one selected batch. A carried parse retry keeps the failed turn's feature when the batch
     * holds that exact retry event and no player message (other non-player notes batched with it don't matter);
     * otherwise command feedback is Doing Tasks and everything else Chat and Personality.
     */
    static Player2Feature featureForTurn(DispatchSlice slice, Collection<? extends Event> batch,
            @Nullable ParseRetryCarry carry) {
        Objects.requireNonNull(slice, "slice");
        if (carryApplies(batch, carry)) {
            return carry.feature();
        }
        return featureForCommandFeedback(slice.commandFeedback());
    }

    /** The batch's requester (M1): a retry batch with no player message keeps the failed turn's requester. */
    static @Nullable String requesterForTurn(DispatchSlice slice, Collection<? extends Event> batch,
            @Nullable ParseRetryCarry carry) {
        Objects.requireNonNull(slice, "slice");
        return carryApplies(batch, carry) ? carry.requester() : turnRequester(slice);
    }

    private static boolean carryApplies(Collection<? extends Event> batch, @Nullable ParseRetryCarry carry) {
        return carry != null && batch != null && containsSameEvent(batch, carry.retryEvent())
                && batch.stream().noneMatch(event -> event instanceof Event.UserMessage);
    }

    /** One selected turn: the head slice, the events taken for it, its frozen origin, and whether it took the carry. */
    record TurnSelection(DispatchSlice slice, Deque<Event> events, DispatchOrigin origin, boolean carryConsumed) {
    }

    /**
     * Today's selection steps on a plain deque: select the head slice, take it, freeze its origin with the
     * feature from {@link #featureForTurn}. Returns {@code null} (queue untouched) when nothing is selectable.
     */
    static @Nullable TurnSelection selectTurn(Deque<Event> queue, String chainInitiator,
            @Nullable ParseRetryCarry carry) {
        DispatchSlice slice = selectDispatchSlice(queue, chainInitiator);
        if (slice.count() <= 0) {
            return null;
        }
        Deque<Event> events = takeDispatchSlice(queue, slice.count());
        DispatchOrigin origin = freezeSelectedTurnOrigin(slice, featureForTurn(slice, events, carry),
                requesterForTurn(slice, events, carry));
        boolean carryConsumed = carry != null && containsSameEvent(events, carry.retryEvent());
        return new TurnSelection(slice, events, origin, carryConsumed);
    }

    /** The feature every model request of the active turn carries. */
    static Player2Feature featureForDispatch(DispatchOrigin activeOrigin) {
        return activeOrigin == null ? Player2Feature.CHAT_AND_PERSONALITY : activeOrigin.feature();
    }

    private static boolean containsSameEvent(Iterable<? extends Event> events, Event target) {
        for (Event event : events) {
            if (event == target) {
                return true;
            }
        }
        return false;
    }

    /**
     * The started turn returned by {@link #beginTurn}. {@code consumedCarry} is the parse-retry carry this batch
     * took (or {@code null}); a history-admission retry hands it back so the re-selected batch keeps its feature.
     */
    record TurnStart(long ticket, DispatchSlice slice, Deque<Event> events, DispatchOrigin origin,
            @Nullable ParseRetryCarry consumedCarry) {
        boolean decisionPlayerTurn() {
            // The frozen billing origin is always tagged. Only the selected queue slice
            // distinguishes a player message from attributed feedback or a system turn.
            return consumedCarry == null && !slice.tagged() && !slice.commandFeedback()
                    && slice.lastUserUsername() != null;
        }
    }

    /**
     * Pure head-slice result shared by dispatcher billing preview and process. {@code commandRequester} is the
     * requester a tagged event carries (M1), never the relay initiator; null for untagged slices.
     */
    record DispatchSlice(
            int count,
            boolean tagged,
            String originUsername,
            String lastUserUsername,
            String relayInitiator,
            boolean commandFeedback,
            String commandRequester, long request) {
        DispatchSlice(int count, boolean tagged, String originUsername, String lastUserUsername,
                String relayInitiator, boolean commandFeedback, String commandRequester) {
            this(count, tagged, originUsername, lastUserUsername, relayInitiator, commandFeedback, commandRequester, 0L);
        }
    }

    /**
     * Selects only the FIFO head origin slice. A tagged InfoMessage is one isolated event, while the
     * legacy untagged prefix ends immediately before the next tagged event.
     */
    static DispatchSlice selectDispatchSlice(Iterable<Event> events, String existingChainInitiator) {
        if (events == null) {
            return new DispatchSlice(0, false, null, null, existingChainInitiator, false, null);
        }
        int count = 0;
        long request = 0L;
        String lastUser = null;
        for (Event event : events) {
            if (count == 0 && event instanceof Event.InfoMessage info) {
                boolean commandFeedback = isCommandFeedbackMessage(info.message());
                if (info.dispatchOriginTagged() || commandFeedback) {
                    boolean tagged = info.dispatchOriginTagged();
                    String relay = tagged ? info.dispatchOriginUsername() : existingChainInitiator;
                    return new DispatchSlice(1, tagged, info.dispatchOriginUsername(), null,
                            relay, commandFeedback, info.commandRequester(), info.request());
                }
            }
            if (count > 0 && event instanceof Event.InfoMessage info && info.dispatchOriginTagged()) {
                break;
            }
            count++;
            if (event instanceof Event.InfoMessage info) request = Math.max(request, info.request());
            if (event instanceof Event.UserMessage user) {
                lastUser = user.userName();
            }
        }
        return new DispatchSlice(count, false, null, lastUser,
                lastUser != null ? lastUser : existingChainInitiator, false, null, request);
    }

    /**
     * Freezes the initiator resolved for one selected model slice. Explicitly
     * tagged InfoMessage slices preserve their tagged-null state; every legacy
     * slice is promoted to an isolated runtime tag so a delayed command result
     * cannot merge into a later user's batch.
     */
    static DispatchOrigin freezeSelectedTurnOrigin(DispatchSlice slice) {
        Objects.requireNonNull(slice, "slice");
        return freezeSelectedTurnOrigin(slice, featureForCommandFeedback(slice.commandFeedback()));
    }

    /** As {@link #freezeSelectedTurnOrigin(DispatchSlice)} with the feature chosen by {@link #featureForTurn}. */
    static DispatchOrigin freezeSelectedTurnOrigin(DispatchSlice slice, Player2Feature feature) {
        return freezeSelectedTurnOrigin(slice, feature, turnRequester(slice));
    }

    /**
     * Only the relay/billing username is promoted from the relay initiator; the requester stays the slice's
     * own (M1), so a system-only turn keeps an explicitly absent requester.
     */
    static DispatchOrigin freezeSelectedTurnOrigin(DispatchSlice slice, Player2Feature feature,
            @Nullable String requester) {
        Objects.requireNonNull(slice, "slice");
        return new DispatchOrigin(true,
                slice.tagged() ? slice.originUsername() : slice.relayInitiator(),
                slice.commandFeedback(), feature, requester, slice.request());
    }

    /** True only while dispatching a model response whose selected event is command feedback. */
    boolean activeTurnIsAutomaticRecovery() {
        return activeTurnOrigin.commandFeedback();
    }

    /** Moves exactly one selected slice into a local deque, retaining every later event in the source. */
    private static Deque<Event> takeDispatchSlice(Deque<Event> source, int count) {
        Deque<Event> selected = new ArrayDeque<>(Math.max(1, count));
        for (int i = 0; i < count; i++) {
            Event event = source.pollFirst();
            if (event == null) break;
            selected.addLast(event);
        }
        return selected;
    }

    static void restoreDispatchSliceForRetry(Deque<Event> destination, Deque<Event> unconsumedSuffix) {
        while (!unconsumedSuffix.isEmpty()) {
            destination.addFirst(unconsumedSuffix.pollLast());
        }
    }

    /**
     * Captures this turn's explicit origin and cancellation watermark before model command execution.
     * The returned callback is terminally one-shot, never rereads mutable chain initiator state, and
     * cannot reopen this conversation after a later cancellation.
     */
    synchronized Consumer<CommandExecutionStopReason> captureCommandExecutionCallback() {
        return captureModelCommandDispatch().callback();
    }

    /**
     * Freezes one model command line from a single active-origin snapshot: its terminal callback (whose
     * feedback is tagged with that origin's relay user and requester) and the requester give/get read (M1).
     */
    synchronized ModelCommandDispatch captureModelCommandDispatch() {
        DispatchOrigin frozen = activeTurnOrigin;
        var run = acceptedAutonomyRun;
        var capturedPulse = run == AutonomyRun.NONE ? null : autonomyPulse();
        // A stop that came after the reply was accepted counts, too.
        long cancellationWatermark = acceptedCommandWatermark >= 0L
                ? acceptedCommandWatermark : conversationTurnGate.captureCancellationWatermark();
        // Decision provenance is frozen here too: the finished action is recorded under the dispatching turn's scope
        // only (null when that turn had none), never under whoever spoke last.
        DecisionFactsCollector.Scope dispatchScope = turnDecisionScope;
        // F2 (ZAR-656 R11, ZAR-669 S5): each captured command is its own identity: it owns its start time, its one
        // terminal row and the codes of the runs its own dispatch starts; overlapping commands never share them
        long telemetryStartedNanos = System.nanoTime();
        TaskOutcomeTelemetry.Command telemetryCommand = null;
        try {
            telemetryCommand = TaskOutcomeTelemetry.commandStarted(telemetryBotUuid());
        } catch (Throwable ignored) {
            // telemetry never affects command dispatch
        }
        TaskOutcomeTelemetry.Command command = telemetryCommand;
        if (command != null && Player2ServerConfigHolder.get().isEnableCommandDecisions()) {
            // The task boundaries this command's dispatch scope causes belong to this conversation's interaction chain
            // while the context epoch stays the current one; any other boundary is a task change (plan §1.5).
            decisionContext.ownDispatch(command);
        }
        Consumer<CommandExecutionStopReason> callback = oneShotCommandExecutionCallback(frozen, (reason, origin) -> {
            // the command's one F2 row is owned by this one-shot terminal: recorded once, also when the conversation
            // drops the completion below as stale (the command did end; only its feedback is discarded)
            recordCommandOutcomeTelemetry(reason, telemetryStartedNanos, command);
            onCommandFinishIfCurrent(reason, origin, cancellationWatermark, dispatchScope, run, capturedPulse);
        });
        // the dispatch (AgentSideEffects) recognises the command by its callback and runs it in its scope
        return new ModelCommandDispatch(command == null ? callback : TaskOutcomeTelemetry.owned(command, callback),
                frozen.requester(), run, () -> !conversationTurnGate.acceptsCancellationWatermark(cancellationWatermark));
    }

    /** Drops a delayed completion captured before cancellation before it can mutate or wake this conversation. */
    private synchronized void onCommandFinishIfCurrent(
            CommandExecutionStopReason stopReason,
            DispatchOrigin origin,
            long cancellationWatermark,
            @Nullable DecisionFactsCollector.Scope dispatchScope,
            com.player2.playerengine.autonomy.AutonomyRun run, @Nullable AutonomyPulse capturedPulse) {
        // Terminal cleanup cannot depend on a current conversation or optional feedback work.
        // The pulse ignores a dropped run; the service still retries an unsaved order removal.
        if (run != AutonomyRun.NONE && !autonomyRunWasRefused(capturedPulse, run)) {
            AutonomyService.ended(run, autonomyEndNote(run, capturedPulse, stopReason));
        }
        if (lifecycleClosed || relocationFenced
                || !conversationTurnGate.acceptsCancellationWatermark(cancellationWatermark)) {
            LOGGER.info("Discarding stale command completion after conversation cancellation");
            return;
        }
        onCommandFinish(stopReason, origin, dispatchScope, run, capturedPulse);
    }

    static Consumer<CommandExecutionStopReason> oneShotCommandExecutionCallback(
            DispatchOrigin frozen, BiConsumer<CommandExecutionStopReason, DispatchOrigin> terminal) {
        Objects.requireNonNull(frozen, "frozen");
        Objects.requireNonNull(terminal, "terminal");
        AtomicBoolean consumed = new AtomicBoolean(false);
        return reason -> {
            if (reason != null && consumed.compareAndSet(false, true)) {
                terminal.accept(reason, frozen);
            }
        };
    }

    /** Test/bridge seam that uses the same selector-to-origin freeze as process(). */
    static Consumer<CommandExecutionStopReason> oneShotCommandExecutionCallbackForSlice(
            DispatchSlice slice, BiConsumer<CommandExecutionStopReason, DispatchOrigin> terminal) {
        return oneShotCommandExecutionCallback(freezeSelectedTurnOrigin(slice), terminal);
    }

    /** Valid-only ordered boundaries for the most recent message (segment_done indexes into this). */
    public List<MarkerParser.SegmentBoundary> getPendingSegmentActions() {
        return pendingSegmentActions;
    }

    /** Returns true only for the first gesture suppression in the current response. */
    public boolean claimGestureSuppressionReport() {
        return gestureSuppressionReportGate.claim();
    }

    /** Wire chunk list for the most recent message (read by onEntityMessage for the stream_tts payload). */
    public List<String> getPendingChunks() {
        return pendingChunks;
    }

    /** Invalid marker tokens from the most recent message (player-facing reporting in onEntityMessage). */
    public List<String> getPendingInvalidMarkers() {
        return pendingInvalidMarkers;
    }

    /**
     * Register a cancel hook for the WS4 server-side fallback timer (keyed by this bot). Replaces any
     * previously pending hook (a new dispatch supersedes the old timer).
     */
    public void setFallbackTimerCancel(Runnable cancel) {
        this.fallbackTimerCancel = cancel;
    }

    /**
     * Cancel the pending fallback timer if one is registered (idempotent). Called from the
     * {@code message_done} handler so the prompter ACK pre-empts the liveness backstop.
     */
    public void cancelFallbackTimer() {
        Runnable c = this.fallbackTimerCancel;
        this.fallbackTimerCancel = null;
        if (c != null) {
            c.run();
        }
    }

    /**
     * Workstream 6: reflect a partial-speech (degraded {@code message_done}) outcome into the MODEL's
     * feedback channel so the AI knows some of its speech did not play and cannot claim full success
     * (DESIGN.md §3). The player-facing line is broadcast separately at the {@code message_done} site.
     */
    public void reportPartialSpeechToModel() {
        onCommandReport(
                "Note: part of your spoken reply did not play for the listener (a TTS chunk failed). "
                + "Do not claim you said everything; if it matters, you may briefly restate the key point.",
                mod == null ? AutonomyRun.NONE : mod.currentAutonomyRun());
    }

    // ## Processing

    // 0 => should not process,
    // otherwise gives a number that increases based on higher priority
    // (for now it is #ns from last processing time)
    public long getTtsCooldownUntilNanos() {
        return ttsCooldownUntilNanos;
    }

    // --- Peer-talk restraint: deterministic fallback gate (Option A), off by default ---
    // The primary mechanism stays model-driven (consecutivePeerReplies + the count-aware reminder). When
    // peerTalkRestraintHardGateEnabled is on, the reply that brings the streak to the threshold arms
    // peerReplyCooldownUntilNanos (recordPeerTurnOutcome); getPriority() then returns 0 for a peer-only head
    // slice until the cooldown ends. Delay, never drop: the message stays queued and is protected from
    // capacity eviction (addEventToQueue). A queued person's message disables the wait. Options B/C are
    // not wired. See masterplan/companion-conversation-plan.md Workstream 2.
    public long getPriority() {
        if (lifecycleClosed || relocationFenced) {
            return 0;
        }
        if (!enabled || isProcessing || !hasDispatchableEvents(eventQueue)) {
            return 0;
        }
        // Work gate (staging-only feature): a reserved companion starts no new model turn.
        if (!CompanionWorkGate.allowsOrdinaryWork(this)) {
            return 0;
        }
        // Self-pace: don't start a new LLM round while this bot's last response is still
        // being spoken client-side.
        if (System.nanoTime() < ttsCooldownUntilNanos) {
            return 0;
        }
        // Listener-pace: defer until another bot's line at the head of the queue has finished
        // playing (estimated cooldown on the sender, or early-clear via tts_playback_done ACK).
        Event head = eventQueue.peek();
        if (head instanceof Event.CharacterMessage charMsg) {
            AgentConversationData sender = charMsg.sendingCharacterData();
            if (!sender.getUUID().equals(getUUID())
                    && System.nanoTime() < sender.getTtsCooldownUntilNanos()) {
                return 0;
            }
        }
        // Peer-talk gate: a peer-only turn waits out the armed cooldown. Never holds a person (see isPeerGateHolding).
        if (isPeerGateHolding()) {
            return 0;
        }
        return System.nanoTime() - lastProcessTime;
    }

    /** Clock for the peer-talk gate (self-tests override; deliberately not {@link #decisionNanoTime}). */
    long peerTalkNanoTime() {
        return System.nanoTime();
    }

    private boolean isPeerGateHolding() {
        return isPeerGateHolding(eventQueue);
    }

    /**
     * True only when the gate is enabled and armed, the cooldown has not ended, no {@link Event.UserMessage} is
     * queued anywhere, and the head dispatch slice is peer-only. The setting is read live, so turning it off
     * releases at once. With the gate never armed this is always false.
     */
    private boolean isPeerGateHolding(Deque<Event> queue) {
        if (peerReplyCooldownUntilNanos == 0L) {
            return false;
        }
        for (Event event : queue) {
            if (event instanceof Event.UserMessage) {
                return false;
            }
        }
        return isPeerGateCooldownActive() && isPeerOnlyHeadSlice(queue, chainInitiatorUsername);
    }

    /** Gate enabled (read live), armed, and its cooldown not yet over. Always false when never armed. */
    private boolean isPeerGateCooldownActive() {
        long until = peerReplyCooldownUntilNanos;
        return until != 0L
                && Player2ServerConfigHolder.get().isPeerTalkRestraintHardGateEnabled()
                && peerTalkNanoTime() - until < 0L;
    }

    /** Pure: the head dispatch slice holds no person, is untagged, is not command feedback and ends with a peer line. */
    static boolean isPeerOnlyHeadSlice(Deque<Event> queue, String chainInitiator) {
        DispatchSlice slice = selectDispatchSlice(queue, chainInitiator);
        if (slice.count() <= 0 || slice.lastUserUsername() != null || slice.tagged() || slice.commandFeedback()) {
            return false;
        }
        Event last = null;
        int index = 0;
        for (Event event : queue) {
            if (index++ >= slice.count()) {
                break;
            }
            last = event;
        }
        return last instanceof Event.CharacterMessage;
    }

    /**
     * Peer-talk bookkeeping after a turn (counter rules unchanged; arms/clears the Option-A cooldown). The
     * increment for a substantive peer reply happens at dispatch; this runs once in the reply's finally.
     */
    void recordPeerTurnOutcome(boolean isPeerTurn, boolean substantiveReply) {
        if (!isPeerTurn) {
            consecutivePeerReplies = 0;
            peerReplyCooldownUntilNanos = 0L;
            return;
        }
        if (!substantiveReply) {
            LOGGER.debug("peer_talk_silence bot={} streak_before={}", getName(), consecutivePeerReplies);
            consecutivePeerReplies = 0;
            peerReplyCooldownUntilNanos = 0L;
            return;
        }
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.get();
        if (cfg.isPeerTalkRestraintHardGateEnabled()
                && consecutivePeerReplies >= cfg.getPeerTalkRestraintGateThresholdClamped()) {
            long until = peerTalkNanoTime()
                    + (long) (cfg.getPeerTalkRestraintCooldownSecondsClamped() * 1_000_000_000L);
            peerReplyCooldownUntilNanos = until == 0L ? 1L : until;
            LOGGER.debug("peer_talk_gate_armed bot={} streak={}", getName(), consecutivePeerReplies);
        }
    }

    /**
     * Capacity eviction for the event queue. Unprotected it is exactly {@code removeFirst()}. Protected, it
     * evicts the oldest event that is neither a {@link Event.CharacterMessage} nor a {@link Event.UserMessage}:
     * capacity is never taken from a person to protect a peer line. If there is none it removes nothing and
     * admits over the cap (bounded by the cooldown; a queued person also releases the gate, so dispatch drains it).
     */
    static void evictForCapacity(Deque<Event> queue, boolean protectPeerMessages) {
        if (!protectPeerMessages) {
            queue.removeFirst();
            return;
        }
        Iterator<Event> it = queue.iterator();
        while (it.hasNext()) {
            Event candidate = it.next();
            if (!(candidate instanceof Event.CharacterMessage) && !(candidate instanceof Event.UserMessage)) {
                it.remove();
                return;
            }
        }
    }

    /**
     * Read-only billing snapshot for the next dispatch round. Mirrors the initiator selection
     * used inside {@link #process} so the bucket key the dispatcher picks matches the eventual
     * API call. Side-effect free; safe to call from the conversation dispatch loop.
     */
    public synchronized Player2PayerResolution.ApiBillingContext previewBilling() {
        String relayInitiator = selectDispatchSlice(eventQueue, chainInitiatorUsername).relayInitiator();
        if (eventQueue.peekFirst() instanceof Event.CharacterMessage peer && peer.autonomyHop() >= 0) {
            relayInitiator = mod.getStableOwnerName().orElse(null);
        }
        if (eventQueue.isEmpty() && autonomyDue()) relayInitiator = autonomyPayerName();
        return Player2PayerResolution.resolve(mod, relayInitiator,
                mod.getPlayer2APIService().getClientId());
    }

    public AutonomyPulse autonomyPulse() {
        if (mod == null || mod.getCompanionOwnerUuid() == null || mod.getCompanionCharacterId() == null
                || mod.getPlayer() == null || mod.getPlayer().getServer() == null) return null;
        return AutonomyService.pulse(mod.getPlayer().getServer(), mod.getCompanionOwnerUuid(),
                mod.getCompanionCharacterId().value());
    }

    private String autonomyPayerName() {
        var run = autonomyPulse().continuation();
        return run == AutonomyRun.NONE ? mod.getStableOwnerName().orElse(null) : run.payerName();
    }

    public synchronized boolean autonomyDue() {
        var pulse = autonomyPulse();
        return !lifecycleClosed && !relocationFenced && enabled && !isProcessing && eventQueue.isEmpty()
                && pulse != null && pulse.due(autonomyTick);
    }

    public long autonomyDueSince() { return autonomyDueSince; }

    public boolean hasRealTurnReady() {
        return getPriority() > 0 && eventQueue.stream().anyMatch(event -> !(event instanceof Event.CharacterMessage peer)
                || peer.autonomyHop() < 0);
    }

    /** Drops what this player said and no turn has taken yet: they turned AI chat off. */
    public void dropQueuedMessagesFrom(UUID player) {
        eventQueue.removeIf(event -> event instanceof Event.UserMessage said
                && player.equals(said.authenticatedUserUuid()));
    }

    private void deferQueuedAutonomousPeers(AutonomyPulse pulse) {
        if (pulse == null) return;
        eventQueue.removeIf(event -> {
            if (event instanceof Event.CharacterMessage peer && peer.autonomyHop() >= 0) {
                pulse.heard(peer.speaker(), peer.message());
                return true;
            }
            return false;
        });
    }

    /** Server thread. Conversation is always acquired before any pulse method. Also runs while off. */
    public synchronized void tickAutonomy(long serverTick) {
        autonomyTick = serverTick;
        if (ownerSeenDistance >= 0 && !ownerInThisDimension()) ownerSeenDistance = -1; // a gap is not movement
        var pulse = autonomyPulse();
        if (pulse == null) {
            gateSpawnGreeting();
            return;
        }
        if (spawnedBeforeBinding) {
            pulse.enter(AutonomyPulse.Entry.SPAWNED);
            spawnedBeforeBinding = false;
        }
        MinecraftServer server = mod.getPlayer().getServer();
        UUID owner = mod.getCompanionOwnerUuid();
        String character = mod.getCompanionCharacterId().value();
        boolean on = AutonomyService.effective(server, owner, character);
        boolean active = enabled && !lifecycleClosed && !relocationFenced && mod.isDefaultStateBoundInMemory() && mod.getOwner() != null
                && mod.getPlayer().isAlive() && !mod.getPlayer().isRemoved()
                && server.getPlayerList().getPlayer(owner) != null && CompanionWorkGate.allowsOrdinaryWork(this);
        AutonomyHold external = !active ? AutonomyHold.INACTIVE
                : AutonomyService.setupHeld(server, owner) ? AutonomyHold.SETUP
                : AutonomyService.order(server, owner, character).isPresent() ? AutonomyHold.ORDER : AutonomyHold.NONE;
        if (on && active && !pulse.stopHeld() && !mod.getTaskRunner().isActive()) {
            mod.getTaskRunner().enable();
            pulse.enter(AutonomyPulse.Entry.RUNNER_ON);
        }
        boolean foreground = mod.getUserTaskChain().hasActiveForegroundTask();
        // The user chain also owns cosmetic gestures. Remember a real job through an overlay,
        // but a standalone gesture ending must only resume the existing quiet wait.
        if (foreground && !(mod.getUserTaskChain().getCurrentTask() instanceof com.player2.playerengine.tasks.movement.BodyLanguageTask)) {
            foregroundWasPresent = true;
        } else if (!foreground) {
            if (foregroundWasPresent && pulse.openRun() == AutonomyRun.NONE) pulse.enter(AutonomyPulse.Entry.JOB_ENDED);
            foregroundWasPresent = false;
        }
        boolean idle = !foreground && !isProcessing && eventQueue.isEmpty();
        boolean quiet = idle && active && pulse.openRun() == AutonomyRun.NONE
                && System.nanoTime() >= ttsCooldownUntilNanos
                && mod.getTaskRunner().getCurrentTaskChain() == mod.getDefaultStateChain()
                && mod.getDefaultStateChain().isActive();
        pulse.tick(serverTick, on, external, quiet, idle);
        // Before ConversationManager.process takes this tick's turns; also with autonomy off. After the pulse's tick,
        // which knows whether she may act on her own now (round 8).
        gateSpawnGreeting();
        if (!on || external != AutonomyHold.NONE || pulse.stopHeld()) deferQueuedAutonomousPeers(pulse);
        if (autonomyMessage != null && !on && isProcessing) invalidateProcessingTurn(false, false);
        AutonomyRun cancel = pulse.takeJobToCancel();
        if (cancel != AutonomyRun.NONE) {
            // The end of its own endless job is a cancel, not an unexpected stop: record the reason before the step
            // tracker sees the job stop, or it reports FATAL:task_stopped_without_finish in red to the owner.
            if (mod.getStepExecutorAdapter() instanceof com.player2.playerengine.executor.TaskStepExecutorAdapter adapter) {
                adapter.armPendingChainCancel(com.player2.playerengine.executor.StopReason.CANCELLED_OPERATOR);
            }
            AutonomyRun.inScope(cancel, () -> mod.getUserTaskChain().cancel(mod));
        }
        AutonomyRun unreported = pulse.takeUnreported();
        if (unreported != AutonomyRun.NONE) recordAutonomyFailure(unreported, "ended without a report");
        queuedFinishRuns.keySet().removeIf(event -> !eventQueue.contains(event));
        if (pulse.armed()) {
            var finishes = queuedFinishRuns.entrySet().iterator();
            while (finishes.hasNext()) {
                var finish = finishes.next();
                if (eventQueue.remove(finish.getKey())) {
                    var pending = finish.getValue();
                    pulse.promptWithdrawn(pending.run());
                    if (pendingFinishRun == null || pendingFinishRun == AutonomyRun.NONE
                            || pendingFinishRun.id() <= pending.run().id()) {
                        pendingFinishRun = pending.run();
                        pendingFinishReason = pending.reason();
                        pendingFinishOrigin = pending.origin();
                    }
                    commandAwaitingFinishAck = null;
                }
                finishes.remove();
            }
        }
        if (pulse.finishPromptDue() && pendingFinishReason != null) {
            enqueueAutonomyFallbackFinish(pendingFinishReason, pendingFinishOrigin);
        }
        if (autonomyDue() || getPriority() > 0 && !hasRealTurnReady()) {
            if (autonomyDueSince == Long.MAX_VALUE) autonomyDueSince = serverTick;
        } else autonomyDueSince = Long.MAX_VALUE;
    }

    private record PendingAutonomyFinish(AutonomyRun run, CommandExecutionStopReason reason, DispatchOrigin origin) {}
    private final java.util.Map<Event, PendingAutonomyFinish> queuedFinishRuns = new java.util.LinkedHashMap<>();

    public synchronized void autonomySpawned() {
        var pulse = autonomyPulse();
        if (pulse == null) spawnedBeforeBinding = true;
        else pulse.enter(AutonomyPulse.Entry.SPAWNED);
    }

    /** The authenticated owner's stop phrase does not go through a model turn. */
    public synchronized void stopAutonomyByOwner() {
        var pulse = autonomyPulse();
        if (pulse == null) return;
        pulse.stopped(AutonomyRun.NONE);
        AutonomyService.endOrder(mod.getPlayer().getServer(), mod.getCompanionOwnerUuid(),
                mod.getCompanionCharacterId().value());
    }

    private void processAutonomy(Consumer<Event.CharacterMessage> onCharacterEvent, LLMCompleter completer) {
        processAutonomy(onCharacterEvent, completer, null);
    }

    private void processAutonomy(Consumer<Event.CharacterMessage> onCharacterEvent, LLMCompleter completer,
            Event.CharacterMessage peer) {
        AutonomyPulse pulse = autonomyPulse();
        periodicAutonomy = peer == null;
        if (peer != null && (!pulse.armed() || !pulse.tryCountCall(autonomyTick))) {
            pulse.heard(peer.speaker(), peer.message());
            return;
        }
        long ticket = conversationTurnGate.issueTicket();
        activeTurnTicket = ticket;
        activeTurnAutonomyRevision = pulse.authorityRevision();
        isProcessing = true;
        autonomyMessage = null;
        try {
            resetB5TurnState();
            autonomyMessage = peer == null ? pulse.begin(autonomyTick)
                    : new AutonomyMessage(null, null, null, 0, null, pulse.log().lines(autonomyTick), List.of(),
                            List.of(AutonomyPulse.boundedHeardLine(peer.speaker(), peer.message())));
            autonomyLookups = 0;
            autonomyLookupIds = List.of();
            autonomyBilling = null;
            // Her own periodic decision asks first what she wants, with no commands (round 5).
            autonomyPhase = peer == null && autonomyMessage.requester() == null ? AutonomyPhase.WANT : AutonomyPhase.SINGLE;
            autonomyWant = null;
            helloTurnGreeting = autonomyPhase == AutonomyPhase.WANT && helloWaitsForFreeTime() ? heldSpawnGreeting : null;
            if (helloTurnGreeting != null) helloTried = true;
            autonomySetupStarts = AutonomyService.setupStarts(mod.getPlayer().getServer(), mod.getCompanionOwnerUuid());
            autonomyMemory = Optional.empty();
            outgoingAutonomyHop = peer == null ? 0 : peer.autonomyHop() + 1;
            acceptedAutonomyRun = AutonomyRun.NONE;
            isGreetingResponse = false;
            activeTurnOrigin = new DispatchOrigin(true,
                    autonomyMessage.requester() == null ? mod.getStableOwnerName().orElse(null) : autonomyMessage.payerName(),
                    true, Player2Feature.DOING_TASKS, autonomyMessage.requesterName(), autonomyMessage.request());
            chainInitiatorUsername = activeTurnOrigin.username();
            var billing = Player2PayerResolution.resolve(mod, chainInitiatorUsername, mod.getPlayer2APIService().getClientId());
            mod.getPlayer2APIService().setActiveBillingContext(billing);
            autonomyBilling = billing;
            var stats = pulse.lastMessage();
            LOGGER.info("Autonomy companion={} n={} wait={} calls={} payer={}", mod.getCompanionCharacterId().value(),
                    stats.n(), stats.waitTicks(), stats.recentCalls(), autonomyMessage.requester() == null ? "owner" : "requester");
            if (billing.onlinePayer() == null && !billing.useStoredToken()) {
                failAutonomy(ticket, "no_payer");
                return;
            }
            maybeUpdateRagSystemPrompt(null);
            sendAutonomy(ticket, onCharacterEvent, completer, null, false, null);
        } catch (RuntimeException partialConstruction) {
            if (periodicAutonomy) pulse.turnEnded(AutonomyPulse.Outcome.CALL_FAILED);
            releaseProcessing(ticket);
        }
    }

    /**
     * One autonomy chat call. handoff: a later call of the same turn (the envelope's statuses are kept). Her own
     * decision (owner decision 2026-12-24, round 5) is call 1, what she wants, with no commands, then call 2, the step,
     * with the commands for her want detailed. With a command decision's lease the call is handed over while call 1's
     * request is still active and submitted fresh, carrying the lease's chat-slot reservation, once it was released; the
     * caller closes the lease. True when the call was accepted.
     */
    private boolean sendAutonomy(long ticket, Consumer<Event.CharacterMessage> onCharacterEvent,
            LLMCompleter completer, String lookupResult, boolean handoff, @Nullable DecisionTurnLease decisionLease) {
        boolean submitted = false;
        try {
            submitted = sendAutonomyRequest(ticket, onCharacterEvent, completer, lookupResult, handoff, decisionLease);
            return submitted;
        } finally {
            // A follow-up call (her step, a lookup's) kept its place under the call limit since the reply that asked for
            // it: dated now that it went out, else given back (round 5).
            var pulse = handoff ? autonomyPulse() : null;
            if (pulse != null) {
                if (submitted) pulse.useReservedCall(autonomyTick);
                else pulse.returnReservedCall();
            }
        }
    }

    private boolean sendAutonomyRequest(long ticket, Consumer<Event.CharacterMessage> onCharacterEvent,
            LLMCompleter completer, String lookupResult, boolean handoff, @Nullable DecisionTurnLease decisionLease) {
        boolean lookupAvailable = autonomyLookupAvailable();
        Set<String> hidden = activeTurnOrigin.requester() == null ? AutonomyCommands.PLAYER_ONLY : Set.of();
        var registry = retrievalService == null ? null : retrievalService.getRegistry();
        if (autonomyPhase == AutonomyPhase.WANT) {
            pendingFullCommandCatalog = null;
            pendingValidCommandsBlock = null;
        } else if (autonomyPhase == AutonomyPhase.STEP && (lookupAvailable || !autonomyLookupIds.isEmpty())) {
            pendingFullCommandCatalog = null;
            pendingValidCommandsBlock = RagPromptBuilder.renderWantCommands(registry, mod.getCommandExecutor(), hidden,
                    autonomyLookupIds).block();
        } else if (autonomyPhase == AutonomyPhase.STEP) {
            // No search and no decision: the full list without the hidden commands, as a turn without lookups has it.
            pendingFullCommandCatalog = RagPromptBuilder.renderAutonomyFullCommandCatalog(mod.getCommandExecutor(), hidden);
            pendingValidCommandsBlock = pendingFullCommandCatalog == null
                    ? RagPromptBuilder.renderWantCommands(registry, mod.getCommandExecutor(), hidden, List.of()).block()
                    : pendingFullCommandCatalog.block();
        } else {
            var rendered = RagPromptBuilder.renderAutonomyCommands(registry, cachedRetrievalHits, mod.getCommandExecutor(),
                    hidden, autonomyLookupIds);
            pendingFullCommandCatalog = lookupAvailable ? null
                    : RagPromptBuilder.renderAutonomyFullCommandCatalog(mod.getCommandExecutor(), hidden);
            pendingValidCommandsBlock = pendingFullCommandCatalog == null ? rendered.block() : pendingFullCommandCatalog.block();
        }
        JsonObject envelope = new JsonObject();
        envelope.addProperty("userMessage", autonomyMessage.userMessage(Prompts.nameForPrompt(getCharacter())));
        // A turn started because another companion named this one (no requester, not periodic) is spoken to: it keeps
        // the ordinary system prompt and may answer (fix round 1). Periodic free-time turns are unchanged.
        boolean spokenTo = activeTurnOrigin.requester() == null && !periodicAutonomy;
        envelope.addProperty("autonomy", switch (autonomyPhase) {
            // Round 6: one sentence more when her bag is full or nearly full.
            case WANT -> AutonomyMessage.wantText(com.player2.playerengine.player2api.status.StatusUtils.getFreeMainSlots(mod),
                    mod.isAttackHostilesOn(), helloTurnGreeting != null);
            case STEP -> helloTurnGreeting == null ? AutonomyMessage.stepText(autonomyWant)
                    : AutonomyMessage.stepText(autonomyWant, helloText());
            case SINGLE -> autonomyMessage.autonomyText(lookupAvailable
                    ? AutonomyPulse.MAX_LOOKUPS - autonomyLookups : AutonomyMessage.NO_LOOKUP, spokenTo);
        });
        if (!handoff) {
            observeOwnerAndTime();
            autonomyWorldStatus = WorldStatus.fromMod(mod).toString();
            autonomyAgentStatus = AgentStatus.fromMod(mod).toString();
            autonomyMood = resolveCurrentMoodBlock();
        }
        if (autonomyOwnerLine != null) envelope.addProperty("owner", autonomyOwnerLine);
        if (autonomyTimeLine != null) envelope.addProperty("time", autonomyTimeLine);
        envelope.addProperty("worldStatus", autonomyWorldStatus);
        envelope.addProperty("agentStatus", autonomyAgentStatus);
        if (pendingValidCommandsBlock != null) envelope.addProperty("validCommands", pendingValidCommandsBlock);
        envelope.addProperty("lastActions", String.join("\n", autonomyMessage.lastActions()));
        envelope.addProperty("reports", String.join("\n", autonomyReports()));
        envelope.addProperty("heardNearby", String.join("\n", autonomyMessage.heardNearby()));
        if (lookupResult != null) envelope.addProperty("lookupResult", lookupResult);
        String query = lastPlayerText != null && !lastPlayerText.isBlank() ? lastPlayerText
                : lastAutonomyLine != null && !lastAutonomyLine.isBlank() ? lastAutonomyLine : autonomyMessage.lastCommand();
        if (!handoff) autonomyMemory = resolveMemoryBlock(query);
        autonomyMemory.ifPresent(value -> envelope.addProperty("memory", value));
        autonomyMood.ifPresent(value -> envelope.addProperty("currentMood", value));
        mod.getAIPersistantData().additionalPromptBlock().ifPresent(value -> envelope.addProperty("additionalPrompt", value));
        ConversationHistory request = responseHistoryData().copyForAutonomy(envelope, pendingFullCommandCatalog,
                activeTurnOrigin.requester() == null && periodicAutonomy, autonomyPhase == AutonomyPhase.WANT);
        if (request == null) {
            failAutonomy(ticket, Player2FailureMessages.PREFIX + "request_too_large");
            return false;
        }
        boolean submitted;
        // The completer's monitor makes the check and the submission one step (round 5, review item 6): while call 1's
        // worker has not released its request, this call is handed over from it; once released, it is submitted fresh.
        synchronized (completer) {
            boolean handoffNow = handoff && !completer.isAvailible();
            // The decision's chat slot goes with the request in both cases (round 5, review note).
            submitted = submitDecisionIfCurrent(ticket, completer, request,
                    reply -> acceptAutonomyReply(ticket, reply, onCharacterEvent, completer),
                    error -> failAutonomy(ticket, error), "autonomy", handoffNow,
                    decisionLease == null ? null : decisionLease.chatSlot(), null);
        }
        if (submitted && !handoff && periodicAutonomy) clearPendingFinish();
        if (!submitted && conversationTurnGate.accepts(ticket)) failAutonomy(ticket, "submission_refused");
        return submitted;
    }

    private boolean autonomyLookupAvailable() {
        return Player2ServerConfigHolder.get().isRagLiveEnabled() && retrievalService != null;
    }

    /**
     * The envelope's {@code owner} and {@code time} for one decision (owner decision 2026-12-24, heartbeat round 1). The
     * owner's distance is compared with the one seen at this companion's previous decision; that value is forgotten
     * while the owner is absent or in another dimension, and does not count after the companion changed dimension.
     */
    private void observeOwnerAndTime() {
        LivingEntity body = mod.getPlayer();
        net.minecraft.world.level.Level level = body.level();
        // In a dimension with fixed time (Nether, End) the day clock says nothing about the sky there (fix round 1).
        autonomyTimeLine = level.dimensionType().hasFixedTime() ? null : AutonomyMessage.timeOfDay(level.getDayTime());
        net.minecraft.world.entity.player.Player owner = mod.getOwner();
        if (owner == null) {
            autonomyOwnerLine = null;
            ownerSeenDistance = -1;
            return;
        }
        String name = owner.getName().getString();
        if (!owner.level().dimension().equals(level.dimension())) {
            autonomyOwnerLine = AutonomyMessage.ownerElsewhere(name);
            ownerSeenDistance = -1;
            return;
        }
        int distance = (int) Math.round(body.distanceTo(owner));
        long now = level.getGameTime();
        boolean earlier = ownerSeenDistance >= 0 && level.dimension().equals(ownerSeenDimension);
        autonomyOwnerLine = AutonomyMessage.ownerLine(name, distance, earlier ? ownerSeenDistance : -1,
                now - ownerSeenGameTime);
        ownerSeenDistance = distance;
        ownerSeenGameTime = now;
        ownerSeenDimension = level.dimension();
    }

    /** The owner is online and in this companion's dimension (read each tick for the stored distance). */
    private boolean ownerInThisDimension() {
        LivingEntity body = mod.getPlayer();
        net.minecraft.world.entity.player.Player owner = mod.getOwner();
        MinecraftServer server = body == null ? null : body.getServer();
        return body != null && owner != null && !owner.isRemoved()
                && (server == null || server.getPlayerList().getPlayer(owner.getUUID()) != null)
                && owner.level().dimension().equals(body.level().dimension());
    }

    private void acceptAutonomyReply(long ticket, JsonObject reply,
            Consumer<Event.CharacterMessage> onCharacterEvent, LLMCompleter completer) {
        queueReplyCommit(ticket, () -> commitAutonomyReply(ticket, reply, onCharacterEvent, completer));
    }

    /** Keep the predecessor's bucket until the server consumes its reply (including a lookup handoff).
     * The bounded worker wait holds no conversation monitor and never blocks the server thread. */
    private void queueReplyCommit(long ticket, Runnable commit) {
        synchronized (this) {
            if (activeTurnTicket != ticket || !conversationTurnGate.accepts(ticket)) return;
            queuedReplyCommitTicket = ticket;
        }
        MinecraftServer server = mod.getPlayer().getServer();
        var claimed = new java.util.concurrent.atomic.AtomicBoolean();
        var completed = new CompletableFuture<Void>();
        Runnable abandon = () -> {
            if (claimed.compareAndSet(false, true)) {
                synchronized (this) {
                    if (activeTurnTicket == ticket) {
                        var pulse = autonomyPulse();
                        if (pulse != null && autonomyMessage != null && periodicAutonomy)
                            pulse.turnEnded(AutonomyPulse.Outcome.CALL_FAILED);
                        invalidateProcessingTurn(false, false);
                    }
                }
                completed.complete(null);
            }
        };
        if (server == null || server.isStopped() || !server.isRunning()) {
            abandon.run();
            return;
        }
        try {
            server.execute(() -> {
                if (!claimed.compareAndSet(false, true)) return;
                if (server.isStopped() || !server.isRunning()) {
                    synchronized (this) {
                        if (activeTurnTicket == ticket) {
                            var pulse = autonomyPulse();
                            if (pulse != null && autonomyMessage != null && periodicAutonomy)
                                pulse.turnEnded(AutonomyPulse.Outcome.CALL_FAILED);
                            invalidateProcessingTurn(false, false);
                        }
                    }
                    completed.complete(null);
                    return;
                }
                try { commit.run(); }
                catch (RuntimeException failed) {
                    // No replay after a partially committed effect. A run keeps its callback/safety-net owner.
                    releaseProcessing(ticket);
                    LOGGER.warn("Reply commit failed; the accepted run retains its terminal owner");
                } finally { completed.complete(null); }
            });
            long deadline = System.nanoTime() + LLMCompleter.chatWorkerTimeoutNanos();
            while (!completed.isDone()) {
                if (server.isStopped() || !server.isRunning() || System.nanoTime() - deadline >= 0) {
                    abandon.run();
                    break;
                }
                try { completed.get(100, TimeUnit.MILLISECONDS); }
                catch (TimeoutException waitingForServer) { /* Recheck liveness and the finite bound. */ }
                catch (InterruptedException cancelled) {
                    abandon.run();
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException failed) {
                    abandon.run();
                    break;
                }
            }
        } catch (RuntimeException refused) { abandon.run(); }
    }

    private boolean autonomyReplyCurrent(long ticket, AutonomyPulse pulse) {
        if (activeTurnTicket != ticket || !conversationTurnGate.accepts(ticket)
                || lifecycleClosed || relocationFenced || !enabled || pulse == null
                || pulse.authorityRevision() != activeTurnAutonomyRevision) return false;
        MinecraftServer server = mod.getPlayer().getServer();
        UUID owner = mod.getCompanionOwnerUuid();
        return server != null && !server.isStopped() && server.isRunning()
                && AutonomyService.effective(server, owner, mod.getCompanionCharacterId().value())
                && !pulse.stopHeld() && pulse.hold() != AutonomyHold.INACTIVE
                && pulse.hold() != AutonomyHold.ORDER
                && AutonomyService.order(server, owner, mod.getCompanionCharacterId().value()).isEmpty()
                && mod.isDefaultStateBoundInMemory() && mod.getOwner() != null
                && mod.getPlayer().isAlive() && !mod.getPlayer().isRemoved()
                && server.getPlayerList().getPlayer(owner) != null
                && CompanionWorkGate.allowsInFlightWork(this);
    }

    /** At most this many characters of a want or a lookup are searched or sent to the command decision. */
    static final int MAX_AIM_CHARS = 200;
    /** A command the decision gave at least this share is detailed for a want (owner decision 2026-12-24, round 5). */
    static final double MIN_WANT_SHARE = 0.05;
    /** Detailed for a want when the decision gave fewer than three commands (round 5). */
    static final List<String> WANT_FILL_IDS = List.of("goto", "follow", "get");
    /** At most this many commands are detailed from the decision and the local search together for a weak answer. */
    static final int MAX_WANT_DETAILED = 5;

    /** Which call of an autonomy turn is under way (round 5): one call, or her own want and then its step. */
    enum AutonomyPhase { SINGLE, WANT, STEP }

    /** Flattened and cut text of a want or lookup, or null when nothing is left. */
    static @Nullable String boundedAim(@Nullable String text) {
        if (text == null) return null;
        String aim = text.replaceAll("\\p{Cntrl}", " ").replaceAll("\\s+", " ").strip();
        if (aim.isEmpty()) return null;
        return aim.length() <= MAX_AIM_CHARS ? aim : aim.substring(0, MAX_AIM_CHARS);
    }

    /** Her want from call 1, or null when she is content ("settled" in any case or punctuation, or nothing). */
    static @Nullable String autonomyWant(@Nullable String want) {
        String aim = boundedAim(want);
        if (aim == null) return null;
        String words = aim.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        return words.isEmpty() || words.equals("settled") || words.startsWith("settled ") ? null : aim;
    }

    /** A player's message waits in the queue: it goes first (round 5, review item 4). */
    /** The setup guide holds her now, or held her since the count {@code starts} was taken (round 5). */
    private boolean setupHeldSince(long starts) {
        MinecraftServer server = mod.getPlayer() == null ? null : mod.getPlayer().getServer();
        UUID owner = mod.getCompanionOwnerUuid();
        return AutonomyService.setupHeld(server, owner) || AutonomyService.setupStarts(server, owner) != starts;
    }

    private boolean playerMessageWaiting() {
        for (Event event : eventQueue) {
            if (event instanceof Event.UserMessage) return true;
        }
        return false;
    }

    /** The local search's best commands for the aim, without the hidden ones; empty when there is no search. */
    private List<String> localCommandIds(String aim, Set<String> offered) {
        if (!autonomyLookupAvailable()) return List.of();
        var config = Player2ServerConfigHolder.get();
        var found = retrievalService.retrieveWithConfidence(aim, config.getRagTopKClamped(), null,
                RetrievalConfidenceThresholds.fromConfig(config));
        if (found == null || found.hits() == null) return List.of();
        List<String> ids = new ArrayList<>();
        for (var hit : found.hits()) {
            if (hit != null && hit.toolId() != null && offered.contains(hit.toolId()) && !ids.contains(hit.toolId())) {
                ids.add(hit.toolId());
            }
        }
        return ids;
    }

    /** The commands an autonomy turn may use, without the hidden player-only ones on her own turn. */
    private Set<String> offeredAutonomyCommands() {
        Set<String> allowed = new java.util.TreeSet<>(DecisionCatalogueStamp.liveCommandIds(decisionCommandExecutor()));
        if (activeTurnOrigin.requester() == null) allowed.removeAll(AutonomyCommands.PLAYER_ONLY);
        return Set.copyOf(allowed);
    }

    /** Today's lookup (a request turn or a turn another companion started): the local search for the aim. */
    private void lookUpLocally(String aim) {
        var config = Player2ServerConfigHolder.get();
        var found = retrievalService.retrieveWithConfidence(aim, config.getRagTopKClamped(), null,
                RetrievalConfidenceThresholds.fromConfig(config));
        cachedRetrievalHits = found == null ? List.of() : found.hits();
        autonomyLookupIds = List.of();
    }

    /** The lookupResult of a lookup: the bounded aim is named here, not in saved history (round 5, review item 3). */
    private static String lookupResult(String aim) {
        return "Command details for \"" + aim.replace("\"", "'") + "\" are in validCommands.";
    }

    /**
     * Owner decision 2026-12-24 (round 5): the command decision ranks the commands allowed on this autonomy turn for
     * her want or a lookup's aim (hidden player-only commands are never offered). Billed like the autonomy call (its
     * billing context), inside the decision cap (her own decisions at most {@link DecisionGate#ownShare} of it), the
     * budget guards and one per turn ticket; the requester of a request it continues can opt out. Sends the aim and
     * nothing else: no history, no facts that need a player. True when it runs; the turn goes on in
     * {@link #resumeAutonomyDecision} on the server thread. False: not eligible, the caller uses the local search.
     */
    private boolean startAutonomyDecision(long ticket, String aim, Consumer<Event.CharacterMessage> onCharacterEvent,
            LLMCompleter completer) {
        try {
            Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
            MinecraftServer server = mod.getPlayer() == null ? null : mod.getPlayer().getServer();
            Player2PayerResolution.ApiBillingContext billing = autonomyBilling;
            var pulse = autonomyPulse();
            if (!config.isEnableCommandDecisions() || server == null || billing == null || pulse == null) return false;
            Set<String> offered = offeredAutonomyCommands();
            if (offered.isEmpty()) return false;
            boolean own = activeTurnOrigin.requester() == null;
            String language = retrievalTurn == null || retrievalTurn.snapshot() == null ? "en_us"
                    : retrievalTurn.snapshot().activeRetrievalLocale();
            DecisionEligibility.Turn turn = new DecisionEligibility.Turn(getUUID(), ticket, billing,
                    own || autonomyMessage == null ? null : autonomyMessage.requester(), true,
                    RagPromptBuilder.hasSubstantiveGoalText(aim, 1), false, DecisionPayerMatrix.inputFor(billing),
                    decisionBaseUrl(config), own);
            UUID companion = getUUID();
            long setupStarts = autonomySetupStarts;
            CommandDecisionService.Admission admission = new CommandDecisionService.Admission(turn,
                    Player2NpcOwnerSettingsReader.decisionSettings(server), mod.getPlayer2APIService(),
                    () -> autonomyDecisionFacts(server::isSameThread, aim, language, companion, offered),
                    List.copyOf(offered), config.getDecisionModel(), config.getDecisionDeadlineMsClamped(),
                    server::isSameThread, task -> scheduleOnServer(server, task), this::releaseProcessing,
                    (lease, resolution) -> resumeAutonomyDecision(ticket, aim, offered, setupStarts, lease, resolution,
                            onCharacterEvent, completer));
            CommandDecisionService.Started started = decisionService().admitAndStart(admission);
            if (started instanceof CommandDecisionService.Running running) {
                activeDecisionLease = running.lease();
                return true;
            }
            LOGGER.debug("Autonomy decision skipped companion={} skip={}", mod.getCompanionCharacterId().value(),
                    ((CommandDecisionService.Skipped) started).reason().code());
            return false;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * Server-thread continuation of an autonomy decision, at most once while the lease is open. A newer state wins
     * (ticket, autonomy revision, stop, order, setup hold also when it began and ended during the wait, relocation,
     * logout, server stop) and nothing is applied; so does a player's message waiting in the queue. For her want
     * (round 5) every answer leads to call 2: the decision's commands with a real share first, the local search's best
     * as well when the answer is weak, and goto, follow and get when it gave fewer than three. For a lookup "no action"
     * ends the turn as nothing started, a ranking details its commands first, anything else is today's local search.
     */
    void resumeAutonomyDecision(long ticket, String aim, Set<String> offered, long setupStarts, DecisionTurnLease lease,
            CommandDecisionService.Resolution resolution, Consumer<Event.CharacterMessage> onCharacterEvent,
            LLMCompleter completer) {
        try {
            synchronized (this) {
                if (lease.isClosed()) return;
                var pulse = autonomyPulse();
                boolean setupMeanwhile = setupHeldSince(setupStarts);
                if (!autonomyReplyCurrent(ticket, pulse) || setupMeanwhile) {
                    logAutonomyDecision(aim, "stale", List.of());
                    // The guide's hold is no failure: she starts again as after any release (round 5).
                    if (activeTurnTicket == ticket && pulse != null && periodicAutonomy) {
                        if (setupMeanwhile) pulse.turnRetired();
                        else pulse.turnEnded(AutonomyPulse.Outcome.CALL_FAILED);
                    }
                    lease.close(DecisionOutcome.TerminalCause.STALE_TICKET);
                    return;
                }
                if (playerMessageWaiting()) {
                    logAutonomyDecision(aim, "player_first", List.of());
                    lease.close(DecisionOutcome.TerminalCause.CANCELLED);
                    return;
                }
                String result = null;
                if (autonomyPhase == AutonomyPhase.STEP) {
                    WantPlan plan = wantPlan(resolution, offered);
                    List<String> local = plan.weak() ? localCommandIdsQuietly(aim, offered) : List.of();
                    // Without the search and without the decision's commands: the full list (see sendAutonomy).
                    autonomyLookupIds = !autonomyLookupAvailable() && plan.ids().isEmpty() ? List.of()
                            : wantCommandIds(plan.ids(), plan.weak(), local, offered);
                    logAutonomyDecision(aim, plan.outcome() + (plan.weak() && !local.isEmpty() ? "+local" : ""),
                            autonomyLookupIds);
                } else {
                    AutonomyLookupPlan plan = autonomyLookupPlan(resolution, offered);
                    // Review item 2: a weak ranking gets the local search's best as well, the decision's first.
                    List<String> local = plan.weak() && !plan.ids().isEmpty() ? localCommandIdsQuietly(aim, offered) : List.of();
                    List<String> ids = withLocalHits(plan.ids(), local, offered);
                    logAutonomyDecision(aim, plan.outcome() + (ids.size() > plan.ids().size() ? "+local" : ""), ids);
                    if (plan.noAction()) {
                        if (periodicAutonomy) pulse.turnEnded(AutonomyPulse.Outcome.NOTHING_STARTED);
                        lease.close(DecisionOutcome.TerminalCause.SUBMISSION_REFUSED);
                        return;
                    }
                    if (!ids.isEmpty()) {
                        autonomyLookupIds = ids;
                    } else {
                        try {
                            lookUpLocally(aim);
                        } catch (RuntimeException unavailable) {
                            failAutonomy(ticket, Player2FailureMessages.PREFIX + "request_failed");
                            lease.close(DecisionOutcome.TerminalCause.SUBMISSION_REFUSED);
                            return;
                        }
                    }
                    result = lookupResult(aim);
                }
                boolean submitted = sendAutonomy(ticket, onCharacterEvent, completer, result, true, lease);
                lease.close(submitted ? DecisionOutcome.TerminalCause.SUBMITTED
                        : conversationTurnGate.accepts(ticket) ? DecisionOutcome.TerminalCause.SUBMISSION_REFUSED
                                : DecisionOutcome.TerminalCause.STALE_TICKET);
            }
        } finally {
            if (activeDecisionLease == lease && lease.isClosed()) activeDecisionLease = null;
        }
    }

    private List<String> localCommandIdsQuietly(String aim, Set<String> offered) {
        try {
            return localCommandIds(aim, offered);
        } catch (RuntimeException unavailable) {
            return List.of();
        }
    }

    /**
     * What a lookup's decision does (round 5): noAction ends the turn as nothing started; ids are the ranked commands
     * allowed on the turn (the same choice as for her want, core controls included), detailed first; weak adds the
     * local search's best to them; empty ids fall back to the local lookup. outcome is the code for the log.
     */
    record AutonomyLookupPlan(boolean noAction, List<String> ids, boolean weak, String outcome) {
        AutonomyLookupPlan {
            ids = List.copyOf(ids);
        }
    }

    static AutonomyLookupPlan autonomyLookupPlan(CommandDecisionService.Resolution resolution, Set<String> offered) {
        DecisionRanking ranking = resolution.kind() == DecisionOutcome.Kind.ANSWERED ? resolution.ranking() : null;
        if (ranking != null && ranking.controlSignal() == DecisionOutcome.ControlSignal.NO_ACTION) {
            return new AutonomyLookupPlan(true, List.of(), false, "no_action");
        }
        WantPlan ranked = wantPlan(resolution, offered);
        List<String> ids = ranking == null || ranking.controlSignal() == DecisionOutcome.ControlSignal.FALLBACK
                ? List.of() : ranked.ids();
        return new AutonomyLookupPlan(false, ids, ranked.weak(),
                (ids.isEmpty() ? "fallback_" : ranked.weak() ? "weak_" : "") + resolution.reason().code());
    }

    /**
     * What the decision gives her want (round 5): the commands with at least {@link #MIN_WANT_SHARE}, core controls
     * included, at most three; weak when there was no answer, it was not informative, a control option won, or no
     * command qualified. No answer never ends the turn here.
     */
    record WantPlan(List<String> ids, boolean weak, String outcome) {
        WantPlan {
            ids = List.copyOf(ids);
        }
    }

    static WantPlan wantPlan(CommandDecisionService.Resolution resolution, Set<String> offered) {
        DecisionRanking ranking = resolution.kind() == DecisionOutcome.Kind.ANSWERED ? resolution.ranking() : null;
        List<String> ids = List.of();
        if (ranking != null) {
            List<String> source = ranking.shares().isEmpty() ? ranking.top3() : ranking.shares().entrySet().stream()
                    .filter(e -> e.getValue() != null && e.getValue() >= MIN_WANT_SHARE)
                    .sorted(java.util.Map.Entry.<String, Double>comparingByValue().reversed())
                    .map(java.util.Map.Entry::getKey).toList();
            ids = source.stream().filter(offered::contains).limit(3).toList();
        }
        boolean weak = ranking == null || !resolution.informative()
                || ranking.controlSignal() != DecisionOutcome.ControlSignal.NONE || ids.isEmpty();
        String outcome = (ranking == null ? "local_" : weak ? "weak_" : "") + resolution.reason().code();
        return new WantPlan(ids, weak, outcome);
    }

    /**
     * The commands detailed in call 2 for her want: the decision's first, then for a weak answer the local search's best
     * (together at most {@link #MAX_WANT_DETAILED}), then goto, follow and get when the decision gave fewer than three.
     */
    static List<String> wantCommandIds(List<String> decided, boolean weak, List<String> local, Set<String> offered) {
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>(withLocalHits(decided, weak ? local : List.of(),
                offered));
        if (decided.size() < 3) {
            for (String id : WANT_FILL_IDS) if (offered.contains(id)) ids.add(id);
        }
        return List.copyOf(ids);
    }

    /** The decision's commands, then the local search's best, together at most {@link #MAX_WANT_DETAILED}. */
    static List<String> withLocalHits(List<String> decided, List<String> local, Set<String> offered) {
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        for (String id : decided) if (offered.contains(id)) ids.add(id);
        for (String id : local) {
            if (ids.size() >= MAX_WANT_DETAILED) break;
            if (offered.contains(id)) ids.add(id);
        }
        return List.copyOf(ids);
    }

    /** The facts of an autonomy decision: the aim and its language only (no history, no player facts). */
    static DecisionFactsCollector.Collected autonomyDecisionFacts(BooleanSupplier onServerThread, String aim,
            String language, UUID companion, Set<String> offered) {
        DecisionFactsCollector.Scope none = new DecisionFactsCollector.Scope(new UUID(0L, 0L), companion,
                new UUID(0L, 0L), "", 0L, 0L, 0L);
        return new DecisionFactsCollector(onServerThread).collect(aim, language, none, null, offered);
    }

    /** One disk line per autonomy decision that ran: the aim's length, the outcome and the ids; never the aim. */
    private void logAutonomyDecision(String aim, String outcome, List<String> ids) {
        LOGGER.info("Autonomy decision companion={} aimChars={} outcome={} ids={}",
                mod.getCompanionCharacterId().value(), aim.length(), outcome, ids);
    }

    /**
     * Call 1 of her own decision answered (owner decision 2026-12-24, round 5): "settled" or nothing ends the turn as
     * nothing started. Else a player's waiting message goes first; call 2 must still fit under the call limit (a
     * command's own paid call may have taken the slot); then the decision for her want, or the local search.
     */
    private void commitWantReply(long ticket, JsonObject reply, AutonomyPulse pulse,
            Consumer<Event.CharacterMessage> onCharacterEvent, LLMCompleter completer) {
        String want = autonomyWant(Utils.getStringJsonSafely(reply, "want"));
        if (want == null) {
            if (periodicAutonomy) pulse.turnEnded(AutonomyPulse.Outcome.NOTHING_STARTED);
            releaseProcessing(ticket);
            return;
        }
        if (playerMessageWaiting()) {
            releaseProcessing(ticket);
            return;
        }
        // No new call (decision or step) while the setup guide holds her, or held her since call 1 went out; no longer
        // wait for it either (round 5, review of want first).
        if (setupHeldSince(autonomySetupStarts)) {
            pulse.turnRetired();
            releaseProcessing(ticket);
            return;
        }
        // The step's place under the call limit is kept from now on and dated when it is sent (sendAutonomy).
        if (!pulse.reserveCall(autonomyTick)) {
            pulse.turnEnded(AutonomyPulse.Outcome.NOTHING_STARTED);
            releaseProcessing(ticket);
            return;
        }
        autonomyWant = want;
        autonomyPhase = AutonomyPhase.STEP;
        // Call 2 starts another worker call; player messages may preempt it as usual.
        queuedReplyCommitTicket = NO_ACTIVE_TURN;
        if (startAutonomyDecision(ticket, want, onCharacterEvent, completer)) return;
        try {
            Set<String> offered = offeredAutonomyCommands();
            autonomyLookupIds = autonomyLookupAvailable()
                    ? wantCommandIds(List.of(), true, localCommandIdsQuietly(want, offered), offered) : List.of();
            sendAutonomy(ticket, onCharacterEvent, completer, null, true, null);
        } catch (RuntimeException unavailable) {
            failAutonomy(ticket, Player2FailureMessages.PREFIX + "request_failed");
        }
    }

    private void commitAutonomyReply(long ticket, JsonObject reply,
            Consumer<Event.CharacterMessage> onCharacterEvent, LLMCompleter completer) {
        Event.CharacterMessage emitted = null;
        synchronized (this) {
            var pulse = autonomyPulse();
            if (!autonomyReplyCurrent(ticket, pulse)) {
                if (activeTurnTicket == ticket && pulse != null && periodicAutonomy)
                    pulse.turnEnded(AutonomyPulse.Outcome.CALL_FAILED);
                releaseProcessing(ticket);
                return;
            }
            autonomyFailureReported = false;
            if (autonomyPhase == AutonomyPhase.WANT) {
                commitWantReply(ticket, reply, pulse, onCharacterEvent, completer);
                return;
            }
            String command = Utils.getStringJsonSafely(reply, "command");
            // An explicit lookup, on a turn of a player's request or one another companion started (round 5: her own
            // decision asks for her want first and has no lookup; its step never makes a third call).
            String aim = autonomyPhase == AutonomyPhase.SINGLE && (command == null || command.isBlank())
                    ? boundedAim(Utils.getStringJsonSafely(reply, "lookup")) : null;
            if (aim != null && autonomyLookupAvailable() && !playerMessageWaiting()
                    && pulse.armed() && !AutonomyService.setupHeld(mod.getPlayer().getServer(), mod.getCompanionOwnerUuid())
                    && autonomyLookups < AutonomyPulse.MAX_LOOKUPS && pulse.reserveCall(autonomyTick)) {
                autonomyLookups++;
                // A lookup starts another worker call; player messages may preempt that call as usual.
                queuedReplyCommitTicket = NO_ACTIVE_TURN;
                // On a turn of a player's request the command decision ranks the commands for the aim; the turn goes on
                // in resumeAutonomyDecision. Another companion's words never buy a decision: local search (round 5).
                if (autonomyMessage.requester() != null && startAutonomyDecision(ticket, aim, onCharacterEvent, completer)) {
                    return;
                }
                try {
                    lookUpLocally(aim);
                    sendAutonomy(ticket, onCharacterEvent, completer, lookupResult(aim), true, null);
                } catch (RuntimeException unavailable) {
                    pulse.returnReservedCall();
                    failAutonomy(ticket, Player2FailureMessages.PREFIX + "request_failed");
                }
                return;
            }
            autonomyFailureReported = false;
            handleMoodDeclaration(reply);
            String message = Utils.getStringJsonSafely(reply, "message");
            String spoken = message == null ? "" : message;
            MarkerParser.ParsedMessage parsed = MarkerParser.parse(spoken);
            spoken = parsed.strippedText();
            pendingChunks = List.copyOf(parsed.chunks());
            pendingSegmentActions = parsed.boundaries().stream().filter(MarkerParser.SegmentBoundary::valid).toList();
            pendingInvalidMarkers = parsed.boundaries().stream().filter(b -> !b.valid()).map(MarkerParser.SegmentBoundary::rawToken).toList();
            try {
                if (command != null && !command.isBlank()) {
                    acceptedAutonomyRun = acceptAutonomyCommand(command, activeTurnOrigin, AutonomyPulse.TurnKind.AUTONOMY);
                    // Its own run keeps its aim for its lastActions line (owner decision 2026-12-24, playtest 3): her
                    // want for the step of her own decision (round 5), else the reply's reason; the pulse ignores it
                    // for a step of a player's request.
                    var reason = reply.get("reason");
                    pulse.aim(acceptedAutonomyRun, autonomyPhase == AutonomyPhase.STEP ? autonomyWant
                            : reason != null && reason.isJsonPrimitive() ? reason.getAsString() : null);
                    if (repeatedCommandFailureGuard.heldBack(command)) {
                        pulse.refused(acceptedAutonomyRun, "this failed twice with the same error");
                        command = null;
                    }
                } else {
                    // Round 5: what she wanted had no command and she said nothing: one line for her next want.
                    if (autonomyPhase == AutonomyPhase.STEP && autonomyWant != null && spoken.isBlank()) {
                        pulse.wantUnmet(autonomyWant);
                    }
                    if (periodicAutonomy) pulse.turnEnded(AutonomyPulse.Outcome.NOTHING_STARTED);
                }
                if (!pendingInvalidMarkers.isEmpty()) pulse.report("An invalid gesture was not performed. Valid gestures are greeting, nod_head, shake_head, victory.");
                if (!spoken.isBlank()) {
                    lastAutonomyLine = spoken;
                    responseHistoryData().addAutonomyReply(spoken);
                    if (helloTurnGreeting != null && helloTurnGreeting == heldSpawnGreeting) {
                        // The hello is said (round 8).
                        heldSpawnGreeting = null;
                        spawnGreeting = null;
                    }
                }
                if (!spoken.isBlank() || (command != null && !command.isBlank()) || !pendingSegmentActions.isEmpty()) {
                    emitted = new Event.CharacterMessage(spoken, command, this,
                            activeTurnOrigin.username(), outgoingAutonomyHop);
                }
            } catch (RuntimeException failed) {
                // A line or command may already have been sent. Retain the accepted run; its real callback or
                // the pulse's no-report safety net owns its end. Never send the turn a second time.
                LOGGER.warn("Autonomy side effects failed; the accepted run keeps its terminal owner");
            }
        }
        // Peer relay can acquire another conversation's monitor. Never carry this monitor into it.
        try { if (emitted != null) onCharacterEvent.accept(emitted); }
        finally { releaseProcessing(ticket); }
    }

    private AutonomyRun acceptAutonomyCommand(String command, DispatchOrigin origin, AutonomyPulse.TurnKind kind) {
        acceptedCommandWatermark = conversationTurnGate.captureCancellationWatermark();
        var pulse = autonomyPulse();
        if (pulse == null) return AutonomyRun.NONE;
        UUID requesterId = requesterIds.get(origin.requester());
        if (autonomyMessage != null && origin.requester() != null) requesterId = autonomyMessage.requester();
        AutonomyRun run = pulse.accept(command, requesterId, origin.requester(),
                origin.username(), origin.request(), kind);
        // The shared service still has the billing of this turn; the next turn changes it while the command runs.
        if (mod.isAutonomyOn()) run.billTo(mod.getPlayer2APIService().captureBillingForBackgroundWork());
        return run;
    }

    private synchronized void failAutonomy(long ticket, String signal) {
        if (!conversationTurnGate.accepts(ticket)) return;
        if (LLMCompleter.CAPTURE_RESERVED_SIGNAL.equals(signal) || !CompanionWorkGate.allowsInFlightWork(this)) {
            var heldPulse = autonomyPulse();
            if (heldPulse != null && periodicAutonomy) heldPulse.turnEnded(AutonomyPulse.Outcome.CALL_FAILED);
            releaseProcessing(ticket);
            return;
        }
        boolean blocked = "no_payer".equals(signal) || signal != null && (signal.equals(Player2FailureMessages.PREFIX + "authentication_required")
                || signal.equals(Player2FailureMessages.PREFIX + "access_denied")
                || signal.equals(Player2FailureMessages.PREFIX + "insufficient_credits") || signal.startsWith("BUDGET"));
        var pulse = autonomyPulse();
        if (pulse != null && periodicAutonomy) pulse.turnEnded(blocked ? AutonomyPulse.Outcome.BLOCKED : AutonomyPulse.Outcome.CALL_FAILED);
        if (!isJsonRetrySignal(signal) && !(signal != null && signal.startsWith("BUDGET")) && !autonomyFailureReported) {
            var billing = mod.getPlayer2APIService().billingOrFallback();
            boolean ownerPays = billing.onlinePayer() != null && Objects.equals(billing.onlinePayer().getUUID(), mod.getCompanionOwnerUuid());
            reportAutonomyFailure(ownerPays && (Player2FailureMessages.PREFIX + "insufficient_credits").equals(signal)
                    ? "no_joules" : "call_failed", null);
            autonomyFailureReported = true;
        }
        releaseProcessing(ticket);
    }

    void reportAutonomyFailure(String kind, String command) {
        MinecraftServer server = mod.getPlayer().getServer();
        if (server == null || mod.getCompanionOwnerUuid() == null) return;
        server.execute(() -> {
            ServerPlayer owner = server.getPlayerList().getPlayer(mod.getCompanionOwnerUuid());
            Component line = switch (kind) {
                case "no_joules" -> Component.translatable("message.playerengine.autonomy.no_joules", getName());
                case "call_limit" -> Component.translatable("message.playerengine.autonomy.call_limit", getName(), command);
                default -> Component.translatable("message.playerengine.autonomy.call_failed", getName());
            };
            if (owner != null) AgentSideEffects.broadcastChatToPlayer(server, line, owner);
        });
    }

    private List<String> autonomyReports() {
        List<String> notes = new java.util.ArrayList<>(autonomyMessage.reports());
        synchronized (deferredInfoQueue) {
            for (InfoMessage note : deferredInfoQueue) {
                if (notes.size() >= AutonomyPulse.MAX_REPORTS) break;
                notes.add(note.message());
            }
        }
        int total = 0;
        List<String> bounded = new java.util.ArrayList<>();
        for (String note : notes) {
            String value = note.length() > AutonomyPulse.MAX_REPORT_CHARS
                    ? "The report was too long to show." : note;
            if (bounded.size() >= AutonomyPulse.MAX_REPORTS || total + value.length() > AutonomyPulse.MAX_REPORT_CHARS) break;
            bounded.add(value);
            total += value.length();
        }
        return List.copyOf(bounded);
    }

    /**
     * Record an estimated speech duration for this bot's most recent message and start a per-bot
     * cooldown. Called from {@link AgentSideEffects#onEntityMessage} right after submitting the
     * TTS payload so dispatch defers this bot (only) for the playback window.
     */
    public void markSpeakingFor(String message) {
        if (message == null) {
            return;
        }
        int waitTimeSec = (int) Math.ceil(message.length() / (double) TTS_CHARS_PER_SECOND) + 1;
        long waitNanos = TimeUnit.SECONDS.toNanos(waitTimeSec);
        ttsCooldownUntilNanos = System.nanoTime() + waitNanos;
    }

    /** Test/clear helper: drop any pending self-pace (e.g. on queue clear / disconnect). */
    public void clearTtsCooldown() {
        ttsCooldownUntilNanos = 0L;
    }

    /** Clear pending events and per-round flags without disturbing persisted history. */
    public void resetForClear() {
        invalidateProcessingTurnAndClearEvents();
        synchronized (deferredInfoQueue) {
            deferredInfoQueue.clear();
        }
        chainInitiatorUsername = null;
        commandRequester = null;
        clearTtsCooldown();
        cachedRetrievalHits = List.of();
        cachedPromptIdHash = 0;
        cachedValidCommandsBlock = null;
        retrievalPromptCache.invalidate();
        resetB5TurnState();
        commandAwaitingFinishAck = null;
        repeatedCommandFailureGuard.reset();
        schematicLookupEpisode.reset();
        modelCommandReceiptLedger.clear();
        consecutiveParseFailures = 0;
        consecutivePeerReplies = 0;
        peerReplyCooldownUntilNanos = 0L;
        // Clear and despawn are a task boundary: earlier facts never reach a later decision.
        decisionContext.retire();
    }

    private void resetB5TurnState() {
        activeRetrievalHits = List.of();
        activePromptToolIds = Set.of();
        pendingValidCommandsBlock = null;
        pendingFullCommandCatalog = null;
        activeRagPromptMode = "unselected";
        activeGuidance = RagPromptBuilder.Guidance.NONE;
        retrievalQuery = null;
        lastRagGoalText = "";
        pendingLearnSuggestion = Optional.empty();
        deepCheckAttemptsThisTurn = 0;
        postDecisionRetryAttempted = false;
        lastRagPromptSource = "first_pass";
        lastDeepCheckTriggerReason = "";
        retrievalTurn = null;
        retrievalService = null;
        turnCommandLocaleModelStatus = "";
        turnCurrentMood = Optional.empty();
        localWaypointLead = null;
        waypointReference = "";
        decisionNeedsRepair = false;
        turnWaypoints = Optional.empty();
        turnDecisionScope = null;
        decisionAnswered = false;
        decisionSubsetActive = false;
        decisionRecoveryAttempted = false;
        decisionTurnBillingKey = null;
        decisionTurnDeadlineNanos = 0L;
    }

    /**
     * Everything the second half of a turn needs ({@link #continueTurn}); captured once in the prelude, so a turn
     * that waited on a command decision resumes with exactly the inputs it would have had synchronously.
     */
    record TurnContinuation(long turnTicket, Event lastEvent, String relayInitiator,
                            @Nullable Event.UserMessage lastUserMsgForRag, Optional<String> reminderString,
                            Consumer<Event.CharacterMessage> onCharacterEvent, Consumer<String> onErrMsg,
                            LLMCompleter completer, boolean playerTurn) {
    }

    /** A null p0 denotes a decision-first turn. Its baseline contains no local ranking or cached hits. */
    record RetrievalStep(RetrievalResult p0, RagPromptStateTransition fallback, ToolRetrievalService retriever,
                         RetrievalTurnSnapshot snapshot, String promptSource, boolean deepCheckAttempted) {
    }

    // get LLM response and add to conversation history
    public void process(
            Consumer<Event.CharacterMessage> onCharacterEvent,
            Consumer<String> extOnErrMsg,
            LLMCompleter completer) {

        synchronized (this) {
            if (!isProcessing && eventQueue.peekFirst() instanceof Event.CharacterMessage peer && peer.autonomyHop() >= 0) {
                eventQueue.removeFirst();
                processAutonomy(onCharacterEvent, completer, peer);
                return;
            }
            if (eventQueue.isEmpty() && autonomyDue()) {
                processAutonomy(onCharacterEvent, completer);
                return;
            }
        }
        final TurnStart turnStart = beginTurn();
        if (turnStart == null) {
            return;
        }
        final long turnTicket = turnStart.ticket();
        final DispatchSlice turnSlice = turnStart.slice();
        final DispatchOrigin turnOrigin = turnStart.origin();
        final Deque<Event> turnEvents = turnStart.events();

        // A passive note can add context to a real turn, but can never create a turn. Prepending keeps
        // the independently dispatchable event last so reminder, RAG, payer and provenance selection
        // continue to describe the event that actually caused this request.
        mergeDeferredInfoForProcessing(turnEvents, deferredInfoQueue);

        Consumer<String> onErrMsg = errMsg -> handleModelErrorForTurn(turnTicket, turnOrigin, errMsg, extOnErrMsg);

        this.lastProcessTime = System.nanoTime();
        resetB5TurnState();

        updateChainInitiator(turnSlice);

        final String relayInitiator = turnSlice.relayInitiator();
        if (relayInitiator != null && !relayInitiator.isBlank()) {
            MinecraftServer srv = mod.getPlayer().getServer();
            if (srv != null && BotBlacklistPolicy.isBlocked(srv, relayInitiator, this)) {
                LOGGER.info("Skipping LLM/API: bot blacklist blocks initiator={} for bot={}", relayInitiator, getName());
                turnEvents.clear();
                releaseProcessing(turnTicket);
                return;
            }
            if (srv != null && UserBlacklistPolicy.isBlocked(srv, relayInitiator, this)) {
                LOGGER.info("Skipping LLM/API: user blacklist blocks initiator={} for bot={}", relayInitiator, getName());
                turnEvents.clear();
                releaseProcessing(turnTicket);
                return;
            }
        }

        Player2PayerResolution.ApiBillingContext billing = Player2PayerResolution.resolve(
                mod, chainInitiatorUsername, mod.getPlayer2APIService().getClientId());
        mod.getPlayer2APIService().setActiveBillingContext(billing);
        if (billing.onlinePayer() == null && !billing.useStoredToken()) {
            releaseProcessing(turnTicket);
            onErrMsg.accept("Player2: no billing player/token available for this API request.");
            return;
        }

        // --- Phase B3: capture last user message text before the queue is drained ---
        Event.UserMessage lastUserMsgForRag = null;
        for (Event e : turnEvents) {
            if (e instanceof Event.UserMessage um) {
                lastUserMsgForRag = um;
            }
        }

        // prepare conversation history for LLM call
        Event lastEvent = mod.getAIPersistantData().dumpEventQueueToConversationHistoryAndReturnLastEvent(turnEvents,
                mod.getPlayer2APIService());
        if (!turnEvents.isEmpty()) {
            // History admission can fail closed when every bounded slot is protected by an uncovered
            // controlled failure (or when its atomic snapshot cannot be committed). Restore the exact
            // unconsumed suffix at the head and retry it on a later turn; do not call the model without it.
            synchronized (this) {
                restoreDispatchSliceForRetry(eventQueue, turnEvents);
                restoreParseRetryCarryForAdmissionRetry(turnTicket, turnStart.consumedCarry());
                // The same batch runs again later: a greeting reply it owes stays owed (fix round 2).
                if (greetingTurnTicket == turnTicket) greetingTurnTicket = NO_ACTIVE_TURN;
            }
            LOGGER.warn("Deferring model turn because conversation-history admission is retry-pending");
            releaseProcessing(turnTicket);
            return;
        }
        Optional<String> reminderString = getReminderStringFromLastEvent(lastEvent);

        // Command decisions: the context scope exists only while the switch is on and nobody opted out.
        turnDecisionScope = beginDecisionContextTurn(billing, lastUserMsgForRag);

        TurnContinuation continuation = new TurnContinuation(turnTicket, lastEvent, relayInitiator,
                lastUserMsgForRag, reminderString, onCharacterEvent, onErrMsg, completer,
                turnStart.decisionPlayerTurn());
        if (maybeStartCommandDecision(continuation, billing)) return;
        // Disabled, opted out, or admission refused. Only now run the local ranker.
        RetrievalStep local = maybeUpdateRagSystemPrompt(lastUserMsgForRag);
        if (local != null && local.p0() != null && local.p0().confidence() != null
                && (decisionNeedsRepair || local.p0().confidence().weak())
                && startDeepCheck(continuation, local, billing, null)) return;
        continueTurn(continuation, null);
    }

    /**
     * The second half of a turn (status, history wrap, stale check, chat submission), unchanged from the former
     * synchronous body of {@link #process}. A command-decision turn passes its chat-slot reservation, which the
     * accepted chat request takes over; every other turn passes null.
     *
     * @return true when the chat request was accepted
     */
    boolean continueTurn(TurnContinuation continuation, @Nullable ChatSlotReservation reservation) {
        final long turnTicket = continuation.turnTicket();
        final Event lastEvent = continuation.lastEvent();
        final String relayInitiator = continuation.relayInitiator();
        final Event.UserMessage lastUserMsgForRag = continuation.lastUserMsgForRag();
        final Consumer<Event.CharacterMessage> onCharacterEvent = continuation.onCharacterEvent();
        final Consumer<String> onErrMsg = continuation.onErrMsg();
        final LLMCompleter completer = continuation.completer();
        ConversationHistory historyWithWrappedStatus = wrappedHistoryForTurn(continuation);

        // A stop can arrive while status/RAG assembly is in progress. Avoid dispatching an already-stale
        // request; the callback ticket remains the final race backstop if invalidation happens after here.
        if (!conversationTurnGate.accepts(turnTicket)) {
            LOGGER.info("Skipping stale model request after authenticated owner stop for bot={}", getName());
            releaseProcessing(turnTicket);
            return false;
        }

        LOGGER.info("[AICommandBridge/processChatWithAPI]: Calling LLM: messages={}",
                historyWithWrappedStatus.getListJSON().size());

        final Event.UserMessage ragUserMsg = lastUserMsgForRag;
        Consumer<JsonObject> onLLMResponse = jsonResp -> handleLlmResponse(
                jsonResp, lastEvent, relayInitiator, onCharacterEvent, onErrMsg, completer,
                historyWithWrappedStatus, ragUserMsg, false, false, turnTicket);
        return submitDecisionIfCurrent(turnTicket, completer, historyWithWrappedStatus,
                onLLMResponse, onErrMsg, "initial", false, reservation, null);
    }

    /**
     * The status and history half of {@link #continueTurn}: reminders, the live world and agent status, memory and
     * mood, wrapped onto the conversation history (it reads the live companion; the offline self-tests replace it).
     */
    ConversationHistory wrappedHistoryForTurn(TurnContinuation continuation) {
        final Event.UserMessage lastUserMsgForRag = continuation.lastUserMsgForRag();
        Optional<String> reminderString = continuation.reminderString();
        if (!turnCommandLocaleModelStatus.isBlank()) {
            reminderString = Optional.of(reminderString
                    .map(value -> value + " | " + turnCommandLocaleModelStatus)
                    .orElse(turnCommandLocaleModelStatus));
        }

        // The compact system contract already states JSON-only once. Preserve the legacy duplicate when
        // the rollback profile is selected so interpretation tests can return to the exact old wording.
        if (!Prompts.isCompactAiNpcPromptEnabled()) {
            String defaultReminderString = " | REMEMBER TO OUTPUT ONLY VALID JSON OUTPUT";
            reminderString = reminderString.map(a -> a + defaultReminderString);
            reminderString = Optional.of(reminderString.orElse(defaultReminderString));
        }

        String agentStatus = AgentStatus.fromMod(this.mod).toString();
        var autonomyPulse = autonomyPulse();
        // Owner decision 2026-12-24 (heartbeat round 1): offered on every player turn while autonomous mode is on.
        String resume = lastUserMsgForRag == null || autonomyPulse == null ? null
                : autonomyPulse.stopHeld() || autonomyPulse.hold() == AutonomyHold.ORDER ? AutonomyMessage.RESUME_OFFER_HELD
                : mod.isAutonomyOn() ? AutonomyMessage.RESUME_OFFER : null;
        if (resume != null) {
            reminderString = Optional.of(reminderString.map(text -> text + " | " + resume).orElse(resume));
        }
        String worldStatus = WorldStatus.fromMod(this.mod).toString();
        // Capture the per-turn status locals so mid-turn follow-ups (deep-check / post-decision retry)
        // can rebuild the wrapped copy with the relocated command block without re-deriving status.
        this.turnWorldStatus = worldStatus;
        this.turnAgentStatus = agentStatus;
        this.turnReminderString = reminderString;
        // Phase D (W5): zero-LLM memory retrieval, hard-gated by the OWNER's patron status (fail-closed
        // → Optional.empty(), request byte-identical to today). Injected at the user-tail only.
        Optional<String> memoryBlock = resolveMemoryBlock(lastUserMsgForRag == null ? null : lastUserMsgForRag.message());
        // Mood (WS3): inject the persisted current mood into the per-turn TAIL only, gated on
        // enableCompanionMood. Flag-off → Optional.empty() → tail byte-identical to pre-mood-feature.
        // toPromptString() is already bounded (enum label + clamped intensity + capped cause); it flows
        // through LogEgressGuard.cappedMessage at the API call site (whole-message backstop, same as
        // every other message — there is no per-field capForModel call). Stored on turnCurrentMood so
        // mid-turn follow-up rebuilds reuse the same value.
        this.turnCurrentMood = resolveCurrentMoodBlock();
        // A decision may have waited on the network. Resolve the current owner, GPS setting,
        // route and dimension afresh before giving the companion any detailed locations.
        boolean sameWorld = turnDecisionScope != null && turnDecisionScope.dimension().equals(decisionDimension());
        turnWaypoints = WaypointPromptContext.capture(mod, continuation.turnTicket(),
                continuation.playerTurn(), lastUserMsgForRag, localWaypointLead,
                "cached_shortlist".equals(lastRagPromptSource) ? List.of() : activeRetrievalHits,
                sameWorld ? waypointReference : "");
        ConversationHistory wrapped = mod.getAIPersistantData()
                .getConversationHistoryWrappedWithStatus(worldStatus, agentStatus,
                        mod.getPlayer2APIService(), reminderString, Optional.ofNullable(pendingValidCommandsBlock),
                        memoryBlock, this.turnCurrentMood, pendingFullCommandCatalog,
                        turnWaypoints.map(snapshot -> snapshot.forFollowUp(continuation.turnTicket())));
        if (autonomyPulse != null) wrapped.addHeardNearby(autonomyPulse.takeHeard());
        return wrapped;
    }

    /**
     * Starts one turn: the "already processing" and "empty queue" early returns, {@link #selectTurn} on the live
     * queue with the pending parse-retry carry, the ticket, and the active-turn state. Clears the carry when this
     * batch took it (and drops a carry whose retry event is no longer queued). {@code null} when no turn starts.
     */
    synchronized @Nullable TurnStart beginTurn() {
        if (lifecycleClosed || relocationFenced) {
            return null;
        }
        if (isProcessing) {
            LOGGER.warn("Called queueData.process even though it was already processing! this should not happen");
            return null;
        }
        ParseRetryCarry carry = pendingParseRetry;
        TurnSelection selection = selectTurn(eventQueue, chainInitiatorUsername, carry);
        if (selection == null) {
            LOGGER.warn("queueData.process called on empty event queue! this should not happen");
            return null;
        }
        long turnTicket = conversationTurnGate.issueTicket();
        activeTurnTicket = turnTicket;
        greetingTurnTicket = isGreetingResponse ? turnTicket : NO_ACTIVE_TURN;
        greetingTurnCarriesSpawnGreeting = isGreetingResponse && spawnGreeting != null
                && containsSameEvent(selection.events(), spawnGreeting);
        greetingTurnForcesGesture = greetingTurnCarriesSpawnGreeting
                && AIPersistantData.asksForGreetingGesture(spawnGreeting);
        isProcessing = true;
        activeTurnOrigin = selection.origin();
        autonomyMessage = null;
        outgoingAutonomyHop = -1;
        acceptedAutonomyRun = com.player2.playerengine.autonomy.AutonomyRun.NONE;
        acceptedCommandWatermark = -1L;
        var pulse = autonomyPulse();
        activeTurnAutonomyRevision = pulse == null ? 0 : pulse.authorityRevision();
        if (pulse != null && selection.slice().lastUserUsername() != null) {
            DispatchOrigin origin = activeTurnOrigin;
            ServerPlayer requester = mod.getPlayer().getServer().getPlayerList().getPlayerByName(origin.requester());
            if (requester != null) requesterIds.put(origin.requester(), requester.getUUID());
            activeTurnOrigin = new DispatchOrigin(origin.tagged(), origin.username(), origin.commandFeedback(),
                    origin.feature(), origin.requester(), pulse.newRequest());
        }
        ParseRetryCarry consumed = null;
        if (selection.carryConsumed()) {
            consumed = carry;
            pendingParseRetry = null;
        } else if (carry != null && !containsSameEvent(eventQueue, carry.retryEvent())) {
            pendingParseRetry = null;
        }
        return new TurnStart(turnTicket, selection.slice(), selection.events(), activeTurnOrigin, consumed);
    }

    /** The started turn's relay/billing chain initiator (prompter-pays); never the command requester (M1). */
    void updateChainInitiator(DispatchSlice turnSlice) {
        if (turnSlice.tagged()) {
            chainInitiatorUsername = turnSlice.originUsername();
        } else if (turnSlice.lastUserUsername() != null) {
            chainInitiatorUsername = turnSlice.lastUserUsername();
        }
    }

    /** History admission put the batch back: give back the carry it took, unless the turn was cancelled since. */
    private void restoreParseRetryCarryForAdmissionRetry(long turnTicket, @Nullable ParseRetryCarry consumed) {
        if (consumed != null && pendingParseRetry == null && conversationTurnGate.accepts(turnTicket)
                && containsSameEvent(eventQueue, consumed.retryEvent())) {
            pendingParseRetry = consumed;
        }
    }

    /**
     * The model-error path of one turn ({@code process()}'s {@code onErrMsg}): stale-ticket discard, the bounded
     * JSON parse-failure retry, the failure-signal branch and the plain error, always releasing processing.
     */
    void handleModelErrorForTurn(long turnTicket, DispatchOrigin turnOrigin, String errMsg,
            Consumer<String> extOnErrMsg) {
        synchronized (this) {
            if (lifecycleClosed || relocationFenced) {
                // A closed or relocating conversation takes no parse retry, model note or player line.
                releaseProcessing(turnTicket);
                return;
            }
            if (LLMCompleter.CAPTURE_RESERVED_SIGNAL.equals(errMsg) || !CompanionWorkGate.allowsInFlightWork(this)) {
                // Work gate (staging-only feature) reserves this companion: the completer refused the send, or a late error of an
                // older turn arrived. No parse retry, model note or "trying again" line may follow, because no
                // retry will run; only the turn slot is released.
                LOGGER.info("Model error not followed up: companion held by the work gate bot={}", getName());
                releaseProcessing(turnTicket);
                return;
            }
            if (!conversationTurnGate.accepts(turnTicket)) {
                LOGGER.info("Discarding stale model error after authenticated owner stop for bot={}", getName());
                releaseProcessing(turnTicket);
                return;
            }
            try {
                // DESIGN.md §3: a model JSON parse failure must reach BOTH audiences, each tailored.
                //   - Model: reflect "your last reply was unparseable; re-send valid JSON" into the
                //     conversation feedback (an InfoMessage) so it retries truthfully next round.
                //   - Player: a concise human line — NEVER the raw com.google.gson exception string.
                // The raw payload is already logged in Utils.parseCleanedJson; do not surface it here.
                if (isJsonRetrySignal(errMsg)) {
                    consecutiveParseFailures++;
                    if (consecutiveParseFailures <= MAX_PARSE_RETRY) {
                        LOGGER.warn("[AICommandBridge]: LLM reply failed to parse as JSON for bot={} "
                                + "(attempt {}/{}); asking model to resend valid JSON and notifying player.",
                                getName(), consecutiveParseFailures, MAX_PARSE_RETRY);
                        recordParseRetry(turnTicket, turnOrigin);
                        extOnErrMsg.accept(getName() + " had trouble understanding that — let me try again.");
                    } else {
                        // Repeated unparseable output: stop re-prompting and tell the player plainly.
                        LOGGER.error("[AICommandBridge]: LLM reply still unparseable after {} retries for bot={}; "
                                + "giving up this chain.", MAX_PARSE_RETRY, getName());
                        consecutiveParseFailures = 0;
                        // Give-up aborts before a model response can acknowledge this finish round.
                        commandAwaitingFinishAck = null;
                        resetSchematicLookupAfterJsonRetryGiveUp(schematicLookupEpisode);
                        extOnErrMsg.accept(getName() + " couldn't respond clearly just now. Please try again.");
                    }
                    return;
                }
                if (Player2FailureMessages.isFailureSignal(errMsg)) {
                    consecutiveParseFailures = resetParseRetryState(
                            consecutiveParseFailures, schematicLookupEpisode);
                    deferInfo(new InfoMessage(Player2FailureMessages.modelFeedback(errMsg)));
                    extOnErrMsg.accept(errMsg);
                    return;
                }
                consecutiveParseFailures = resetParseRetryState(
                        consecutiveParseFailures, schematicLookupEpisode);
                extOnErrMsg.accept(errMsg);
            } finally {
                releaseProcessing(turnTicket);
            }
        }
    }

    /**
     * Enqueues the parse-failure retry and remembers it with the failed turn's feature, only while
     * {@code turnTicket} is still current; a stale ticket enqueues nothing and sets no carry.
     */
    synchronized boolean recordParseRetry(long turnTicket, DispatchOrigin turnOrigin) {
        if (!conversationTurnGate.accepts(turnTicket)) {
            return false;
        }
        // The retry of the turn that carried the spawn greeting is tagged with that turn's payer, so it is dispatched
        // alone and never joins a player's message in one turn (fix round 2). Every other retry is untagged, as before.
        boolean greetingRetry = turnTicket == greetingTurnTicket && greetingTurnCarriesSpawnGreeting;
        InfoMessage retry = new InfoMessage(PARSE_RETRY_MESSAGE, greetingRetry,
                greetingRetry ? turnOrigin.username() : null, false, null, turnOrigin.request());
        addEventToQueue(retry);
        // An identical retry already at the tail is kept instead of the new one; carry the queued instance.
        Event queued = eventQueue.peekLast();
        InfoMessage carried = queued instanceof InfoMessage tail && tail.equals(retry) ? tail : retry;
        pendingParseRetry = parseRetryCarry(carried, turnOrigin);
        return true;
    }

    /** Self-test read accessor for the pending parse-retry carry. */
    synchronized @Nullable ParseRetryCarry pendingParseRetryForSelfTest() {
        return pendingParseRetry;
    }

    /**
     * Phase D (W5) per-turn memory retrieval. Resolves the OWNER's billing context, runs the W7 patron
     * gate, and only on an {@code allowed} (patron + master-flag-on) decision performs the zero-LLM
     * graph retrieval over the companion's published snapshot. Non-patron / disabled / no store / empty
     * graph → {@link Optional#empty()} (request byte-identical to today). Never throws — any failure
     * degrades to no memory block. Graph retrieval itself is deterministic on-device; the ONE Player2
     * call this may make is the W8d single turn-embedding ({@code POST /v1/embeddings}, off-tick inside
     * {@link com.player2.playerengine.memory.retrieval.MemoryRetriever}), which degrades to null (no
     * dense) on any failure — the retrieval result is unchanged when the embed is unavailable.
     */
    private Optional<String> resolveMemoryBlock(String turnText) {
        try {
            if (turnText == null || turnText.isBlank()) {
                return Optional.empty();
            }
            LivingEntity self = mod.getPlayer();
            if (self == null) {
                return Optional.empty();
            }
            MinecraftServer server = self.getServer();
            if (server == null) {
                return Optional.empty();
            }
            Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.get();
            // Resolve the OWNER billing context (never the prompter's), then the fail-closed patron gate.
            com.player2.playerengine.player2api.Player2PayerResolution.ApiBillingContext ownerBilling =
                    com.player2.playerengine.player2api.Player2PayerResolution.resolve(
                            mod, mod.getOwnerUsername(), cfg.getHeartbeatClientId());
            com.player2.playerengine.memory.budget.MemoryGateDecision decision =
                    com.player2.playerengine.memory.budget.MemoryGate.preflight(server, ownerBilling);
            com.player2.playerengine.memory.budget.Layer3Context ctx =
                    com.player2.playerengine.memory.budget.Layer3Context.fromGate(ownerBilling, decision);
            if (!ctx.layer3Enabled()) {
                return Optional.empty(); // not a patron / disabled / over budget
            }

            // Resolve this companion's scope + live store (lazy-load via the registry).
            Character character = mod.getAIPersistantData() != null
                    ? mod.getAIPersistantData().getCharacter() : null;
            String companionId = character != null ? character.id() : null;
            if (companionId == null || companionId.isBlank()) {
                return Optional.empty();
            }
            UUID ownerUuid = (mod.getOwner() != null) ? mod.getOwner().getUUID() : null;
            com.player2.playerengine.memory.MemoryScope scope = (ownerUuid != null)
                    ? com.player2.playerengine.memory.MemoryScope.of(ownerUuid, companionId)
                    : com.player2.playerengine.memory.MemoryScope.ofEntityFallback(self.getUUID(), companionId);

            com.player2.playerengine.memory.MemoryStore store =
                    com.player2.playerengine.memory.MemoryStoreRegistry.getOrLoad(server, scope);
            if (store == null) {
                return Optional.empty();
            }
            // H1 backfill trigger (Bug-2 fix, 2026-07-01): kick the off-tick dense backfill whenever the
            // store is resolved and not already fully embedded. The prior gate keyed on the store being
            // ABSENT at THIS chat hook (peek == null before getOrLoad); but the store is loaded much
            // earlier — at companion SUMMON (ensureCompanionExists -> MemoryStoreRegistry.getOrLoad) —
            // so by the time the first chat runs peek != null, the guard never fired, and the pre-existing
            // vectorless nodes were never embedded. backfillDenseVectors is idempotent, off-tick
            // (MEMORY_EXECUTOR), and EMBED_IN_FLIGHT-guarded, so calling it every turn is safe; the
            // denseBackfillComplete() check keeps a fully-embedded store from scheduling a no-op pass each
            // turn (a completed store schedules nothing). Never touches the tick.
            if (!store.denseBackfillComplete()) {
                com.player2.playerengine.memory.ingest.MemoryIngestionService.backfillDenseVectors(
                        mod, server, ownerBilling, scope);
            }

            long gameTime = server.overworld() != null ? server.overworld().getGameTime() : 0L;
            com.player2.playerengine.memory.retrieval.MemoryRetriever.Thresholds thresholds =
                    new com.player2.playerengine.memory.retrieval.MemoryRetriever.Thresholds(
                            cfg.getMemoryMaxHopsClamped(),
                            cfg.getMemoryMaxEgoNodesClamped(),
                            cfg.getMemoryBlockCharCapClamped(),
                            cfg.getMemoryMinConfidenceClamped(),
                            cfg.getMemoryDecayBaseClamped(),
                            cfg.getMemoryGameTimeUnitClamped(),
                            cfg.getMemoryRetrievalTopKClamped());
            // W8d: wire the dense-retrieval context so the full retrieve path embeds the turn ONCE
            // (off-tick) and threads the shared vector into both fusion sites. The OWNER billing context
            // (never the prompter's) is already resolved above for the patron gate; reuse it. When dense
            // is off / unavailable / the embed degrades, both fusion sites are byte-identical to pre-W8.
            com.player2.playerengine.memory.retrieval.MemoryRetriever retriever =
                    new com.player2.playerengine.memory.retrieval.MemoryRetriever(store,
                            new com.player2.playerengine.memory.retrieval.MemoryRetriever.DenseContext(
                                    mod, ownerBilling));
            // Pass the self/owner anchor names so the knowledge-boundary discriminator
            // (specificSeedMatches) can fire — without these, the 6-arg overload nulls both
            // anchors and the hallucination-boundary verdict override is inert.
            String companionName = (character != null) ? character.name() : null;
            String ownerName = mod.getOwnerUsername();
            com.player2.playerengine.memory.retrieval.MemoryRetrievalResult result =
                    retriever.retrieve(turnText, ownerUuid, companionId, companionName, ownerName,
                            gameTime, thresholds, true);
            return result != null ? result.memoryBlock() : Optional.empty();
        } catch (Exception e) {
            LOGGER.warn("[Memory] retrieval failed; degrading to no memory block ({})",
                    e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * Companion mood (WS2 + WS4): reads the optional {@code "mood"} object from the LLM reply, validates
     * it deterministically, updates + persists {@link com.player2.playerengine.player2api.mood.CompanionMood},
     * reports an invalid label to the MODEL ONLY (no player chat), and on a model-flagged +
     * code-confirmed meaningful transition mints one memory EVENT (patron-gated inside the ingest call).
     *
     * <p>Gated on {@code enableCompanionMood} (WS5): when off this is a complete no-op (no parse, no
     * write) so the per-turn behavior is byte-identical to pre-mood-feature. Never throws.
     */
    private void handleMoodDeclaration(JsonObject jsonResp) {
        try {
            if (!Player2ServerConfigHolder.get().isEnableCompanionMood()) {
                return;
            }
            AIPersistantData data = mod.getAIPersistantData();
            if (data == null) {
                return;
            }
            // Read the optional "mood" object directly (decision 1: absent = no change).
            JsonObject moodObj = (jsonResp.has("mood") && jsonResp.get("mood").isJsonObject())
                    ? jsonResp.getAsJsonObject("mood") : null;

            com.player2.playerengine.player2api.mood.CompanionMood prevMood = data.getCurrentMood();
            com.player2.playerengine.player2api.mood.MoodUpdate.MoodUpdateResult result =
                    com.player2.playerengine.player2api.mood.MoodUpdate.apply(moodObj, prevMood);

            // Invalid label → tell the MODEL only (mirrors the invalid-marker InfoMessage path); mood
            // stays unchanged; no player chat (mood is a soft state — do not spam the player).
            if (result.invalidLabel()) {
                enqueueAutonomyNote(new InfoMessage(
                        "Note: the mood label you declared is not valid and your mood was NOT changed. "
                        + "Valid moods are: neutral, happy, content, excited, curious, sad, anxious, "
                        + "angry, afraid, determined. Do not claim a mood you did not set."));
                return;
            }

            com.player2.playerengine.player2api.mood.CompanionMood newMood = result.mood();
            // Unchanged (absent/partial mood, same object) → nothing to persist or mint.
            if (newMood == prevMood) {
                return;
            }

            // Deterministic update + persist (mirrors updateMood → saveHistoryNow sequencing).
            data.updateMood(newMood);
            data.saveMoodNow();

            // WS4: model-flagged (memorable) AND code-confirmed meaningful transition → mint one EVENT.
            // ingestMoodEventDirectly runs MemoryGate.preflight internally (patron + enableGraphRagMemory
            // + budget); a complete no-op for non-patrons / memory off. The cause it writes is the
            // already-capped newMood.cause(), never the raw model JSON.
            if (com.player2.playerengine.player2api.mood.MoodMemoryRule.isMeaningfulTransition(
                    prevMood, newMood, result.memorable())) {
                com.player2.playerengine.memory.ingest.MemoryIngestionService.ingestMoodEventDirectly(
                        this.mod, prevMood, newMood);
            }
        } catch (Exception e) {
            LOGGER.warn("[Mood] declaration handling failed; mood unchanged ({})",
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Mood (WS3): resolves the per-turn currentMood block for the user-tail, gated on
     * {@code enableCompanionMood}. When the flag is off this returns {@link Optional#empty()} so the
     * tail is byte-identical to pre-mood-feature. When on, the persisted mood's
     * {@link com.player2.playerengine.player2api.mood.CompanionMood#toPromptString()} (already bounded:
     * enum label + clamped intensity + capped cause) is injected at the tail only — never the static
     * system block. Never throws; any failure degrades to no mood block.
     */
    private Optional<String> resolveCurrentMoodBlock() {
        try {
            if (!Player2ServerConfigHolder.get().isEnableCompanionMood()) {
                return Optional.empty();
            }
            AIPersistantData data = mod.getAIPersistantData();
            if (data == null) {
                return Optional.empty();
            }
            com.player2.playerengine.player2api.mood.CompanionMood mood = data.getCurrentMood();
            if (mood == null) {
                return Optional.empty();
            }
            String block = mood.toPromptString();
            return (block == null || block.isBlank()) ? Optional.empty() : Optional.of(block);
        } catch (Exception e) {
            LOGGER.warn("[Mood] currentMood block resolution failed; degrading to no mood block ({})",
                    e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private boolean isEventDuplicateOfLastMessage(Event evt) {
        boolean isDuplicate = eventQueue.peekLast() != null && eventQueue.peekLast().equals(evt);
        if (isDuplicate) {
            if (evt instanceof Event.UserMessage um && um.fromVoice()) {
                LOGGER.warn("STT/voice: duplicate user message dropped for companion={} preview=\"{}\"",
                        getName(), com.player2.playerengine.player2api.utils.SttLogging.messagePreview(um.message()));
            } else {
                LOGGER.warn("[EventQueueData]: duplicate event dropped companion={} type={}",
                        getName(), evt.getClass().getSimpleName());
            }
            return true;
        }
        return false;
    }

    private synchronized void addEventToQueue(Event event) {
        if (lifecycleClosed || relocationFenced) {
            LOGGER.info("[EventQueueData]: event not queued, conversation closed or relocating type={}",
                    event == null ? "null" : event.getClass().getSimpleName());
            return;
        }
        if (!CompanionWorkGate.allowsInFlightWork(this)) {
            LOGGER.info("[EventQueueData]: event not queued, companion held by the work gate companion={} type={}",
                    getName(), event == null ? "null" : event.getClass().getSimpleName());
            return;
        }
        if (isEventDuplicateOfLastMessage(event)) {
            return; // skip
        }
        if (!(event instanceof Event.CharacterMessage peer) || peer.autonomyHop() < 0) {
            deferQueuedAutonomousPeers(autonomyPulse());
        }
        if (eventQueue.size() > MAX_EVENT_QUEUE_SIZE) {
            // Delay, never drop: while the gate's cooldown runs, peer lines and person messages are not evicted.
            // This covers a line held before or after this append, and one a newly queued person just released
            // but that has not been dispatched yet. Gate off (never armed): exactly removeFirst().
            evictForCapacity(eventQueue, isPeerGateCooldownActive());
        }
        LOGGER.info("queue for UUID={} name={} adding event={} ", getUUID(), getName(), event);
        eventQueue.add(event);
    }

    /** Removes only automatic command feedback, retaining user/peer events and unrelated notes. */
    static boolean purgeQueuedCommandFeedback(Deque<? extends Event> events) {
        return events != null && events.removeIf(event -> event instanceof InfoMessage info
                && isCommandFeedbackMessage(info.message()));
    }

    static boolean isAutomaticRecoveryOrigin(DispatchOrigin origin) {
        return origin != null && origin.commandFeedback();
    }

    /** Resets the bounded JSON-recovery chain after a new root or a terminal model transport error. */
    static int resetParseRetryState(int previousParseFailures, SchematicLookupEpisode episode) {
        if (episode != null) {
            episode.reset();
        }
        return 0;
    }

    /**
     * Queue bounded, curated model context without waking the conversation dispatcher. Oversized or
     * blank input is rejected instead of truncated so arbitrary external output can never be smuggled
     * into a later prompt through this path.
     */
    public boolean deferInfo(Event.InfoMessage message) {
        // The relocation fence deliberately lets this bounded note through; a closed conversation never takes one.
        if (lifecycleClosed || !CompanionWorkGate.allowsInFlightWork(this)) {
            return false;
        }
        return addDeferredInfo(deferredInfoQueue, message);
    }

    /**
     * Destination-owned durable append for terminal task-chain feedback.
     *
     * <p>The controlled reason token is mapped to a fixed bounded English template here. The token,
     * ticket JSON, model rationale, HTTP body, exception, and diagnostic text are never concatenated into
     * model history. A delivery-before-outbox-ack retry is deduplicated by the receipt marker committed
     * inside {@link ConversationHistory#appendSystemMessageOnce}.
     */
    public ConversationHistory.AppendOnceResult enqueueRecoveryFeedbackOnce(
            UUID receiptId,
            String controlledReason
    ) {
        return enqueueRecoveryFeedbackOnce(receiptId, controlledReason, RecoveryFaultInjector.NONE);
    }

    /** Fault-injectable destination seam used by deterministic recovery crash-window tests. */
    public ConversationHistory.AppendOnceResult enqueueRecoveryFeedbackOnce(
            UUID receiptId,
            String controlledReason,
            RecoveryFaultInjector faults
    ) {
        Path historyFile = mod.getAIPersistantData().getConversationHistoryFile();
        if (historyFile == null) {
            return ConversationHistory.AppendOnceResult.DURABILITY_UNAVAILABLE;
        }
        Optional<ConversationHistory> destination = ConversationHistory.activeFor(historyFile);
        if (destination.isEmpty()) {
            return ConversationHistory.AppendOnceResult.DURABILITY_UNAVAILABLE;
        }
        return destination.get().appendSystemMessageOnce(
                receiptId,
                recoveryFeedbackTemplate(controlledReason),
                mod.getPlayer2APIService(),
                faults);
    }

    /** Pre-side-effect hard-cap reservation for a stable completion receipt. */
    public ConversationHistory.ReceiptReservationResult reserveRecoveryFeedbackReceipt(
            UUID receiptId,
            long nowEpochMs
    ) {
        Path historyFile = mod.getAIPersistantData().getConversationHistoryFile();
        return ConversationHistory.activeFor(historyFile)
                .map(history -> history.reserveRecoveryFeedbackReceipt(receiptId, nowEpochMs))
                .orElse(ConversationHistory.ReceiptReservationResult.DURABILITY_UNAVAILABLE);
    }

    /** Roll back only a pre-delivery reservation when durable operation acceptance failed. */
    public ConversationHistory.ReceiptAbandonResult abandonRecoveryFeedbackReceipt(UUID receiptId) {
        Path historyFile = mod.getAIPersistantData().getConversationHistoryFile();
        return ConversationHistory.activeFor(historyFile)
                .map(history -> history.abandonRecoveryFeedbackReceipt(receiptId))
                .orElse(ConversationHistory.ReceiptAbandonResult.DURABILITY_UNAVAILABLE);
    }

    /** Release destination protection only after the adjacent sender outbox becomes durably terminal. */
    public ConversationHistory.ReceiptTerminalResult markRecoveryFeedbackReceiptTerminal(
            UUID receiptId,
            RecoveryFeedbackReceiptLedger.TerminalDisposition disposition,
            long nowEpochMs
    ) {
        Path historyFile = mod.getAIPersistantData().getConversationHistoryFile();
        return ConversationHistory.activeFor(historyFile)
                .map(history -> history.markRecoveryFeedbackReceiptTerminal(
                        receiptId, disposition, nowEpochMs))
                .orElse(ConversationHistory.ReceiptTerminalResult.DURABILITY_UNAVAILABLE);
    }

    static String recoveryFeedbackTemplate(String controlledReason) {
        return RecoveryFeedbackReceiptLedger.controlledModelText(controlledReason);
    }

    /**
     * Terminal operator-stop barrier. It does not wake the model: pending dispatchable events are
     * removed, any pre-stop response ticket becomes stale, and a bounded truthfulness note waits for
     * the next genuine conversation turn.
     */
    public boolean cancelPendingModelActionsForOperatorStop() {
        final LLMCompleter.CancellationOutcome cancellation;
        synchronized (this) {
            cancellation = invalidateProcessingTurnAndClearEvents();
            commandAwaitingFinishAck = null;
            repeatedCommandFailureGuard.reset();
            consecutiveParseFailures = resetParseRetryState(
                    consecutiveParseFailures, schematicLookupEpisode);
            clearTtsCooldown();
            pendingSegmentActions = List.of();
            pendingChunks = List.of();
            pendingInvalidMarkers = List.of();
            gestureSuppressionReportGate.reset();
            // An owner stop ends the companion's task: a task boundary for the decision context (plan §1.5).
            decisionContext.retire();
        }
        boolean requestStillDraining = cancellation == LLMCompleter.CancellationOutcome.RETIREMENT_LIMIT_REACHED;
        String modelNote = requestStillDraining
                ? "The owner issued an immediate stop. Automation and queued actions were cancelled, but a stuck "
                        + "prior model request is still draining because the bounded worker safety limit was reached. "
                        + "New replies may be delayed; do not resume the prior action."
                : "The owner issued an immediate stop. Automation and any queued or in-flight action were cancelled. "
                        + "Do not claim the prior action completed or resume it unless the owner explicitly asks.";
        deferInfo(new InfoMessage(modelNote));
        return requestStillDraining;
    }

    /** Clears pre-stop events before atomically releasing the dispatcher slot for a new owner request. */
    private synchronized LLMCompleter.CancellationOutcome invalidateProcessingTurnAndClearEvents() {
        return invalidateProcessingTurn(true, true);
    }

    /** Invalidates only an automatic recovery turn; unrelated queued user events remain intact. */
    private synchronized LLMCompleter.CancellationOutcome invalidateAutomaticRecoveryTurnAndKeepEvents() {
        if (!isAutomaticRecoveryOrigin(activeTurnOrigin)) {
            return LLMCompleter.CancellationOutcome.NOT_ACTIVE;
        }
        return invalidateProcessingTurn(false, false);
    }

    private LLMCompleter.CancellationOutcome invalidateProcessingTurn(
            boolean clearQueuedEvents, boolean invalidateCommandCallbacks) {
        conversationTurnGate.invalidate();
        // A turn waiting on a command decision ends here too: fence aborted, lease closed, no chat call.
        cancelActiveDecision();
        releaseRepairBucket(activeTurnTicket);
        AIPersistantData historyData = responseHistoryData();
        if (historyData != null) {
            historyData.invalidatePendingCompaction();
        }
        if (invalidateCommandCallbacks) {
            conversationTurnGate.invalidateCommandCallbacks();
        }
        if (clearQueuedEvents) {
            eventQueue.clear();
            // A spawn greeting kept back by the setup hold is cleared with the queue it would have joined.
            heldSpawnGreeting = null;
        }
        endGreetingTurn(activeTurnTicket);
        LLMCompleter completer = activeLlmCompleter;
        LLMCompleter.Submission submission = activeLlmSubmission;
        activeLlmCompleter = null;
        activeLlmSubmission = null;
        turnWaypoints = Optional.empty();
        activeTurnTicket = NO_ACTIVE_TURN;
        queuedReplyCommitTicket = NO_ACTIVE_TURN;
        isProcessing = false;
        activeTurnOrigin = DispatchOrigin.untagged();
        if (invalidateCommandCallbacks) {
            // M1: a stopped command line's requester must not reach a later give/get
            commandRequester = null;
        }
        pendingParseRetry = null;
        if (completer != null && submission != null) {
            return completer.cancel(submission);
        }
        return LLMCompleter.CancellationOutcome.NOT_ACTIVE;
    }

    /** A stale callback cannot release a newer request because every dispatched turn has a unique ticket. */
    private synchronized void releaseProcessing(long turnTicket) {
        if (activeTurnTicket == turnTicket) {
            endGreetingTurn(turnTicket);
            activeLlmCompleter = null;
            activeLlmSubmission = null;
            turnWaypoints = Optional.empty();
            activeTurnTicket = NO_ACTIVE_TURN;
            queuedReplyCommitTicket = NO_ACTIVE_TURN;
            isProcessing = false;
            activeTurnOrigin = DispatchOrigin.untagged();
        }
    }

    /**
     * The greeting's turn is over (a reply was committed, or it failed, timed out or was fenced): the forced gesture
     * belongs to no later turn (fix round 2).
     */
    private void endGreetingTurn(long turnTicket) {
        if (turnTicket != NO_ACTIVE_TURN && greetingTurnTicket == turnTicket) {
            isGreetingResponse = false;
            greetingTurnTicket = NO_ACTIVE_TURN;
        }
    }

    /**
     * The turn of this ticket carries the first-meeting greeting: its reply is forced into the greeting gesture, it
     * sees the core controls only and skips the decision pre-check. Any other first reply of a conversation (a return
     * or death-revival message, a player's first message after a relocation) is an ordinary turn (owner decision
     * 2026-12-24, playtest 3).
     */
    private boolean firstMeetingGreetingTurn(long turnTicket) {
        return isGreetingResponse && turnTicket != NO_ACTIVE_TURN && greetingTurnTicket == turnTicket
                && greetingTurnForcesGesture;
    }

    /** Serializes the final ticket check, billing-bucket submission, and cancellable handle capture. */
    private synchronized boolean submitDecisionIfCurrent(
            long turnTicket,
            LLMCompleter completer,
            ConversationHistory history,
            Consumer<JsonObject> onResponse,
            Consumer<String> onError,
            String phase,
            boolean handoffFromActiveRequest) {
        return submitDecisionIfCurrent(turnTicket, completer, history, onResponse, onError, phase,
                handoffFromActiveRequest, null, null, null);
    }

    /** As above for a post-reply retry: {@code retryHandoff} is marked the moment its follow-up is accepted. */
    private synchronized boolean submitDecisionIfCurrent(
            long turnTicket,
            LLMCompleter completer,
            ConversationHistory history,
            Consumer<JsonObject> onResponse,
            Consumer<String> onError,
            String phase,
            boolean handoffFromActiveRequest,
            RetryHandoffState retryHandoff) {
        return submitDecisionIfCurrent(turnTicket, completer, history, onResponse, onError, phase,
                handoffFromActiveRequest, null, null, retryHandoff);
    }

    private synchronized boolean submitDecisionIfCurrent(
            long turnTicket,
            LLMCompleter completer,
            ConversationHistory history,
            Consumer<JsonObject> onResponse,
            Consumer<String> onError,
            String phase,
            boolean handoffFromActiveRequest,
            @Nullable ChatSlotReservation reservation,
            @Nullable Long deadlineNanos) {
        return submitDecisionIfCurrent(turnTicket, completer, history, onResponse, onError, phase,
                handoffFromActiveRequest, reservation, deadlineNanos, null);
    }

    /**
     * As above, carrying a command decision's chat-slot reservation (initial submission only) or a governing turn
     * deadline (the decision recovery's handoff only). The completer transfers the reservation to the accepted
     * request; a refusal leaves it with the caller's lease, which releases it. With a deadline the completer never
     * starts the request after it and stops waiting at it. A post-reply retry's {@code retryHandoff} is marked
     * submitted as soon as acceptance is known, before any further step.
     */
    private synchronized boolean submitDecisionIfCurrent(
            long turnTicket,
            LLMCompleter completer,
            ConversationHistory history,
            Consumer<JsonObject> onResponse,
            Consumer<String> onError,
            String phase,
            boolean handoffFromActiveRequest,
            @Nullable ChatSlotReservation reservation,
            @Nullable Long deadlineNanos,
            @Nullable RetryHandoffState retryHandoff) {
        if (lifecycleClosed || relocationFenced
                || activeTurnTicket != turnTicket || !conversationTurnGate.accepts(turnTicket)) {
            LOGGER.info("Skipping stale {} model request after authenticated owner stop for bot={}",
                    phase, getName());
            releaseProcessing(turnTicket);
            return false;
        }
        if (!CompanionWorkGate.allowsInFlightWork(this)) {
            LOGGER.info("Skipping {} model request: companion held by the work gate bot={}", phase, getName());
            releaseProcessing(turnTicket);
            return false;
        }
        if (pendingValidCommandsBlock != null && !LogEgressGuard.retainsCommandBlock(
                history.getCappedMessages("RAG command preflight"),
                pendingValidCommandsBlock)) {
            applyRagPromptState(RagPromptStateTransition.requestBudgetFailure());
            retrievalPromptCache.invalidate();
            pendingLearnSuggestion = Optional.empty();
            traceRetrieval("request_budget_failure", null);
            deferInfo(new InfoMessage(
                    "The command request was not sent because its required instructions exceeded the request limit. "
                    + "No action was taken. Ask for a shorter request before trying again."));
            MinecraftServer server = mod.getPlayer().getServer();
            if (server != null) {
                server.execute(() -> mod.reportAgenticProgress(Component.translatable(
                        "message.playerengine.rag.prompt_budget_failed"), true));
            }
            releaseProcessing(turnTicket);
            return false;
        }
        if (retrievalTurn != null) {
            retrievalTurn.seal();
        }
        traceRetrieval("dispatch_" + phase, null);
        // Initial dispatch, deep-search handoff (C2) and post-decision retry (C3) all keep the turn's feature.
        Player2Feature feature = featureForDispatch(activeTurnOrigin);
        LLMCompleter.Submission submission = submitModelRequest(completer, activeLlmSubmission, history,
                onResponse, onError, feature, handoffFromActiveRequest, reservation, deadlineNanos);
        if (submission.accepted() && retryHandoff != null) {
            retryHandoff.markSubmitted();
        }
        if (!submission.accepted()) {
            LOGGER.warn("Model request submission was rejected for bot={} phase={}", getName(), phase);
            releaseProcessing(turnTicket);
            return false;
        }
        activeLlmCompleter = completer;
        activeLlmSubmission = submission;
        return true;
    }

    /**
     * The low-level billing-bucket submission of {@link #submitDecisionIfCurrent} (seam for the offline self-tests,
     * which replace only the network send). The outer ticket, work-gate and request-budget checks, accepted/refused
     * handling and active-submission bookkeeping stay in the caller. Network dependencies are resolved here.
     */
    LLMCompleter.Submission submitModelRequest(
            LLMCompleter completer,
            @Nullable LLMCompleter.Submission activeSubmission,
            ConversationHistory history,
            Consumer<JsonObject> onResponse,
            Consumer<String> onError,
            Player2Feature feature,
            boolean handoffFromActiveRequest,
            @Nullable ChatSlotReservation reservation,
            @Nullable Long deadlineNanos) {
        Player2APIService service = mod.getPlayer2APIService();
        return handoffFromActiveRequest && deadlineNanos != null
                ? completer.processToJsonAfter(activeSubmission,
                        service, history, onResponse, onError, true, AiTaskClass.DECISION,
                        feature, deadlineNanos)
                : handoffFromActiveRequest
                ? completer.processToJsonAfter(activeSubmission,
                        service, history, onResponse, onError, true, AiTaskClass.DECISION,
                        feature, reservation)
                : reservation != null
                ? completer.processToJson(
                        service, history, onResponse, onError, true, AiTaskClass.DECISION,
                        feature, reservation)
                : completer.processToJson(
                        service, history, onResponse, onError, true, AiTaskClass.DECISION,
                        feature);
    }

    static boolean hasDispatchableEvents(Deque<Event> events) {
        return events != null && !events.isEmpty();
    }

    static boolean addDeferredInfo(Deque<Event.InfoMessage> target, Event.InfoMessage message) {
        if (target == null || message == null || message.message() == null
                || message.message().isBlank()
                || message.message().length() > MAX_DEFERRED_INFO_MESSAGE_LENGTH) {
            return false;
        }
        synchronized (target) {
            if (target.contains(message)) {
                return true;
            }
            while (target.size() >= MAX_DEFERRED_INFO_QUEUE_SIZE) {
                target.pollFirst();
            }
            target.addLast(message);
            return true;
        }
    }

    static int mergeDeferredInfoForProcessing(
            Deque<Event> dispatchableEvents,
            Deque<Event.InfoMessage> deferredInfo) {
        if (!hasDispatchableEvents(dispatchableEvents) || deferredInfo == null || deferredInfo.isEmpty()) {
            return 0;
        }
        List<Event.InfoMessage> pending = new ArrayList<>(MAX_DEFERRED_INFO_QUEUE_SIZE);
        synchronized (deferredInfo) {
            Event.InfoMessage next;
            while ((next = deferredInfo.pollFirst()) != null) {
                pending.add(next);
            }
        }
        for (int i = pending.size() - 1; i >= 0; i--) {
            dispatchableEvents.addFirst(pending.get(i));
        }
        return pending.size();
    }

    private Optional<String> getReminderStringFromLastEvent(Event lastEvent) {
        if (lastEvent instanceof Event.UserMessage) {
            String audienceReminder = ((Event.UserMessage) lastEvent).userName().equals(getMod().getOwnerUsername())
                    ? Prompts.reminderOnOwnerMsg
                    : Prompts.reminderOnOtherUSerMsg;
            return Optional.of(Prompts.isCompactAiNpcPromptEnabled()
                    ? audienceReminder
                    : audienceReminder + " " + Prompts.generalConversationReminder);
        }
        if (lastEvent instanceof Event.CharacterMessage) {
            // This plan (masterplan/peer-talk-restraint-plan.md) OWNS the CharacterMessage reminder text
            // (the single per-turn reminder slot for a peer head event). Do NOT overwrite this slot from
            // another track — extend Prompts.reminderOnAIMsg(int) instead. The streak read here reflects
            // the START-OF-TURN value: this method is called at process() (~:424) BEFORE handleLlmResponse
            // increments/resets consecutivePeerReplies for this turn, so the reminder count is correct.
            String peerReminder = Prompts.reminderOnAIMsg(getConsecutivePeerReplies());
            return Optional.of(Prompts.isCompactAiNpcPromptEnabled()
                    ? peerReminder
                    : peerReminder + " " + Prompts.generalConversationReminder);
        }
        return Prompts.isCompactAiNpcPromptEnabled()
                ? Optional.empty()
                : Optional.of(Prompts.generalConversationReminder);
    }

    // --- Phase B3: per-turn RAG helpers ---

    /**
     * Updates the NPC system prompt with a RAG-retrieved command set for the given turn.
     *
     * <p>Skips retrieval on greeting turns and when the goal text is too short.
     * Reuses cached hits when the batch contains only InfoMessage events.
     * Uses the full registered catalogue when retrieval is empty, weak or unavailable.
     */
    @Nullable RetrievalStep maybeUpdateRagSystemPrompt(Event.UserMessage lastUserMsgForRag) {
        Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
        retrievalQuery = lastUserMsgForRag == null ? null : lastUserMsgForRag.message();
        if (!config.isRagLiveEnabled()) {
            // A live disable must not retain the previous turn's reduced RAG block. Restore the
            // full/base prompt on this turn and discard session-scoped retrieval material so a later
            // re-enable starts from a clean retrieval state. This emits no log or feedback text.
            cachedRetrievalHits = List.of();
            cachedPromptIdHash = 0;
            cachedValidCommandsBlock = null;
            retrievalPromptCache.invalidate();
            retrievalTurn = null;
            retrievalService = null;
            activeRetrievalHits = List.of();
            activePromptToolIds = Set.of();
            pendingValidCommandsBlock = null;
            pendingFullCommandCatalog = null;
            activeRagPromptMode = "rag_disabled";
            lastRagGoalText = "";
            ragFallbackWarnedOnce = false;
            if (liveRagManagedSystemPrompt) {
                mod.getAIPersistantData().updateSystemPrompt();
                liveRagManagedSystemPrompt = false;
            }
            traceRetrieval("rag_disabled", null);
            return null;
        }
        liveRagManagedSystemPrompt = true;

        MinecraftServer server = mod.getPlayer().getServer();
        UUID ownerUuid = mod.getOwner() != null ? mod.getOwner().getUUID() : null;
        retrievalTurn = RagIndex.beginTurn(server, ownerUuid, retrievalPromptCache);
        RetrievalTurnSnapshot snapshot = retrievalTurn == null ? null : retrievalTurn.snapshot();
        retrievalService = snapshot == null ? null : RagIndex.getServiceForOwner(server, ownerUuid, retrievalTurn);
        retrievalService = RetrievalTraceLogger.trace(retrievalService, getUUID(), ownerUuid, activeTurnTicket);
        snapshot = synchronizeEffectiveRetrievalSnapshot(retrievalService);
        RetrievalPromptCache.Entry cached = snapshot == null ? null : retrievalPromptCache.get(snapshot);
        if (cached == null) {
            retrievalPromptCache.invalidate();
            cachedRetrievalHits = List.of();
            cachedPromptIdHash = 0;
            cachedValidCommandsBlock = null;
        } else {
            cachedRetrievalHits = cached.hits();
            cachedValidCommandsBlock = cached.renderedValidCommands();
            cachedPromptIdHash = RagPromptBuilder.toolIdSetHash(
                    RagPromptBuilder.ALWAYS_INCLUDE_IDS, cached.hits());
        }

        // Greeting turn: inject the always-include set only (no content-based retrieval yet). That is the first-meeting
        // greeting's turn and any other first reply of a conversation without a player message (a return or
        // death-revival message: a new body has no cached hits, so the cache path would send the full list). A
        // player's first message after a relocation retrieves as usual (playtest 3, fix D).
        if (firstMeetingGreetingTurn(activeTurnTicket) || (isGreetingResponse && lastUserMsgForRag == null)) {
            updateSystemPromptAlwaysIncludeOnly();
            traceRetrieval("greeting", null);
            return null;
        }

        // InfoMessage-only batch or autonomous step: reuse cached hits from the previous user turn.
        if (lastUserMsgForRag == null) {
            applyRagPromptFromCache(config, "info_or_autonomous");
            return null;
        }

        // Short goal text: not enough signal for BM25 — reuse cached hits.
        String goalText = lastUserMsgForRag.message();
        lastRagGoalText = goalText;
        if (!RagPromptBuilder.hasSubstantiveGoalText(goalText, config.getRagMinGoalCharsClamped())) {
            applyRagPromptFromCache(config, "short_goal");
            return null;
        }

        // Resolve the owner-scoped composed service once under this turn's immutable snapshot.
        ToolRetrievalService retriever = retrievalService;

        if (retriever == null) {
            if (!ragFallbackWarnedOnce) {
                LOGGER.warn("[RAG] retriever null for bot={} owner={}; set ragLiveEnabled=false to silence. "
                        + "Using the full registered command catalogue.", getName(), ownerUuid);
                ragFallbackWarnedOnce = true;
            }
            applyRagPromptState(RagPromptStateTransition.fromActiveResult(
                    null, true, Set.of(), Set.of(), "retriever_unavailable")
                    .render(null, mod.getCommandExecutor()));
            pendingLearnSuggestion = Optional.empty();
            traceRetrieval("retriever_unavailable", null);
            mod.getAIPersistantData().updateSystemPromptStatic();
            return null;
        }

        int topK = config.getRagTopKClamped();
        RetrievalConfidenceThresholds thresholds = RetrievalConfidenceThresholds.fromConfig(config);
        RetrievalResult firstPass = retriever.retrieveWithConfidence(
                goalText, topK, null, thresholds, snapshot);
        snapshot = synchronizeEffectiveRetrievalSnapshot(retriever);

        localWaypointLead = firstPass == null || firstPass.hits() == null || firstPass.hits().isEmpty()
                ? null : firstPass.hits().get(0).toolId();
        // Hold the local prompt before any paid work. A weak local match is the best reason to ask Jev first.
        RagPromptStateTransition transition = RagPromptStateTransition.fromActiveResult(
                firstPass, config.isRagFallbackToFullList(), Set.of(), Set.of(), "first_pass")
                .withGoal(goalText).render(retriever.getRegistry(), mod.getCommandExecutor());
        pendingLearnSuggestion = Optional.empty();
        applyRagPromptState(transition);
        traceRetrieval("first_pass", firstPass);
        retrievalPromptCache.put(snapshot, cachedRetrievalHits, cachedValidCommandsBlock);
        mod.getAIPersistantData().updateSystemPromptStatic();
        return new RetrievalStep(firstPass, transition, retriever, snapshot, "first_pass", false);
    }

    // --- Command decisions (plan W4): prelude admission, server-thread continuation, recovery, context ---

    /** The service this conversation's decisions run through; offline self-tests substitute their own. */
    CommandDecisionService decisionService() {
        return CommandDecisionService.global();
    }

    /** Local confidence, shortlists and aliases have no vote on an eligible Jev turn. */
    private boolean maybeStartCommandDecision(TurnContinuation continuation,
            Player2PayerResolution.ApiBillingContext billing) {
        Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
        Event.UserMessage userMsg = continuation.lastUserMsgForRag();
        if (!config.isEnableCommandDecisions() || !continuation.playerTurn()
                || firstMeetingGreetingTurn(continuation.turnTicket())
                || userMsg == null || !RagPromptBuilder.hasSubstantiveGoalText(userMsg.message(), 1) || billing == null) {
            return false;
        }
        LivingEntity body = mod.getPlayer();
        MinecraftServer server = body == null ? null : body.getServer();
        if (server == null) return false;

        // Resolve language and syntax metadata only. No owner index lookup or local scoring on this path.
        UUID owner = mod.getOwner() == null ? null : mod.getOwner().getUUID();
        retrievalQuery = lastRagGoalText = userMsg.message();
        retrievalTurn = RagIndex.beginTurn(server, owner, retrievalPromptCache);
        retrievalService = RagIndex.getGlobal();
        RetrievalStep step = decisionPrelude(lastRagGoalText, retrievalService,
                retrievalTurn == null ? null : retrievalTurn.snapshot(), decisionCommandExecutor());
        DecisionEligibility.Turn turn = new DecisionEligibility.Turn(getUUID(), continuation.turnTicket(), billing,
                userMsg.authenticatedUserUuid(), continuation.playerTurn(), true, false,
                DecisionPayerMatrix.inputFor(billing), decisionBaseUrl(config));
        Set<String> liveIds = DecisionCatalogueStamp.liveCommandIds(decisionCommandExecutor());
        return startCommandDecision(continuation, step, turn, Player2NpcOwnerSettingsReader.decisionSettings(server),
                mod.getPlayer2APIService(), () -> collectDecisionFacts(server, userMsg, step, liveIds),
                config.getDecisionModel(), config.getDecisionDeadlineMsClamped(), server::isSameThread,
                task -> scheduleOnServer(server, task));
    }

    static RetrievalStep decisionPrelude(String goal, ToolRetrievalService metadata, RetrievalTurnSnapshot snapshot,
            CommandExecutor executor) {
        // A neutral full catalogue supports chat/clarify responses and later autonomous turns without
        // leaking the previous user turn's cached candidates. The ranker receives the live IDs directly.
        RagPromptStateTransition neutral = RagPromptStateTransition.decisionBaseline(goal)
                .render(metadata == null ? null : metadata.getRegistry(), executor);
        return new RetrievalStep(null, neutral, metadata, snapshot, "decision_first", false);
    }

    /**
     * Admission and start of one decision with the turn's live inputs (package-private so the offline self-tests
     * can supply fakes for the world-bound inputs). The catalogue stamp is taken here, on the server thread.
     */
    boolean startCommandDecision(TurnContinuation continuation, RetrievalStep step, DecisionEligibility.Turn turn,
            DecisionEligibility.Settings settings, Player2APIService service,
            Supplier<DecisionFactsCollector.Collected> facts, String model, int deadlineMs,
            BooleanSupplier onServerThread, CommandDecisionService.ServerScheduler scheduler) {
        CommandExecutor executor = decisionCommandExecutor();
        List<String> optionIds = DecisionCatalogueStamp.liveCommandIds(executor).stream().sorted().toList();
        String catalogueHash = DecisionCatalogueStamp.liveCommandSetHash(optionIds);
        CommandDecisionService.Admission admission = new CommandDecisionService.Admission(turn, settings, service,
                facts, optionIds, model, deadlineMs, onServerThread, scheduler, this::releaseProcessing,
                (lease, resolution) -> resumeDecisionTurn(continuation, step, catalogueHash, lease, resolution));
        CommandDecisionService.Started started = decisionService().admitAndStart(admission);
        if (started instanceof CommandDecisionService.Running running) {
            activeDecisionLease = running.lease();
            return true;
        }
        DecisionOutcome reason = ((CommandDecisionService.Skipped) started).reason();
        if (reason != DecisionOutcome.DISABLED_SERVER && reason != DecisionOutcome.DISABLED_PLAYER) {
            traceDecision("decision_skip_" + reason.code(), null);
        }
        // Preserve the extra repair opportunity for technical refusals. A player opt-out or a
        // payer/budget guard never turns a strong local result into an extra paid request.
        decisionNeedsRepair = switch (reason) {
            case UNSUPPORTED, BUSY_LOCAL, TOO_MANY_OPTIONS, TOO_LARGE, INVALID_LOCAL, INTERNAL_ERROR -> true;
            default -> false;
        };
        return false;
    }

    void publishDecisionPrompt() {
        liveRagManagedSystemPrompt = true;
        mod.getAIPersistantData().updateSystemPromptStatic();
    }

    /** The live executor the decision offers and re-checks (seam for the offline self-tests). */
    CommandExecutor decisionCommandExecutor() {
        return mod.getCommandExecutor();
    }

    /** Retrieval-trace line for a decision step (disk log only; reason codes, never text). */
    void traceDecision(String code, @Nullable RetrievalResult result) {
        traceRetrieval(code, result);
    }

    /** Where a decision for this server would be sent; unsupported marks and criteria format are kept per target. */
    private static String decisionBaseUrl(Player2ServerRuntimeConfig config) {
        if (config.isDedicatedClientProxy()) {
            return "relay";
        }
        try {
            String baseUrl = Player2HTTPUtils.transport().baseUrl();
            return baseUrl == null ? "unknown" : baseUrl;
        } catch (RuntimeException unavailable) {
            return "unknown";
        }
    }

    /** Server tick queue only; a stopping server refuses (the lease then closes with SCHEDULE_FAILED). */
    private static boolean scheduleOnServer(MinecraftServer server, Runnable task) {
        if (server == null || server.isStopped() || !server.isRunning()) {
            return false;
        }
        server.tell(new TickTask(server.getTickCount() + 1, task));
        return true;
    }

    /**
     * The context scope of a player turn (plan §1.5), or null: switch off, not a player turn, no authenticated player
     * or payer, no world, no task chain, or the payer or the player opted out. A task change since the last observation
     * advances the context epoch first; so does a player turn whose identity (player, payer, world) differs from the
     * previous player turn's, or has none, so facts of another task, speaker, payer or world (including ones from
     * before a change away and back) never match. A turn no player started keeps the epoch and has no scope. Facts
     * outside the current scope never reach a request.
     */
    @Nullable DecisionFactsCollector.Scope beginDecisionContextTurn(
            @Nullable Player2PayerResolution.ApiBillingContext billing, @Nullable Event.UserMessage userMsg) {
        if (userMsg == null || !Player2ServerConfigHolder.get().isEnableCommandDecisions()) {
            return null;
        }
        boolean taskChain = observeDecisionTask();
        CommandDecisionService.ConversationContext.Identity identity = taskChain
                ? decisionIdentity(billing, userMsg) : null;
        long epoch = decisionContext.beginPlayerTurn(identity);
        if (identity == null) {
            return null;
        }
        return new DecisionFactsCollector.Scope(identity.player(), getUUID(), identity.payer(), identity.dimension(),
                decisionService().sessionId(), epoch, 0L);
    }

    /** Player, payer and world of a player turn, or null when unprovable or when either of them opted out. */
    private @Nullable CommandDecisionService.ConversationContext.Identity decisionIdentity(
            @Nullable Player2PayerResolution.ApiBillingContext billing, Event.UserMessage userMsg) {
        UUID player = userMsg.authenticatedUserUuid();
        UUID payer = billing == null ? null : billing.payerUuid();
        DecisionEligibility.Settings settings = decisionSettings();
        String dimension = decisionDimension();
        if (player == null || payer == null || settings == null || dimension == null) {
            return null;
        }
        if (settings.optedOut(payer) || settings.optedOut(player)) {
            return null;
        }
        return new CommandDecisionService.ConversationContext.Identity(player, payer, dimension);
    }

    /** The owner settings of this companion's server, or null without one (seam for the offline self-tests). */
    @Nullable DecisionEligibility.Settings decisionSettings() {
        LivingEntity body = mod == null ? null : mod.getPlayer();
        MinecraftServer server = body == null ? null : body.getServer();
        return server == null ? null : Player2NpcOwnerSettingsReader.decisionSettings(server);
    }

    /** The companion's current dimension id, or null without a world (seam for the offline self-tests). */
    @Nullable String decisionDimension() {
        LivingEntity body = mod == null ? null : mod.getPlayer();
        return body == null || body.level() == null ? null : body.level().dimension().location().toString();
    }

    /**
     * Server tick (plan §1.5): a dimension change or a task change since the last tick, or the server switch going
     * off, advances the context epoch and drops this conversation's facts. With the switch off nothing about the world
     * or the task is read.
     */
    public void observeDecisionContextBoundaries() {
        if (!Player2ServerConfigHolder.get().isEnableCommandDecisions()) {
            decisionContext.observe(null);
            decisionContext.forgetTask();
            return;
        }
        decisionContext.observe(decisionDimension());
        observeDecisionTask();
    }

    /** The companion's user task chain, or null without one (seam for the offline self-tests). */
    @Nullable UserTaskChain decisionTaskChain() {
        return mod == null ? null : mod.getUserTaskChain();
    }

    /**
     * Accounts for the companion's task boundaries since the last observation (plan §1.5 task change): one not caused
     * by this conversation's own current-epoch model command, or a missing task chain, advances the context epoch and
     * drops the facts. Call only with the switch on.
     *
     * @return false when the companion has no task chain (task provenance cannot be proven)
     */
    private boolean observeDecisionTask() {
        UserTaskChain chain = decisionTaskChain();
        if (chain == null) {
            decisionContext.observeTask(null, List.of());
            return false;
        }
        if (!decisionContext.knowsTaskGeneration(chain.taskGeneration())) {
            UserTaskChain.TaskBoundaries boundaries = chain.taskBoundaries();
            decisionContext.observeTask(boundaries.generation(), boundaries.origins());
        }
        return true;
    }

    /**
     * A recorded fact's scope may still be used: the switch is on, neither its player nor its payer opted out since,
     * and it belongs to this session. An opt-out or the switch going off also drops the facts already held. A task
     * change since the last observation is accounted for first, so a fact from before it carries a retired epoch and
     * the context records nothing for it.
     */
    private boolean decisionScopeStillPermitted(DecisionFactsCollector.Scope scope) {
        DecisionEligibility.Settings settings = Player2ServerConfigHolder.get().isEnableCommandDecisions()
                ? decisionSettings() : null;
        if (settings == null || !settings.enabled() || settings.optedOut(scope.player())
                || settings.optedOut(scope.payer())) {
            decisionContext.retire();
            return false;
        }
        if (!observeDecisionTask()) {
            return false;
        }
        // Another session, or a world other than the one the scope was taken in, is never recorded (the tick or the
        // next player turn retires that epoch).
        return scope.session() == decisionService().sessionId()
                && Objects.equals(decisionDimension(), scope.dimension());
    }

    /** One bounded facts snapshot on the server thread, after eligibility and before dispatch (plan §1.5). */
    private DecisionFactsCollector.Collected collectDecisionFacts(MinecraftServer server, Event.UserMessage userMsg,
            RetrievalStep step, Set<String> liveIds) {
        String language = step.snapshot() == null ? "en_us" : step.snapshot().activeRetrievalLocale();
        DecisionFactsCollector.Scope scope = turnDecisionScope;
        DecisionFactsCollector.Snapshot source = null;
        if (scope != null && !observeDecisionTask()) {
            scope = null;
        }
        if (scope == null) {
            // No provable provenance: only the safe current-turn facts.
            scope = new DecisionFactsCollector.Scope(new UUID(0L, 0L), getUUID(), new UUID(0L, 0L), "", 0L, 0L, 0L);
        } else {
            source = decisionContext.snapshot(scope, decisionCompanionFacts());
        }
        DecisionFactsCollector.Collected facts = new DecisionFactsCollector(server::isSameThread)
                .collect(userMsg.message(), language, scope, source, liveIds);
        // The admission supplier runs on the server thread after opt-outs and payer checks.
        // Discard the detailed view before dispatch. Never hold coordinates across the decision wait.
        waypointReference = WaypointPromptContext.resourceReference(userMsg.message(), facts.facts().exchanges());
        return WaypointPromptContext.capture(mod, activeTurnTicket, true, userMsg, null, List.of(), waypointReference)
                .map(snapshot -> facts.withWaypoints(snapshot.decisionWaypoints())).orElse(facts);
    }

    /** Busy flag and held item only; the current task's item, count and target stay unknown (never inferred). */
    private DecisionFacts.Companion decisionCompanionFacts() {
        boolean busy = false;
        String held = null;
        try {
            busy = mod.getUserTaskChain() != null && mod.getUserTaskChain().isActive();
            LivingEntity body = mod.getPlayer();
            ItemStack stack = body == null ? ItemStack.EMPTY : body.getMainHandItem();
            if (!stack.isEmpty()) {
                String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                held = id.length() <= 64 ? id : null;
            }
        } catch (RuntimeException unavailable) {
            // Unknown companion state is left unknown.
        }
        return new DecisionFacts.Companion(busy, null, held, null, null, null);
    }

    /**
     * Server-thread continuation of a decision turn; called at most once, only while the lease is open. Picks the
     * prompt (decision subset, today's held fallback, or today's prompt re-rendered after a catalogue change), then
     * runs the unchanged second half of the turn with the reservation and closes the lease exactly once.
     */
    void resumeDecisionTurn(TurnContinuation continuation, RetrievalStep step, String preludeCatalogueHash,
            DecisionTurnLease lease, CommandDecisionService.Resolution resolution) {
        try {
            continueDecisionTurn(continuation, step, preludeCatalogueHash, lease, resolution);
        } finally {
            if (activeDecisionLease == lease && lease.isClosed()) {
                activeDecisionLease = null;
            }
        }
    }

    private void continueDecisionTurn(TurnContinuation continuation, RetrievalStep step, String preludeCatalogueHash,
            DecisionTurnLease lease, CommandDecisionService.Resolution resolution) {
        long ticket = continuation.turnTicket();
        if (lease.isClosed()) {
            return;
        }
        if (!conversationTurnGate.accepts(ticket) || !decisionBotAlive()) {
            // Whoever invalidated the turn already ended it: no chat call.
            lease.close(DecisionOutcome.TerminalCause.STALE_TICKET);
            return;
        }
        CommandExecutor executor = decisionCommandExecutor();
        String liveHash = DecisionCatalogueStamp.liveCommandSetHash(executor);
        DecisionContinuation plan = decisionContinuation(step, preludeCatalogueHash, liveHash, resolution,
                step.retriever() == null ? null : step.retriever().getRegistry(), executor,
                mod != null && mod.isAutonomyOn());
        decisionSubsetActive = plan.decisionUsed();
        decisionAnswered = plan.decisionUsed() || (resolution.kind() == DecisionOutcome.Kind.ANSWERED
                && resolution.ranking() != null && resolution.ranking().informative()
                && switch (resolution.reason()) {
                    case DECISION_CHAT, DECISION_CLARIFY, DECISION_CORE_FIRST -> true;
                    default -> false;
                });
        boolean sameCatalogue = Objects.equals(preludeCatalogueHash, liveHash);
        if (!decisionAnswered && sameCatalogue) {
            // Neither the Jev shortlist nor a precomputed local guess is reused on failure.
            // A null local step has already installed the cache, unavailable or disabled prompt.
            step = maybeUpdateRagSystemPrompt(continuation.lastUserMsgForRag());
        } else {
            applyRagPromptState(plan.transition());
            publishDecisionPrompt();
        }
        decisionTurnBillingKey = lease.billingKey();
        // The governing turn deadline: the decision wait's own bound plus one chat request's worker bound.
        decisionTurnDeadlineNanos = lease.bound().deadlineNanos() + LLMCompleter.chatWorkerTimeoutNanos();
        // A decision never creates a learn suggestion or an alias (plan §2.2).
        pendingLearnSuggestion = Optional.empty();
        traceDecision(plan.trace(), step == null ? null : step.p0());
        if (step != null && step.snapshot() != null) {
            retrievalPromptCache.put(step.snapshot(), cachedRetrievalHits, cachedValidCommandsBlock);
        }
        // A changed live catalogue has already been re-rendered. Do not repair obsolete candidates.
        if (!decisionAnswered && sameCatalogue && step != null
                && startDeepCheck(continuation, step, lease.admitted().billing(), lease)) return;
        boolean submitted = continueTurn(continuation, lease.chatSlot());
        lease.close(submitted
                ? plan.decisionUsed() ? DecisionOutcome.TerminalCause.SUBMITTED
                        : DecisionOutcome.TerminalCause.FALLBACK_SUBMITTED
                : conversationTurnGate.accepts(ticket) ? DecisionOutcome.TerminalCause.SUBMISSION_REFUSED
                        : DecisionOutcome.TerminalCause.STALE_TICKET);
    }

    /** Only the HTTP request leaves the tick. Capture the payer before a stop can start a different turn. */
    Supplier<DeepCheckRephraseService.Reply> deepCheckRequest(String prompt) {
        Player2APIService captured = mod.getPlayer2APIService().captureBillingForBackgroundWork();
        return () -> DeepCheckRephraseService.request(captured, prompt);
    }

    BudgetThresholds deepCheckLimits(Player2PayerResolution.ApiBillingContext billing) {
        return mod.getPlayer2APIService().thresholdsFor(billing);
    }

    Executor deepCheckExecutor() {
        return PlayerEngine.getExecutor();
    }

    CommandDecisionService.ServerScheduler deepCheckScheduler() {
        MinecraftServer server = mod.getPlayer().getServer();
        return task -> scheduleOnServer(server, task);
    }

    private synchronized boolean holdRepairBucket(TurnContinuation turn) {
        if (activeTurnTicket != turn.turnTicket() || !conversationTurnGate.accepts(turn.turnTicket())
                || !turn.completer().holdForRepair(turn)) return false;
        heldRepairTurn = turn;
        return true;
    }

    private synchronized void releaseRepairBucket(long ticket) {
        if (heldRepairTurn != null && heldRepairTurn.turnTicket() == ticket) {
            heldRepairTurn.completer().releaseRepair(heldRepairTurn);
            heldRepairTurn = null;
        }
    }

    boolean startDeepCheck(TurnContinuation turn, RetrievalStep step, Player2PayerResolution.ApiBillingContext billing,
            @Nullable DecisionTurnLease lease) {
        Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
        if (!config.isEnableDeepCheckRephrase() || decisionAnswered || step.deepCheckAttempted()
                || deepCheckAttemptsThisTurn >= config.getDeepCheckMaxAttemptsPerTurnClamped()
                || step.p0() == null || step.p0().confidence() == null || step.retriever() == null
                || RetrievalFailureReason.isCode(step.p0().confidence().reason())
                || turn.lastUserMsgForRag() == null || !conversationTurnGate.accepts(turn.turnTicket())
                || !decisionBotAlive() || !CompanionWorkGate.allowsInFlightWork(this)) return false;

        Player2PayerResolution.ApiBillingContext current = decisionRecoveryBilling();
        if (current == null || billing == null || billing.billingKey() == null
                || !billing.billingKey().equals(current.billingKey())) return false;
        DeepCheckBudgetGate.SkipReason skip = DeepCheckBudgetGate.preflight(billing);
        if (skip != DeepCheckBudgetGate.SkipReason.NONE) {
            traceDecision("deep_check_skipped_" + skip.name().toLowerCase(Locale.ROOT), step.p0());
            return false;
        }
        if (!BudgetTracker.canAffordRepairAndChat(billing.billingKey(), deepCheckLimits(billing),
                lease == null ? null : lease.chatSlot())) {
            traceDecision("deep_check_keep_chat_slot", step.p0());
            return false;
        }
        String goal = turn.lastUserMsgForRag().message();
        String prompt = DeepCheckPrompt.buildUserPrompt(goal, step.p0().hits(), step.retriever().getRegistry(),
                step.p0().confidence());
        Supplier<DeepCheckRephraseService.Reply> request = deepCheckRequest(prompt);
        CommandDecisionService.ServerScheduler scheduler = deepCheckScheduler();
        String catalogue = DecisionCatalogueStamp.liveCommandSetHash(decisionCommandExecutor());
        if (lease == null && !holdRepairBucket(turn)) return false;
        if (!DeepCheckBudgetGate.reserveDeepCheckSlot(billing)) {
            if (lease == null) releaseRepairBucket(turn.turnTicket());
            return false;
        }
        if (lease != null && !decisionService().deferForFallback(lease)) return false;
        deepCheckAttemptsThisTurn++;
        lastDeepCheckTriggerReason = lease == null && step.p0().confidence().weak() ? "heuristic_weak" : "decision_fallback";
        long ticket = turn.turnTicket();
        try {
            traceDecision("deep_check_start_" + lastDeepCheckTriggerReason, step.p0());
            CompletableFuture.supplyAsync(() -> {
                if (!Player2ServerConfigHolder.get().isEnableDeepCheckRephrase()
                        || !conversationTurnGate.accepts(ticket) || (lease != null && lease.isClosed())
                        || !CompanionWorkGate.allowsInFlightWork(this)) return null;
                return request.get();
            }, deepCheckExecutor()).orTimeout(LLMCompleter.chatWorkerTimeoutNanos(), TimeUnit.NANOSECONDS)
                    .whenComplete((reply, error) -> {
                        try {
                            if (scheduler.schedule(() -> resumeDeepCheck(turn, step, lease, catalogue, reply))) return;
                        } catch (RuntimeException refused) {
                            LOGGER.warn("deep_check_schedule_refused");
                        }
                        finishDeepCheck(ticket, lease, DecisionOutcome.TerminalCause.SCHEDULE_FAILED);
                    });
        } catch (RuntimeException refused) {
            // The held local prompt is still usable when no worker is available.
            resumeDeepCheck(turn, step, lease, catalogue, null);
        }
        return true;
    }

    private void resumeDeepCheck(TurnContinuation turn, RetrievalStep step, @Nullable DecisionTurnLease lease,
            String catalogue, @Nullable DeepCheckRephraseService.Reply reply) {
        DecisionOutcome.TerminalCause cause = DecisionOutcome.TerminalCause.STALE_TICKET;
        try {
            if ((lease != null && lease.isClosed()) || !conversationTurnGate.accepts(turn.turnTicket())
                    || !decisionBotAlive() || !CompanionWorkGate.allowsInFlightWork(this)) return;
            cause = DecisionOutcome.TerminalCause.SUBMISSION_REFUSED;
            CommandExecutor executor = decisionCommandExecutor();
            ToolRetrievalService retriever = step.retriever();
            Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
            RagDeepCheckPipeline.ApplyResult result = RagDeepCheckPipeline.ApplyResult.noOp(step.p0());
            boolean changed = !Objects.equals(catalogue, DecisionCatalogueStamp.liveCommandSetHash(executor));
            if (!changed && reply != null && config.isEnableDeepCheckRephrase()) {
                try {
                    result = RagDeepCheckPipeline.mergeAttempt(retriever, step.snapshot(),
                            turn.lastUserMsgForRag().message(), config.getRagTopKClamped(), null,
                            RetrievalConfidenceThresholds.fromConfig(config), step.p0(), reply.validate(executor));
                } catch (RuntimeException invalid) {
                    LOGGER.warn("deep_check_merge_failed");
                }
            }
            if (changed || result.success()) {
                RagPromptStateTransition updated = RagPromptStateTransition.fromActiveResult(result.activeResult(),
                        config.isRagFallbackToFullList(), Set.of(), Set.of(), result.promptSource());
                updated = updated.withGuidance(updated.guidance().merge(step.fallback().guidance()))
                        .render(retriever.getRegistry(), executor);
                RetrievalTurnSnapshot snapshot = synchronizeEffectiveRetrievalSnapshot(retriever);
                applyRagPromptState(updated);
                pendingLearnSuggestion = result.learnSuggestion()
                        .filter(suggestion -> activePromptToolIds.contains(suggestion.toolId()));
                if (snapshot != null) retrievalPromptCache.put(snapshot, cachedRetrievalHits, cachedValidCommandsBlock);
            }
            traceDecision(changed ? "deep_check_stale_catalogue" : !result.deepCheckAttempted()
                    ? "deep_check_unavailable" : "deep_check_" + result.promptSource(), result.activeResult());
            if (continueTurn(turn, lease == null ? null : lease.chatSlot())) {
                cause = DecisionOutcome.TerminalCause.FALLBACK_SUBMITTED;
            }
        } finally {
            finishDeepCheck(turn.turnTicket(), lease, cause);
        }
    }

    private void finishDeepCheck(long ticket, @Nullable DecisionTurnLease lease, DecisionOutcome.TerminalCause cause) {
        if (lease != null) {
            decisionService().finishFallback(lease, cause);
            if (activeDecisionLease == lease) activeDecisionLease = null;
        } else {
            releaseRepairBucket(ticket);
            if (cause != DecisionOutcome.TerminalCause.FALLBACK_SUBMITTED) releaseProcessing(ticket);
        }
    }

    /** The prompt a resumed decision turn uses, and whether it is the decision subset. */
    record DecisionContinuation(RagPromptStateTransition transition, boolean decisionUsed, String trace) {
    }

    /**
     * Pure continuation choice (plan §2.2, §2.4). A changed live catalogue falls back to today's prompt rendered
     * against the current executor; a valid informative ranking gives the decision subset; anything else is the
     * turn's held fallback (today's prompt, already rendered in the prelude).
     */
    static DecisionContinuation decisionContinuation(RetrievalStep step, String preludeCatalogueHash,
            String liveCatalogueHash, CommandDecisionService.Resolution resolution,
            @Nullable ToolMetadataRegistry registry, CommandExecutor executor) {
        return decisionContinuation(step, preludeCatalogueHash, liveCatalogueHash, resolution, registry, executor, false);
    }

    /** As above; autonomyOn: autonomous mode is on, so the hint of a request that may be ambiguous offers resume. */
    static DecisionContinuation decisionContinuation(RetrievalStep step, String preludeCatalogueHash,
            String liveCatalogueHash, CommandDecisionService.Resolution resolution,
            @Nullable ToolMetadataRegistry registry, CommandExecutor executor, boolean autonomyOn) {
        if (!Objects.equals(preludeCatalogueHash, liveCatalogueHash)) {
            RagPromptStateTransition rerendered = RagPromptStateTransition.fromActiveResult(step.p0(),
                    Player2ServerConfigHolder.get().isRagFallbackToFullList(), Set.of(), Set.of(),
                    step.promptSource()).withGuidance(step.fallback().guidance()).render(registry, executor);
            return new DecisionContinuation(rerendered, false, "decision_" + DecisionOutcome.STALE_CATALOGUE.code());
        }
        if (resolution.kind() == DecisionOutcome.Kind.ANSWERED) {
            RagPromptStateTransition decided = RagPromptStateTransition.fromDecision(resolution.ranking(),
                    step.fallback(), resolution.reason().code(), autonomyOn);
            if (decided.mode() == RagPromptStateTransition.Mode.DECISION_SUBSET) {
                decided = decided.render(registry, executor);
            }
            boolean used = decided.mode() == RagPromptStateTransition.Mode.DECISION_SUBSET;
            return new DecisionContinuation(decided, used, used ? resolution.reason().code()
                    : DecisionOutcome.DECISION_FALLBACK.code());
        }
        return new DecisionContinuation(step.fallback(), false,
                "decision_fallback_" + resolution.reason().code());
    }

    /** The companion still exists and this conversation still owns it (a despawn or removal ends the turn). */
    boolean decisionBotAlive() {
        LivingEntity body = mod == null ? null : mod.getPlayer();
        return body != null && body.isAlive() && !body.isRemoved()
                && ConversationManager.queueData.get(body.getUUID()) == this;
    }

    /** Aborts the send fence and closes a waiting decision lease with CANCELLED; no chat call follows. */
    private void cancelActiveDecision() {
        DecisionTurnLease lease = activeDecisionLease;
        if (lease == null) {
            return;
        }
        activeDecisionLease = null;
        decisionService().cancelFor(lease.botUuid());
        lease.bound().abort();
        lease.close(DecisionOutcome.TerminalCause.CANCELLED);
    }

    /**
     * A complete player/companion pair of this turn, kept only under this turn's own scope while it is still
     * permitted (switch on, nobody opted out, same session, world and epoch).
     */
    private void recordDecisionExchange(@Nullable DecisionFactsCollector.Scope scope,
            @Nullable Event.UserMessage userMsg, @Nullable String companionMessage) {
        if (scope != null && userMsg != null && decisionScopeStillPermitted(scope)) {
            decisionContext.recordExchange(scope, userMsg.message(), companionMessage);
        }
    }

    /**
     * A finished registered command and its closed result, never the feedback text, recorded under the scope its
     * dispatching turn captured. Unknown provenance (null scope) records nothing; so do an opt-out or a switch-off
     * since dispatch, another session or world, and an epoch that has moved on.
     */
    private void recordDecisionAction(CommandExecutionStopReason stopReason,
            @Nullable DecisionFactsCollector.Scope dispatchScope) {
        if (dispatchScope == null || stopReason == null || !decisionScopeStillPermitted(dispatchScope)) {
            return;
        }
        CommandExecutor executor = decisionCommandExecutor();
        if (executor == null) {
            return;
        }
        String commandId;
        try {
            commandId = resolveCommandId(stopReason.commandName(), executor);
        } catch (RuntimeException unparsable) {
            return;
        }
        if (commandId == null || executor.get(commandId) == null) {
            return;
        }
        DecisionFacts.ActionResult result;
        if (stopReason instanceof CommandExecutionStopReason.Finished finished) {
            result = finished.note() == null || finished.note().isBlank()
                    ? DecisionFacts.ActionResult.SUCCESS : DecisionFacts.ActionResult.PARTIAL;
        } else if (stopReason instanceof CommandExecutionStopReason.Error) {
            result = DecisionFacts.ActionResult.FAILED;
        } else if (stopReason instanceof CommandExecutionStopReason.DurablyReported durable) {
            result = durable.successful() ? DecisionFacts.ActionResult.SUCCESS : DecisionFacts.ActionResult.FAILED;
        } else {
            result = DecisionFacts.ActionResult.CANCELLED;
        }
        decisionContext.recordAction(dispatchScope, commandId, result);
    }

    private void applyRagPromptState(RagPromptStateTransition transition) {
        activeRetrievalHits = transition.activeRetrievalHits();
        activePromptToolIds = transition.activePromptToolIds();
        cachedRetrievalHits = transition.cachedRetrievalHits();
        cachedPromptIdHash = transition.cachedPromptIdHash();
        cachedValidCommandsBlock = transition.cachedValidCommandsBlock();
        pendingValidCommandsBlock = transition.pendingValidCommandsBlock();
        pendingFullCommandCatalog = transition.fullCatalog();
        activeGuidance = transition.guidance();
        activeRagPromptMode = transition.mode().name();
        lastRagPromptSource = transition.source();
    }

    void traceRetrieval(String decision, RetrievalResult result) {
        RetrievalTraceLogger.record(getUUID(), mod.getOwner() == null ? null : mod.getOwner().getUUID(),
                activeTurnTicket, retrievalQuery, Player2ServerConfigHolder.get().getRagTopKClamped(),
                retrievalTurn == null ? null : retrievalTurn.snapshot(), decision, result,
                activeRagPromptMode, activePromptToolIds);
        recordRetrievalTelemetry(decision, result);
    }

    private void recordRetrievalTelemetry(String decision, RetrievalResult result) {
        try {
            if (mod.getOwner() == null) return;
            RetrievalTurnSnapshot snapshot = retrievalTurn == null ? null : retrievalTurn.snapshot();
            String locale = snapshot == null ? "en_us" : snapshot.activeRetrievalLocale();
            String resolution = snapshot == null ? null : snapshot.isEnglishFallback() ? "fallback_en"
                    : retrievalTurn.resolution().followsMinecraft() ? "follow_minecraft" : "explicit";
            if (result == null || result.confidence() == null) {
                if ("retriever_unavailable".equals(decision)) {
                    TelemetryRecorder.record(mod.getOwner().getUUID(),
                            SummaryContributionRecord.retrieval(locale, "pack_fault", -1, resolution));
                    TelemetryRecorder.record(mod.getOwner().getUUID(), new CommandNotUnderstoodRecord(
                            Instant.now(), TelemetryRecordSupport.nextSequence(), locale, "pack_fault", null, null));
                }
                return;
            }
            var confidence = result.confidence();
            int band = confidenceBand(confidence.reason());
            String reason = decision != null && decision.toLowerCase(Locale.ROOT).contains("pack_fault")
                    ? "pack_fault" : confidence.empty() ? "no_match"
                    : confidence.weak() ? "low_confidence" : "matched";
            String commandFamily = confidence.weak() && !result.hits().isEmpty()
                    ? result.hits().get(0).toolId() : null;
            TelemetryRecorder.record(mod.getOwner().getUUID(),
                    SummaryContributionRecord.retrieval(locale, reason, band, resolution));
            if ("no_match".equals(reason) || "low_confidence".equals(reason) || "pack_fault".equals(reason)) {
                TelemetryRecorder.record(mod.getOwner().getUUID(), new CommandNotUnderstoodRecord(
                        Instant.now(), TelemetryRecordSupport.nextSequence(), locale, reason, band, commandFamily));
            }
        } catch (Throwable ignored) {
            // Retrieval telemetry is best-effort and never sees the query or candidate text.
        }
    }

    private static int confidenceBand(String reason) {
        if ("canonical_exact".equals(reason) || "curated_exact".equals(reason) || "strong".equals(reason)) return 4;
        if ("low_coverage".equals(reason) || "learned_only".equals(reason)) return 3;
        if ("small_gap".equals(reason) || "indirect_only".equals(reason) || "parameter_only".equals(reason)) return 2;
        if ("low_score".equals(reason)) return 1;
        return 0;
    }

    private void handleLlmResponse(
            JsonObject jsonResp,
            Event lastEvent,
            String relayInitiator,
            Consumer<Event.CharacterMessage> onCharacterEvent,
            Consumer<String> onErrMsg,
            LLMCompleter completer,
            ConversationHistory historyWithWrappedStatus,
            Event.UserMessage lastUserMsgForRag,
            boolean isFollowUpDecision,
            boolean isModelDeepSearchFollowUp,
            long turnTicket) {
        handleLlmResponse(jsonResp, lastEvent, relayInitiator, onCharacterEvent, onErrMsg, completer,
                historyWithWrappedStatus, lastUserMsgForRag, isFollowUpDecision, isModelDeepSearchFollowUp, turnTicket,
                null);
    }

    /**
     * @param acceptDeadlineNanos the absolute turn deadline a command-decision recovery reply must arrive before, or
     *                            null. Checked here at acceptance on the turn's clock, independent of any watchdog: an
     *                            expired reply ends the turn once through the error path, with no history, command,
     *                            further recovery or replay of the superseded reply.
     */
    void handleLlmResponse(
            JsonObject jsonResp,
            Event lastEvent,
            String relayInitiator,
            Consumer<Event.CharacterMessage> onCharacterEvent,
            Consumer<String> onErrMsg,
            LLMCompleter completer,
            ConversationHistory historyWithWrappedStatus,
            Event.UserMessage lastUserMsgForRag,
            boolean isFollowUpDecision,
            boolean isModelDeepSearchFollowUp,
            long turnTicket,
            @Nullable Long acceptDeadlineNanos) {
        // Persistent hold changes belong to the server, and only a real player turn can resume.
        if (lastEvent instanceof Event.UserMessage
                && "resume".equals(Utils.getStringJsonSafely(jsonResp, "autonomy"))) {
            MinecraftServer server = mod.getPlayer().getServer();
            if (server == null || !server.isSameThread()) {
                final long revision;
                synchronized (this) {
                    if (activeTurnTicket != turnTicket || !conversationTurnGate.accepts(turnTicket)) return;
                    revision = activeTurnAutonomyRevision;
                }
                queueReplyCommit(turnTicket, () -> {
                    synchronized (this) {
                        var pulse = autonomyPulse();
                        if (activeTurnTicket != turnTicket || !conversationTurnGate.accepts(turnTicket)
                                || lifecycleClosed || relocationFenced || pulse == null
                                || revision != pulse.authorityRevision()) {
                            releaseProcessing(turnTicket);
                            return;
                        }
                    }
                    handleLlmResponse(jsonResp, lastEvent, relayInitiator, onCharacterEvent, onErrMsg, completer,
                            historyWithWrappedStatus, lastUserMsgForRag, isFollowUpDecision,
                            isModelDeepSearchFollowUp, turnTicket, acceptDeadlineNanos);
                });
                return;
            }
        }
        final boolean greetingResponse;
        final DispatchOrigin responseOrigin;
        final DecisionFactsCollector.Scope responseDecisionScope;
        synchronized (this) {
            responseDecisionScope = this.turnDecisionScope;
            if (lifecycleClosed || relocationFenced) {
                LOGGER.info("Discarding model response: conversation closed or relocating bot={}", getName());
                releaseProcessing(turnTicket);
                return;
            }
            if (!CompanionWorkGate.allowsInFlightWork(this)) {
                // Work gate (staging-only feature) proved this companion quiescent: a late or duplicate success must not touch mood,
                // history, memory, learning or side effects. (A continuation during ARMING is still allowed.)
                LOGGER.info("Discarding model response: companion held by the work gate bot={}", getName());
                releaseProcessing(turnTicket);
                return;
            }
            if (!conversationTurnGate.accepts(turnTicket)) {
                LOGGER.info("Discarding stale model response after authenticated owner stop for bot={}", getName());
                releaseProcessing(turnTicket);
                return;
            }
            if (acceptDeadlineNanos != null && decisionDeadlinePassed(acceptDeadlineNanos)) {
                // A recovery reply after the turn deadline is never accepted, whatever the watchdog did: the turn ends
                // as a chat worker timeout does (the error path releases it).
                traceDecision("decision_recovery_expired", null);
                onErrMsg.accept(LLMCompleter.WORKER_TIMEOUT_SIGNAL);
                return;
            }
            // A response reached us = the LLM reply parsed successfully; clear the parse-retry guard.
            this.consecutiveParseFailures = 0;
            // Only the reply of the turn that carries the first-meeting greeting is the forced gesture (fix round 2,
            // playtest 3).
            greetingResponse = firstMeetingGreetingTurn(turnTicket);
            responseOrigin = this.activeTurnOrigin;
            this.isGreetingResponse = false;
            if (!isFollowUpDecision && !isModelDeepSearchFollowUp) {
                handleMoodDeclaration(jsonResp);
            }
        }
        String llmMessage = Utils.getStringJsonSafely(jsonResp, "message");
        String command = greetingResponse ? "bodylang greeting"
                : Utils.getStringJsonSafely(jsonResp, "command");

        // --- Companion mood: declare-parse + deterministic update (WS2) + mood→memory trigger (WS4) ---
        // Gated on enableCompanionMood (WS5): flag-off → no parse, no mood write, no extra request bytes.
        // The "mood" object is read directly from jsonResp (no marker fragility); MoodUpdate.apply
        // validates the label against the fixed vocabulary code-side and caps the cause (data-egress).
        // First-pass ONLY: mood is declared at most once per logical turn. Deep-check and post-decision
        // retry responses (isModelDeepSearchFollowUp / isFollowUpDecision) carry the pre-first-pass
        // turnCurrentMood in their tail, so a mood field on a follow-up would be reacting to stale
        // context and could double-mint; ignore mood on those passes.
        String cmdId = resolveCommandId(command);
        if (isModelDeepSearchFollowUp && RagDeepSearchCommands.isMetaCommandId(cmdId)) {
            LOGGER.warn("[B5] model_deepsearch_loop_blocked bot={}", getName());
            command = null;
            cmdId = null;
        }

        if (tryPostReplyRetries(command, cmdId, lastUserMsgForRag, relayInitiator, onCharacterEvent, onErrMsg,
                completer, historyWithWrappedStatus, lastEvent, isFollowUpDecision, turnTicket)) {
            return;
        }

        if (RagDeepSearchCommands.isMetaCommandId(cmdId)) {
            traceRetrieval("model_deepsearch_unhandled", null);
            command = null;
            // Keep cmdId in sync with the rewritten command (mirrors the isModelDeepSearchFollowUp
            // guard above). Otherwise the stale meta-command cmdId leaks into the peer-talk
            // substantiveReply predicate below and would inflate the streak on a no-action turn.
            cmdId = null;
        }
        // Final reply of this turn: keep the complete pair for later decisions (only under a live scope).
        recordDecisionExchange(responseDecisionScope, lastUserMsgForRag, llmMessage);

        SchematicLookupEpisode.Attempt automaticNoCommandAttempt = null;
        boolean automaticNoCommandWasAlreadyTerminal = false;
        synchronized (this) {
            if (lifecycleClosed || relocationFenced || !conversationTurnGate.accepts(turnTicket)) {
                LOGGER.info("Discarding stale schematic lookup response after authenticated owner stop for bot={}",
                        getName());
                releaseProcessing(turnTicket);
                return;
            }
            boolean automaticRecovery = isAutomaticRecoveryOrigin(responseOrigin);
            boolean automaticSchematicNoCommand = automaticRecovery
                    && schematicLookupEpisode.hasPendingEpisode()
                    && (command == null || command.isBlank());
            if (automaticSchematicNoCommand) {
                automaticNoCommandWasAlreadyTerminal = schematicLookupEpisode.exhausted();
                automaticNoCommandAttempt = schematicLookupEpisode.recordAutomaticNoCommand();
                command = null;
                cmdId = null;
                llmMessage = "";
            } else {
                resetSchematicLookupAfterResolvedCommand(
                        schematicLookupEpisode, command, cmdId, automaticRecovery);
            }
        }

        String previousAssistant = responseHistoryData().getLastAssistantContent().orElse("");
        boolean redundantAfterInfo = lastEvent instanceof Event.InfoMessage
                && ConversationHistory.isRedundantAssistantAfterInfo(previousAssistant, llmMessage);
        if (redundantAfterInfo) {
            LOGGER.info(
                    "[AICommandBridge/processCharWithAPI]: Suppressing duplicate assistant chat after Info (command feedback) round");
            llmMessage = "";
        }
        if (llmMessage == null) {
            llmMessage = "";
        }
        // --- Bodylang TTS-timed gestures: deterministic marker parse (Workstream 1) ---
        // Strip inline [bl:<action>] markers from the message ONCE here (decision 2 — the single
        // choke-point) and build the ordered chunk + boundary lists. The CharacterMessage is then
        // constructed with the STRIPPED text in its message field, so chat (AgentSideEffects:55), TTS
        // (:58), and markSpeakingFor (:63) all operate on stripped text with no second strip.
        MarkerParser.ParsedMessage parsed = MarkerParser.parse(llmMessage);
        String strippedMessage = parsed.strippedText();
        // Store the valid-only boundary list (segment_done / fallback timer index into this) and the
        // wire chunk list (read by onEntityMessage). Invalid markers are reported below, not stored.
        List<MarkerParser.SegmentBoundary> validBoundaries = new java.util.ArrayList<>();
        List<String> invalidTokens = new java.util.ArrayList<>();
        for (MarkerParser.SegmentBoundary b : parsed.boundaries()) {
            if (b.valid()) {
                validBoundaries.add(b);
            } else {
                invalidTokens.add(b.rawToken());
            }
        }
        LOGGER.info("[AICommandBridge/processCharWithAPI]: Processed LLM response: messageChars={} hasCommand={}",
                strippedMessage.length(), command != null && !command.isBlank());
        // --- Peer-talk restraint (masterplan/peer-talk-restraint-plan.md), Workstreams 1 & 4 ---
        // Compute the "substantive peer reply" predicate ONCE here, at the dispatch site. Both the
        // increment and the silence-credit derive from this single predicate (the same notion of
        // substance the relay/TTS guard at AgentSideEffects:69 and the command guard at :102 use). The
        // discriminators (strippedMessage / cmdId / validBoundaries) are already in scope. NOTE: the
        // start-of-turn streak the model saw was already baked into the reminder back in process()
        // (getReminderStringFromLastEvent) BEFORE this point, so mutating the counter now is correct.
        boolean isPeerTurn = lastEvent instanceof Event.CharacterMessage;
        boolean substantiveReply = !strippedMessage.isEmpty()
                || (cmdId != null && !"idle".equals(cmdId))   // a real, non-idle command counts
                || !validBoundaries.isEmpty();                 // a valid gesture counts
        Event.CharacterMessage emitted = null;
        beforeResponseCommit();
        synchronized (this) {
            // Final commit fence: a lifecycle close or relocation that won the monitor makes this reply inert.
            if (lifecycleClosed || relocationFenced || !conversationTurnGate.accepts(turnTicket)) {
                LOGGER.info("Discarding stale model side effects after authenticated owner stop for bot={}", getName());
                releaseProcessing(turnTicket);
                return;
            }
            if (!CompanionWorkGate.allowsInFlightWork(this)) {
                // Work gate (staging-only feature): checked again right before history, memory and side effects are committed.
                LOGGER.info("Discarding model side effects: companion held by the work gate bot={}", getName());
                releaseProcessing(turnTicket);
                return;
            }
            this.pendingSegmentActions = List.copyOf(validBoundaries);
            this.pendingChunks = List.copyOf(parsed.chunks());
            this.pendingInvalidMarkers = List.copyOf(invalidTokens);
            this.gestureSuppressionReportGate.reset();
            // DESIGN.md §3 (truthfulness): an unknown marker is NOT silently dropped. Report it to the
            // MODEL here via an InfoMessage so the AI knows that gesture did not fire and cannot claim it
            // did. (The player-facing chat line is emitted in AgentSideEffects — Workstream 6.) Do NOT
            // call markSpeakingFor here (decision 4 — it stays at AgentSideEffects:63).
            if (!invalidTokens.isEmpty()) {
                LOGGER.warn("[Bodylang] bot={} emitted unknown gesture marker(s): {}", getName(), invalidTokens);
                enqueueAutonomyNote(new InfoMessage(String.format(
                        "Note: the gesture marker(s) %s are not valid and were NOT performed. "
                        + "Valid gestures are: greeting, nod_head, shake_head, victory. "
                        + "Do not claim you performed an invalid gesture.",
                        String.join(", ", invalidTokens))));
            }
            if (automaticNoCommandAttempt != null) {
                if (automaticNoCommandWasAlreadyTerminal) {
                    schematicLookupEpisode.reset();
                    repeatedCommandFailureGuard.reset();
                } else if (automaticNoCommandAttempt.totalAttemptCapReached()) {
                    schematicLookupEpisode.reset();
                    repeatedCommandFailureGuard.reset();
                    MinecraftServer server = mod.getWorld() == null ? null : mod.getWorld().getServer();
                    if (server != null) {
                        int attemptsUsed = automaticNoCommandAttempt.totalAttemptsUsed();
                        server.execute(() -> mod.reportAgenticProgress(Component.translatable(
                                "command.playerengine.build.automatic_attempts_exhausted",
                                attemptsUsed), true));
                    }
                    deferInfo(controlledFailureFeedback(
                            responseOrigin, automaticSchematicNoCommandTerminalFeedback()));
                } else {
                    addEventToQueue(commandFeedback(
                            responseOrigin,
                            automaticSchematicNoCommandRetryFeedback(automaticNoCommandAttempt)));
                }
            }
            try {
                var pulse = autonomyPulse();
                if (lastEvent instanceof Event.UserMessage && responseOrigin.requester() != null && pulse != null
                        && activeTurnAutonomyRevision == pulse.authorityRevision()
                        && (pulse.stopHeld() || pulse.hold() == AutonomyHold.ORDER
                            || AutonomyService.order(mod.getPlayer().getServer(), mod.getCompanionOwnerUuid(),
                                mod.getCompanionCharacterId().value()).isPresent())
                        && "resume".equals(Utils.getStringJsonSafely(jsonResp, "autonomy"))) {
                    pulse.resumed();
                    AutonomyService.endOrder(mod.getPlayer().getServer(), mod.getCompanionOwnerUuid(),
                            mod.getCompanionCharacterId().value());
                } else if (lastEvent instanceof Event.UserMessage && responseOrigin.requester() != null && pulse != null
                        && activeTurnAutonomyRevision == pulse.authorityRevision() && pulse.armed()
                        && (command == null || command.isBlank())
                        && "resume".equals(Utils.getStringJsonSafely(jsonResp, "autonomy"))) {
                    // Owner decision 2026-12-24 (heartbeat round 1): the player left the choice to the companion while
                    // nothing holds it, so its next own decision comes soon. A command in the same reply wins.
                    pulse.freeTimeGiven();
                }
                // Fire the CharacterMessage when there is stripped text, a command, OR at least one valid
                // gesture boundary — a marker-only message ("[bl:greeting]") strips to empty text but must
                // still dispatch so its gesture fires via the TTS/segment path.
                if (!strippedMessage.isEmpty() || command != null || !validBoundaries.isEmpty()) {
                    registerPendingLearnCandidate();
                    // The forced first greeting is a cosmetic engine gesture, whose legacy path skips
                    // command completion. It must not open a run or change the autonomy wait/count.
                    if (!greetingResponse && command != null && !command.isBlank()) {
                        acceptedAutonomyRun = acceptAutonomyCommand(command, responseOrigin,
                                responseOrigin.requester() != null && !responseOrigin.commandFeedback() ? AutonomyPulse.TurnKind.PLAYER
                                        : AutonomyPulse.TurnKind.FOLLOW_UP);
                    }
                    responseHistoryData().addAssistantMessage(strippedMessage, responseApiService());
                    emitted = new Event.CharacterMessage(strippedMessage, command, this, relayInitiator);
                    // Substantive reply to a peer turn: grow the peer-reply streak. (The dispatch condition
                    // above is intentionally BROADER than substantiveReply — it lets marker-only/blank-command
                    // turns through — so the counter is gated on substantiveReply, not on dispatch.)
                    if (isPeerTurn && substantiveReply) {
                        this.consecutivePeerReplies++;
                    }
                } else {
                    LOGGER.warn(
                            "[AICommandBridge/processChatWithAPI/onLLMResponse]: Generated null llm message and command");
                }
            } catch (Exception e) {
                LOGGER.error("[AICommandBridge/processChatWithAPI/onLLMResponse]: ERROR RUNNING SIDE EFFECTS, errMsg={}",
                        e.getMessage());
            }
        }
        try { if (emitted != null) onCharacterEvent.accept(emitted); }
        catch (RuntimeException failed) {
            LOGGER.warn("Reply side effects failed; the accepted run retains its terminal owner");
        } finally {
            synchronized (this) {
                recordPeerTurnOutcome(isPeerTurn, substantiveReply);
                acknowledgeCommandFinishRoundIfComplete(lastEvent, command);
                var pulse = autonomyPulse();
                if (lastEvent instanceof Event.UserMessage && acceptedAutonomyRun == AutonomyRun.NONE && pulse != null) {
                    pulse.enter(AutonomyPulse.Entry.PLAYER_TURN_ENDED);
                }
                releaseProcessing(turnTicket);
            }
        }
    }

    private String resolveCommandId(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        return resolveCommandId(command, decisionCommandExecutor());
    }

    /** No-op hook immediately before the reply's final commit monitor (seam for the held-reply self-tests). */
    void beforeResponseCommit() {
    }

    /** History owner the reply handler reads and appends to (seam for the offline lifecycle self-tests). */
    @Nullable AIPersistantData responseHistoryData() {
        return mod == null ? null : mod.getAIPersistantData();
    }

    /** API service passed to the reply's assistant append (seam for the offline lifecycle self-tests). */
    @Nullable Player2APIService responseApiService() {
        return mod == null ? null : mod.getPlayer2APIService();
    }

    private static String resolveCommandId(String command, CommandExecutor executor) {
        if (command == null || command.isBlank()) {
            return null;
        }
        String withPrefix = executor.isClientCommand(command)
                ? command
                : executor.getCommandPrefix() + command;
        return AgentSideEffects.firstCommandId(withPrefix, executor);
    }

    /** Stable retry discriminator; callers never need to inspect a response body or exception text. */
    static boolean isJsonRetrySignal(String errorMessage) {
        return errorMessage != null
                && (errorMessage.startsWith(
                        com.player2.playerengine.player2api.utils.LlmJsonParseException.SENTINEL)
                        || errorMessage.startsWith(
                                Player2APIService.InvalidTextResponseException.SENTINEL));
    }

    /** A schematic retry survives only while the next resolved model choice is still another build. */
    static boolean resetSchematicLookupAfterResolvedCommand(
            SchematicLookupEpisode episode, String command, String commandId) {
        return resetSchematicLookupAfterResolvedCommand(episode, command, commandId, false);
    }

    static boolean resetSchematicLookupAfterResolvedCommand(
            SchematicLookupEpisode episode,
            String command,
            String commandId,
            boolean automaticRecovery) {
        if (episode == null || !episode.hasPendingEpisode()) {
            return false;
        }
        boolean blankCommand = command == null || command.isBlank();
        if (automaticRecovery && blankCommand) {
            return false;
        }
        boolean resolvedNonBuild = blankCommand || commandId == null
                || !isSchematicBuildCommand(commandId);
        if (!resolvedNonBuild) {
            return false;
        }
        episode.reset();
        return true;
    }

    static String automaticSchematicNoCommandRetryFeedback(
            SchematicLookupEpisode.Attempt attempt) {
        Objects.requireNonNull(attempt, "attempt");
        return "Command feedback: @build was not issued; "
                + SchematicBuildCommand.lookupRetryGuidance(attempt)
                + "; automatic attempt "
                + attempt.totalAttemptsUsed() + " of " + SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS
                + " used.";
    }

    static String automaticSchematicNoCommandTerminalFeedback() {
        return "Automatic schematic lookup stopped after the bounded attempt cap; no build was started. "
                + "Consult the player before proceeding.";
    }

    static void resetSchematicLookupAfterJsonRetryGiveUp(SchematicLookupEpisode episode) {
        if (episode != null) {
            episode.reset();
        }
    }

    private static boolean isSchematicBuildCommand(String commandId) {
        return "build".equals(normalizeCommandNameForFinishAck(commandId));
    }

    /**
     * The three post-reply branches of the response handler, in their fixed order: model-requested Deep Check, then
     * the command-decision catalogue recovery (before any post-decision retry and any side effect of this reply),
     * then the post-decision retry. Both Deep Check retries run through {@link #runRetryGuarded}. The offline
     * self-tests call this same method.
     *
     * @return true when a branch took over (or ended) the turn, so the reply is not dispatched
     */
    boolean tryPostReplyRetries(
            String command,
            String cmdId,
            Event.UserMessage lastUserMsgForRag,
            String relayInitiator,
            Consumer<Event.CharacterMessage> onCharacterEvent,
            Consumer<String> onErrMsg,
            LLMCompleter completer,
            ConversationHistory historyWithWrappedStatus,
            Event lastEvent,
            boolean isFollowUpDecision,
            long turnTicket) {
        if (!isFollowUpDecision && runRetryGuarded(turnTicket, onErrMsg, handoff -> maybeModelRequestedDeepSearch(
                command, cmdId, lastUserMsgForRag, relayInitiator, onCharacterEvent, onErrMsg, completer,
                historyWithWrappedStatus, lastEvent, turnTicket, handoff))) {
            return true;
        }

        // Command decisions (plan §2.3.1): a name-only pick after a narrowed prompt gets one full-syntax re-ask,
        // before any post-decision retry and before any side effect of this reply.
        if (!isFollowUpDecision && maybeDecisionCatalogueRecovery(
                cmdId, lastUserMsgForRag, relayInitiator, onCharacterEvent, onErrMsg, completer, lastEvent,
                turnTicket)) {
            return true;
        }

        return !isFollowUpDecision && runRetryGuarded(turnTicket, onErrMsg, handoff -> maybePostDecisionRetry(
                command, lastUserMsgForRag, relayInitiator, onCharacterEvent, onErrMsg, completer,
                historyWithWrappedStatus, lastEvent, turnTicket, handoff));
    }

    /** Whether one post-reply retry's follow-up chat request was accepted (then its handlers own the release). */
    static final class RetryHandoffState {
        private volatile boolean submitted;

        boolean submitted() {
            return submitted;
        }

        void markSubmitted() {
            submitted = true;
        }
    }

    /** Points inside both post-reply retries where the offline self-tests inject a fault or a latch. */
    enum RetryCheckpoint { BEFORE_HELPER, AFTER_HELPER, AFTER_SUBMIT }

    /** No-op in production; the self-tests override it to throw or wait at a checkpoint. */
    void retryCheckpoint(RetryCheckpoint checkpoint) {
    }

    /** The bounded failure signal a failed post-reply retry reports (the error path's REQUEST_FAILED category). */
    static final String RETRY_FAILURE_SIGNAL = Player2FailureMessages.PREFIX + "request_failed";

    /**
     * Runs one post-reply retry so that a RuntimeException cannot leave the turn held. Before its follow-up chat was
     * accepted, the failure ends the turn once through {@code onErrMsg} (the turn's error path: keyed player line and
     * controlled model note) and a ticket-scoped release; after acceptance, the accepted request's handlers own the
     * release and only a bounded log line is written. Never releases a newer ticket and never calls
     * {@code onErrMsg} twice, even if it throws.
     */
    boolean runRetryGuarded(long turnTicket, Consumer<String> onErrMsg, Predicate<RetryHandoffState> retry) {
        RetryHandoffState handoff = new RetryHandoffState();
        try {
            return retry.test(handoff);
        } catch (RuntimeException failure) {
            if (handoff.submitted()) {
                LOGGER.warn("post_reply_retry_failed_after_handoff bot={} failure={}", getName(),
                        failure.getClass().getSimpleName());
                return true;
            }
            LOGGER.warn("post_reply_retry_failed bot={} failure={}", getName(), failure.getClass().getSimpleName());
            try {
                onErrMsg.accept(RETRY_FAILURE_SIGNAL);
            } catch (RuntimeException reportFailed) {
                LOGGER.warn("post_reply_retry_report_failed bot={} failure={}", getName(),
                        reportFailed.getClass().getSimpleName());
            } finally {
                releaseProcessing(turnTicket);
            }
            return true;
        }
    }

    /**
     * Post-reply Deep Check: the same budget rules as the pipeline's apply with {@code reserveSlot=true}, with the
     * HTTP request on {@link #deepCheckExecutor()} instead of the reply-handler thread. The handler waits only
     * interruptibly and for at most one chat-worker timeout (the request's own watchdog still interrupts earlier).
     * Interrupt, timeout, refusal or a request failure give a skipped attempt; a late result is ignored. Validation
     * and the local merge stay on this thread.
     */
    RagDeepCheckPipeline.ApplyResult postReplyDeepCheck(ToolRetrievalService retriever, RetrievalTurnSnapshot snapshot,
            String goal, RetrievalConfidenceThresholds thresholds, RetrievalResult firstPass,
            Player2PayerResolution.ApiBillingContext billing, long turnTicket) {
        DeepCheckBudgetGate.SkipReason skip = DeepCheckBudgetGate.preflight(billing);
        if (skip != DeepCheckBudgetGate.SkipReason.NONE) {
            return RagDeepCheckPipeline.ApplyResult.skipped(firstPass, skip.name());
        }
        if (!DeepCheckBudgetGate.reserveDeepCheckSlot(billing)) {
            return RagDeepCheckPipeline.ApplyResult.skipped(firstPass, "deep_check_cap_skip");
        }
        String prompt = DeepCheckPrompt.buildUserPrompt(goal, firstPass.hits(), retriever.getRegistry(),
                firstPass.confidence());
        Supplier<DeepCheckRephraseService.Reply> request = deepCheckRequest(prompt);
        DeepCheckRephraseService.Reply reply = null;
        CompletableFuture<DeepCheckRephraseService.Reply> pending = null;
        try {
            pending = CompletableFuture.supplyAsync(() -> {
                if (lifecycleClosed || relocationFenced || !conversationTurnGate.accepts(turnTicket)
                        || !Player2ServerConfigHolder.get().isEnableDeepCheckRephrase()) return null;
                return request.get();
            }, deepCheckExecutor());
            reply = pending.get(LLMCompleter.chatWorkerTimeoutNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOGGER.warn("deep_check_retry_wait_interrupted");
        } catch (TimeoutException | ExecutionException | CancellationException | RejectedExecutionException failed) {
            LOGGER.warn("deep_check_retry_request_failed failure={}", failed.getClass().getSimpleName());
        } finally {
            if (reply == null && pending != null) {
                pending.cancel(true);
            }
        }
        if (lifecycleClosed || relocationFenced || !conversationTurnGate.accepts(turnTicket)) {
            reply = null;
        }
        DeepCheckAttemptResult attempt = reply == null
                ? DeepCheckAttemptResult.skipped("deep_check_request_failed")
                : reply.validate(decisionCommandExecutor());
        try {
            return RagDeepCheckPipeline.mergeAttempt(retriever, snapshot, goal,
                    Player2ServerConfigHolder.get().getRagTopKClamped(), null, thresholds, firstPass, attempt);
        } catch (RuntimeException invalid) {
            LOGGER.warn("deep_check_retry_merge_failed");
            return RagDeepCheckPipeline.ApplyResult.noOp(firstPass);
        }
    }

    private boolean maybeModelRequestedDeepSearch(
            String command,
            String cmdId,
            Event.UserMessage lastUserMsgForRag,
            String relayInitiator,
            Consumer<Event.CharacterMessage> onCharacterEvent,
            Consumer<String> onErrMsg,
            LLMCompleter completer,
            ConversationHistory historyWithWrappedStatus,
            Event lastEvent,
            long turnTicket,
            RetryHandoffState handoff) {
        Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
        if (decisionAnswered || !config.isEnableDeepCheckRephrase() || !RagDeepSearchCommands.isMetaCommandId(cmdId)) {
            return false;
        }
        if (deepCheckAttemptsThisTurn >= config.getDeepCheckMaxAttemptsPerTurnClamped()) {
            traceRetrieval("model_deepsearch_attempt_cap", null);
            return false;
        }
        if (lastUserMsgForRag == null || lastRagGoalText.isBlank()) {
            traceRetrieval("model_deepsearch_no_goal", null);
            return false;
        }

        traceRetrieval("model_deepsearch_requested", null);

        Player2PayerResolution.ApiBillingContext billing = decisionRecoveryBilling();
        DeepCheckBudgetGate.SkipReason skip = DeepCheckBudgetGate.preflight(billing);
        if (skip != DeepCheckBudgetGate.SkipReason.NONE) {
            traceRetrieval("model_deepsearch_" + skip.name().toLowerCase(Locale.ROOT), null);
            return false;
        }

        ToolRetrievalService retriever = retrievalService;
        RetrievalTurnSnapshot snapshot = synchronizeEffectiveRetrievalSnapshot(retriever);
        if (retriever == null || snapshot == null) {
            return false;
        }

        synchronized (this) {
            if (!conversationTurnGate.accepts(turnTicket)) {
                releaseProcessing(turnTicket);
                return true;
            }
            deepCheckAttemptsThisTurn++;
            if (config.isEnableDeepCheckMessage()) {
                addEventToQueue(new InfoMessage("Let me check the command list for a better match."));
            }
        }

        RetrievalConfidenceThresholds thresholds = RetrievalConfidenceThresholds.fromConfig(config);
        RetrievalResult firstPass = retriever.retrieveWithConfidence(
                lastRagGoalText, config.getRagTopKClamped(), null, thresholds, snapshot);
        snapshot = synchronizeEffectiveRetrievalSnapshot(retriever);
        retryCheckpoint(RetryCheckpoint.BEFORE_HELPER);
        RagDeepCheckPipeline.ApplyResult applied = isSealedRetrievalFailure(firstPass)
                ? RagDeepCheckPipeline.ApplyResult.noOp(firstPass)
                : postReplyDeepCheck(retriever, snapshot, lastRagGoalText, thresholds, firstPass, billing, turnTicket);
        retryCheckpoint(RetryCheckpoint.AFTER_HELPER);
        snapshot = synchronizeEffectiveRetrievalSnapshot(retriever);
        synchronized (this) {
            if (!conversationTurnGate.accepts(turnTicket)) {
                releaseProcessing(turnTicket);
                return true;
            }
            applyRetrievalToPrompt(retriever, snapshot, applied);
            lastRagPromptSource = "model_deepsearch";
            lastDeepCheckTriggerReason = "model_requested";
            traceRetrieval("model_deepsearch_" + applied.promptSource(), applied.activeResult());

            // Rebuild the wrapped copy so the newly-retrieved command set reaches the user tail (the prior
            // copy still carries the first-pass block). System message is not mutated mid-turn.
            ConversationHistory followUpHistory = rebuildWrappedStatusForFollowUp();
            Consumer<JsonObject> followUp = jsonResp -> handleLlmResponse(
                    jsonResp, lastEvent, relayInitiator, onCharacterEvent, onErrMsg, completer,
                    followUpHistory, lastUserMsgForRag, true, true, turnTicket);
            submitDecisionIfCurrent(turnTicket, completer, followUpHistory,
                    followUp, onErrMsg, "deep-search-follow-up", true, handoff);
            retryCheckpoint(RetryCheckpoint.AFTER_SUBMIT);
            return true;
        }
    }

    private void applyRetrievalToPrompt(ToolRetrievalService retriever, RetrievalTurnSnapshot snapshot,
                                        RagDeepCheckPipeline.ApplyResult applied) {
        applyRagPromptState(RagPromptStateTransition.fromActiveResult(
                applied.success() ? applied.activeResult() : null, true, Set.of(), Set.of(),
                applied.success() ? applied.promptSource() : "retry_failed_full")
                .withGoal(lastRagGoalText).render(retriever.getRegistry(), decisionCommandExecutor()));
        pendingLearnSuggestion = applied.learnSuggestion()
                .filter(suggestion -> activePromptToolIds.contains(suggestion.toolId()));
        // Prefix-cache restructure: do NOT mutate message 0 mid-turn (it would re-bust the cache and
        // would not reach the already-built wrapped copy anyway). Stage the block; the follow-up call
        // sites rebuild the wrapped copy carrying this block in the user tail.
        retrievalPromptCache.put(snapshot, cachedRetrievalHits, cachedValidCommandsBlock);
    }

    /**
     * Rebuilds the wrapped user-tail copy for a mid-turn follow-up LLM call (deep-check / post-decision
     * retry) using the status locals captured at first-pass assembly plus the freshly-staged
     * {@link #pendingValidCommandsBlock}. Re-supplies world/agent status and reminders so the follow-up
     * turn keeps full status; the system message stays byte-stable for the conversation. (It reads the live
     * companion; the offline self-tests replace it.)
     */
    ConversationHistory rebuildWrappedStatusForFollowUp() {
        // Thread the per-turn currentMood (resolved once in process()) through the follow-up tail rebuild
        // so deep-check / post-decision retry turns carry the same mood block. Empty memory block here
        // matches the pre-mood follow-up behavior (memory is first-pass only); mood is tail-only.
        return mod.getAIPersistantData().getConversationHistoryWrappedWithStatus(
                turnWorldStatus, turnAgentStatus,
                mod.getPlayer2APIService(), turnReminderString,
                Optional.ofNullable(pendingValidCommandsBlock),
                Optional.empty(), turnCurrentMood, pendingFullCommandCatalog,
                turnWaypoints.map(snapshot -> snapshot.forFollowUp(activeTurnTicket)));
    }

    private void registerPendingLearnCandidate() {
        if (pendingLearnSuggestion.isEmpty()) {
            return;
        }
        UUID ownerUuid = mod.getOwner() != null ? mod.getOwner().getUUID() : null;
        if (ownerUuid == null || pendingLearnSuggestion.isEmpty()) {
            return;
        }
        String triggerReason = lastDeepCheckTriggerReason.isBlank()
                ? lastRagPromptSource
                : lastDeepCheckTriggerReason;
        pendingLearnSuggestion.ifPresent(s -> AliasLearningService.registerPendingFromSuggestion(
                ownerUuid,
                getUUID(),
                lastRagGoalText,
                s,
                triggerReason,
                retrievalTurn == null ? null : retrievalTurn.snapshot()));
        pendingLearnSuggestion = Optional.empty();
    }

    /**
     * Plan §2.3.1: the first reply of a decision-narrowed turn named a live command that the prompt offered by name
     * only. With a current ticket, the same payer and chat budget, the companion is asked once more with today's full
     * catalogue (complete syntax) through the ordinary chat path; the superseded reply never runs or enters history.
     * Works with deep-check rephrasing off, never asks the decision again and blocks any later post-decision retry.
     *
     * @return false when a guard fails, so the original reply takes the ordinary validation path
     */
    private boolean maybeDecisionCatalogueRecovery(
            String cmdId,
            Event.UserMessage lastUserMsgForRag,
            String relayInitiator,
            Consumer<Event.CharacterMessage> onCharacterEvent,
            Consumer<String> onErrMsg,
            LLMCompleter completer,
            Event lastEvent,
            long turnTicket) {
        synchronized (this) {
            // The turn's one absolute deadline, captured once: admission, dispatch, the completer and acceptance of the
            // recovery reply all use this same value, never a recomputed or fresh bound.
            final long recoveryDeadlineNanos = decisionTurnDeadlineNanos;
            DecisionRecovery start = beginDecisionRecovery(cmdId, turnTicket);
            if (start == DecisionRecovery.NOT_TAKEN) {
                return false;
            }
            if (start == DecisionRecovery.STALE) {
                releaseProcessing(turnTicket);
                return true;
            }
            ConversationHistory recoveryHistory = rebuildWrappedStatusForFollowUp();
            if (decisionDeadlinePassed(recoveryDeadlineNanos)) {
                // The turn deadline passed before dispatch: no further chat starts and the superseded reply is never
                // replayed; the turn ends as a chat worker timeout does (the error path releases the turn).
                traceDecision("decision_recovery_expired", null);
                onErrMsg.accept(LLMCompleter.WORKER_TIMEOUT_SIGNAL);
                return true;
            }
            Consumer<JsonObject> recoveryHandler = jsonResp -> handleLlmResponse(
                    jsonResp, lastEvent, relayInitiator, onCharacterEvent, onErrMsg, completer,
                    recoveryHistory, lastUserMsgForRag, true, false, turnTicket, recoveryDeadlineNanos);
            submitDecisionIfCurrent(turnTicket, completer, recoveryHistory,
                    recoveryHandler, onErrMsg, "decision-recovery", true, null, recoveryDeadlineNanos);
            return true;
        }
    }

    /** The turn deadline has passed on the turn's clock (overflow-safe {@link System#nanoTime()} comparison). */
    private boolean decisionDeadlinePassed(long deadlineNanos) {
        return decisionNanoTime() - deadlineNanos >= 0L;
    }

    enum DecisionRecovery { NOT_TAKEN, STALE, STARTED }

    /** Time a recovery needs left before the turn deadline: one ordinary chat request's transport timeout. */
    static final long DECISION_RECOVERY_MIN_REMAINING_NANOS = TimeUnit.SECONDS.toNanos(
            Player2ClientApiBridge.defaultTimeoutForEndpoint("/v1/chat/completions"));

    /** Time left until this decision turn's governing deadline (negative once it passed). */
    long decisionTurnRemainingNanos() {
        return decisionTurnDeadlineNanos - decisionNanoTime();
    }

    /** The clock the turn deadline is checked against ({@link System#nanoTime()}; seam for the offline self-tests). */
    long decisionNanoTime() {
        return System.nanoTime();
    }

    /**
     * The guards and state change of the plan §2.3.1 recovery, before its chat dispatch: a decision-narrowed turn, a
     * live command outside the detailed set, the recovery unused, the same payer and chat budget, one ordinary chat
     * request's time left before the turn deadline, and a current ticket. On {@code STARTED} the turn is marked (one
     * recovery, no later post-decision retry) and today's full live catalogue is applied; the caller then asks the
     * companion once more.
     */
    synchronized DecisionRecovery beginDecisionRecovery(String cmdId, long turnTicket) {
        if (!decisionSubsetActive || decisionRecoveryAttempted || decisionTurnBillingKey == null) {
            return DecisionRecovery.NOT_TAKEN;
        }
        Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
        if (!config.isEnableCommandDecisions() || !config.isEnableCommandDecisionRecovery()) {
            return DecisionRecovery.NOT_TAKEN;
        }
        CommandExecutor executor = decisionCommandExecutor();
        if (!RagPromptStateTransition.commandNeedsPostDecisionRetry(activePromptToolIds, cmdId)
                || executor == null || executor.get(cmdId) == null) {
            return DecisionRecovery.NOT_TAKEN;
        }
        if (!conversationTurnGate.accepts(turnTicket)) {
            return DecisionRecovery.STALE;
        }
        if (decisionTurnRemainingNanos() < DECISION_RECOVERY_MIN_REMAINING_NANOS) {
            // Not enough turn time for one more ordinary chat request: ordinary validation of the original reply.
            traceDecision("decision_recovery_deadline_skip", null);
            return DecisionRecovery.NOT_TAKEN;
        }
        if (!decisionRecoveryAffordable(decisionTurnBillingKey)) {
            // Ordinary validation of the original reply; its command asks for anything it is missing.
            return DecisionRecovery.NOT_TAKEN;
        }
        decisionRecoveryAttempted = true;
        postDecisionRetryAttempted = true;
        ToolRetrievalService retriever = retrievalService;
        applyRagPromptState(RagPromptStateTransition.fromActiveResult(
                null, true, Set.of(), Set.of(), DecisionOutcome.DECISION_RECOVERY.code())
                .withGuidance(activeGuidance).render(retriever == null ? null : retriever.getRegistry(), executor));
        decisionSubsetActive = false;
        traceDecision(DecisionOutcome.DECISION_RECOVERY.code(), null);
        return DecisionRecovery.STARTED;
    }

    /**
     * One more ordinary chat request is allowed: the payer resolved now is the one the decision admission captured,
     * and a read-only budget preflight passes (the chat call itself still runs its atomic budget check).
     */
    boolean decisionRecoveryAffordable(String billingKey) {
        Player2PayerResolution.ApiBillingContext billing = decisionRecoveryBilling();
        if (billing == null || !billingKey.equals(billing.billingKey())) {
            traceDecision("decision_recovery_payer_changed", null);
            return false;
        }
        if (BudgetTracker.peek(billingKey, mod.getPlayer2APIService().thresholdsFor(billing))
                != BudgetTracker.BudgetCheckResult.OK) {
            traceDecision("decision_recovery_budget_skip", null);
            return false;
        }
        return true;
    }

    /** The payer one more chat request of this turn would bill now (seam for the offline self-tests). */
    @Nullable Player2PayerResolution.ApiBillingContext decisionRecoveryBilling() {
        return Player2PayerResolution.resolve(mod, chainInitiatorUsername, mod.getPlayer2APIService().getClientId());
    }

    private boolean maybePostDecisionRetry(
            String command,
            Event.UserMessage lastUserMsgForRag,
            String relayInitiator,
            Consumer<Event.CharacterMessage> onCharacterEvent,
            Consumer<String> onErrMsg,
            LLMCompleter completer,
            ConversationHistory historyWithWrappedStatus,
            Event lastEvent,
            long turnTicket,
            RetryHandoffState handoff) {
        Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
        // A Jev shortlist has its own recovery policy. Deep Check must not bypass a disabled or skipped retry.
        if (decisionAnswered || decisionSubsetActive || !config.isEnableDeepCheckRephrase() || postDecisionRetryAttempted) {
            return false;
        }
        String cmdId = resolveCommandId(command);
        if (!RagPromptStateTransition.commandNeedsPostDecisionRetry(activePromptToolIds, cmdId)) {
            return false;
        }
        if (deepCheckAttemptsThisTurn >= config.getDeepCheckMaxAttemptsPerTurnClamped()) {
            return false;
        }
        Player2PayerResolution.ApiBillingContext billing = decisionRecoveryBilling();
        if (DeepCheckBudgetGate.preflight(billing) != DeepCheckBudgetGate.SkipReason.NONE) {
            traceRetrieval("post_decision_retry_budget_skip", null);
            return false;
        }
        if (lastUserMsgForRag == null || lastRagGoalText.isBlank()) {
            return false;
        }

        synchronized (this) {
            if (!conversationTurnGate.accepts(turnTicket)) {
                releaseProcessing(turnTicket);
                return true;
            }
            postDecisionRetryAttempted = true;
        }
        ToolRetrievalService retriever = retrievalService;
        RetrievalTurnSnapshot snapshot = synchronizeEffectiveRetrievalSnapshot(retriever);
        if (retriever == null || snapshot == null) {
            return false;
        }

        RetrievalConfidenceThresholds thresholds = RetrievalConfidenceThresholds.fromConfig(config);
        RetrievalResult firstPass = retriever.retrieveWithConfidence(
                lastRagGoalText, config.getRagTopKClamped(), null, thresholds, snapshot);
        snapshot = synchronizeEffectiveRetrievalSnapshot(retriever);
        synchronized (this) {
            if (!conversationTurnGate.accepts(turnTicket)) {
                releaseProcessing(turnTicket);
                return true;
            }
            deepCheckAttemptsThisTurn++;
        }

        String enrichedGoal = lastRagGoalText + " (model chose command: " + cmdId + ")";
        retryCheckpoint(RetryCheckpoint.BEFORE_HELPER);
        RagDeepCheckPipeline.ApplyResult applied = isSealedRetrievalFailure(firstPass)
                ? RagDeepCheckPipeline.ApplyResult.noOp(firstPass)
                : postReplyDeepCheck(retriever, snapshot, enrichedGoal, thresholds, firstPass, billing, turnTicket);
        retryCheckpoint(RetryCheckpoint.AFTER_HELPER);
        snapshot = synchronizeEffectiveRetrievalSnapshot(retriever);
        synchronized (this) {
            if (!conversationTurnGate.accepts(turnTicket)) {
                releaseProcessing(turnTicket);
                return true;
            }
            applyRetrievalToPrompt(retriever, snapshot, applied);
            lastRagPromptSource = applied.promptSource();
            lastDeepCheckTriggerReason = "post_decision_out_of_top_k";
            traceRetrieval("post_decision_retry_" + applied.promptSource(), applied.activeResult());

            // Rebuild the wrapped copy so the re-retrieved command set reaches the user tail. System message
            // is not mutated mid-turn.
            ConversationHistory retryHistory = rebuildWrappedStatusForFollowUp();
            Consumer<JsonObject> retryHandler = jsonResp -> handleLlmResponse(
                    jsonResp, lastEvent, relayInitiator, onCharacterEvent, onErrMsg, completer,
                    retryHistory, lastUserMsgForRag, true, false, turnTicket);
            submitDecisionIfCurrent(turnTicket, completer, retryHistory,
                    retryHandler, onErrMsg, "post-decision-retry", true, handoff);
            retryCheckpoint(RetryCheckpoint.AFTER_SUBMIT);
            return true;
        }
    }

    /**
     * Reports an immutable fallback fence without exposing query or pack text. Explicit owner
     * preferences receive one keyed player notification per distinct status; Follow Minecraft
     * remains visible through settings and avoids per-turn chat spam. The model receives only a
     * short controlled English status so it cannot claim localized guidance was active.
     */
    private void recordCommandLocaleFallback() {
        if (retrievalTurn == null) return;
        RetrievalTurnSnapshot snapshot = retrievalTurn.snapshot();
        try {
            if (mod.getOwner() != null && snapshot.isEnglishFallback()) {
                TelemetryRecorder.record(mod.getOwner().getUUID(),
                        SummaryContributionRecord.languageFallback(snapshot.activeRetrievalLocale()));
            }
        } catch (Throwable ignored) {
            // The locale is a fixed, validated retrieval-locale code; telemetry cannot affect fallback behavior.
        }
        if (!snapshot.isEnglishFallback()) {
            lastPlayerCommandLocaleFallback = "";
            return;
        }
        String reason = snapshot.packStatusReason();
        String requested = snapshot.resolvedPreferenceLocale();
        if (RetrievalFailureReason.PERSISTED_LOCALE_INVALID.code().equals(reason)) {
            turnCommandLocaleModelStatus = "Command retrieval status: the saved command language was invalid; "
                    + "canonical English guidance was used for this turn and localized or learned aliases were not used.";
        } else if (RetrievalFailureReason.CLIENT_LOCALE_UNSUPPORTED.code().equals(reason)) {
            turnCommandLocaleModelStatus = "Command retrieval status: the Minecraft language hint was unsupported; "
                    + "canonical English guidance was used for this turn and localized or learned aliases were not used.";
        } else {
            turnCommandLocaleModelStatus = "Command retrieval status: requested locale " + requested
                    + " fell back to canonical English for this turn (" + reason
                    + "); localized and learned aliases were not used.";
        }
        if (retrievalTurn.resolution().followsMinecraft()
                || RetrievalFailureReason.PERSISTED_LOCALE_INVALID.code().equals(reason)) return;
        String notificationKey = requested + "|" + reason;
        if (notificationKey.equals(lastPlayerCommandLocaleFallback)) return;
        if (mod.getOwner() instanceof ServerPlayer owner && owner.getServer() != null) {
            Component message = "KILL_SWITCH_ENGLISH".equals(reason)
                    ? Component.translatable("message.playerengine.command_locale.kill_switch", requested)
                    : Component.translatable("message.playerengine.command_locale.pack_fallback", requested, reason);
            AgentSideEffects.broadcastChatToPlayer(owner.getServer(), message, owner);
            lastPlayerCommandLocaleFallback = notificationKey;
        }
    }

    /** Commits a composed service's one-way pre-prompt fallback and returns the current turn fence. */
    private RetrievalTurnSnapshot synchronizeEffectiveRetrievalSnapshot(ToolRetrievalService service) {
        if (retrievalTurn == null) return null;
        RetrievalTurnSnapshot before = retrievalTurn.snapshot();
        RetrievalTurnSnapshot effective = service == null ? null : service.effectiveSnapshot();
        if (effective != null && !effective.equals(before)) {
            if (retrievalTurn.isSealed()) {
                LOGGER.warn("[RAG] rejected post-publication retrieval snapshot mutation for bot={}", getName());
            } else {
                retrievalTurn.commitEffectiveSnapshot(effective);
            }
        }
        if (!before.equals(retrievalTurn.snapshot())) {
            cachedRetrievalHits = List.of();
            cachedPromptIdHash = 0;
            cachedValidCommandsBlock = null;
            pendingLearnSuggestion = Optional.empty();
        }
        recordCommandLocaleFallback();
        return retrievalTurn.snapshot();
    }

    private boolean isSealedRetrievalFailure(RetrievalResult result) {
        return retrievalTurn != null && retrievalTurn.isSealed()
                && result != null && result.confidence() != null
                && RetrievalFailureReason.isCode(result.confidence().reason());
    }

    /** Exposes the prompt-published retrieval fence and its locale-source provenance. */
    RetrievalTurnHandoff sealedRetrievalHandoffForCommand() {
        RetrievalTurnCoordinator turn = retrievalTurn;
        return turn != null && turn.isSealed()
                ? new RetrievalTurnHandoff(turn.snapshot(), turn.resolution().followsMinecraft())
                : null;
    }

    private void applyRagPromptFromCache(Player2ServerRuntimeConfig config, String cause) {
        boolean cacheHit = cachedValidCommandsBlock != null && !cachedRetrievalHits.isEmpty();
        RagPromptStateTransition transition = RagPromptStateTransition.fromCache(
                cachedRetrievalHits,
                cachedValidCommandsBlock,
                cachedPromptIdHash,
                config.isRagFallbackToFullList(),
                Set.of(),
                cacheHit ? "cached_shortlist" : "cache_miss_full").render(
                        retrievalService == null ? null : retrievalService.getRegistry(), mod.getCommandExecutor());
        applyRagPromptState(transition);
        traceRetrieval(cause + (cacheHit ? "_cache_hit" : "_cache_miss"), null);
        RetrievalTurnSnapshot snapshot = retrievalTurn == null ? null : retrievalTurn.snapshot();
        if (snapshot != null) {
            retrievalPromptCache.put(snapshot, cachedRetrievalHits, cachedValidCommandsBlock);
        }
        mod.getAIPersistantData().updateSystemPromptStatic();
    }

    private void updateSystemPromptAlwaysIncludeOnly() {
        ToolRetrievalService global = retrievalTurn == null
                ? RagIndex.getGlobal()
                : RagIndex.getGlobalService(retrievalTurn);
        applyRagPromptState(RagPromptStateTransition.fromActiveResult(
                null, false, Set.of(), Set.of(), "core_controls")
                .render(global == null ? null : global.getRegistry(), mod.getCommandExecutor()));
        retrievalPromptCache.invalidate();
        pendingLearnSuggestion = Optional.empty();
        mod.getAIPersistantData().updateSystemPromptStatic();
    }

    // --- end B3 ---

    public synchronized void onEvent(Event event) {
        if (lifecycleClosed || relocationFenced) {
            return;
        }
        // Work gate (staging-only feature): a new user message is a new admission; other events continue in-flight work.
        if (event instanceof Event.UserMessage ? !CompanionWorkGate.allowsOrdinaryWork(this)
                : !CompanionWorkGate.allowsInFlightWork(this)) {
            LOGGER.info("[EventQueueData]: event not admitted, companion held by the work gate companion={} type={}",
                    getName(), event == null ? "null" : event.getClass().getSimpleName());
            return;
        }
        if (event instanceof Event.UserMessage) {
            // Autonomy origins also carry commandFeedback. Preserve a returned reply through BOTH
            // preemption paths below; model work still in flight remains preemptible as before.
            boolean keepQueuedAutonomyReply = autonomyMessage != null && isProcessing
                    && queuedReplyCommitTicket == activeTurnTicket;
            var pulse = autonomyPulse();
            if (pulse != null) {
                if (autonomyMessage != null && isProcessing && !keepQueuedAutonomyReply)
                    invalidateProcessingTurn(false, false);
                pulse.playerSpoke();
            }
            lastPlayerText = event.message();
            helloTried = true; // the player's turn goes first, then the greeting's own (round 8)
            Event.UserMessage playerMessage = (Event.UserMessage) event;
            if (playerMessage.authenticatedUserUuid() != null) {
                requesterIds.put(playerMessage.userName(), playerMessage.authenticatedUserUuid());
            }
            autonomyFailureReported = false;
            autonomyRepeatedFailuresReported.clear();
            purgeQueuedCommandFeedback(eventQueue);
            if (!keepQueuedAutonomyReply) invalidateAutomaticRecoveryTurnAndKeepEvents();
            commandAwaitingFinishAck = null;
            repeatedCommandFailureGuard.reset();
            consecutiveParseFailures = resetParseRetryState(
                    consecutiveParseFailures, schematicLookupEpisode);
            deferReleasedSpawnGreeting();
        }
        addEventToQueue(event);
    }

    public SchematicLookupEpisode schematicLookupEpisode() {
        return schematicLookupEpisode;
    }

    public void resetSchematicLookupEpisode() {
        schematicLookupEpisode.reset();
    }

    public synchronized void onAICharacterMessage(Event.CharacterMessage msg) {
        boolean comingFromThisCharacter = msg.sendingCharacterData().getUUID().equals(getUUID());
        // is our character <=> dont add because we will already have added assistant
        // msg
        if (comingFromThisCharacter) {
            return;
        }
        if (lifecycleClosed || relocationFenced || !CompanionWorkGate.allowsOrdinaryWork(this)) {
            return;
        }
        if (helloWaitsForFreeTime()) {
            // The same for a line from another companion's ordinary turn, for example its hello (round 8).
            autonomyPulse().heard(msg.speaker(), msg.message());
            return;
        }
        deferQueuedAutonomousPeers(autonomyPulse());
        eventQueue.add(msg);
    }

    public synchronized void hearAutonomousPeer(Event.CharacterMessage msg, boolean named) {
        var pulse = autonomyPulse();
        if (pulse == null) return;
        // Before her own hello it is only heard: her first decision sees it and starts something as well (round 8).
        if (!named || msg.autonomyHop() >= 2 || !pulse.armed() || helloWaitsForFreeTime()
                || !CompanionWorkGate.allowsOrdinaryWork(this)
                || eventQueue.stream().anyMatch(event -> !(event instanceof Event.CharacterMessage peer) || peer.autonomyHop() < 0)) {
            pulse.heard(msg.speaker(), msg.message());
        } else addEventToQueue(msg);
    }

    public synchronized void onCommandReport(String text, AutonomyRun run) {
        var pulse = autonomyPulse();
        if (pulse != null && pulse.armed()) pulse.report(text);
        else onEvent(new InfoMessage(text, run != AutonomyRun.NONE, run.payerName(), false,
                run.requesterName(), run.request()));
    }

    private void enqueueAutonomyNote(InfoMessage event) {
        var pulse = autonomyPulse();
        if (pulse != null && pulse.armed()) pulse.report(event.message());
        else addEventToQueue(event);
    }

    public void onGreeting() {
        if (!CompanionWorkGate.allowsOrdinaryWork(this)) {
            return;
        }
        // queue up greeting
        queueSpawnGreeting(mod.getAIPersistantData().getGreetingEvent());
    }

    public void onReturn(String ownerName) {
        if (!CompanionWorkGate.allowsOrdinaryWork(this)) {
            return;
        }
        queueSpawnGreeting(mod.getAIPersistantData().getReturnEvent(ownerName));
    }

    /**
     * The spawn greeting or return message of this spawn. While the owner's setup hold is set it is kept back and
     * queued once the hold ends (owner decision 2026-12-24, heartbeat round 1). A death-revival message never waits.
     */
    private synchronized void queueSpawnGreeting(Event greeting) {
        if (heldSpawnGreeting != null) isGreetingResponse = heldGreetingResponse; // a newer one replaces it
        spawnGreeting = greeting;
        heldSpawnGreeting = null;
        releasedSpawnGreeting = false;
        helloTried = false;
        helloWaitSince = -1L;
        if (spawnGreetingHeld()) holdSpawnGreeting(greeting);
        else addEventToQueue(greeting);
    }

    /**
     * At a managed spawn the greeting is queued before the owner binding sets the companion's owner UUID, so the
     * attached owner counts too (fix round 1).
     */
    private boolean spawnGreetingHeld() {
        LivingEntity body = mod.getPlayer();
        UUID owner = mod.getCompanionOwnerUuid();
        if (owner == null && mod.getOwner() != null) owner = mod.getOwner().getUUID();
        if (body != null && AutonomyService.setupHeld(body.getServer(), owner)) {
            // Whatever happened during the guide: her first decision after it may say the hello (round 8).
            helloTried = false;
            helloWaitSince = -1L;
            return true;
        }
        return mayGreetInFreeTime();
    }

    /** Her first free-time decision can still say the hello: she may act on her own and has no job (round 8). */
    private boolean mayGreetInFreeTime() {
        if (helloTried) return false;
        var pulse = autonomyPulse();
        return pulse != null && pulse.armed() && pulse.openRun() == AutonomyRun.NONE;
    }

    /** The greeting is kept back for her first free-time decision, which has not begun yet (round 8). */
    private boolean helloWaitsForFreeTime() {
        return heldSpawnGreeting != null && mayGreetInFreeTime();
    }

    /** What the step of her first decision says instead of "usually do not speak" (round 8). */
    private String helloText() {
        return AutonomyMessage.helloText(mod.getStableOwnerName().orElse("your owner"),
                mod.getAIPersistantData().firstMeeting(), getCharacter() == null ? null : getCharacter().greetingInfo());
    }

    private void holdSpawnGreeting(Event greeting) {
        heldSpawnGreeting = greeting;
        heldGreetingResponse = isGreetingResponse;
        // A reply to a player in the meantime is not the greeting's reply.
        isGreetingResponse = false;
    }

    /**
     * Server thread, each tick before turns are taken: a hold that began after the greeting was queued keeps it back
     * as long as no turn took it, and the end of the hold queues it once. It is queued only into an empty queue, so
     * it never shares a turn with waiting player work (fix round 1), and only while the work gate (staging capture)
     * would accept the append; otherwise it keeps waiting (fix round 2). While she may act on her own it waits for her
     * first free-time decision instead, which then comes at once (round 8).
     */
    private void gateSpawnGreeting() {
        if (spawnGreeting == null) return;
        if (!helloTried && helloWaitSince >= 0 && autonomyTick - helloWaitSince >= MAX_HELLO_WAIT_TICKS) helloTried = true;
        if (heldSpawnGreeting == null) {
            if (!eventQueue.contains(spawnGreeting)) spawnGreeting = null; // taken by a turn, or cleared
            else if (spawnGreetingHeld()) {
                eventQueue.remove(spawnGreeting);
                holdSpawnGreeting(spawnGreeting);
            }
        } else if (!spawnGreetingHeld() && !isProcessing && eventQueue.isEmpty() && !lifecycleClosed
                && !relocationFenced && CompanionWorkGate.allowsInFlightWork(this)) {
            Event greeting = heldSpawnGreeting;
            heldSpawnGreeting = null;
            releasedSpawnGreeting = true;
            isGreetingResponse = heldGreetingResponse;
            addEventToQueue(greeting);
        }
        if (helloWaitsForFreeTime()) {
            if (helloWaitSince < 0) helloWaitSince = autonomyTick;
            if (mod.getPlayer().tickCount >= NEW_BODY_TICKS) autonomyPulse().skipWait();
        }
    }

    /**
     * A player's message arrived while a greeting released from the hold still waits for its turn: it waits again, so
     * the player's turn runs by itself and the greeting follows in its own turn (fix round 1).
     */
    private void deferReleasedSpawnGreeting() {
        if (releasedSpawnGreeting && spawnGreeting != null && heldSpawnGreeting == null
                && eventQueue.remove(spawnGreeting)) {
            holdSpawnGreeting(spawnGreeting);
        }
    }

    public void onDeathRevival(String deathCause) {
        if (!CompanionWorkGate.allowsOrdinaryWork(this)) {
            return;
        }
        addEventToQueue(mod.getAIPersistantData().getDeathRevivalEvent(deathCause));
    }

    /**
     * Permanent lifecycle fence (removal, server stop, pruning, discard). Under this monitor the first call sets
     * {@code lifecycleClosed}, invalidates the turn ticket, command callbacks, active decision and pending compaction
     * (no executor wait) and clears queued work; a reply already committing under this monitor finished first and is
     * included, a later one finds the fence and does nothing. Then, outside the monitor so no cleanup step can wait
     * on a thread that wants it, {@code terminalCleanup} runs and {@code flushAndClose} runs in finally. Terminal
     * cleanup may append to history synchronously but cannot re-enable queue or model work. A repeated call neither
     * fences nor tears down again; the history's first-close-wins rule makes its repeated flush a no-op.
     */
    public void closeForLifecycle(@Nullable Runnable terminalCleanup, @Nullable Runnable flushAndClose) {
        boolean firstClose;
        synchronized (this) {
            firstClose = !lifecycleClosed;
            if (firstClose) {
                lifecycleClosed = true;
                try {
                    invalidateProcessingTurn(true, true);
                } catch (RuntimeException failed) {
                    LOGGER.warn("conversation_lifecycle_fence step=invalidate failure={}",
                            failed.getClass().getSimpleName());
                }
                deferredInfoQueue.clear();
                pendingSegmentActions = List.of();
                pendingChunks = List.of();
                pendingInvalidMarkers = List.of();
                commandAwaitingFinishAck = null;
            }
        }
        try {
            if (firstClose && terminalCleanup != null) {
                terminalCleanup.run();
            }
        } catch (RuntimeException failed) {
            LOGGER.warn("conversation_lifecycle_fence step=terminal_cleanup failure={}",
                    failed.getClass().getSimpleName());
        } finally {
            if (flushAndClose != null) {
                flushAndClose.run();
            }
        }
    }

    /** True once {@link #closeForLifecycle} fenced this conversation; never reset. */
    public boolean isLifecycleClosed() {
        return lifecycleClosed;
    }

    /** A detached queue for an already-closed controller: closed from birth, it admits nothing. */
    public synchronized void markLifecycleClosedDetached() {
        lifecycleClosed = true;
    }

    /**
     * Relocation (1d): a temporary admission, callback and compaction fence, separate from the permanent lifecycle
     * fence. Queued events stay; an in-flight turn is invalidated without waiting, and so is every command callback
     * captured before the fence (cancellation watermark), so neither can act during the fence or after release.
     * {@link #deferInfo} stays open.
     */
    public synchronized void beginRelocationFence() {
        if (lifecycleClosed || relocationFenced) {
            return;
        }
        relocationFenced = true;
        try {
            invalidateProcessingTurn(false, true);
        } catch (RuntimeException failed) {
            LOGGER.warn("conversation_relocation_fence step=invalidate failure={}", failed.getClass().getSimpleName());
        }
    }

    /**
     * Releases the relocation fence idempotently with a fresh turn ticket and a fresh command-callback watermark, so
     * model and command callbacks captured before or during the fence stay stale while new turns and newly captured
     * callbacks work again. Returns true only for the call that released it.
     */
    public synchronized boolean releaseRelocationFence() {
        if (!relocationFenced) {
            return false;
        }
        relocationFenced = false;
        conversationTurnGate.invalidate();
        conversationTurnGate.invalidateCommandCallbacks();
        return true;
    }

    public boolean isRelocationFenced() {
        return relocationFenced;
    }

    /** Self-test seam: queue one event through the real private {@link #addEventToQueue}. */
    synchronized void enqueueEventForSelfTest(Event event) {
        addEventToQueue(event);
    }

    /** Self-test seam (peer-talk gate): seeds the real peer-reply streak. */
    synchronized void setPeerReplyStreakForSelfTest(int streak) {
        if (streak < 0) {
            throw new IllegalArgumentException("streak must not be negative");
        }
        consecutivePeerReplies = streak;
    }

    /** Self-test read accessor: the armed peer-talk cooldown end, {@code 0L} when not armed. */
    long peerReplyCooldownUntilForSelfTest() {
        return peerReplyCooldownUntilNanos;
    }

    /** Self-test read accessor: a copy of the queued (not deferred) events, head first. */
    synchronized List<Event> queuedEventsForSelfTest() {
        return List.copyOf(eventQueue);
    }

    /** Self-test read accessor: the command-list mode of the last prompt (for example ALWAYS_INCLUDE_ONLY). */
    synchronized String ragPromptModeForSelfTest() {
        return activeRagPromptMode;
    }

    /** Self-test read accessor: whether a turn currently holds the processing slot. */
    synchronized boolean isProcessingForSelfTest() {
        return isProcessing;
    }

    /** Self-test read accessor: number of queued (not deferred) events. */
    synchronized int queuedEventCountForSelfTest() {
        return eventQueue.size();
    }

    /** Self-test read accessor: number of deferred passive notes. */
    int deferredInfoCountForSelfTest() {
        return deferredInfoQueue.size();
    }

    /**
     * Self-test seam (Deep Check retries): the retrieval state a started turn's prelude would leave behind, for a
     * fresh turn. Resets this turn's Deep Check attempts, the one-shot post-decision retry and the decision flags.
     */
    synchronized void prepareRetrievalForSelfTest(String goal, ToolRetrievalService service,
            RetrievalTurnCoordinator turn, Set<String> promptIds) {
        lastRagGoalText = goal;
        retrievalService = service;
        retrievalTurn = turn;
        activePromptToolIds = Set.copyOf(promptIds);
        deepCheckAttemptsThisTurn = 0;
        postDecisionRetryAttempted = false;
        decisionAnswered = false;
        decisionSubsetActive = false;
        decisionRecoveryAttempted = false;
    }

    /** Self-test read accessor: Deep Check attempts counted for the current turn. */
    synchronized int deepCheckAttemptsForSelfTest() {
        return deepCheckAttemptsThisTurn;
    }

    /** Self-test seam: seeds this turn's Deep Check attempt count (cap-boundary cases; no other state changes). */
    synchronized void setDeepCheckAttemptsForSelfTest(int attempts) {
        deepCheckAttemptsThisTurn = attempts;
    }

    /** Self-test seam: the real ticket-scoped release. */
    void releaseProcessingForSelfTest(long turnTicket) {
        releaseProcessing(turnTicket);
    }

    /**
     * Quiescence check (server thread, used by the staging-only work gate): no active or queued turn, model submission, parse retry or
     * command awaiting its finish acknowledgement. Deferred passive notes do not create work and are ignored.
     */
    public synchronized boolean isQuiescent() {
        return !isProcessing && eventQueue.isEmpty() && activeLlmSubmission == null && pendingParseRetry == null
                && commandAwaitingFinishAck == null;
    }

    /**
     * Capture proved this companion quiescent (server thread): completion authority issued before that proof is made
     * obsolete, so a delayed or duplicate response carrying the last issued turn ticket is stale.
     */
    public synchronized void fenceCompletionsForCapture() {
        conversationTurnGate.invalidate();
    }

    /** All bounded command-feedback events are automatic-follow-up provenance, including failures. */
    private static boolean isCommandFeedbackMessage(String message) {
        return message != null && message.startsWith("Command feedback:");
    }

    private static boolean isCommandFinishPromptMessage(String message) {
        return message != null
                && isCommandFeedbackMessage(message)
                && message.contains("finished running");
    }

    private static String normalizeCommandNameForFinishAck(String commandName) {
        if (commandName == null) {
            return "";
        }
        String s = commandName.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("@")) {
            s = s.substring(1);
        }
        int space = s.indexOf(' ');
        return space > 0 ? s.substring(0, space) : s;
    }

    private static boolean isNonTaskCommandForFinishPrompt(String commandName) {
        String base = normalizeCommandNameForFinishAck(commandName);
        return base.contains("bodylang")
                || "idle".equals(base)
                || "place_sign".equals(base)
                || "read_signs".equals(base);
    }

    private boolean shouldEnqueueCommandFinishPrompt(String commandName) {
        if (isNonTaskCommandForFinishPrompt(commandName)) {
            LOGGER.info("Skipping command finish prompt for non-task cmd={}", commandName);
            return false;
        }
        String normalized = normalizeCommandNameForFinishAck(commandName);
        if (commandAwaitingFinishAck != null && commandAwaitingFinishAck.equals(normalized)) {
            LOGGER.info("Skipping duplicate command finish prompt for cmd={}", commandName);
            return false;
        }
        return true;
    }

    private void enqueueCommandFinishPrompt(String commandName) {
        enqueueCommandFinishPrompt(commandName, null, DispatchOrigin.untagged());
    }

    private void enqueueCommandFinishPrompt(String commandName, String note) {
        enqueueCommandFinishPrompt(commandName, note, DispatchOrigin.untagged());
    }

    private void enqueueCommandFinishPrompt(
            String commandName, String note, DispatchOrigin origin) {
        if (note == null || note.isBlank()) {
            // Clean success: byte-identical to the original single-InfoMessage prompt.
            addEventToQueue(commandFeedback(origin, String.format(
                    "Command feedback: %s finished running. What shall we do next? If no new action is needed to finish user's request, generate empty command `\"\"`.",
                    commandName)));
        } else if (note.startsWith(INFO_RESULT_NOTE_PREFIX)) {
            // Succeeded with an informational RESULT payload (e.g. locate_storage coordinates) — NOT a
            // degradation. Frame it as a result, not a "but:", so the model neither treats the payload
            // as a problem nor loses the standard "what next?" cue (which the old enqueueInfo+finish()
            // path suppressed by leaving a non-empty event queue at finish time).
            addEventToQueue(commandFeedback(origin, String.format(
                    "Command feedback: %s finished running. Result: %s. What shall we do next? If no new action is needed to finish user's request, generate empty command `\"\"`.",
                    commandName,
                    note.substring(INFO_RESULT_NOTE_PREFIX.length()))));
        } else {
            // Succeeded-but-degraded: same single InfoMessage, with a factual clause so the model can
            // truthfully report the degradation instead of claiming a clean success.
            addEventToQueue(commandFeedback(origin, String.format(
                    "Command feedback: %s finished running, but: %s. What shall we do next? If no new action is needed to finish user's request, generate empty command `\"\"`.",
                    commandName,
                    note)));
        }
        commandAwaitingFinishAck = normalizeCommandNameForFinishAck(commandName);
    }

    /** Tagged with the command's relay origin and, separately, its frozen requester (M1). */
    private static InfoMessage commandFeedback(DispatchOrigin origin, String message) {
        return origin != null && origin.tagged()
                ? new InfoMessage(message, true, origin.username(), false, origin.requester(), origin.request())
                : new InfoMessage(message);
    }

    static InfoMessage controlledFailureFeedback(DispatchOrigin origin, String message) {
        return origin != null && origin.tagged()
                ? new InfoMessage(message, true, origin.username(), true, origin.requester(), origin.request())
                : InfoMessage.controlledFailure(message);
    }

    private boolean hasQueuedSameOrigin(DispatchOrigin origin) {
        if (origin == null || !origin.tagged()) return false;
        for (Event event : eventQueue) {
            // a skipped finish must not hand its turn to an event naming a different requester (M1)
            if (event instanceof InfoMessage info
                    && info.dispatchOriginTagged()
                    && Objects.equals(info.dispatchOriginUsername(), origin.username())
                    && Objects.equals(info.commandRequester(), origin.requester())) {
                return true;
            }
        }
        return false;
    }

    private void acknowledgeCommandFinishRoundIfComplete(Event lastEvent, String command) {
        if (!(lastEvent instanceof InfoMessage info) || !isCommandFinishPromptMessage(info.message())) {
            return;
        }
        // The model has now RESPONDED to this command-finish-prompt round (with any command — terminal
        // or a follow-up like another `get`). The round is acknowledged, so the dedup guard has done its
        // job and must be cleared. Previously this only cleared on a terminal command (idle/empty), so a
        // normal follow-up command left the ack set; the NEXT command's successful finish then matched
        // the stale ack, was suppressed as a "duplicate", enqueued no event, and — with an empty queue
        // and no auto-tick — the model idled until an external UserMessage cleared the ack (dead-callback
        // idle). Clearing unconditionally here lets each successful command's finish enqueue its own
        // "what next?" prompt and reliably drive the model's next turn. This does NOT re-introduce genuine
        // duplicate prompts: the ack is SET at enqueue time and a true double-fire of onCommandFinish for
        // the SAME execution happens before the model responds (while the finish InfoMessage is still
        // queued / isProcessing is still true), so the duplicate is still suppressed; this clear only runs
        // after the model has actually answered the round, when no duplicate remains to guard against.
        LOGGER.info("Command-finish round complete (model responded with cmd={}); clearing finish-ack for cmd={}",
                command, commandAwaitingFinishAck);
        commandAwaitingFinishAck = null;
    }

    public void onCommandFinish(AgentSideEffects.CommandExecutionStopReason stopReason) {
        // an untagged completion (a gesture, a direct caller) was not captured as a command start: it records its row
        // without a duration and never takes the codes of the agentic run a captured command owns (ZAR-656 R11)
        recordCommandOutcomeTelemetry(stopReason, 0L, null);
        // No captured dispatch: no decision provenance, so nothing is recorded for decisions.
        onCommandFinish(stopReason, DispatchOrigin.untagged(), null, AutonomyRun.NONE, null);
    }

    private static boolean autonomyRunWasRefused(@Nullable AutonomyPulse pulse, AutonomyRun run) {
        return pulse != null && pulse.log().entries().stream().anyMatch(entry ->
                entry.runId() == run.id() && entry.note().result() == CommandNote.Result.REFUSED);
    }

    private static CommandNote autonomyEndNote(AutonomyRun run, @Nullable AutonomyPulse pulse,
            CommandExecutionStopReason stopReason) {
        CommandNote.Result result = stopReason instanceof CommandExecutionStopReason.Error ? CommandNote.Result.FAILED
                : stopReason instanceof CommandExecutionStopReason.Finished ? CommandNote.Result.DONE
                : stopReason instanceof CommandExecutionStopReason.DurablyReported durable
                        ? durable.successful() ? CommandNote.Result.DONE : CommandNote.Result.FAILED
                        : CommandNote.Result.CANCELLED;
        String note = stopReason instanceof CommandExecutionStopReason.Error error
                ? RepeatedCommandFailureGuard.boundedFailureReason(error.errMsg())
                : stopReason instanceof CommandExecutionStopReason.Finished done ? done.note() : null;
        String actionNote = note == null ? null : note.startsWith(INFO_RESULT_NOTE_PREFIX)
                ? "result: " + note.substring(INFO_RESULT_NOTE_PREFIX.length())
                : result == CommandNote.Result.DONE ? "but: " + note : note;
        return new CommandNote(run.commandLine(), run.requester(), pulse == null ? 0 : pulse.ranTicks(run), result, actionNote);
    }

    private synchronized void onCommandFinish(
            AgentSideEffects.CommandExecutionStopReason stopReason, DispatchOrigin origin,
            @Nullable DecisionFactsCollector.Scope dispatchScope, AutonomyRun run, @Nullable AutonomyPulse capturedPulse) {
        if (lifecycleClosed || relocationFenced) {
            // Relocation fence: no completion (captured or untagged) may touch decision, failure-guard or queue
            // state while the body moves; captured callbacks also stay stale after release (watermark).
            LOGGER.info("Discarding command completion after the conversation lifecycle closed or while relocating");
            return;
        }
        LOGGER.info("on command finish for cmd={}", stopReason.commandName());
        Event tailBeforeFinish = eventQueue.peekLast();
        recordDecisionAction(stopReason, dispatchScope);
        if (run != AutonomyRun.NONE) {
            var pulse = capturedPulse;
            if (run.dropped() || autonomyRunWasRefused(pulse, run)) return;
            CommandNote terminal = autonomyEndNote(run, pulse, stopReason);
            CommandNote.Result result = terminal.result();
            String note = stopReason instanceof CommandExecutionStopReason.Error error
                    ? RepeatedCommandFailureGuard.boundedFailureReason(error.errMsg()) : null;
            String actionNote = terminal.note();
            boolean suppress = pulse != null && (pulse.armed() || run.ownChoice());
            if (suppress) {
                if (stopReason instanceof CommandExecutionStopReason.DurablyReported) repeatedCommandFailureGuard.reset();
                else if (result == CommandNote.Result.FAILED) recordAutonomyFailure(run, note);
                else if (!isNonTaskCommandForFinishPrompt(run.commandLine())) {
                    repeatedCommandFailureGuard.reset();
                    if (result == CommandNote.Result.DONE) {
                        autonomyRepeatedFailuresReported.remove(RepeatedCommandFailureGuard.commandId(run.commandLine()));
                    }
                }
                // A command that went on without the call and ended well did not fail.
                if (result == CommandNote.Result.FAILED && run.limitHit() && !autonomyFailureReported) {
                    reportAutonomyFailure("call_limit", RepeatedCommandFailureGuard.commandId(run.commandLine()));
                    autonomyFailureReported = true;
                }
                if (run.requester() != null || pulse.hold() == AutonomyHold.ORDER) {
                    String historyNote = "Command feedback: "
                            + RepeatedCommandFailureGuard.boundedCommandForModel(run.commandLine()) + " "
                            + result.name().toLowerCase(java.util.Locale.ROOT)
                            + (actionNote == null ? "." : ": " + actionNote);
                    deferInfo(commandFeedback(origin, historyNote.substring(0,
                            Math.min(MAX_DEFERRED_INFO_MESSAGE_LENGTH, historyNote.length()))));
                }
                if (run.requester() != null && pulse.armed()) {
                    pendingFinishRun = run;
                    pendingFinishOrigin = origin;
                    pendingFinishReason = stopReason;
                }
                return;
            }
            pendingFinishRun = run;
            pendingFinishOrigin = origin;
            pendingFinishReason = stopReason;
        }
        if (stopReason instanceof CommandExecutionStopReason.DurablyReported durable) {
            repeatedCommandFailureGuard.reset();
            commandAwaitingFinishAck = null;
            LOGGER.info("Durable outbox owns terminal feedback for cmd={} success={}",
                    durable.commandName(), durable.successful());
            return;
        } else if (stopReason instanceof CommandExecutionStopReason.Finished) {
            // Cosmetic/non-task finishes are not progress on the failed request. In particular,
            // an interleaved gesture must not erase the repeated-failure circuit breaker.
            if (!isNonTaskCommandForFinishPrompt(stopReason.commandName())) {
                repeatedCommandFailureGuard.reset();
            }
            LOGGER.info("on command={} finish case", stopReason.commandName());
            if (shouldIgnoreGreetingDance && stopReason.commandName().contains("bodylang greeting")) {
                LOGGER.info("Skipping on command finish because should ignore greeting dance");
                // ignore first greeting command finish:
                shouldIgnoreGreetingDance = false;
                return;
            } else {
                shouldIgnoreGreetingDance = false;
            }
            String note = ((CommandExecutionStopReason.Finished) stopReason).note();
            boolean cleanSuccess = note == null || note.isBlank();
            boolean taggedOrigin = origin != null && origin.tagged();
            boolean sameOriginOfferQueued = hasQueuedSameOrigin(origin);
            if (cleanSuccess && taggedOrigin && sameOriginOfferQueued) {
                LOGGER.info("Skipping tagged clean finish prompt for cmd={} because same-origin event is queued",
                        stopReason.commandName());
            } else if (cleanSuccess && !taggedOrigin && !eventQueue.isEmpty()) {
                LOGGER.info("Skipping command finish prompt for cmd={} because event queue is not empty",
                        stopReason.commandName());
            } else if (shouldEnqueueCommandFinishPrompt(stopReason.commandName())) {
                LOGGER.info("Enqueueing command finish prompt for cmd={}", stopReason.commandName());
                enqueueCommandFinishPrompt(stopReason.commandName(), note, origin);
            }
        } else if (stopReason instanceof CommandExecutionStopReason.Error error) {
            String boundedReason = RepeatedCommandFailureGuard.boundedFailureReason(error.errMsg());
            String privateDiscriminator = isSchematicBuildCommand(
                    RepeatedCommandFailureGuard.commandId(stopReason.commandName()))
                    ? schematicLookupEpisode.failureDiscriminator() : "";
            RepeatedCommandFailureGuard.Decision decision = repeatedCommandFailureGuard.record(
                    stopReason.commandName(), boundedReason, privateDiscriminator);
            if (decision == RepeatedCommandFailureGuard.Decision.HALT_AUTOMATIC_RETRY) {
                String commandId = RepeatedCommandFailureGuard.commandId(stopReason.commandName());
                LOGGER.warn("Stopping repeated command-error feedback loop for bot={} commandId={}",
                        getName(), commandId);
                if (isSchematicBuildCommand(commandId)) {
                    schematicLookupEpisode.reset();
                }
                deferInfo(controlledFailureFeedback(origin,
                        "Automatic retrying stopped after the command '" + commandId
                                + "' failed twice with the same error. Do not claim it succeeded or retry it "
                                + "unless the player explicitly asks."));
                reportRepeatedCommandFailureStopped(commandId);
                commandAwaitingFinishAck = null;
                return;
            }
            LOGGER.info("adding cmd={} to queue because it errored", stopReason.commandName());
            addEventToQueue(controlledFailureFeedback(origin, String.format(
                    "Command feedback: %s FAILED. The error was %s.",
                    RepeatedCommandFailureGuard.boundedCommandForModel(stopReason.commandName()),
                    boundedReason)));
        } else {
            repeatedCommandFailureGuard.reset();
            LOGGER.info("Skipping command stop for cmd={} because it was cancelled", stopReason.commandName());
        }
        // (if canceled dont modify queue)
        if (run != AutonomyRun.NONE && eventQueue.peekLast() != tailBeforeFinish
                && eventQueue.peekLast() instanceof InfoMessage finish && isCommandFeedbackMessage(finish.message())) {
            queuedFinishRuns.put(finish, new PendingAutonomyFinish(run, stopReason, origin));
            clearPendingFinish();
        }
    }

    /** True once for each kind of notice about the companion's own commands, until the player speaks. */
    synchronized boolean claimAutonomyNotice(String about) {
        return autonomyRepeatedFailuresReported.add("notice: " + about);
    }

    private void recordAutonomyFailure(AutonomyRun run, String reason) {
        if (repeatedCommandFailureGuard.record(run.commandLine(), reason)
                == RepeatedCommandFailureGuard.Decision.HALT_AUTOMATIC_RETRY) {
            String id = RepeatedCommandFailureGuard.commandId(run.commandLine());
            if (!run.ownChoice() || autonomyRepeatedFailuresReported.add(id)) reportRepeatedCommandFailureStopped(id);
        }
    }

    private void enqueueAutonomyFallbackFinish(CommandExecutionStopReason reason, DispatchOrigin origin) {
        if (reason instanceof CommandExecutionStopReason.Finished done) {
            enqueueCommandFinishPrompt(done.commandName(), done.note(), origin);
        } else if (reason instanceof CommandExecutionStopReason.Error error) {
            addEventToQueue(controlledFailureFeedback(origin, "Command feedback: "
                    + RepeatedCommandFailureGuard.boundedCommandForModel(error.commandName()) + " FAILED. The error was "
                    + RepeatedCommandFailureGuard.boundedFailureReason(error.errMsg()) + "."));
        }
        if (eventQueue.peekLast() instanceof InfoMessage finish && isCommandFeedbackMessage(finish.message())) {
            queuedFinishRuns.put(finish, new PendingAutonomyFinish(pendingFinishRun, reason, origin));
        }
        clearPendingFinish();
    }

    private void clearPendingFinish() {
        pendingFinishReason = null;
        pendingFinishOrigin = null;
        pendingFinishRun = AutonomyRun.NONE;
    }

    private void recordCommandOutcomeTelemetry(CommandExecutionStopReason reason, long startedNanos,
                                               TaskOutcomeTelemetry.Command command) {
        try {
            // F2 at the authoritative terminal, durable task-chain completions included; codes come only from the
            // typed degradation levels of the runs this command started, never from Finished.note or Error.errMsg
            TaskOutcomeTelemetry.commandFinished(telemetryOwnerUuid(), command, reason, startedNanos);
        } catch (Throwable ignored) {
            // Stop reason names are finite enums; free-form notes/error text are deliberately never read.
        }
    }

    /** The account F2 rows are recorded for (the recorder keeps only the host's); overridable by the hook's self-test. */
    UUID telemetryOwnerUuid() {
        try {
            return mod.getOwner() == null ? null : mod.getOwner().getUUID();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** The key AgenticRunRegistry uses for the bot's runs; overridable by the hook's self-test. */
    UUID telemetryBotUuid() {
        try {
            return mod.getEntity() == null ? null : mod.getEntity().getUUID();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void reportRepeatedCommandFailureStopped(String commandId) {
        if (!(mod.getOwner() instanceof ServerPlayer owner) || owner.getServer() == null) {
            return;
        }
        AgentSideEffects.broadcastChatToPlayer(owner.getServer(),
                Component.translatable("message.playerengine.agent.repeated_command_stopped", getName(), commandId),
                owner);
    }

    // Utils:
    public float getDistance(UUID target) {
        return StatusUtils.getDistanceToUUID(mod, target);
    }

    public UUID getUUID() {
        return mod.getPlayer().getUUID();
    }

    public PlayerEngineController getMod() {
        return mod;
    }

    /** Package-visible ledger used only by the model CharacterMessage command route. */
    ModelCommandReceiptLedger getModelCommandReceiptLedger() {
        return modelCommandReceiptLedger;
    }

    public boolean isOwner(UUID playerToCheck) {
        return mod.isOwner(playerToCheck);
    }

    public LivingEntity getEntity() {
        return mod.getPlayer();
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Character getCharacter() {
        return mod.getAIPersistantData().getCharacter();
    }

    public Player2APIService getPlayer2apiService() {
        return mod.getPlayer2APIService();
    }

    public String getName() {
        return getCharacter().shortName();
    }

    /** Transient peer-reply streak (consecutive non-silent replies to peer turns); read by the reminder builder. */
    int getConsecutivePeerReplies() {
        return consecutivePeerReplies;
    }

}
