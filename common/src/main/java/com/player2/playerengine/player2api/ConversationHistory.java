package com.player2.playerengine.player2api;

import com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedger;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.player2api.status.ObjectStatus;
import com.player2.playerengine.player2api.utils.Utils;
import com.player2.playerengine.automaton.utils.DirUtil;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;
import java.io.BufferedReader;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class ConversationHistory {
   private static final Logger LOGGER = LogManager.getLogger();
   private static final int MAX_RECOVERY_FEEDBACK_CHARS = 512;
   private static final ConcurrentMap<Path, ActiveHistory> ACTIVE_BY_FILE =
         new ConcurrentHashMap<>();
   private static final ConcurrentMap<Path, Object> FILE_LOCKS = new ConcurrentHashMap<>();
   private static final AtomicLong AUTHORITY_SEQUENCE = new AtomicLong();
   /** Never run a summary on its caller (which may hold the server's conversation monitor). */
   private static final ThreadPoolExecutor SUMMARY_EXECUTOR = new ThreadPoolExecutor(
         2, 2, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), runnable -> {
            Thread thread = new Thread(runnable, "playerengine-history-summary");
            thread.setDaemon(true);
            return thread;
         }, new ThreadPoolExecutor.AbortPolicy());
   private final List<JsonObject> conversationHistory = new ArrayList<>();
   private final Path historyFile;
   private RecoveryFeedbackReceiptLedger recoveryFeedbackReceipts = new RecoveryFeedbackReceiptLedger();
   /** False means uncertain receipt metadata was observed; all writes fail closed to preserve evidence. */
   private boolean recoveryReceiptMetadataHealthy = true;
   private boolean loadedFromFile = false;
   static final int MAX_HISTORY = 16;
   static final int MAX_PENDING_HISTORY = 32;
   static final int COMPACTION_TAIL_COUNT = 8;
   private static final int MAX_RETAINED_SPEAKERS = 2;
   private static final String PLAYER_MESSAGE_PREFIX = "User Message: [";
   static final String SUMMARY_FAILURE_FIELD = "_playerengine_summary_failure";
   private long summaryGeneration;
   private long historyRevision;
   private long lastCompactionAttemptRevision = -1L;
   private long nextCompactionRetryNanos;
   private int compactionFailureCount;
   private CompletableFuture<Void> pendingCompaction;
   private long authorityGeneration;
   /** Null while open. The first lifecycle close caches SAVED, SKIPPED or its non-SAVED result here. */
   private SaveResult closeResult;

   public ConversationHistory(String initialSystemPrompt, Path historyFile) {
      this.historyFile = historyFile;
      if (this.historyFile != null) {
         synchronized (fileLock(this.historyFile)) {
            if (Files.exists(this.historyFile)) {
               this.loadFromFile();
               this.setBaseSystemPrompt(initialSystemPrompt);
               this.loadedFromFile = true;
            } else {
               this.setBaseSystemPrompt(initialSystemPrompt);
               this.loadedFromFile = false;
            }
            this.registerActiveHistory();
         }
      } else {
         this.setBaseSystemPrompt(initialSystemPrompt);
         this.loadedFromFile = false;
      }
   }

   /**
    * Legacy ctor (config-dir + name keyed). Kept for backward compatibility.
    * New code should prefer the {@link #ConversationHistory(String, Path)} constructor.
    */
   public ConversationHistory(String initialSystemPrompt, String characterName, String characterShortName) {
      Path configDir = DirUtil.getConfigDir();
      String nameSlug = characterName.replaceAll("\\s+", "_");
      String shortSlug = characterShortName != null && !characterShortName.isBlank()
         ? characterShortName.replaceAll("\\s+", "_")
         : "conversation";
      Path canonicalFile = configDir.resolve(nameSlug + "_" + shortSlug + ".txt");
      Path legacyDuplicateNameFile = configDir.resolve(nameSlug + "_" + nameSlug + ".txt");
      if (Files.exists(canonicalFile)) {
         this.historyFile = canonicalFile;
      } else if (Files.exists(legacyDuplicateNameFile)) {
         this.historyFile = legacyDuplicateNameFile;
      } else {
         this.historyFile = canonicalFile;
      }

      synchronized (fileLock(this.historyFile)) {
         if (Files.exists(this.historyFile)) {
            this.loadFromFile();
            this.setBaseSystemPrompt(initialSystemPrompt);
            this.loadedFromFile = true;
         } else {
            this.setBaseSystemPrompt(initialSystemPrompt);
            this.loadedFromFile = false;
         }
         this.registerActiveHistory();
      }
   }

   public ConversationHistory(String initialSystemPrompt) {
      this.historyFile = null;
      this.setBaseSystemPrompt(initialSystemPrompt);
      this.loadedFromFile = false;
   }

   public boolean isLoadedFromFile() {
      return this.loadedFromFile;
   }

   public void addHistory(JsonObject text, boolean doCutOff, Player2APIService player2apiService) {
      AdmissionResult result = this.tryAddHistory(text, doCutOff, player2apiService);
      if (result != AdmissionResult.ADDED) {
         LOGGER.warn("Conversation-history admission deferred reason={}", result);
      }
   }

   /**
    * Admit one message without ever replacing authoritative history with an unvalidated summary.
    * Pending raw history may grow to 32 total entries; successful compaction returns it to 10.
    */
   public synchronized AdmissionResult tryAddHistory(
         JsonObject text,
         boolean doCutOff,
         Player2APIService player2apiService
   ) {
      if (text == null) {
         return AdmissionResult.INVALID_MESSAGE;
      }

      List<JsonObject> candidate = new ArrayList<>(this.conversationHistory);
      candidate.add(Utils.deepCopy(text));
      boolean compactionEligible = false;
      if (ordinarySize(candidate) > MAX_HISTORY && doCutOff) {
         if (this.historyFile != null && (!this.recoveryReceiptMetadataHealthy
               || !this.isCurrentAuthority(this.historyFile.toAbsolutePath().normalize()))) {
            LOGGER.warn("Conversation-summary deferred reason=PERSISTENCE_AUTHORITY_UNAVAILABLE");
            return AdmissionResult.DURABILITY_FAILED;
         }
         compactionEligible = true;
      }

      boolean sourceEvicted = false;
      if (candidate.size() > MAX_PENDING_HISTORY) {
         int removeIndex = oldestUnprotectedRawIndex(candidate);
         if (removeIndex < 0 || removeIndex == candidate.size() - 1) {
            LOGGER.warn("Conversation-history admission deferred reason=SATURATED_PROTECTED size={}",
                  this.conversationHistory.size());
            // A full protected history cannot admit a user/event, so no assistant response can
            // arrive to trigger recovery. The blocked admission itself supplies bounded demand.
            this.scheduleCompaction(player2apiService);
            return AdmissionResult.SATURATED_PROTECTED;
         }
         candidate.remove(removeIndex);
         sourceEvicted = true;
         LOGGER.warn("Conversation-history pending window evicted one oldest unprotected record size={}",
               candidate.size());
      }

      // Once raw history is pending beyond the normal 16-entry target, make disk and memory one
      // transaction. A persistence failure leaves both the previous memory and disk authoritative.
      boolean atomicSnapshotRequired = compactionEligible || candidate.size() > MAX_HISTORY;
      if (atomicSnapshotRequired && this.historyFile != null) {
         try {
            this.writeSnapshot(candidate, this.recoveryFeedbackReceipts);
         } catch (IOException | RuntimeException ignored) {
            LOGGER.warn("Conversation-history admission deferred reason=DURABILITY_FAILED");
            return AdmissionResult.DURABILITY_FAILED;
         }
      }

      this.conversationHistory.clear();
      this.conversationHistory.addAll(candidate);
      this.recordHistoryChange(sourceEvicted);
      if (!atomicSnapshotRequired && doCutOff
            && this.conversationHistory.size() % 8 == 0
            && this.historyFile != null) {
         this.saveToFile();
      }
      if (compactionEligible) this.scheduleCompaction(player2apiService);
      return AdmissionResult.ADDED;
   }

   /** Called only under the history monitor, after raw admission has committed. No network work here. */
   private void scheduleCompaction(Player2APIService player2apiService) {
      if (pendingCompaction != null || player2apiService == null
            || ordinarySize(conversationHistory) <= MAX_HISTORY) return;
      if (!hasCompactionAuthority()) return;
      if (lastCompactionAttemptRevision == historyRevision && nextCompactionRetryNanos != 0L
            && System.nanoTime() - nextCompactionRetryNanos < 0L) return;
      if (lastCompactionAttemptRevision != historyRevision) compactionFailureCount = 0;
      lastCompactionAttemptRevision = historyRevision;
      final Player2APIService capturedService;
      try {
         capturedService = player2apiService.captureBillingForBackgroundWork();
      } catch (RuntimeException unavailable) {
         deferCompactionRetry();
         LOGGER.warn("Conversation-summary deferred reason=SERVICE_UNAVAILABLE");
         return;
      }
      List<JsonObject> snapshot = getListJSON();
      long generation = ++summaryGeneration;
      CompletableFuture<Void> completion = new CompletableFuture<>();
      pendingCompaction = completion;
      try {
         SUMMARY_EXECUTOR.execute(() -> runCompaction(snapshot, capturedService, generation, completion));
      } catch (RejectedExecutionException saturated) {
         pendingCompaction = null;
         deferCompactionRetry();
         completion.complete(null);
         LOGGER.warn("Conversation-summary deferred reason=WORKER_CAPACITY");
      }
   }

   private void runCompaction(List<JsonObject> snapshot, Player2APIService service,
         long generation, CompletableFuture<Void> completion) {
      boolean committed = false;
      try {
         synchronized (this) {
            if (generation != summaryGeneration || !hasCompactionAuthority()) return;
         }
         // Both history and AgentConversationData are unlocked for the entire Player2 round trip.
         int tailStart = compactionTailStart(snapshot.size());
         // Keep recent speakers' actual words even when the entire tail is passive feedback.
         // Partition before assigning source IDs. The retained lines aren't summarized again.
         Set<Integer> keep = recentPlayerMessages(snapshot, tailStart);
         List<JsonObject> retained = new ArrayList<>();
         List<JsonObject> sources = new ArrayList<>();
         for (int i = 1; i < tailStart; i++) {
            if (isAutonomyReply(snapshot.get(i))) continue;
            if (keep.contains(i)) retained.add(snapshot.get(i));
            else sources.add(snapshot.get(i));
         }
         JsonObject summary = compactCandidate(sources, service, generation);
         if (summary == null) return;
         synchronized (this) {
            if (generation != summaryGeneration || !hasCompactionAuthority()
                  || conversationHistory.size() < tailStart
                  || !conversationHistory.subList(1, tailStart).equals(snapshot.subList(1, tailStart))) {
               LOGGER.info("Conversation-summary discarded generation={} reason=STALE_SNAPSHOT", generation);
               return;
            }
            // Keep the live base prompt, all concurrent appends, and the live durable receipt ledger.
            List<JsonObject> candidate = new ArrayList<>();
            candidate.add(Utils.deepCopy(conversationHistory.get(0)));
            candidate.add(summary);
            candidate.addAll(retained);
            candidate.addAll(conversationHistory.subList(tailStart, conversationHistory.size()));
            candidate.removeIf(ConversationHistory::isAutonomyReply);
            if (historyFile != null) {
               try {
                  writeSnapshot(candidate, recoveryFeedbackReceipts);
               } catch (IOException | RuntimeException unavailable) {
                  LOGGER.warn("Conversation-summary deferred generation={} reason=DURABILITY_FAILED", generation);
                  return;
               }
            }
            conversationHistory.clear();
            conversationHistory.addAll(candidate);
            recordHistoryChange(false);
            compactionFailureCount = 0;
            nextCompactionRetryNanos = 0L;
            committed = true;
            LOGGER.info("Conversation-summary committed generation={} resultEntries={}", generation, candidate.size());
         }
      } catch (RuntimeException invalid) {
         LOGGER.warn("Conversation-summary deferred generation={} reason=COMPACTION_FAILED", generation);
      } finally {
         synchronized (this) {
            if (pendingCompaction == completion) pendingCompaction = null;
            if (!committed && generation == summaryGeneration) deferCompactionRetry();
         }
         completion.complete(null);
      }
   }

   private boolean hasCompactionAuthority() {
      if (closeResult != null) return false;
      return historyFile == null || (recoveryReceiptMetadataHealthy
            && isCurrentAuthority(historyFile.toAbsolutePath().normalize()));
   }

   /** A changed source may retry after its stale job drains; this is not a terminal cancellation. */
   private void recordHistoryChange(boolean sourceEvicted) {
      historyRevision++;
      if (sourceEvicted) summaryGeneration++;
   }

   /** Caller-driven backoff only: completion never opens another model request by itself. */
   private void deferCompactionRetry() {
      compactionFailureCount = Math.min(5, compactionFailureCount + 1);
      long delaySeconds = Math.min(300L, 30L << (compactionFailureCount - 1));
      nextCompactionRetryNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(delaySeconds);
   }

   /** Stop/reset invalidates queued and in-flight summaries without waiting for an uncooperative provider. */
   public synchronized void invalidatePendingCompaction() {
      summaryGeneration++;
      // Suppress the pre-cancellation demand even if an eviction changed its revision. A later
      // blocked admission can still recover after the cooldown; it never needs an assistant first.
      lastCompactionAttemptRevision = historyRevision;
      compactionFailureCount = 0;
      deferCompactionRetry();
   }

   /** Diagnostic barrier for the regression suite; conversation/tick code never waits on summaries. */
   synchronized CompletableFuture<Void> pendingCompactionCompletion() {
      return pendingCompaction == null ? CompletableFuture.completedFuture(null) : pendingCompaction;
   }

   /** Returns only a validated summary; the live history remains authoritative until guarded commit. */
   private JsonObject compactCandidate(
         List<JsonObject> sources,
         Player2APIService player2apiService,
         long generation
   ) {
      int sourceChars = 0;
      int systemRoles = 0;
      int userRoles = 0;
      int assistantRoles = 0;
      boolean priorSummary = false;
      for (JsonObject source : sources) {
         if (source != null && source.has("content") && !source.get("content").isJsonNull()) {
            sourceChars += source.get("content").getAsString().length();
         }
         if (hasRole(source, "system")) systemRoles++;
         if (hasRole(source, "user")) userRoles++;
         if (hasRole(source, "assistant")) assistantRoles++;
         priorSummary |= isSummaryMessage(source);
      }

      ConversationSummaryContract.Preparation preparation =
            ConversationSummaryContract.prepare(sources);
      int requiredFailures = preparation.requiredFailureSourceIds().size();
      if (!preparation.accepted()) {
         LOGGER.warn("Conversation-summary deferred generation={} reason={} sources={} chars={} roles={}/{}/{} priorSummary={} requiredFailures={}",
               generation, preparation.reason(), sources.size(), sourceChars,
               systemRoles, userRoles, assistantRoles, priorSummary, requiredFailures);
         return null;
      }
      if (player2apiService == null) {
         LOGGER.warn("Conversation-summary deferred generation={} reason=SERVICE_UNAVAILABLE sources={} chars={} roles={}/{}/{} priorSummary={} requiredFailures={}",
               generation, sources.size(), sourceChars,
               systemRoles, userRoles, assistantRoles, priorSummary, requiredFailures);
         return null;
      }

      List<JsonObject> requestMessages = preparation.requestMessages();
      ConversationHistory request = new ConversationHistory(
            requestMessages.get(0).get("content").getAsString());
      for (int i = 1; i < requestMessages.size(); i++) {
         request.addHistory(requestMessages.get(i), false, null);
      }

      final String response;
      try {
         response = player2apiService.completeConversationSummaryToString(request);
      } catch (Player2APIService.InvalidTextResponseException invalidResponse) {
         LOGGER.warn("Conversation-summary deferred generation={} reason=RESPONSE_{} sources={} chars={} requiredFailures={}",
               generation, invalidResponse.failure(), sources.size(), sourceChars, requiredFailures);
         return null;
      } catch (Exception ignored) {
         LOGGER.warn("Conversation-summary deferred generation={} reason=API_EXCEPTION sources={} chars={} requiredFailures={}",
               generation, sources.size(), sourceChars, requiredFailures);
         return null;
      }

      int responseChars = response == null ? 0 : response.length();
      ConversationSummaryContract.Validation validation =
            ConversationSummaryContract.validate(response, preparation);
      if (!validation.accepted()) {
         LOGGER.warn("Conversation-summary deferred generation={} reason={} sources={} chars={} responseChars={} requiredFailures={}",
               generation, validation.reason(), sources.size(), sourceChars, responseChars, requiredFailures);
         return null;
      }

      JsonObject summary = new JsonObject();
      summary.addProperty("role", "assistant");
      summary.addProperty("content", validation.persistedSummary());
      if (requiredFailures > 0) {
         // Carry mandatory failure coverage across later summary generations. The marker remains
         // private request metadata; the next compactor sees only required_kind=failure.
         summary.addProperty(SUMMARY_FAILURE_FIELD, true);
      }
      return summary;
   }

   private void saveToFile() {
      if (this.closeResult != null) return;
      try {
         this.writeSnapshot(this.conversationHistory, this.recoveryFeedbackReceipts);
      } catch (IOException | RuntimeException ignored) {
         // Deliberately generic: persistence diagnostics never become model-facing text.
         LOGGER.warn("saveToFile: durable conversation history write failed");
      }
   }

   private void writeSnapshot(
         List<JsonObject> messages,
         RecoveryFeedbackReceiptLedger receiptLedger
   ) throws IOException {
      if (this.historyFile == null) {
         throw new IOException("history persistence is unavailable");
      }
      if (this.closeResult != null) {
         throw new IOException("history is closed");
      }
      if (!this.recoveryReceiptMetadataHealthy) {
         throw new IOException("receipt metadata is unavailable");
      }
      Path target = this.historyFile.toAbsolutePath().normalize();
      synchronized (fileLock(target)) {
         this.requireCurrentAuthority(target);
         Path parent = target.getParent();
         if (parent == null) {
            throw new IOException("history path has no parent");
         }
         Files.createDirectories(parent);

         StringBuilder encoded = new StringBuilder();
         if (receiptLedger.size() > 0) {
            encoded.append(receiptLedger.toMetadataJson()).append('\n');
         }
         for (JsonObject message : messages) {
            encoded.append(message).append('\n');
         }

         Path temporary = Files.createTempFile(parent, target.getFileName().toString() + ".", ".tmp");
         boolean replaced = false;
         try {
            byte[] bytes = encoded.toString().getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temporary,
                  StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
               ByteBuffer buffer = ByteBuffer.wrap(bytes);
               while (buffer.hasRemaining()) {
                  channel.write(buffer);
               }
               channel.force(true);
            }
            try {
               Files.move(temporary, target,
                     StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
               replaced = true;
            } catch (AtomicMoveNotSupportedException unsupported) {
               // A non-atomic fallback could acknowledge a partial marker/message pair, so fail closed.
               throw new IOException("atomic history replacement is unavailable", unsupported);
            }
            forceDirectoryBestEffort(parent);
         } finally {
            if (!replaced) {
               Files.deleteIfExists(temporary);
            }
         }
      }
   }

   private static void forceDirectoryBestEffort(Path directory) {
      try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
         channel.force(true);
      } catch (IOException | RuntimeException ignored) {
         // The temp file was fsynced and atomically replaced. Some supported hosts cannot fsync a directory.
      }
   }

   private synchronized void loadFromFile() {
      this.recordHistoryChange(false);
      this.invalidatePendingCompaction();
      List<JsonObject> loaded = new ArrayList<>();
      RecoveryFeedbackReceiptLedger loadedReceipts = new RecoveryFeedbackReceiptLedger();
      boolean metadataSeen = false;
      boolean metadataHealthy = true;

      try (BufferedReader reader = Files.newBufferedReader(this.historyFile)) {
            String line;
            while ((line = reader.readLine()) != null) {
               JsonObject obj;
                try {
                   obj = Utils.parseCleanedJson(line);
                } catch (com.player2.playerengine.player2api.utils.LlmJsonParseException ex) {
                   // The line might have been receipt metadata. Preserve readable messages, but fail
                   // all future durable writes closed rather than silently recreating an empty ledger.
                   metadataHealthy = false;
                   LOGGER.warn("loadFromFile: skipping unparseable history line");
                   continue;
               }
               if (obj.has("_playerengine_internal")) {
                  if (metadataSeen || !RecoveryFeedbackReceiptLedger.isMetadataLine(obj)) {
                     metadataHealthy = false;
                     continue;
                  }
                  metadataSeen = true;
                  try {
                     loadedReceipts = RecoveryFeedbackReceiptLedger.fromMetadataJson(obj);
                  } catch (RuntimeException invalidMetadata) {
                     metadataHealthy = false;
                  }
                  continue;
               }
               // Valid rows keep their exact persisted content; only outbound request copies are capped.
               if (loaded.size() >= MAX_PENDING_HISTORY
                     && oldestUnprotectedRawIndex(loaded) < 0) {
                  // This can only arise from an externally modified/legacy over-cap file. Keep every
                  // protected record already admitted, leave the unread source intact on disk, and
                   // fail closed instead of projecting more than 32 entries to the model.
                  metadataHealthy = false;
                  LOGGER.warn("loadFromFile: stopped at an over-cap protected history boundary");
                  break;
               }
               loaded.add(obj);
               trimOldestToPendingLimit(loaded);
            }

            this.conversationHistory.clear();
            this.conversationHistory.addAll(loaded);
            this.recoveryFeedbackReceipts = loadedReceipts;
            this.recoveryReceiptMetadataHealthy = metadataHealthy;
            if (!metadataHealthy) {
               LOGGER.warn("loadFromFile: recovery receipt metadata is invalid; durable history writes disabled");
            }
      } catch (IOException ignored) {
         LOGGER.warn("loadFromFile: conversation history read failed");
         this.conversationHistory.clear();
         this.recoveryReceiptMetadataHealthy = false;
      }
   }

   public void addUserMessage(String userText, Player2APIService player2apiService) {
      AdmissionResult result = this.tryAddUserMessage(userText, false, player2apiService);
      if (result != AdmissionResult.ADDED) {
         LOGGER.warn("Conversation-history user admission deferred reason={}", result);
      }
   }

   public AdmissionResult tryAddUserMessage(
         String userText,
         boolean controlledSummaryFailure,
         Player2APIService player2apiService
   ) {
      JsonObject objectToAdd = new JsonObject();
      objectToAdd.addProperty("role", "user");
      objectToAdd.addProperty("content", LogEgressGuard.capForModel(userText, "user"));
      if (controlledSummaryFailure) {
         objectToAdd.addProperty(SUMMARY_FAILURE_FIELD, true);
      }
      return this.tryAddHistory(objectToAdd, false, player2apiService);
   }

   public synchronized void setBaseSystemPrompt(String newPrompt) {
      List<JsonObject> candidate = this.conversationHistory.stream()
            .map(Utils::deepCopy)
            .collect(Collectors.toCollection(ArrayList::new));
      if (!candidate.isEmpty()
            && "system".equals(candidate.get(0).get("role").getAsString())) {
         candidate.get(0).addProperty("content", LogEgressGuard.capForModel(newPrompt, "system"));
      } else {
         JsonObject systemMessage = new JsonObject();
         systemMessage.addProperty("role", "system");
         systemMessage.addProperty("content", LogEgressGuard.capForModel(newPrompt, "system"));
         candidate.add(0, systemMessage);
      }
      // A corrupt/missing persisted system line can leave the pending window full. Restore the
      // base prompt while keeping the hard total pending-history ceiling.
      boolean sourceEvicted = candidate.size() > MAX_PENDING_HISTORY;
      if (!trimOldestToPendingLimit(candidate)) {
         LOGGER.warn("setBaseSystemPrompt: deferred because every pending history record is protected");
         return;
      }
      this.conversationHistory.clear();
      this.conversationHistory.addAll(candidate);
      if (sourceEvicted) this.recordHistoryChange(true);
   }

   public void addSystemMessage(String systemText, Player2APIService player2apiService) {
      JsonObject objectToAdd = new JsonObject();
      objectToAdd.addProperty("role", "system");
      objectToAdd.addProperty("content", LogEgressGuard.capForModel(systemText, "system"));
      this.addHistory(objectToAdd, false, player2apiService);
   }

   /**
    * Atomically append one logical recovery-feedback entry and its destination-owned receipt marker.
    *
    * <p>The metadata is persisted in a private JSONL line and is never added to
    * {@link #conversationHistory}, so it cannot enter a Player2 request. Retrying a receipt after a
    * delivery-before-ack crash returns {@link AppendOnceResult#ALREADY_PRESENT} without appending.
    * This path makes no Player2 call; the service parameter preserves the ordinary history append seam.
    */
   public AppendOnceResult appendSystemMessageOnce(
         UUID receiptId,
         String boundedText,
         Player2APIService player2apiService
   ) {
      return this.appendSystemMessageOnce(
            receiptId, boundedText, player2apiService, RecoveryFaultInjector.NONE);
   }

   /** Fault-injectable overload used by the deterministic crash-window harness. */
   public synchronized AppendOnceResult appendSystemMessageOnce(
         UUID receiptId,
         String boundedText,
         Player2APIService player2apiService,
         RecoveryFaultInjector faults
   ) {
      if (receiptId == null || this.historyFile == null || !this.recoveryReceiptMetadataHealthy) {
         return AppendOnceResult.DURABILITY_UNAVAILABLE;
      }
      if (faults == null) {
         return AppendOnceResult.DURABILITY_UNAVAILABLE;
      }
      if (this.recoveryFeedbackReceipts.containsDelivered(receiptId)) {
         // Re-assert the durable snapshot before allowing a sender to acknowledge. This also covers an
         // externally removed history file while the live destination still remembers the marker.
         try {
            this.writeSnapshot(this.conversationHistory, this.recoveryFeedbackReceipts);
            return AppendOnceResult.ALREADY_PRESENT;
         } catch (IOException | RuntimeException ignored) {
            LOGGER.warn("appendSystemMessageOnce: existing receipt could not be re-committed durably");
            return AppendOnceResult.DURABILITY_FAILED;
         }
      }
      if (!isControlledRecoveryFeedbackText(boundedText)) {
         return AppendOnceResult.INVALID_CONTROLLED_TEXT;
      }

      RecoveryFeedbackReceiptLedger candidateLedger = this.recoveryFeedbackReceipts.copy();
      RecoveryFeedbackReceiptLedger.DeliveryResult markerResult =
            candidateLedger.recordDelivered(receiptId, System.currentTimeMillis());
      if (markerResult == RecoveryFeedbackReceiptLedger.DeliveryResult.ALREADY_PRESENT) {
         return AppendOnceResult.ALREADY_PRESENT;
      }
      if (markerResult == RecoveryFeedbackReceiptLedger.DeliveryResult.CAPACITY_REJECTED) {
         return AppendOnceResult.CAPACITY_REJECTED;
      }
      if (markerResult != RecoveryFeedbackReceiptLedger.DeliveryResult.RECORDED) {
         return AppendOnceResult.RECEIPT_TERMINAL;
      }

      JsonObject message = new JsonObject();
      message.addProperty("role", "system");
      message.addProperty("content", LogEgressGuard.capForModel(boundedText, "system"));
      if (RecoveryFeedbackReceiptLedger.isControlledFailureModelText(boundedText)) {
         message.addProperty(SUMMARY_FAILURE_FIELD, true);
      }
      List<JsonObject> candidateHistory = new ArrayList<>(this.conversationHistory);
      candidateHistory.add(message);
      boolean sourceEvicted = candidateHistory.size() > MAX_PENDING_HISTORY;
      if (candidateHistory.size() > MAX_PENDING_HISTORY) {
         // Durable receipt delivery can run on the server tick. Never perform a second synchronous
         // Player2 call here; assistant completion already owns remote compaction attempts.
         int removeIndex = oldestUnprotectedRawIndex(candidateHistory);
         if (removeIndex < 0 || removeIndex == candidateHistory.size() - 1) {
            return AppendOnceResult.CAPACITY_REJECTED;
         }
         candidateHistory.remove(removeIndex);
         LOGGER.warn("Recovery-feedback admission evicted one oldest unprotected history record size={}",
               candidateHistory.size());
      }
      try {
         faults.at(RecoveryFaultInjector.Hook.BEFORE_HISTORY_RECEIPT_APPEND, receiptId);
         this.writeSnapshot(candidateHistory, candidateLedger);
      } catch (RecoveryFaultInjector.InjectedFault injected) {
         // The pre-append fault is a controlled ambiguous delivery result; never persist its text.
         return AppendOnceResult.DURABILITY_FAILED;
      } catch (IOException | RuntimeException ignored) {
         LOGGER.warn("appendSystemMessageOnce: durable receipt/message commit failed");
         return AppendOnceResult.DURABILITY_FAILED;
      }

      this.conversationHistory.clear();
      this.conversationHistory.addAll(candidateHistory);
      this.recoveryFeedbackReceipts = candidateLedger;
      this.recordHistoryChange(sourceEvicted);
      try {
         faults.at(RecoveryFaultInjector.Hook.AFTER_HISTORY_RECEIPT_APPEND, receiptId);
      } catch (RecoveryFaultInjector.InjectedFault injected) {
         // The atomic snapshot is already authoritative. Report retryable ambiguity so the sender
         // retries the stable receipt and receives ALREADY_PRESENT without a second logical append.
         return AppendOnceResult.DURABILITY_FAILED;
      }
      return AppendOnceResult.APPENDED;
   }

   /** Reserve a protected destination slot before the durable operation's first side effect. */
   public synchronized ReceiptReservationResult reserveRecoveryFeedbackReceipt(
         UUID receiptId,
         long nowEpochMs
   ) {
      if (receiptId == null || this.historyFile == null || !this.recoveryReceiptMetadataHealthy) {
         return ReceiptReservationResult.DURABILITY_UNAVAILABLE;
      }
      RecoveryFeedbackReceiptLedger candidate = this.recoveryFeedbackReceipts.copy();
      RecoveryFeedbackReceiptLedger.ReservationResult result = candidate.reserve(receiptId, nowEpochMs);
      if (result == RecoveryFeedbackReceiptLedger.ReservationResult.CAPACITY_REJECTED) {
         return ReceiptReservationResult.CAPACITY_REJECTED;
      }
      if (result != RecoveryFeedbackReceiptLedger.ReservationResult.RESERVED) {
         try {
            this.writeSnapshot(this.conversationHistory, this.recoveryFeedbackReceipts);
            return ReceiptReservationResult.ALREADY_RESERVED;
         } catch (IOException | RuntimeException ignored) {
            LOGGER.warn("reserveRecoveryFeedbackReceipt: existing reservation could not be re-committed");
            return ReceiptReservationResult.DURABILITY_FAILED;
         }
      }
      try {
         this.writeSnapshot(this.conversationHistory, candidate);
      } catch (IOException | RuntimeException ignored) {
         LOGGER.warn("reserveRecoveryFeedbackReceipt: durable reservation failed");
         return ReceiptReservationResult.DURABILITY_FAILED;
      }
      this.recoveryFeedbackReceipts = candidate;
      return ReceiptReservationResult.RESERVED;
   }

   /** Atomically remove a still-reserved marker after durable acceptance failed. */
   public synchronized ReceiptAbandonResult abandonRecoveryFeedbackReceipt(UUID receiptId) {
      if (receiptId == null || this.historyFile == null || !this.recoveryReceiptMetadataHealthy) {
         return ReceiptAbandonResult.DURABILITY_UNAVAILABLE;
      }
      RecoveryFeedbackReceiptLedger candidate = this.recoveryFeedbackReceipts.copy();
      RecoveryFeedbackReceiptLedger.AbandonResult result = candidate.abandonReservation(receiptId);
      if (result == RecoveryFeedbackReceiptLedger.AbandonResult.NOT_FOUND) {
         return ReceiptAbandonResult.NOT_FOUND;
      }
      if (result == RecoveryFeedbackReceiptLedger.AbandonResult.STATE_CONFLICT) {
         return ReceiptAbandonResult.STATE_CONFLICT;
      }
      try {
         this.writeSnapshot(this.conversationHistory, candidate);
      } catch (IOException | RuntimeException ignored) {
         LOGGER.warn("abandonRecoveryFeedbackReceipt: durable reservation rollback failed");
         return ReceiptAbandonResult.DURABILITY_FAILED;
      }
      this.recoveryFeedbackReceipts = candidate;
      return ReceiptAbandonResult.ABANDONED;
   }

   /**
    * Release receipt protection after the sender's adjacent outbox is durably ACKNOWLEDGED or
    * UNDELIVERABLE. This never changes the task's terminal outcome.
    */
   public synchronized ReceiptTerminalResult markRecoveryFeedbackReceiptTerminal(
         UUID receiptId,
         RecoveryFeedbackReceiptLedger.TerminalDisposition disposition,
         long nowEpochMs
   ) {
      if (receiptId == null || disposition == null || this.historyFile == null
            || !this.recoveryReceiptMetadataHealthy) {
         return ReceiptTerminalResult.DURABILITY_UNAVAILABLE;
      }
      RecoveryFeedbackReceiptLedger candidate = this.recoveryFeedbackReceipts.copy();
      RecoveryFeedbackReceiptLedger.TerminalResult result =
            candidate.markTerminal(receiptId, disposition, nowEpochMs);
      if (result == RecoveryFeedbackReceiptLedger.TerminalResult.NOT_FOUND) {
         return ReceiptTerminalResult.NOT_FOUND;
      }
      if (result == RecoveryFeedbackReceiptLedger.TerminalResult.STATE_CONFLICT) {
         return ReceiptTerminalResult.STATE_CONFLICT;
      }
      if (result == RecoveryFeedbackReceiptLedger.TerminalResult.ALREADY_TERMINAL) {
         try {
            this.writeSnapshot(this.conversationHistory, this.recoveryFeedbackReceipts);
            return ReceiptTerminalResult.ALREADY_TERMINAL;
         } catch (IOException | RuntimeException ignored) {
            LOGGER.warn("markRecoveryFeedbackReceiptTerminal: existing terminal marker could not be re-committed");
            return ReceiptTerminalResult.DURABILITY_FAILED;
         }
      }
      try {
         this.writeSnapshot(this.conversationHistory, candidate);
      } catch (IOException | RuntimeException ignored) {
         LOGGER.warn("markRecoveryFeedbackReceiptTerminal: durable marker update failed");
         return ReceiptTerminalResult.DURABILITY_FAILED;
      }
      this.recoveryFeedbackReceipts = candidate;
      return ReceiptTerminalResult.MARKED_TERMINAL;
   }

   public synchronized boolean canReserveRecoveryFeedbackReceipt(long nowEpochMs) {
      return this.historyFile != null
            && this.recoveryReceiptMetadataHealthy
            && this.recoveryFeedbackReceipts.canReserve(nowEpochMs);
   }

   public synchronized int recoveryFeedbackReceiptCount() {
      return this.recoveryFeedbackReceipts.size();
   }

   public synchronized boolean hasDeliveredRecoveryFeedbackReceipt(UUID receiptId) {
      return receiptId != null && this.recoveryFeedbackReceipts.containsDelivered(receiptId);
   }

   private static boolean isControlledRecoveryFeedbackText(String text) {
      if (text == null || text.isBlank() || text.length() > MAX_RECOVERY_FEEDBACK_CHARS) {
         return false;
      }
      for (int i = 0; i < text.length(); i++) {
         char c = text.charAt(i);
         if (c < 0x20 || c > 0x7e) {
            return false;
         }
      }
      return RecoveryFeedbackReceiptLedger.isControlledModelText(text);
   }

   public void addAssistantMessage(String messageText, Player2APIService player2apiService) {
      JsonObject objectToAdd = new JsonObject();
      objectToAdd.addProperty("role", "assistant");
      objectToAdd.addProperty("content", LogEgressGuard.capForModel(messageText, "assistant"));
      this.addHistory(objectToAdd, true, player2apiService);
   }

   private static final String AUTONOMY_REPLY = "_playerengine_autonomy";

   private static boolean isAutonomyReply(JsonObject entry) {
      return entry.has(AUTONOMY_REPLY) && entry.get(AUTONOMY_REPLY).isJsonPrimitive()
            && "true".equals(entry.get(AUTONOMY_REPLY).getAsString());
   }

   private static long ordinarySize(List<JsonObject> entries) {
      return entries.stream().filter(entry -> !isAutonomyReply(entry)).count();
   }

   /** A spoken autonomous line never starts compaction and never displaces real chat. */
   public synchronized void addAutonomyReply(String text) {
      if (text == null || text.isBlank()) return;
      if (historyFile != null && (!recoveryReceiptMetadataHealthy
            || !isCurrentAuthority(historyFile.toAbsolutePath().normalize()))) return;
      String bounded = LogEgressGuard.capForModel(text.substring(0, Math.min(300, text.length())), "assistant");
      List<JsonObject> candidate = new ArrayList<>(conversationHistory);
      if (candidate.size() > 1 && isAutonomyReply(candidate.get(candidate.size() - 1))) {
         candidate.remove(candidate.size() - 1);
      }
      while (candidate.stream().filter(ConversationHistory::isAutonomyReply).count() >= 3
            || candidate.size() >= MAX_PENDING_HISTORY) {
         int oldest = -1;
         for (int i = 1; i < candidate.size(); i++) {
            if (isAutonomyReply(candidate.get(i))) { oldest = i; break; }
         }
         if (oldest < 0) return;
         candidate.remove(oldest);
      }
      JsonObject reply = new JsonObject();
      reply.addProperty("role", "assistant");
      reply.addProperty("content", bounded);
      reply.addProperty(AUTONOMY_REPLY, true);
      candidate.add(reply);
      if (historyFile != null) {
         try { writeSnapshot(candidate, recoveryFeedbackReceipts); }
         catch (IOException | RuntimeException unavailable) { return; }
      }
      conversationHistory.clear();
      conversationHistory.addAll(candidate);
   }

   /** Saved prefix plus one ephemeral envelope. No writes, trimming or summary demand. */
   synchronized ConversationHistory copyForAutonomy(JsonObject envelope) {
      return copyForAutonomy(envelope, conversationHistory.get(0).get("content").getAsString());
   }

   /** The throwaway request can use the static prompt even when ordinary turns keep the full catalogue. */
   synchronized ConversationHistory copyForAutonomy(JsonObject envelope, String systemPrompt) {
      return copyForAutonomy(envelope, systemPrompt, null);
   }

   synchronized ConversationHistory copyForAutonomy(JsonObject envelope, String systemPrompt,
         com.player2.playerengine.retrieval.RagPromptBuilder.FullCommandCatalog catalog) {
      ConversationHistory copy = new ConversationHistory(systemPrompt);
      copy.fullCommandCatalog = catalog;
      for (int i = 1; i < conversationHistory.size(); i++) {
         copy.conversationHistory.add(Utils.deepCopy(conversationHistory.get(i)));
      }
      JsonObject tail = new JsonObject();
      tail.addProperty("role", "user");
      JsonObject context = envelope.deepCopy();
      JsonObject fixed = new JsonObject();
      for (String field : List.of("userMessage", "autonomy")) {
         if (context.has(field)) fixed.add(field, context.remove(field));
      }
      // Reserve the fixed identity/autonomy instructions as well as the indivisible command block.
      String bounded = LogEgressGuard.cappedStatusEnvelope(context.toString(),
            copy.conversationHistory.get(0).get("content").getAsString() + fixed + " ".repeat(64), catalog);
      if (bounded == null) return null;
      JsonObject result = com.google.gson.JsonParser.parseString(bounded).getAsJsonObject();
      fixed.entrySet().forEach(entry -> result.add(entry.getKey(), entry.getValue()));
      tail.addProperty("content", result.toString());
      copy.conversationHistory.add(tail);
      return copy;
   }

   /** Only used on the throwaway status copy. Peer hearing is never persisted. */
   synchronized void addHeardNearby(List<String> lines) {
      if (lines == null || lines.isEmpty() || conversationHistory.size() < 2) return;
      JsonObject last = conversationHistory.get(conversationHistory.size() - 1);
      if (!"user".equals(last.get("role").getAsString())) return;
      JsonObject envelope = com.google.gson.JsonParser.parseString(last.get("content").getAsString()).getAsJsonObject();
      envelope.addProperty("heardNearby", String.join("\n", lines));
      String bounded = LogEgressGuard.cappedStatusEnvelope(envelope.toString(),
            conversationHistory.get(0).get("content").getAsString(), fullCommandCatalog);
      last.addProperty("content", bounded == null ? "{\"contextNotice\":\"Required command instructions did not fit the request limit.\"}" : bounded);
   }

   public synchronized List<JsonObject> getListJSON() {
      return this.conversationHistory.stream()
            .map(Utils::deepCopy)
            .collect(Collectors.toCollection(ArrayList::new));
   }

   // Set only on a throwaway status-wrapped copy; never parsed from history or written to disk.
   private com.player2.playerengine.retrieval.RagPromptBuilder.FullCommandCatalog fullCommandCatalog;

   public synchronized com.google.gson.JsonArray getCappedMessages(String surface) {
      return LogEgressGuard.cappedMessages(getListJSON(), surface, fullCommandCatalog);
   }

   /**
    * Most recent assistant message body, scanning from the end of history.
    */
   public synchronized Optional<String> getLastAssistantContent() {
      for (int i = this.conversationHistory.size() - 1; i >= 0; i--) {
         JsonObject m = this.conversationHistory.get(i);
         if (!m.has("role") || !"assistant".equals(m.get("role").getAsString())) {
            continue;
         }
         if (!m.has("content")) {
            return Optional.of("");
         }
         return Optional.of(m.get("content").getAsString());
      }
      return Optional.empty();
   }

   private static String normalizeAssistantTextForComparison(String s) {
      if (s == null) {
         return "";
      }
      String n = s.toLowerCase(Locale.ROOT)
            .replace('\u2011', '-')
            .replace('\u2013', '-')
            .replace('\u2014', '-')
            .replaceAll("\\s+", " ")
            .trim();
      return n;
   }

   private static Set<String> significantTokens(String normalizedLowercase) {
      String stripped = normalizedLowercase.replace('\'', ' ').replaceAll("[^a-z0-9\\s]", " ");
      return Arrays.stream(stripped.split("\\s+"))
            .filter(w -> w.length() > 2)
            .collect(Collectors.toCollection(HashSet::new));
   }

   private static double tokenJaccard(String a, String b) {
      Set<String> sa = significantTokens(normalizeAssistantTextForComparison(a));
      Set<String> sb = significantTokens(normalizeAssistantTextForComparison(b));
      if (sa.size() < 4 || sb.size() < 4) {
         return 0.0;
      }
      int inter = 0;
      for (String w : sa) {
         if (sb.contains(w)) {
            inter++;
         }
      }
      int union = sa.size() + sb.size() - inter;
      return union == 0 ? 0.0 : (double) inter / union;
   }

   /**
    * Command-feedback (Info) turns often make the model repeat the previous assistant reply.
    * When that happens, drop the duplicate wording for history and chat; commands still run.
    */
   public static boolean isRedundantAssistantAfterInfo(String previousAssistant, String newAssistant) {
      String p = normalizeAssistantTextForComparison(previousAssistant);
      String n = normalizeAssistantTextForComparison(newAssistant);
      if (p.isEmpty() || n.isEmpty()) {
         return false;
      }
      if (p.equals(n)) {
         return true;
      }
      if (p.contains(n) || n.contains(p)) {
         return true;
      }
      return tokenJaccard(previousAssistant, newAssistant) >= 0.45;
   }

   // ReminderString adds a reminder to the latest user message if present.
   // validCommandsBlock (when present) carries the per-turn RAG-retrieved command subset; it is injected
   // ONLY into this throwaway copy (historyFile == null) and so is never persisted to conversation.jsonl.
   public synchronized ConversationHistory copyThenWrapLatestWithStatus(String worldStatus, String agentStatus,
         Player2APIService player2apiService, Optional<String> reminderString,
         Optional<String> validCommandsBlock) {
      // Existing-arity delegate: no memory block → behavior byte-identical to pre-Phase-D.
      return copyThenWrapLatestWithStatus(worldStatus, agentStatus,
            player2apiService, reminderString, validCommandsBlock, Optional.empty());
   }

   // Phase D (W5) overload: identical body PLUS the per-turn memory block injected at the TAIL of the
   // throwaway copy, AFTER validCommands. The memory block lives ONLY in this never-persisted copy
   // (historyFile == null), so it never reaches conversation.jsonl. An absent / blank block is dropped
   // by the .filter guard, so the non-patron / empty path produces a byte-identical request.
   public synchronized ConversationHistory copyThenWrapLatestWithStatus(String worldStatus, String agentStatus,
         Player2APIService player2apiService, Optional<String> reminderString,
         Optional<String> validCommandsBlock, Optional<String> memoryBlock) {
      // Mood overload delegate: no mood block → tail byte-identical to pre-mood-feature.
      return copyThenWrapLatestWithStatus(worldStatus, agentStatus,
            player2apiService, reminderString, validCommandsBlock, memoryBlock, Optional.empty());
   }

   // Mood overload: identical body PLUS the per-turn currentMood block injected at the TAIL of the
   // throwaway copy, AFTER memory. Like memory/validCommands it lives ONLY in this never-persisted copy
   // (historyFile == null), so it never reaches conversation.jsonl, and it must NEVER enter the static
   // system block (prefix-cache invariant). An absent / blank block is dropped by the .filter guard so
   // the flag-off / neutral path keeps the tail byte-identical.
   public synchronized ConversationHistory copyThenWrapLatestWithStatus(String worldStatus, String agentStatus,
         Player2APIService player2apiService, Optional<String> reminderString,
         Optional<String> validCommandsBlock, Optional<String> memoryBlock, Optional<String> moodBlock) {
      return copyThenWrapLatestWithStatus(worldStatus, agentStatus,
            player2apiService, reminderString, validCommandsBlock, memoryBlock, moodBlock, Optional.empty());
   }

   // Additional prompt overload: identical body PLUS the player-authored per-character prompt injected
   // at the TAIL of the throwaway copy, AFTER currentMood. It never enters message 0 or persisted
   // conversation.jsonl, preserving the prefix-cache invariant.
   public synchronized ConversationHistory copyThenWrapLatestWithStatus(String worldStatus, String agentStatus,
         Player2APIService player2apiService, Optional<String> reminderString,
         Optional<String> validCommandsBlock, Optional<String> memoryBlock, Optional<String> moodBlock,
         Optional<String> additionalPromptBlock) {
      return copyThenWrapLatestWithStatus(worldStatus, agentStatus, player2apiService, reminderString,
            validCommandsBlock, memoryBlock, moodBlock, additionalPromptBlock, null);
   }

   public synchronized ConversationHistory copyThenWrapLatestWithStatus(String worldStatus, String agentStatus,
         Player2APIService player2apiService, Optional<String> reminderString,
         Optional<String> validCommandsBlock, Optional<String> memoryBlock, Optional<String> moodBlock,
         Optional<String> additionalPromptBlock,
         com.player2.playerengine.retrieval.RagPromptBuilder.FullCommandCatalog fullCatalog) {
      return copyThenWrapLatestWithStatus(worldStatus, agentStatus, player2apiService, reminderString,
            validCommandsBlock, memoryBlock, moodBlock, additionalPromptBlock, fullCatalog, Optional.empty());
   }

   synchronized ConversationHistory copyThenWrapLatestWithStatus(String worldStatus, String agentStatus,
         Player2APIService player2apiService, Optional<String> reminderString,
         Optional<String> validCommandsBlock, Optional<String> memoryBlock, Optional<String> moodBlock,
         Optional<String> additionalPromptBlock,
         com.player2.playerengine.retrieval.RagPromptBuilder.FullCommandCatalog fullCatalog,
         Optional<String> waypoints) {
      ConversationHistory copy = new ConversationHistory(this.conversationHistory.get(0).get("content").getAsString());
      copy.fullCommandCatalog = fullCatalog;

      int previous = previousPlayerMessageIndex();
      for (int i = 1; i < this.conversationHistory.size() - 1; i++) {
         JsonObject earlier = Utils.deepCopy(this.conversationHistory.get(i));
         if (i == previous) {
            // Label in place, never replay a past command inside the current request or save the label.
            earlier.addProperty("content", LogEgressGuard.capForModel(
                  "Previous message from the current player (historical context only): "
                        + earlier.get("content").getAsString(), "user"));
         }
         copy.addHistory(earlier, false, player2apiService);
      }

      if (this.conversationHistory.size() > 1) {
         JsonObject last = Utils.deepCopy(this.conversationHistory.get(this.conversationHistory.size() - 1));
         if ("user".equals(last.get("role").getAsString())) {
            String originalContent = last.get("content").getAsString();
            ObjectStatus msgObj = new ObjectStatus();
            msgObj.add("userMessage", originalContent);
            reminderString.ifPresent(remind -> {
               msgObj.add("reminders", remind);
            });
            msgObj.add("worldStatus", worldStatus);
            msgObj.add("agentStatus", agentStatus);
            waypoints.ifPresent(block -> msgObj.add("ellieGPS", block));
            validCommandsBlock
                  .filter(s -> !s.isBlank())
                  .ifPresent(block -> msgObj.add("validCommands", block));
            // W5: memory injected at the TAIL, after validCommands. Absent/blank → key omitted.
            memoryBlock
                  .filter(s -> !s.isBlank())
                  .ifPresent(block -> msgObj.add("memory", block));
            // Mood: currentMood injected at the TAIL, AFTER memory. Absent/blank → key omitted, so the
            // flag-off / neutral-empty path keeps the tail byte-identical to pre-mood-feature.
            moodBlock
                  .filter(s -> !s.isBlank())
                  .ifPresent(block -> msgObj.add("currentMood", block));
            additionalPromptBlock
                  .filter(s -> !s.isBlank())
                  .ifPresent(block -> msgObj.add("additionalPrompt", block));
            String envelope = msgObj.toString();
            if (waypoints.isPresent() || validCommandsBlock.filter(block -> !block.isBlank()).isPresent()) {
               envelope = LogEgressGuard.cappedStatusEnvelope(envelope,
                     copy.conversationHistory.get(0).get("content").getAsString(), fullCatalog);
               if (envelope == null) {
                  // The dispatch seam detects the absent command field and clears its authority.
                  // This bounded envelope is never substituted for a partially exposed command list.
                  envelope = "{\"contextNotice\":\"Required command instructions did not fit the request limit.\"}";
               }
            }
            last.addProperty("content", envelope);
         }

         copy.addHistory(last, false, player2apiService);
      }

      return copy;
   }

   @Override
   public synchronized String toString() {
      StringBuilder sb = new StringBuilder();
      sb.append("ConversationHistory {\n");

      for (JsonObject message : this.conversationHistory) {
         String role = message.has("role") ? message.get("role").getAsString() : "unknown";
         String content = message.has("content") ? message.get("content").getAsString() : "";
         sb.append("  [").append(role).append("] ").append(content).append("\n");
      }

      sb.append("}");
      return sb.toString();
   }

   public synchronized void clear() {
      this.recordHistoryChange(false);
      this.invalidatePendingCompaction();
      if (!this.conversationHistory.isEmpty()) {
         JsonObject systemPrompt = this.conversationHistory.get(0);
         this.conversationHistory.clear();
         this.conversationHistory.add(systemPrompt);
      }

      if (this.historyFile != null && this.closeResult == null) {
         if (!this.recoveryReceiptMetadataHealthy) {
            // Unknown metadata may contain the only dedup evidence; never delete it on a reset.
            LOGGER.warn("clear: retained history file because recovery receipt metadata is uncertain");
         } else if (this.recoveryFeedbackReceipts.size() > 0) {
            // Conversation reset must not erase dedup evidence still inside its 37-day retention window.
            this.saveToFile();
         } else {
            try {
               Files.deleteIfExists(this.historyFile);
            } catch (IOException ignored) {
               LOGGER.warn("clear: conversation history deletion failed");
            }
         }
      }
   }

   public synchronized void saveNow() {
      SaveResult result = this.saveNowChecked();
      if (this.closeResult == null && result != SaveResult.SAVED && result != SaveResult.NO_FILE) {
         // Deliberately generic: persistence diagnostics never become model-facing text.
         LOGGER.warn("saveToFile: durable conversation history write failed");
      }
   }

   /** Like {@link #saveNow()}, but reports why nothing was written. Never throws. A closed history does no I/O. */
   public synchronized SaveResult saveNowChecked() {
      if (this.closeResult != null) return this.closeResult;
      return this.writeChecked();
   }

   private SaveResult writeChecked() {
      if (this.historyFile == null) return SaveResult.NO_FILE;
      if (!this.recoveryReceiptMetadataHealthy) return SaveResult.DURABILITY_DISABLED;
      if (!this.isCurrentAuthority(this.historyFile.toAbsolutePath().normalize())) return SaveResult.STALE_AUTHORITY;
      try {
         this.writeSnapshot(this.conversationHistory, this.recoveryFeedbackReceipts);
         return SaveResult.SAVED;
      } catch (IOException | RuntimeException failed) {
         return SaveResult.WRITE_FAILED;
      }
   }

   /** True once a lifecycle close (preserving or non-persisting) has run; a closed history is never reopened. */
   public synchronized boolean isClosed() {
      return this.closeResult != null;
   }

   /** The first close's cached result, or null while the history is open. */
   public synchronized @Nullable SaveResult closeResult() {
      return this.closeResult;
   }

   /** First close wins: makes the one checked terminal write, then blocks every later write path. */
   private synchronized CloseOutcome closeAndFlush() {
      if (this.closeResult != null) return new CloseOutcome(this.closeResult, false);
      SaveResult result = SaveResult.WRITE_FAILED;
      try {
         result = this.writeChecked();
      } finally {
         this.closeResult = result;
         this.invalidatePendingCompaction();
      }
      return new CloseOutcome(result, true);
   }

   /** First close wins: blocks every write path without writing (a discarded or orphan body). */
   private synchronized CloseOutcome closeWithoutSave() {
      if (this.closeResult != null) return new CloseOutcome(this.closeResult, false);
      this.closeResult = SaveResult.SKIPPED;
      this.invalidatePendingCompaction();
      return new CloseOutcome(SaveResult.SKIPPED, true);
   }

   /**
    * Lifecycle entry point (server stop, removal): one checked save, then the history is closed. Bounded log only;
    * never throws; never waits on an executor. A repeated call returns the first close's cached result without I/O.
    */
   public static SaveResult flushForLifecycle(@Nullable ConversationHistory history, String reason) {
      if (history == null) {
         logLifecycleResult(reason, SaveResult.NO_HISTORY);
         return SaveResult.NO_HISTORY;
      }
      CloseOutcome outcome;
      try {
         outcome = history.closeAndFlush();
      } catch (RuntimeException failed) {
         outcome = new CloseOutcome(SaveResult.WRITE_FAILED, true);
      }
      if (outcome.firstClose()) logLifecycleResult(reason, outcome.result());
      return outcome.result();
   }

   /** Non-persisting lifecycle close (1d): every write is blocked, nothing is written. Never throws. */
   public static SaveResult closeWithoutSaveForLifecycle(@Nullable ConversationHistory history, String reason) {
      if (history == null) {
         return SaveResult.NO_HISTORY;
      }
      CloseOutcome outcome;
      try {
         outcome = history.closeWithoutSave();
      } catch (RuntimeException failed) {
         outcome = new CloseOutcome(SaveResult.SKIPPED, true);
      }
      if (outcome.firstClose()) logLifecycleResult(reason, outcome.result());
      return outcome.result();
   }

   private static void logLifecycleResult(String reason, SaveResult result) {
      if (result == SaveResult.SAVED || result == SaveResult.SKIPPED) {
         LOGGER.info("conversation_history_flush reason={} result={}", reason, result);
      } else {
         LOGGER.warn("conversation_history_flush reason={} result={}", reason, result);
      }
   }

   private record CloseOutcome(SaveResult result, boolean firstClose) {
   }

   /**
    * Reloads history from disk (if present). Note: callers should typically re-apply the latest
    * system prompt after reload via {@link #setBaseSystemPrompt(String)}.
    */
   public synchronized void reloadNow() {
      if (this.historyFile == null) {
         this.loadedFromFile = false;
         return;
      }
      synchronized (fileLock(this.historyFile)) {
         Path target = this.historyFile.toAbsolutePath().normalize();
         if (!this.isCurrentAuthority(target)) {
            LOGGER.warn("reloadNow: stale conversation-history instance cannot reclaim path authority");
            return;
         }
         if (Files.exists(this.historyFile)) {
            this.loadFromFile();
            this.loadedFromFile = true;
         } else {
            this.loadedFromFile = false;
         }
      }
   }

   public Path getHistoryFile() {
      return this.historyFile;
   }

   static Optional<ConversationHistory> activeFor(Path historyFile) {
      if (historyFile == null) {
         return Optional.empty();
      }
      Path key = historyFile.toAbsolutePath().normalize();
      ActiveHistory authority = ACTIVE_BY_FILE.get(key);
      ConversationHistory active = authority == null ? null : authority.reference().get();
      if (active == null && authority != null) {
         ACTIVE_BY_FILE.remove(key, authority);
      }
      return Optional.ofNullable(active);
   }

   private void registerActiveHistory() {
      if (this.historyFile != null) {
         Path key = this.historyFile.toAbsolutePath().normalize();
         synchronized (fileLock(key)) {
            long generation = AUTHORITY_SEQUENCE.incrementAndGet();
            this.authorityGeneration = generation;
            ACTIVE_BY_FILE.put(key, new ActiveHistory(generation, new WeakReference<>(this)));
         }
      }
   }

   private void requireCurrentAuthority(Path target) throws IOException {
      if (!this.isCurrentAuthority(target)) {
         throw new IOException("stale conversation-history writer");
      }
   }

   private boolean isCurrentAuthority(Path target) {
      ActiveHistory authority = ACTIVE_BY_FILE.get(target);
      return authority != null
            && authority.generation() == this.authorityGeneration
            && authority.reference().get() == this;
   }

   private static Object fileLock(Path path) {
      Path key = path.toAbsolutePath().normalize();
      return FILE_LOCKS.computeIfAbsent(key, ignored -> new Object());
   }

   private record ActiveHistory(long generation, WeakReference<ConversationHistory> reference) {
   }

   public enum SaveResult {
      SAVED,
      NO_FILE,
      DURABILITY_DISABLED,
      STALE_AUTHORITY,
      WRITE_FAILED,
      NO_HISTORY,
      /** 1d: closed without saving on purpose. */
      SKIPPED
   }

   public enum AppendOnceResult {
      APPENDED,
      ALREADY_PRESENT,
      CAPACITY_REJECTED,
      RECEIPT_TERMINAL,
      INVALID_CONTROLLED_TEXT,
      DURABILITY_UNAVAILABLE,
      DURABILITY_FAILED
   }

   public enum AdmissionResult {
      ADDED,
      SATURATED_PROTECTED,
      DURABILITY_FAILED,
      INVALID_MESSAGE
   }

   public enum ReceiptReservationResult {
      RESERVED,
      ALREADY_RESERVED,
      CAPACITY_REJECTED,
      DURABILITY_UNAVAILABLE,
      DURABILITY_FAILED
   }

   public enum ReceiptAbandonResult {
      ABANDONED,
      NOT_FOUND,
      STATE_CONFLICT,
      DURABILITY_UNAVAILABLE,
      DURABILITY_FAILED
   }

   public enum ReceiptTerminalResult {
      MARKED_TERMINAL,
      ALREADY_TERMINAL,
      NOT_FOUND,
      STATE_CONFLICT,
      DURABILITY_UNAVAILABLE,
      DURABILITY_FAILED
   }

   static int compactionTailStart(int historySize) {
      return Math.max(1, historySize - COMPACTION_TAIL_COUNT);
   }

   static boolean trimOldestToPendingLimit(List<JsonObject> history) {
      if (history == null) {
         return true;
      }
      while (history.size() > MAX_PENDING_HISTORY) {
         int removeIndex = oldestUnprotectedRawIndex(history);
         if (removeIndex < 0) {
            return false;
         }
         history.remove(removeIndex);
      }
      return true;
   }

   // Only Event.UserMessage has this exact framing. Info and Other AI events also have role=user.
   private static String playerName(JsonObject message) {
      if (message == null || !message.has("role") || !message.get("role").isJsonPrimitive()
            || !hasRole(message, "user") || !message.has("content") || !message.get("content").isJsonPrimitive()
            || message.has(SUMMARY_FAILURE_FIELD)) return null;
      String content = message.get("content").getAsString();
      if (!content.startsWith(PLAYER_MESSAGE_PREFIX)) return null;
      int start = PLAYER_MESSAGE_PREFIX.length();
      int end = content.indexOf("]: ", start);
      if (end <= start || end - start > Event.MAX_DISPATCH_ORIGIN_USERNAME_LENGTH
            || end + 3 >= content.length()) return null;
      String name = content.substring(start, end);
      return name.isBlank() || name.contains("[") || name.contains("]") ? null : name;
   }

   private int previousPlayerMessageIndex() {
      int latest = conversationHistory.size() - 1;
      String speaker = playerName(conversationHistory.get(latest));
      if (speaker != null) {
         for (int i = latest - 1; i > 0; i--) {
            if (speaker.equals(playerName(conversationHistory.get(i)))) return i;
         }
      }
      return -1;
   }

   private static Set<Integer> recentPlayerMessages(List<JsonObject> history, int before) {
      Set<Integer> retained = new HashSet<>();
      Set<String> speakers = new HashSet<>();
      for (int i = before - 1; i >= 0 && retained.size() < MAX_RETAINED_SPEAKERS; i--) {
         String speaker = playerName(history.get(i));
         if (speaker != null && speakers.add(speaker)) retained.add(i);
      }
      return retained;
   }

   static int oldestUnprotectedRawIndex(List<JsonObject> history) {
      if (history == null) {
         return -1;
      }
      // The incoming row must not replace its own previous turn before it can be wrapped.
      Set<Integer> recent = recentPlayerMessages(history, history.size() - 1);
      int oldest = -1;
      for (int i = 0; i < history.size(); i++) {
         JsonObject message = history.get(i);
         if (i == 0 && hasRole(message, "system")) {
            continue;
         }
         if (isSummaryMessage(message) || isTaggedSummaryFailure(message)) {
            continue;
         }
         if (oldest < 0) oldest = i;
         if (i < history.size() - 1 && !recent.contains(i)) return i;
      }
      // Recall never displaces protected failures or blocks admission on its own.
      return oldest;
   }

   static boolean isTaggedSummaryFailure(JsonObject message) {
      return message != null
            && message.has(SUMMARY_FAILURE_FIELD)
            && !message.get(SUMMARY_FAILURE_FIELD).isJsonNull()
            && message.get(SUMMARY_FAILURE_FIELD).getAsBoolean();
   }

   private static boolean isSummaryMessage(JsonObject message) {
      return message != null
            && message.has("content")
            && !message.get("content").isJsonNull()
            && message.get("content").getAsString().startsWith(ConversationSummaryContract.SUMMARY_PREFIX);
   }

   private static boolean hasRole(JsonObject message, String role) {
      return message != null
            && message.has("role")
            && !message.get("role").isJsonNull()
            && role.equals(message.get("role").getAsString());
   }
}
