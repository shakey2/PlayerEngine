package com.player2.playerengine.player2api.config;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.player2.playerengine.PlayerEnginePaths;
import com.player2.playerengine.chunkloading.ChunkLoadingPolicy;
import com.player2.playerengine.player2api.BudgetLimitChange;
import com.player2.playerengine.util.helpers.ConfigHelper;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Loads {@code playerengine/server_player2.json}. Thread-safe reads.
 */
public final class Player2ServerConfigHolder {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final String CONFIG_PATH = "server_player2.json";

    public static final int MEMORY_EXTRACTION_BATCH_MAX_VALUE = 100;
    public static final int MEMORY_EXTRACTION_LENGTH_THRESHOLD_MAX_VALUE = 32_768;

    private static final Gson READER_GSON = new Gson();

    private static volatile Player2ServerRuntimeConfig cached = defaultConfig();
    /** The file the settings in use were read from or written to; null while they are only the defaults. */
    private static volatile Path inUseFrom;
    /** The defaults stand in for a file that is there but could not be read: they must never be written over it. */
    private static volatile boolean standIn;

    /**
     * TEST ONLY: makes {@link #saveChecked()} and {@link #setAndSaveChecked} fail as if the disk refused the
     * write. Checked first; every test that sets it resets it in a {@code finally}.
     */
    static volatile boolean failSavesForTest = false;

    private Player2ServerConfigHolder() {
    }

    private static Player2ServerRuntimeConfig defaultConfig() {
        return new Player2ServerRuntimeConfig();
    }

    /** TEST ONLY: as at the start of the program, before the first {@link #load}. */
    static synchronized void forgetForTest() {
        cached = defaultConfig();
        inUseFrom = null;
        standIn = false;
    }

    public static Player2ServerRuntimeConfig get() {
        return cached;
    }

    public static Player2ServerRuntimeConfig copyCurrent() {
        return ConfigHelper.copyConfig(cached, Player2ServerRuntimeConfig.class);
    }

    /**
     * A fresh disk read used by administrative UIs and guarded writes. A failed read returns a
     * defensive live fallback for display only; callers must honor
     * {@link FreshLoadResult#loadFailed()} and must
     * not persist that fallback over the unreadable file.
     */
    public record FreshLoadResult(Player2ServerRuntimeConfig config, boolean loadFailed) {
    }

    public static FreshLoadResult freshLoadResult() {
        Player2ServerRuntimeConfig fresh = null;
        boolean loadFailed = false;
        Path path = PlayerEnginePaths.userFile(CONFIG_PATH);
        if (Files.notExists(path)) {
            // Moved away or deleted while its settings are in use: a change starts from those, not from the defaults.
            fresh = path.equals(inUseFrom) ? copyCurrent() : defaultConfig();
        } else {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                JsonElement root = JsonParser.parseReader(reader);
                if (root == null || !root.isJsonObject()) {
                    loadFailed = true;
                } else {
                    fresh = READER_GSON.fromJson(root, Player2ServerRuntimeConfig.class);
                    loadFailed = fresh == null;
                }
            } catch (IOException | RuntimeException ignored) {
                loadFailed = true;
            }
        }

