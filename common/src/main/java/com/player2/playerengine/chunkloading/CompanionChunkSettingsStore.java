package com.player2.playerengine.chunkloading;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.elliegps.EllieGPSMigrationAtomicFiles;
import com.player2.playerengine.player2api.AIPersistantData;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.util.Debug;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Reads and writes a companion's {@code chunk_loading.json}: {@code {"schemaVersion":1,"enabled":true,"range":20}},
 * where both values are optional. An unreadable or newer-schema file counts as unset. An unreadable file is replaced
 * when the player changes a value; a newer-schema file is never written.
 */
public final class CompanionChunkSettingsStore {
   static final int SCHEMA_VERSION = 1;

   /** What {@link #update} did. Only {@link #OK} changed the file and the live values. */
   public enum UpdateResult {
      OK,
      /** A missing target, an unsafe character id or a range outside the policy's limits; nothing was written. */
      INVALID_VALUE,
      /** The file couldn't be written, or it has a newer schema; the old value stays live. */
      SAVE_FAILED
   }

   private enum FileState {
      MISSING,
      CURRENT,
      UNREADABLE,
      NEWER
   }

   private record Loaded(FileState state, CompanionChunkSettings settings) {
   }

   /** Files already warned about, so that repeated reads log once. */
   private static final Set<Path> WARNED = ConcurrentHashMap.newKeySet();

   private CompanionChunkSettingsStore() {
   }

   /** The stored values of a companion; unset without a readable file. A stored range is clamped. */
   public static CompanionChunkSettings read(MinecraftServer server, UUID ownerUuid, String characterId) {
      if (server == null) {
         return CompanionChunkSettings.UNSET;
      }
      return read(server.getWorldPath(LevelResource.ROOT), ownerUuid, characterId);
   }

   static CompanionChunkSettings read(Path worldRoot, UUID ownerUuid, String characterId) {
      Path file = fileOrNull(worldRoot, ownerUuid, characterId);
      return read(file);
   }

   /** As {@link #read(MinecraftServer, UUID, String)}, for a resolved file (null counts as unset). */
   public static CompanionChunkSettings read(Path file) {
      return file == null ? CompanionChunkSettings.UNSET : load(file).settings();
   }

   /**
    * Saves a companion's new values (both unset deletes the file), then hands them to every live controller of that
    * companion and to its dormant record. Server thread only.
    */
   public static UpdateResult update(
         MinecraftServer server, UUID ownerUuid, String characterId, CompanionChunkSettings settings) {
      if (server == null) {
         return UpdateResult.INVALID_VALUE;
      }
      Path worldRoot = server.getWorldPath(LevelResource.ROOT);
      return update(worldRoot, ownerUuid, characterId, settings,
            saved -> publish(server, ownerUuid, characterId, fileOrNull(worldRoot, ownerUuid, characterId), saved));
   }

   /** The save and its result without a game: {@code publish} runs only after a successful save. */
   static synchronized UpdateResult update(Path worldRoot, UUID ownerUuid, String characterId,
         CompanionChunkSettings settings, Consumer<CompanionChunkSettings> publish) {
      if (settings == null || !hasValidRange(settings)) {
         return UpdateResult.INVALID_VALUE;
      }
      Path file = fileOrNull(worldRoot, ownerUuid, characterId);
      if (file == null) {
         return UpdateResult.INVALID_VALUE;
      }
      if (load(file).state() == FileState.NEWER) {
         return UpdateResult.SAVE_FAILED;
      }
      try {
         if (settings.isUnset()) {
            Files.deleteIfExists(file);
         } else {
            EllieGPSMigrationAtomicFiles.writeAtomically(file, encode(settings));
         }
      } catch (IOException | RuntimeException failed) {
         Debug.logWarning("Chunk loading: could not save chunk_loading.json for character %s", characterId);
         return UpdateResult.SAVE_FAILED;
      }
      WARNED.remove(file);
      publish.accept(settings);
      return UpdateResult.OK;
   }

