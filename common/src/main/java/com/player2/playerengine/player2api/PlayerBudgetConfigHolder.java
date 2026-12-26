package com.player2.playerengine.player2api;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.player2.playerengine.player2api.config.PlayerBudgetConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Loads and saves per-player budget configuration (Phase A4).
 *
 * <p>Files live at {@code player2npc/persistentdata/owners/<uuid>/player-budget.json} in the
 * world folder, alongside other per-player Player2 data.
 *
 * <p>An in-memory cache avoids disk reads on every completion call. Call {@link #invalidate(UUID)}
 * after saving to refresh the cache on the next read.
 *
 * <p>A damaged file is kept as {@code player-budget.json.corrupt-<time>} and its player is told once, because no
 * limit applies any more. A file that can't be read or renamed is never written over.
 */
public final class PlayerBudgetConfigHolder {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "player-budget.json";

    private PlayerBudgetConfigHolder() {
    }

    private static final ConcurrentHashMap<UUID, PlayerBudgetConfig> CACHE = new ConcurrentHashMap<>();
    /** Player to the new name of their damaged file, until they have been told. */
    private static final ConcurrentHashMap<UUID, String> DAMAGED_FILE_NOTICES = new ConcurrentHashMap<>();

    /**
     * Load the budget config for the given player UUID.
     * Returns defaults (all limits disabled) if no file exists.
     * Uses in-memory cache — fast for the LLM hot-path.
     * To change a value, use {@link BudgetLimitChange#own}: this is the object in use, not a copy.
     */
    public static PlayerBudgetConfig load(MinecraftServer server, UUID playerUuid) {
        if (playerUuid == null) return new PlayerBudgetConfig();
        PlayerBudgetConfig config = CACHE.computeIfAbsent(playerUuid, uuid -> loadFromDisk(server, uuid));
        tellAboutDamagedFile(server, playerUuid);
        // Not cached when the file could not be read just now: the next call tries again.
        return config != null ? config : new PlayerBudgetConfig();
    }

    /**
     * Save the config for a player and update the in-memory cache. False when it could not be written; the earlier
     * limits then stay in the file and in use.
     *
     * @param base what {@link #load} returned and the change started from. When the file could not be read, that is
     *             not the object in use, and nothing is saved, even if the file can be read again by now.
     */
    public static synchronized boolean save(MinecraftServer server, UUID playerUuid, PlayerBudgetConfig base,
            PlayerBudgetConfig config) {
        if (playerUuid == null || config == null || base == null || CACHE.get(playerUuid) != base) return false;
        Path path = Player2NpcPersistencePaths.playerBudgetFile(server, playerUuid);
        Path temporary = path.resolveSibling(FILE_NAME + ".tmp");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(temporary, GSON.toJson(config), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
            CACHE.put(playerUuid, config);
            LOGGER.debug("PlayerBudgetConfigHolder: saved budget for player {}", playerUuid);
            return true;
        } catch (IOException e) {
            LOGGER.warn("PlayerBudgetConfigHolder: failed to save budget for {}: {}", playerUuid, e.getMessage());
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // The next save writes over it.
            }
            return false;
        }
    }

    /** Evict a player's config from the in-memory cache (forces disk re-read on next access). */
    public static void invalidate(UUID playerUuid) {
        if (playerUuid != null) {
            CACHE.remove(playerUuid);
        }
    }

    /** Null when a file is there but could be neither read nor set aside. */
    private static @Nullable PlayerBudgetConfig loadFromDisk(MinecraftServer server, UUID playerUuid) {
        Path path = Player2NpcPersistencePaths.playerBudgetFile(server, playerUuid);
        if (Files.notExists(path)) {
            return new PlayerBudgetConfig();
        }
        String problem;
        try {
            PlayerBudgetConfig cfg = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), PlayerBudgetConfig.class);
            if (cfg != null) {
                cfg.bringIntoRange();
                return cfg;
            }
            problem = "the file is empty";
        } catch (RuntimeException | CharacterCodingException e) {
            problem = e.toString();
        } catch (IOException e) {
            LOGGER.warn("PlayerBudgetConfigHolder: could not read the budget of {}: {}", playerUuid, e.toString());
            return null;
        }
        String keptAs = FILE_NAME + ".corrupt-" + System.currentTimeMillis();
        try {
            Files.move(path, path.resolveSibling(keptAs));
        } catch (IOException e) {
            LOGGER.warn("PlayerBudgetConfigHolder: the budget of {} is damaged ({}) and could not be renamed: {}",
                    playerUuid, problem, e.toString());
            return null;
        }
        LOGGER.warn("PlayerBudgetConfigHolder: the budget of {} is damaged ({}); kept as {}, no limits apply",
                playerUuid, problem, keptAs);
        DAMAGED_FILE_NOTICES.put(playerUuid, keptAs);
        return new PlayerBudgetConfig();
    }

    private static void tellAboutDamagedFile(MinecraftServer server, UUID playerUuid) {
        if (!DAMAGED_FILE_NOTICES.containsKey(playerUuid) || server == null || server.getPlayerList() == null) {
            return;
        }
        ServerPlayer player = server.getPlayerList().getPlayer(playerUuid);
        String keptAs = player == null ? null : DAMAGED_FILE_NOTICES.remove(playerUuid);
        if (keptAs != null) {
            player.sendSystemMessage(Component.translatable("message.playerengine.budget.player_file_damaged", keptAs)
                    .withStyle(ChatFormatting.RED));
        }
    }
}