        if (fresh == null) {
            fresh = copyCurrent();
        }
        if (fresh == null) {
            fresh = defaultConfig();
        }
        // In memory only (a fresh read never saves): an admin edit made after a failed conversion save then
        // writes the converted form, never the legacy keys again.
        LegacyProfileRoutingMigration.apply(fresh);
        validateAndFix(fresh);
        return new FreshLoadResult(fresh, loadFailed);
    }

    /**
     * The one ordered load transaction (also run by {@code /playerengine player2 reload}): bind the file,
     * migrate the retired profile settings once, normalise, publish, then save the published object.
     *
     * <p>False when the file is there but can't be read. Nothing is written then, and settings that came from this
     * file stay in use; before the first good read the defaults stand in for it. Without a file, the settings in use
     * are written again, at a first start the defaults.
     */
    public static synchronized boolean load() {
        // 1. Bind. The save right after it still writes the legacy keys (nothing is converted yet); that is
        //    harmless, and a crash here just repeats the conversion on the next start.
        Path path = PlayerEnginePaths.userFile(CONFIG_PATH);
        boolean inUse = path.equals(inUseFrom);
        ConfigHelper.ReadResult<Player2ServerRuntimeConfig> read =
                ConfigHelper.readConfig(CONFIG_PATH, Player2ServerRuntimeConfig.class);
        boolean failed = read.state() == ConfigHelper.ReadState.FAILED
                || inUse && read.state() == ConfigHelper.ReadState.EMPTY;
        if (failed && (inUse || standIn)) {
            LOGGER.warn("Player2 config: {} could not be read; the settings in use stay as they are.", path);
            return false;
        }
        Player2ServerRuntimeConfig next = read.config() != null ? read.config() : inUse ? copyCurrent() : defaultConfig();
        if (!failed) {
            ConfigHelper.saveConfig(CONFIG_PATH, next);
        }
        // 2. Migrate once. This is the only call in the load path; validateAndFix does not call it.
        LegacyProfileRoutingMigration.MigrationOutcome outcome = LegacyProfileRoutingMigration.apply(next);
        // 3. Normalise.
        validateAndFix(next);
        // 4. Publish the intended object.
        cached = next;
        inUseFrom = failed ? null : path;
        standIn = failed;
        // 5. Persist exactly the published object, so the legacy keys leave the file.
        if (outcome.changed()) {
            boolean saved = saveChecked();
            if (outcome.switchConverted()) {
                LOGGER.warn("Player2 config: budget profile switching was removed; budgetFallbackBehavior SWITCH_PROFILE is now stop-at-limit. Soft limits pause AI requests until the window resets.");
            }
            if (!saved) {
                LOGGER.warn("Player2 config: legacy profile routing converted in memory but not saved; it will be converted again on the next start.");
            }
        }
        LOGGER.info("Player2 server config: payerMode={} dedicated={} ownerOfflineContinue={} callByNameChat={} maxSpawnedCompanions={} maxStoredCharacterIds={}",
                cached.getPayerMode(), cached.isDedicatedClientProxy(), cached.isOwnerOfflineServerContinuation(),
                cached.isCallByNameChat(), cached.getMaxSpawnedCompanionsPerPlayer(), cached.getMaxStoredCharacterIdsPerPlayer());
        LOGGER.info("Player2 chat completion cap: maxOutputTokens={}",
                cached.getChatCompletionMaxOutputTokensClamped());
        LOGGER.info("Player2 RAG config: ragLiveEnabled={} localizedCommandAliasesEnabled={} ragTopK={} automaticFallback=full_catalogue ragMinGoalChars={}",
                cached.isRagLiveEnabled(), cached.isLocalizedCommandAliasesEnabled(),
                cached.getRagTopKClamped(),
                cached.getRagMinGoalCharsClamped());
        LOGGER.info("Player2 TTS pacing config: botTtsPlaybackAckEnabled={} bodylangMarkerPauseMs={} bodylangGaplessPrefetch={}",
                cached.isBotTtsPlaybackAckEnabled(), cached.getBodylangMarkerPauseMs(), cached.isBodylangGaplessPrefetch());
        LOGGER.info("Player2 bot lifecycle config: serverOverridesPlayerConfig={} serverAutoRespawn={} serverBotPermadeath={}",
                cached.isServerOverridesPlayerConfig(), cached.isServerAutoRespawn(),
                cached.getServerBotPermadeath() == null ? "unset" : cached.getServerBotPermadeath());
        LOGGER.info("Player2 ModIntelligence config: enabled={} enrichmentEnabled={} maxEnrichmentCallsPerLaunch={} maxEnrichmentFailuresPerLaunch={}",
                cached.isModIntelligenceEnabled(), cached.isModIntelligenceEnrichmentEnabled(),
                cached.getModIntelligenceMaxEnrichmentCallsPerLaunch() <= 0
                        ? "unlimited" : cached.getModIntelligenceMaxEnrichmentCallsPerLaunch(),
                cached.getModIntelligenceMaxEnrichmentFailuresPerLaunch());
        return !failed;
    }

    /**
     * True when the settings in use may not be the base of a save, because the defaults only stand in for the file.
     * Reads the file again, so that the next change finds its settings once it can be read.
     */
    private static boolean refuseStandIn() {
        if (!standIn) {
            return false;
        }
        LOGGER.warn("Player2 config: not saved, because the file could not be read when it was loaded; reading it again.");
        load();
        return true;
    }

    public static void save() {
        saveChecked();
    }

    public static synchronized boolean saveChecked() {
        if (failSavesForTest) {
            return false;
        }
        if (refuseStandIn()) {
            return false;
        }
        Player2ServerRuntimeConfig current = cached;
        if (!hasValidCallLimitPair(current) || freshLoadResult().loadFailed()) {
            return false;
        }
        validateAndFix(current);
        // Re-publish after mutation so readers that acquire the volatile reference observe all field writes.
        cached = current;
        boolean saved = ConfigHelper.saveConfigChecked(CONFIG_PATH, current);
        if (saved) {
            inUseFrom = PlayerEnginePaths.userFile(CONFIG_PATH);
        }
        return saved;
    }

    public static synchronized void setAndSave(Player2ServerRuntimeConfig cfg) {
        setAndSaveChecked(cfg);
    }

    public static synchronized boolean setAndSaveChecked(Player2ServerRuntimeConfig cfg) {
        if (failSavesForTest) {
            return false;
        }
        if (refuseStandIn() || cfg == null || !hasValidCallLimitPair(cfg) || freshLoadResult().loadFailed()) {
            return false;
        }
        // The notice flag is holder-owned: an admin copy can neither resurrect a delivered notice nor clear a
        // pending one.
        cfg.setProfileSwitchRetiredNoticePending(cached.isProfileSwitchRetiredNoticePending());
        validateAndFix(cfg);
        if (!ConfigHelper.saveConfigChecked(CONFIG_PATH, cfg)) {
            return false;
        }
        cached = cfg;
        inUseFrom = PlayerEnginePaths.userFile(CONFIG_PATH);
        return true;
    }

    /**
     * Clears the pending retired-profile-switch notice and persists that. Returns the save result; on a failed
     * save the flag stays cleared in memory (no repeat this session) and the file may still say pending, which
     * costs at most one repeat on a later start.
     */
    public static synchronized boolean markProfileSwitchNoticeDelivered() {
        cached.setProfileSwitchRetiredNoticePending(false);
        boolean saved = saveChecked();
        if (!saved) {
            LOGGER.warn("Player2 config: could not save that the profile-switch notice was delivered; the operator may see it once more after a restart.");
        }
        return saved;
    }

    public static void validateAndFix(Player2ServerRuntimeConfig c) {
        if (c == null) {
            return;
        }
        // Missing or blank -> factory preset; any other value is kept as written (R5: resolution falls back).
        c.setDefaultSuggestionPreset(c.getDefaultSuggestionPreset());
        // Gson may assign null directly, bypassing the null-normalising enum setters.
        c.setPayerMode(c.getPayerMode());
        c.setBotKeepInventoryOverride(c.getBotKeepInventoryOverride());
        if (c.isDedicatedClientProxy() && c.isOwnerOfflineServerContinuation()) {
            LOGGER.warn("Player2 config: dedicatedClientProxy and ownerOfflineServerContinuation are mutually exclusive; disabling ownerOfflineServerContinuation.");
            c.setOwnerOfflineServerContinuation(false);
        }
        if (c.getPayerMode() == Player2PayerMode.PROMPTER_PAYS && c.isOwnerOfflineServerContinuation()) {
            LOGGER.warn("Player2 config: ownerOfflineServerContinuation only applies to OWNER_PAYS_ALL; disabling.");
            c.setOwnerOfflineServerContinuation(false);
        }
        int chunkRange = c.getServerChunkLoadingMaxRange();
        if (chunkRange != ChunkLoadingPolicy.clampRange(chunkRange)) {
            LOGGER.warn("Player2 config: serverChunkLoadingMaxRange out of range {}-{} (got {}); using clamped value {}.",
                    ChunkLoadingPolicy.MIN_RANGE, ChunkLoadingPolicy.MAX_RANGE, chunkRange,
                    ChunkLoadingPolicy.clampRange(chunkRange));
            c.setServerChunkLoadingMaxRange(ChunkLoadingPolicy.clampRange(chunkRange));
        }
        int maxSpawn = c.getMaxSpawnedCompanionsPerPlayer();
        if (maxSpawn < 1 || maxSpawn > 20) {
            LOGGER.warn("Player2 config: maxSpawnedCompanionsPerPlayer out of range 1–20 (got {}); using 3.", maxSpawn);
            c.setMaxSpawnedCompanionsPerPlayer(3);
        }
        int maxStored = c.getMaxStoredCharacterIdsPerPlayer();
        if (maxStored < 0 || maxStored > 100) {
            LOGGER.warn("Player2 config: maxStoredCharacterIdsPerPlayer out of range 0–100 (got {}); using 20.", maxStored);
            c.setMaxStoredCharacterIdsPerPlayer(20);
        }
        int chatOutputCap = c.getChatCompletionMaxOutputTokens();
        if (chatOutputCap < 1 || chatOutputCap > 100000) {
            LOGGER.warn("Player2 config: chatCompletionMaxOutputTokens out of range 1-100000 (got {}); using clamped value {}.",
                    chatOutputCap, c.getChatCompletionMaxOutputTokensClamped());
            c.setChatCompletionMaxOutputTokens(c.getChatCompletionMaxOutputTokensClamped());
        }

        // Phase A4: budget field validation
        int window = c.getBudgetWindowMinutes();
        if (window < 1 || window > 1440) {
            LOGGER.warn("Player2 config: budgetWindowMinutes out of range 1–1440 (got {}); using 60.", window);
            c.setBudgetWindowMinutes(60);
        }
        int joulesRefresh = c.getJoulesRefreshIntervalSeconds();
        if (joulesRefresh < 60 || joulesRefresh > 86400) {
            LOGGER.warn("Player2 config: joulesRefreshIntervalSeconds out of range 60–86400 (got {}); using 300.", joulesRefresh);
            c.setJoulesRefreshIntervalSeconds(300);
        }
        int soft = c.getSoftBudgetCallsPerWindow();
        int hard = c.getHardBudgetCallsPerWindow();
        if (soft > 0 && hard > 0 && soft >= hard) {
            c.setSoftBudgetCallsPerWindow(0);
            LOGGER.warn("Player2 config: softBudgetCallsPerWindow ({}) >= hardBudgetCallsPerWindow ({}) — soft should be lower than hard.", soft, hard);
        }

        // Joules limits are kept as saved, in either order: switching one off here would lift a limit somebody set.
        // BudgetLimitChange refuses new pairs in the wrong order.

        int ragTopK = c.getRagTopK();
        if (ragTopK < 1 || ragTopK > 50) {
            LOGGER.warn("Player2 config: ragTopK out of range 1–50 (got {}); using clamped value {}.", ragTopK, c.getRagTopKClamped());
            c.setRagTopK(c.getRagTopKClamped());
        }
        int ragMin = c.getRagMinGoalChars();
        if (ragMin < 1 || ragMin > 16) {
            LOGGER.warn("Player2 config: ragMinGoalChars out of range 1–16 (got {}); using clamped value {}.", ragMin, c.getRagMinGoalCharsClamped());
            c.setRagMinGoalChars(c.getRagMinGoalCharsClamped());
        }

        // Phase B5: persist the same effective values that runtime consumers previously clamped on read.
        c.setDeepCheckMaxAttemptsPerTurn(c.getDeepCheckMaxAttemptsPerTurnClamped());
        c.setDeepCheckCallsPerWindow(c.getDeepCheckCallsPerWindowClamped());
        c.setDeepCheckWindowMinutes(c.getDeepCheckWindowMinutesClamped());
        c.setPeerTalkRestraintGateThreshold(c.getPeerTalkRestraintGateThresholdClamped());
        c.setPeerTalkRestraintCooldownSeconds(c.getPeerTalkRestraintCooldownSecondsClamped());
        c.setDeepCheckWeakBelowScore(normalizeUnitInterval(c.getDeepCheckWeakBelowScore(), 0.015));
        c.setDeepCheckWeakGapRatio(normalizeUnitInterval(c.getDeepCheckWeakGapRatio(), 0.15));
        c.setDeepCheckWeakTokenCoverage(normalizeUnitInterval(c.getDeepCheckWeakTokenCoverage(), 0.35));

        // Phase D: keep manual edits and GUI edits on one bounded, persisted contract.
        c.setMemoryWindowMinutes(c.getMemoryWindowMinutesClamped());
        int batchMin = clamp(c.getMemoryExtractionBatchMin(), 1, MEMORY_EXTRACTION_BATCH_MAX_VALUE);
        int batchMax = clamp(c.getMemoryExtractionBatchMax(), 1, MEMORY_EXTRACTION_BATCH_MAX_VALUE);
        if (batchMax < batchMin) {
            batchMax = batchMin;
        }
        c.setMemoryExtractionBatchMin(batchMin);
        c.setMemoryExtractionBatchMax(batchMax);
        c.setMemoryExtractionLengthThreshold(clamp(c.getMemoryExtractionLengthThreshold(),
                1, MEMORY_EXTRACTION_LENGTH_THRESHOLD_MAX_VALUE));
        c.setMemoryMaxHops(c.getMemoryMaxHopsClamped());
        c.setMemoryMaxEgoNodes(c.getMemoryMaxEgoNodesClamped());
        c.setMemoryBlockCharCap(c.getMemoryBlockCharCapClamped());
        c.setMemoryMinConfidence(normalizeUnitInterval(c.getMemoryMinConfidence(), 0.20));
        double decayBase = c.getMemoryDecayBase();
        c.setMemoryDecayBase(Double.isFinite(decayBase) && decayBase > 0.0 && decayBase <= 1.0
                ? decayBase : 0.995);
        c.setMemoryRetrievalTopK(c.getMemoryRetrievalTopKClamped());
        c.setReflectionImportanceThreshold(c.getReflectionImportanceThresholdClamped());
        c.setRelationshipSummaryCharCap(c.getRelationshipSummaryCharCapClamped());

        int inspectCap = c.getModIntelligenceMaxInspectEntriesPerLaunch();
        if (inspectCap < 0 || inspectCap > 50000) {
            LOGGER.warn("Player2 config: modIntelligenceMaxInspectEntriesPerLaunch out of range 0–50000 (got {}); using 5000.", inspectCap);
            c.setModIntelligenceMaxInspectEntriesPerLaunch(5000);
        }
        int enrichCalls = c.getModIntelligenceMaxEnrichmentCallsPerLaunch();
        if (enrichCalls < 0) {
            LOGGER.warn("Player2 config: modIntelligenceMaxEnrichmentCallsPerLaunch is negative (got {}); using 50. Use 0 for unlimited.", enrichCalls);
            c.setModIntelligenceMaxEnrichmentCallsPerLaunch(50);
        }
        int enrichFails = c.getModIntelligenceMaxEnrichmentFailuresPerLaunch();
        if (enrichFails < 1 || enrichFails > 500) {
            LOGGER.warn("Player2 config: modIntelligenceMaxEnrichmentFailuresPerLaunch out of range 1–500 (got {}); using 20.", enrichFails);
            c.setModIntelligenceMaxEnrichmentFailuresPerLaunch(20);
        }
        int capTopK = c.getModIntelligenceQueryTopK();
        if (capTopK < 1 || capTopK > 50) {
            c.setModIntelligenceQueryTopK(c.getModIntelligenceQueryTopKClamped());
        }
        double minConf = c.getModIntelligenceMinQueryConfidence();
        if (!Double.isFinite(minConf) || minConf < 0.0 || minConf > 1.0) {
            LOGGER.warn("Player2 config: modIntelligenceMinQueryConfidence out of range 0–1 (got {}); using 0.5.", minConf);
            c.setModIntelligenceMinQueryConfidence(0.5);
        }
        int obsCap = c.getModIntelligenceMaxObservedSamplesPerSubject();
        if (obsCap < 0 || obsCap > 50) {
            LOGGER.warn("Player2 config: modIntelligenceMaxObservedSamplesPerSubject out of range 0–50 (got {}); using 5.", obsCap);
            c.setModIntelligenceMaxObservedSamplesPerSubject(5);
        }

        int markerPause = c.getBodylangMarkerPauseMs();
        if (markerPause < 0 || markerPause > 2000) {
            LOGGER.warn("Player2 config: bodylangMarkerPauseMs out of range 0–2000 (got {}); clamping.", markerPause);
            c.setBodylangMarkerPauseMs(markerPause); // setter clamps to [0, 2000]
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double normalizeUnitInterval(double value, double nonFiniteFallback) {
        if (!Double.isFinite(value)) {
            return nonFiniteFallback;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    /** False for a call pair that {@link #validateAndFix} would change, so no save switches a limit off. */
    private static boolean hasValidCallLimitPair(BudgetThresholds thresholds) {
        return thresholds != null && BudgetLimitChange.callsInOrder(
                thresholds.getSoftBudgetCallsPerWindow(), thresholds.getHardBudgetCallsPerWindow());
    }

    /** When true, companion controller tick may send /v1/health from the server for owner-paid mode. */
    public static boolean shouldSendServerControllerHeartbeat(Player2ServerRuntimeConfig c,
            boolean ownerTokenPresent, boolean ownerClientOnline) {
        if (c.getPayerMode() != Player2PayerMode.OWNER_PAYS_ALL) {
            return false;
        }
        if (c.isDedicatedClientProxy()) {
            return false;
        }
        if (ownerClientOnline) {
            return true;
        }
        return c.isOwnerOfflineServerContinuation() && ownerTokenPresent;
    }

    /** True when each player's client should periodically send /v1/health for usage attribution. */
    public static boolean shouldClientSendPlayerHeartbeat(Player2ServerRuntimeConfig c) {
        return c.isDedicatedClientProxy() || c.getPayerMode() == Player2PayerMode.PROMPTER_PAYS;
    }

    public static boolean serverHasPlayer2ConnectivityGuess(MinecraftServer server) {
        return com.player2.playerengine.player2api.utils.LocalAPIDiscovery.getLocalApiUrl() != null
                || true;
    }
}
