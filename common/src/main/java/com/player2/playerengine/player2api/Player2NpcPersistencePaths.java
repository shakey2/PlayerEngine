package com.player2.playerengine.player2api;

import com.player2.playerengine.state.CompanionCharacterId;
import com.player2.playerengine.agentic.elliegps.EllieGPSStorageLocation;
import com.player2.playerengine.agentic.elliegps.EllieGPSStorageScope;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Paths under {@code player2npc/persistentdata/} used by PlayerEngine for cross-mod features.
 * Kept in sync with Player2NPC {@code OwnerCharacterStoragePaths} layout (no compile dependency on NPC).
 */
public final class Player2NpcPersistencePaths {
    public static final String BOT_BLACKLIST_FILE_NAME = "botblacklist.json";
    public static final String USER_BLACKLIST_FILE_NAME = "userblacklist.json";
    public static final String BOT_WHITELIST_FILE_NAME = "botwhitelist.json";
    public static final String USER_WHITELIST_FILE_NAME = "userwhitelist.json";
    public static final String USER_SETTINGS_FILE_NAME = "user-settings.json";
    public static final String PLAYER_BUDGET_FILE_NAME = "player-budget.json";
    public static final String SERVER_USERNAME_UUID_CACHE_FILE_NAME = "server_username_uuid_cache.json";
    /** Filename for per-owner (and global) tool keyword/example overlay files. */
    public static final String TOOL_OVERRIDES_FILE_NAME = "tool_overrides.json";
    /** Per-owner learned overlay (B5); separate from manual {@link #TOOL_OVERRIDES_FILE_NAME}. */
    public static final String TOOL_LEARNED_OVERRIDES_FILE_NAME = "tool_learned_overrides.json";
    /** Versioned per-owner learned alias store used by the locale-aware retrieval lane. */
    public static final String TOOL_LEARNED_OVERRIDES_V2_FILE_NAME = "tool_learned_overrides_v2.json";
    public static final String LEARN_AUDIT_FILE_NAME = "learn_audit.jsonl";

    private Player2NpcPersistencePaths() {
    }

    public static Path persistentDataRoot(Path worldRoot) {
        return worldRoot.resolve("player2npc").resolve("persistentdata");
    }

    public static Path ownersRoot(Path worldRoot) {
        return persistentDataRoot(worldRoot).resolve("owners");
    }

    /** Canonical validated directory for one owner-plus-character identity. */
    public static Path characterDirectory(Path worldRoot, UUID ownerUuid, CompanionCharacterId characterId) {
        try {
            Path trustedRoot = Objects.requireNonNull(worldRoot, "worldRoot")
                    .toAbsolutePath().normalize();
            Path ownerDirectory = ownersRoot(trustedRoot)
                    .resolve(Objects.requireNonNull(ownerUuid, "ownerUuid").toString());
            return CompanionCharacterId.resolveContainedChild(
                    trustedRoot, ownerDirectory, characterId);
        } catch (IOException unsafePath) {
            throw new IllegalArgumentException("unsafe companion character path", unsafePath);
        }
    }

    public static Path characterDirectory(MinecraftServer server, UUID ownerUuid,
                                          CompanionCharacterId characterId) {
        return characterDirectory(server.getWorldPath(LevelResource.ROOT), ownerUuid, characterId);
    }

    /** Durable desired-policy file; never shares authority with inventory.dat or entity NBT. */
    public static Path behaviorFile(Path worldRoot, UUID ownerUuid, CompanionCharacterId characterId) {
        return characterDirectory(worldRoot, ownerUuid, characterId).resolve("behavior.json");
    }

    public static Path behaviorFile(MinecraftServer server, UUID ownerUuid,
                                    CompanionCharacterId characterId) {
        return behaviorFile(server.getWorldPath(LevelResource.ROOT), ownerUuid, characterId);
    }

    public static Path botBlacklistFile(Path worldRoot, UUID ownerUuid) {
        return ownersRoot(worldRoot).resolve(ownerUuid.toString()).resolve(BOT_BLACKLIST_FILE_NAME);
    }

    public static Path userBlacklistFile(Path worldRoot, UUID ownerUuid) {
        return ownersRoot(worldRoot).resolve(ownerUuid.toString()).resolve(USER_BLACKLIST_FILE_NAME);
    }