   private static void publish(MinecraftServer server, UUID ownerUuid, String characterId, Path file,
         CompanionChunkSettings settings) {
      boolean live = false;
      for (PlayerEngineController controller : PlayerEngineController.staticControllers.values()) {
         AIPersistantData data = controller.getAIPersistantData();
         if (data == null || controller.getPlayer() == null || controller.getPlayer().getServer() != server) {
            continue;
         }
         boolean sameIdentity = ownerUuid.equals(controller.getCompanionOwnerUuid())
               && controller.getCompanionCharacterId() != null
               && characterId.equals(controller.getCompanionCharacterId().value());
         if (sameIdentity || file.equals(data.getChunkSettingsFile())) {
            data.updateChunkSettings(settings);
            live = true;
         }
      }
      if (!live) {
         CompanionChunkHolds.ownSettingsChanged(server, ownerUuid, characterId, settings);
      }
   }

   private static boolean hasValidRange(CompanionChunkSettings settings) {
      Integer range = settings.range();
      return range == null || range == ChunkLoadingPolicy.clampRange(range);
   }

   private static Path fileOrNull(Path worldRoot, UUID ownerUuid, String characterId) {
      if (worldRoot == null || ownerUuid == null || characterId == null) {
         return null;
      }
      try {
         return Player2NpcPersistencePaths.chunkLoadingFile(worldRoot, ownerUuid, characterId);
      } catch (IllegalArgumentException unsafe) {
         return null;
      }
   }

   private static byte[] encode(CompanionChunkSettings settings) {
      JsonObject json = new JsonObject();
      json.addProperty("schemaVersion", SCHEMA_VERSION);
      if (settings.enabled() != null) {
         json.addProperty("enabled", settings.enabled());
      }
      if (settings.range() != null) {
         json.addProperty("range", settings.range());
      }
      return json.toString().getBytes(StandardCharsets.UTF_8);
   }

   private static Loaded load(Path file) {
      if (Files.notExists(file)) {
         return new Loaded(FileState.MISSING, CompanionChunkSettings.UNSET);
      }
      try {
         JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
         BigDecimal version = number(json.get("schemaVersion"));
         if (version != null && version.compareTo(BigDecimal.valueOf(SCHEMA_VERSION)) > 0) {
            return unusable(file, FileState.NEWER, "has a newer schema");
         }
         if (version == null || version.compareTo(BigDecimal.valueOf(SCHEMA_VERSION)) != 0) {
            return unusable(file, FileState.UNREADABLE, "is unreadable");
         }
         Boolean enabled = null;
         if (json.has("enabled")) {
            JsonPrimitive value = json.getAsJsonPrimitive("enabled");
            if (!value.isBoolean()) {
               return unusable(file, FileState.UNREADABLE, "is unreadable");
            }
            enabled = value.getAsBoolean();
         }
         Integer range = null;
         if (json.has("range")) {
            BigDecimal value = number(json.get("range"));
            if (value == null) {
               return unusable(file, FileState.UNREADABLE, "is unreadable");
            }
            range = value.max(BigDecimal.valueOf(ChunkLoadingPolicy.MIN_RANGE))
                  .min(BigDecimal.valueOf(ChunkLoadingPolicy.MAX_RANGE))
                  .intValue();
         }
         return new Loaded(FileState.CURRENT, new CompanionChunkSettings(enabled, range));
      } catch (IOException | RuntimeException broken) {
         return unusable(file, FileState.UNREADABLE, "is unreadable");
      }
   }

   private static BigDecimal number(JsonElement element) {
      return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()
            ? element.getAsBigDecimal() : null;
   }

   /** The path and a fixed phrase only: nothing from the file reaches a log or a prompt. */
   private static Loaded unusable(Path file, FileState state, String why) {
      if (WARNED.add(file)) {
         Debug.logWarning("Chunk loading: %s %s; the companion's own settings count as unset", file, why);
      }
      return new Loaded(state, CompanionChunkSettings.UNSET);
   }
}