    public static Path botWhitelistFile(Path worldRoot, UUID ownerUuid) {
        return ownersRoot(worldRoot).resolve(ownerUuid.toString()).resolve(BOT_WHITELIST_FILE_NAME);
    }

    public static Path userWhitelistFile(Path worldRoot, UUID ownerUuid) {
        return ownersRoot(worldRoot).resolve(ownerUuid.toString()).resolve(USER_WHITELIST_FILE_NAME);
    }

    public static Path userSettingsFile(Path worldRoot, UUID ownerUuid) {
        return ownersRoot(worldRoot).resolve(ownerUuid.toString()).resolve(USER_SETTINGS_FILE_NAME);
    }

    public static Path ownerDirectory(Path worldRoot, UUID ownerUuid) {
        return ownersRoot(worldRoot).resolve(ownerUuid.toString());
    }

    public static Path ownerDirectory(MinecraftServer server, UUID ownerUuid) {
        return ownerDirectory(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path playerBudgetFile(Path worldRoot, UUID ownerUuid) {
        return ownersRoot(worldRoot).resolve(ownerUuid.toString()).resolve(PLAYER_BUDGET_FILE_NAME);
    }

    public static Path serverUsernameUuidCacheFile(Path worldRoot) {
        return persistentDataRoot(worldRoot).resolve(SERVER_USERNAME_UUID_CACHE_FILE_NAME);
    }

    public static Path toolOverridesFile(Path worldRoot, UUID ownerUuid) {
        return ownersRoot(worldRoot).resolve(ownerUuid.toString()).resolve(TOOL_OVERRIDES_FILE_NAME);
    }

    public static Path botBlacklistFile(MinecraftServer server, UUID ownerUuid) {
        return botBlacklistFile(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path userBlacklistFile(MinecraftServer server, UUID ownerUuid) {
        return userBlacklistFile(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path botWhitelistFile(MinecraftServer server, UUID ownerUuid) {
        return botWhitelistFile(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path userWhitelistFile(MinecraftServer server, UUID ownerUuid) {
        return userWhitelistFile(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path userSettingsFile(MinecraftServer server, UUID ownerUuid) {
        return userSettingsFile(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path playerBudgetFile(MinecraftServer server, UUID ownerUuid) {
        return playerBudgetFile(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path serverUsernameUuidCacheFile(MinecraftServer server) {
        return serverUsernameUuidCacheFile(server.getWorldPath(LevelResource.ROOT));
    }

    public static Path toolOverridesFile(MinecraftServer server, UUID ownerUuid) {
        return toolOverridesFile(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path toolLearnedOverridesFile(Path worldRoot, UUID ownerUuid) {
        return ownersRoot(worldRoot).resolve(ownerUuid.toString()).resolve(TOOL_LEARNED_OVERRIDES_FILE_NAME);
    }

    public static Path toolLearnedOverridesFile(MinecraftServer server, UUID ownerUuid) {
        return toolLearnedOverridesFile(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path toolLearnedOverridesV2File(Path worldRoot, UUID ownerUuid) {
        return ownerDirectory(worldRoot, ownerUuid).resolve(TOOL_LEARNED_OVERRIDES_V2_FILE_NAME);
    }

    public static Path toolLearnedOverridesV2File(MinecraftServer server, UUID ownerUuid) {
        return toolLearnedOverridesV2File(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    public static Path learnAuditFile(Path worldRoot) {
        return persistentDataRoot(worldRoot).resolve(LEARN_AUDIT_FILE_NAME);
    }

    public static Path learnAuditFile(MinecraftServer server) {
        return learnAuditFile(server.getWorldPath(LevelResource.ROOT));
    }

    // -------------------------------------------------------------------------
    // EllieGPS paths (Part C5)
    // -------------------------------------------------------------------------

    /** Directory name for EllieGPS per-world data. */
    public static final String ELLIEGPS_DIR_NAME = "elliegps";
    public static final String ELLIEGPS_WAYPOINTS_FILE_NAME = "waypoints.json";
    public static final String ELLIEGPS_INDEX_DIR_NAME = "index";
    public static final String ELLIEGPS_MIGRATION_ID = "elliegps-owner-character-v1";
    public static final String ELLIEGPS_MIGRATION_RECEIPT_FILE_NAME =
            ELLIEGPS_MIGRATION_ID + ".json";
    public static final String ELLIEGPS_MIGRATION_WORKSPACE_DIR_NAME =
            ELLIEGPS_MIGRATION_ID + ".in-progress";

    /**
     * Root EllieGPS directory: {@code <worldRoot>/player2npc/persistentdata/elliegps/}.
     *
     * <p>Contains {@code waypoints.json} (source of truth) and the {@code index/} subdirectory
     * ({@code waypoints.bin} + {@code version.txt}).
     */
    public static Path ellieGpsRoot(Path worldRoot) {
        return persistentDataRoot(worldRoot).resolve(ELLIEGPS_DIR_NAME);
    }

    public static Path ellieGpsRoot(MinecraftServer server) {
        return ellieGpsRoot(server.getWorldPath(LevelResource.ROOT));
    }

    /**
     * Authoritative waypoints file: {@code <worldRoot>/player2npc/persistentdata/elliegps/waypoints.json}.
     * Written via atomic tmp-rename on every mutation; always the recovery source.
     */
    public static Path ellieGpsWaypointsFile(Path worldRoot) {
        return ellieGpsRoot(worldRoot).resolve(ELLIEGPS_WAYPOINTS_FILE_NAME);
    }

    public static Path ellieGpsWaypointsFile(MinecraftServer server) {
        return ellieGpsWaypointsFile(server.getWorldPath(LevelResource.ROOT));
    }

    /**
     * EllieGPS index directory: {@code <worldRoot>/player2npc/persistentdata/elliegps/index/}.
     *
     * <p>Contains {@code waypoints.bin} (serialized {@code LexicalIndex.State} +
     * {@code MinHashIndex.State}) and {@code version.txt} (the version token). This directory
     * is a derived cache; it is always rebuildable from {@link #ellieGpsWaypointsFile}.
     */
    public static Path ellieGpsIndexDir(Path worldRoot) {
        return ellieGpsRoot(worldRoot).resolve(ELLIEGPS_INDEX_DIR_NAME);
    }

    public static Path ellieGpsIndexDir(MinecraftServer server) {
        return ellieGpsIndexDir(server.getWorldPath(LevelResource.ROOT));
    }

    /**
     * Resolves the complete typed EllieGPS location.  Global paths deliberately use the unchanged
     * legacy helpers; scoped paths are rooted under the validated owner/character directory.
     */
    public static EllieGPSStorageLocation ellieGpsStorageLocation(
            Path worldRoot,
            EllieGPSStorageScope scope) {
        Objects.requireNonNull(worldRoot, "worldRoot");
        Objects.requireNonNull(scope, "scope");
        Path root = scope.isGlobal()
                ? ellieGpsRoot(worldRoot)
                : characterDirectory(
                        worldRoot,
                        scope.ownerUuid(),
                        scope.characterId()).resolve(ELLIEGPS_DIR_NAME);
        return new EllieGPSStorageLocation(
                scope,
                worldRoot,
                root.resolve(ELLIEGPS_WAYPOINTS_FILE_NAME),
                root.resolve(ELLIEGPS_INDEX_DIR_NAME));
    }

    public static EllieGPSStorageLocation ellieGpsStorageLocation(
            MinecraftServer server,
            EllieGPSStorageScope scope) {
        return ellieGpsStorageLocation(server.getWorldPath(LevelResource.ROOT), scope);
    }

    /** Explicit scoped-root helper for migration/path-policy callers. */
    public static Path ellieGpsScopedRoot(
            Path worldRoot,
            UUID ownerUuid,
            CompanionCharacterId characterId) {
        return characterDirectory(worldRoot, ownerUuid, characterId).resolve(ELLIEGPS_DIR_NAME);
    }

    public static Path ellieGpsScopedWaypointsFile(
            Path worldRoot,
            UUID ownerUuid,
            CompanionCharacterId characterId) {
        return ellieGpsScopedRoot(worldRoot, ownerUuid, characterId)
                .resolve(ELLIEGPS_WAYPOINTS_FILE_NAME);
    }

    public static Path ellieGpsScopedIndexDir(
            Path worldRoot,
            UUID ownerUuid,
            CompanionCharacterId characterId) {
        return ellieGpsScopedRoot(worldRoot, ownerUuid, characterId)
                .resolve(ELLIEGPS_INDEX_DIR_NAME);
    }

    /** World-local completion receipt; migration code owns its contents and atomic writes. */
    public static Path ellieGpsMigrationReceiptFile(Path worldRoot) {
        return persistentDataRoot(worldRoot)
                .resolve("migrations")
                .resolve(ELLIEGPS_MIGRATION_RECEIPT_FILE_NAME);
    }

    public static Path ellieGpsMigrationReceiptFile(MinecraftServer server) {
        return ellieGpsMigrationReceiptFile(server.getWorldPath(LevelResource.ROOT));
    }

    /** World-local crash/retry workspace; migration code owns its contents. */
    public static Path ellieGpsMigrationWorkspaceDir(Path worldRoot) {
        return persistentDataRoot(worldRoot)
                .resolve("migrations")
                .resolve(ELLIEGPS_MIGRATION_WORKSPACE_DIR_NAME);
    }

    public static Path ellieGpsMigrationWorkspaceDir(MinecraftServer server) {
        return ellieGpsMigrationWorkspaceDir(server.getWorldPath(LevelResource.ROOT));
    }

    /** Naming aliases retained for migration callers that refer to these as paths/roots. */
    public static Path ellieGpsMigrationReceiptPath(Path worldRoot) {
        return ellieGpsMigrationReceiptFile(worldRoot);
    }

    public static Path ellieGpsMigrationInProgressDir(Path worldRoot) {
        return ellieGpsMigrationWorkspaceDir(worldRoot);
    }

    public static Path ellieGpsMigrationReceipt(Path worldRoot) {
        return ellieGpsMigrationReceiptFile(worldRoot);
    }

    // -------------------------------------------------------------------------
    // GraphRAG memory paths (Phase D, W2) — per companion, PRIVATE
    // -------------------------------------------------------------------------

    /** Per-companion memory subdirectory name. */
    public static final String MEMORY_DIR_NAME = "memory";

    /** Authoritative memory graph filename within a companion's memory directory. */
    public static final String MEMORY_GRAPH_FILE_NAME = "graph.json";

    /**
     * Owner-resolved per-companion memory directory:
     * {@code <worldRoot>/player2npc/persistentdata/owners/<ownerUuid>/<companionId>/memory/}.
     *
     * <p>Mirrors the conversation-history canonical layout. The memory graph is strictly private
     * to one {@code (ownerUuid, companionId)} pair.
     */
    public static Path memoryDir(Path worldRoot, UUID ownerUuid, String companionId) {
        return characterDirectory(worldRoot, ownerUuid, CompanionCharacterId.of(companionId))
                .resolve(MEMORY_DIR_NAME);
    }

    public static Path memoryDir(MinecraftServer server, UUID ownerUuid, String companionId) {
        return memoryDir(server.getWorldPath(LevelResource.ROOT), ownerUuid, companionId);
    }

    /**
     * Owner-UUID-unresolvable fallback memory directory:
     * {@code <worldRoot>/player2npc/persistentdata/<entityUuid>/<companionId>/memory/}.
     *
     * <p>Mirrors the conversation-history entity-scoped fallback (see {@code AIPersistantData}):
     * used when the owner UUID cannot be resolved this session.
     */
    public static Path memoryDirEntityFallback(Path worldRoot, UUID entityUuid, String companionId) {
        return persistentDataRoot(worldRoot)
                .resolve(entityUuid.toString())
                .resolve(companionId)
                .resolve(MEMORY_DIR_NAME);
    }

    public static Path memoryDirEntityFallback(MinecraftServer server, UUID entityUuid, String companionId) {
        return memoryDirEntityFallback(server.getWorldPath(LevelResource.ROOT), entityUuid, companionId);
    }

    /**
     * Authoritative memory graph file (owner-resolved):
     * {@code owners/<ownerUuid>/<companionId>/memory/graph.json}.
     */
    public static Path memoryGraphFile(Path worldRoot, UUID ownerUuid, String companionId) {
        return memoryDir(worldRoot, ownerUuid, companionId).resolve(MEMORY_GRAPH_FILE_NAME);
    }

    /** Authoritative memory graph file (owner-unresolvable fallback). */
    public static Path memoryGraphFileEntityFallback(Path worldRoot, UUID entityUuid, String companionId) {
        return memoryDirEntityFallback(worldRoot, entityUuid, companionId).resolve(MEMORY_GRAPH_FILE_NAME);
    }

    // -------------------------------------------------------------------------
    // Companion mood paths (Lightweight Companion Mood System — WS1) — per companion
    // -------------------------------------------------------------------------

    /** Filename for a companion's persisted current {@code CompanionMood}. */
    public static final String MOOD_FILE_NAME = "mood.json";
    /** Filename for a companion's player-authored additional prompt. */
    public static final String ADDITIONAL_PROMPT_FILE_NAME = "additional_prompt.txt";

    /**
     * Owner-resolved per-companion mood file:
     * {@code <worldRoot>/player2npc/persistentdata/owners/<ownerUuid>/<characterId>/mood.json}.
     *
     * <p>Parallel to {@code conversation.jsonl} (same {@code owners/<ownerUuid>/<characterId>/}
     * directory). Holds the single current {@code CompanionMood} record; missing/corrupt → neutral.
     */
    public static Path moodFile(Path worldRoot, UUID ownerUuid, String characterId) {
        return characterDirectory(worldRoot, ownerUuid, CompanionCharacterId.of(characterId))
                .resolve(MOOD_FILE_NAME);
    }

    public static Path moodFile(MinecraftServer server, UUID ownerUuid, String characterId) {
        return moodFile(server.getWorldPath(LevelResource.ROOT), ownerUuid, characterId);
    }

    /**
     * Owner-resolved per-companion additional prompt file:
     * {@code <worldRoot>/player2npc/persistentdata/owners/<ownerUuid>/<characterId>/additional_prompt.txt}.
     */
    public static Path additionalPromptFile(Path worldRoot, UUID ownerUuid, String characterId) {
        return characterDirectory(worldRoot, ownerUuid, CompanionCharacterId.of(characterId))
                .resolve(ADDITIONAL_PROMPT_FILE_NAME);
    }

    public static Path additionalPromptFile(MinecraftServer server, UUID ownerUuid, String characterId) {
        return additionalPromptFile(server.getWorldPath(LevelResource.ROOT), ownerUuid, characterId);
    }

    // -------------------------------------------------------------------------
    // Chunk-loading paths
    // -------------------------------------------------------------------------

    /** Filename for a companion's own chunk-loading switch and range. */
    public static final String CHUNK_LOADING_FILE_NAME = "chunk_loading.json";
    /** Filename of the per-world marker of the one-time chunk-loading notice. */
    public static final String CHUNK_LOADING_NOTICE_FILE_NAME = "chunk_loading_notice.json";

    /** {@code .../persistentdata/owners/<ownerUuid>/<characterId>/chunk_loading.json}. */
    public static Path chunkLoadingFile(Path worldRoot, UUID ownerUuid, String characterId) {
        return characterDirectory(worldRoot, ownerUuid, CompanionCharacterId.of(characterId))
                .resolve(CHUNK_LOADING_FILE_NAME);
    }

    public static Path chunkLoadingFile(MinecraftServer server, UUID ownerUuid, String characterId) {
        return chunkLoadingFile(server.getWorldPath(LevelResource.ROOT), ownerUuid, characterId);
    }

    /** {@code .../persistentdata/chunk_loading_notice.json}. */
    public static Path chunkLoadingNoticeFile(Path worldRoot) {
        return persistentDataRoot(worldRoot).resolve(CHUNK_LOADING_NOTICE_FILE_NAME);
    }

    public static Path chunkLoadingNoticeFile(MinecraftServer server) {
        return chunkLoadingNoticeFile(server.getWorldPath(LevelResource.ROOT));
    }

    // -------------------------------------------------------------------------
    // Autonomous-mode paths
    // -------------------------------------------------------------------------

    /** Filename for a companion's own autonomy switch and order. */
    public static final String AUTONOMY_FILE_NAME = "autonomy.json";
    /** Filename of the per-world starting value of autonomous mode. */
    public static final String AUTONOMY_START_FILE_NAME = "autonomy_start.json";

    /** {@code .../persistentdata/owners/<ownerUuid>/<characterId>/autonomy.json}. */
    public static Path autonomyFile(Path worldRoot, UUID ownerUuid, String characterId) {
        return characterDirectory(worldRoot, ownerUuid, CompanionCharacterId.of(characterId))
                .resolve(AUTONOMY_FILE_NAME);
    }

    public static Path autonomyFile(MinecraftServer server, UUID ownerUuid, String characterId) {
        return autonomyFile(server.getWorldPath(LevelResource.ROOT), ownerUuid, characterId);
    }

    /** {@code .../persistentdata/autonomy_start.json}. */
    public static Path autonomyStartFile(Path worldRoot) {
        return persistentDataRoot(worldRoot).resolve(AUTONOMY_START_FILE_NAME);
    }

    public static Path autonomyStartFile(MinecraftServer server) {
        return autonomyStartFile(server.getWorldPath(LevelResource.ROOT));
    }

    // -------------------------------------------------------------------------
    // Deferred-job store paths (WS7)
    // -------------------------------------------------------------------------

    /** Directory name for deferred-job per-world data. */
    public static final String DEFERRED_JOBS_DIR_NAME = "deferredjobs";

    /**
     * Root deferred-jobs directory:
     * {@code <worldRoot>/player2npc/persistentdata/deferredjobs/}.
     *
     * <p>Contains {@code jobs.json} (source of truth for all active deferred jobs).
     */
    public static Path deferredJobsRoot(Path worldRoot) {
        return persistentDataRoot(worldRoot).resolve(DEFERRED_JOBS_DIR_NAME);
    }

    public static Path deferredJobsRoot(MinecraftServer server) {
        return deferredJobsRoot(server.getWorldPath(LevelResource.ROOT));
    }

    /**
     * Authoritative deferred-jobs file:
     * {@code <worldRoot>/player2npc/persistentdata/deferredjobs/jobs.json}.
     * Written via atomic tmp-rename on every mutation; always the recovery source.
     */
    public static Path deferredJobsFile(Path worldRoot) {
        return deferredJobsRoot(worldRoot).resolve("jobs.json");
    }

    public static Path deferredJobsFile(MinecraftServer server) {
        return deferredJobsFile(server.getWorldPath(LevelResource.ROOT));
    }

    // -------------------------------------------------------------------------
    // Player-placed-block store paths (respect player structures)
    // -------------------------------------------------------------------------

    /** Directory name for the per-world player-placed-block store. */
    public static final String PLAYER_PLACED_DIR_NAME = "playerplaced";

    /** Filename for each dimension's player-placed-block data. */
    public static final String PLAYER_PLACED_FILE_NAME = "blocks.json";

    /**
     * Root player-placed directory:
     * {@code <worldRoot>/player2npc/persistentdata/playerplaced/}.
     *
     * <p>Holds one {@code <dimension-sanitized>/blocks.json} per loaded dimension.
     */
    public static Path playerPlacedRoot(Path worldRoot) {
        return persistentDataRoot(worldRoot).resolve(PLAYER_PLACED_DIR_NAME);
    }

    public static Path playerPlacedRoot(MinecraftServer server) {
        return playerPlacedRoot(server.getWorldPath(LevelResource.ROOT));
    }

    /**
     * Per-dimension player-placed-block file:
     * {@code <worldRoot>/player2npc/persistentdata/playerplaced/<dimension-sanitized>/blocks.json}.
     * The dimension id (e.g. {@code minecraft:overworld}) is sanitized into a single safe path segment.
     */
    public static Path playerPlacedFile(Path worldRoot, String dimensionId) {
        return playerPlacedRoot(worldRoot).resolve(sanitizeDimensionId(dimensionId)).resolve(PLAYER_PLACED_FILE_NAME);
    }

    public static Path playerPlacedFile(MinecraftServer server, String dimensionId) {
        return playerPlacedFile(server.getWorldPath(LevelResource.ROOT), dimensionId);
    }

    /** Sanitizes a dimension id (e.g. {@code minecraft:the_nether}) into a single filesystem path segment. */
    private static String sanitizeDimensionId(String dimensionId) {
        return dimensionId.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
