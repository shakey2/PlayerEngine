package com.player2.playerengine.autonomy;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.agentic.elliegps.EllieGPSMigrationAtomicFiles;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.HeroGuardTether;
import com.player2.playerengine.util.Debug;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Reads and writes a companion's {@code autonomy.json}:
 * {@code {"schemaVersion":1,"enabled":false,"enabledFlipId":"..","order":{"state":"HERO","flipId":"..",
 * "anchor":{"dimension":"minecraft:overworld","x":0.5,"y":64.0,"z":0.5}}}}. {@code enabled} with its id and
 * {@code order} are optional; {@code anchor} is there for {@code HERO} only. A damaged file is replaced when the
 * player changes a value; a newer-schema file is never written.
 */
public final class CompanionAutonomyStore {
   static final int SCHEMA_VERSION = 1;

   /** Files already warned about, so that repeated reads log once. */
   private static final Set<Path> WARNED = ConcurrentHashMap.newKeySet();

   private CompanionAutonomyStore() {
   }

   public static CompanionAutonomy read(MinecraftServer server, UUID ownerUuid, String characterId) {
      return server == null ? unreadable()
            : read(server.getWorldPath(LevelResource.ROOT), ownerUuid, characterId);
   }

   public static CompanionAutonomy read(Path worldRoot, UUID ownerUuid, String characterId) {
      return read(fileOrNull(worldRoot, ownerUuid, characterId));
   }

   /** A file that cannot be told apart from a damaged one (also a null path) reads as damaged, never as missing. */
   public static CompanionAutonomy read(Path file) {
      if (file == null) {
         return unreadable();
      }
      if (Files.notExists(file)) {
         return missing();
      }
      try {
         if (!Files.isRegularFile(file)) {
            return unusable(file, CompanionAutonomy.State.UNREADABLE, "is unreadable");
         }
         JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
         BigDecimal version = number(json.get("schemaVersion"));
         if (version != null && version.compareTo(BigDecimal.valueOf(SCHEMA_VERSION)) > 0) {
            return unusable(file, CompanionAutonomy.State.NEWER, "has a newer schema");
         }
         if (version == null || version.compareTo(BigDecimal.valueOf(SCHEMA_VERSION)) != 0) {
            return unusable(file, CompanionAutonomy.State.UNREADABLE, "is unreadable");
         }
         Boolean enabled = null;
         String enabledFlipId = null;
         if (json.has("enabled")) {
            JsonElement value = json.get("enabled");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
               return unusable(file, CompanionAutonomy.State.UNREADABLE, "is unreadable");
            }
            enabled = value.getAsBoolean();
            enabledFlipId = flipId(json.get("enabledFlipId"));
         }
         AutonomyOrder order = json.has("order") ? order(json.get("order").getAsJsonObject()) : null;
         return new CompanionAutonomy(enabled, enabledFlipId, order, CompanionAutonomy.State.CURRENT);
      } catch (IOException | RuntimeException broken) {
         return unusable(file, CompanionAutonomy.State.UNREADABLE, "is unreadable");
      }
   }

   /** False when nothing was written; the old value then stays live. A value with nothing in it deletes the file. */
   public static boolean write(Path file, CompanionAutonomy value) {
      if (file == null || value == null || read(file).state() == CompanionAutonomy.State.NEWER) {
         return false;
      }
      try {
         if (value.enabled() == null && value.order() == null) {
            Files.deleteIfExists(file);
         } else {
            EllieGPSMigrationAtomicFiles.writeAtomically(file, encode(value));
         }
      } catch (IOException | RuntimeException failed) {
         Debug.logWarning("Autonomy: could not save %s", file);
         return false;
      }
      WARNED.remove(file);
      return true;
   }

   static Path fileOrNull(Path worldRoot, UUID ownerUuid, String characterId) {
      if (worldRoot == null || ownerUuid == null || characterId == null) {
         return null;
      }
      try {
         return Player2NpcPersistencePaths.autonomyFile(worldRoot, ownerUuid, characterId);
      } catch (IllegalArgumentException unsafe) {
         return null;
      }
   }

   /** Throws for anything that is not a complete order: that makes the whole file damaged. */
   private static AutonomyOrder order(JsonObject json) {
      CompanionDefaultState state = CompanionDefaultState.valueOf(text(json.get("state")));
      HeroGuardTether anchor = null;
      if (state == CompanionDefaultState.HERO) {
         JsonObject at = json.getAsJsonObject("anchor");
         anchor = HeroGuardTether.resolved(text(at.get("dimension")), new HeroGuardTether.AnchorPosition(
               number(at.get("x")).doubleValue(), number(at.get("y")).doubleValue(),
               number(at.get("z")).doubleValue()));
      }
      return new AutonomyOrder(state, flipId(json.get("flipId")), anchor);
   }

   private static byte[] encode(CompanionAutonomy value) {
      JsonObject json = new JsonObject();
      json.addProperty("schemaVersion", SCHEMA_VERSION);
      if (value.enabled() != null) {
         json.addProperty("enabled", value.enabled());
         json.addProperty("enabledFlipId", value.enabledFlipId());
      }
      AutonomyOrder order = value.order();
      if (order != null) {
         JsonObject encoded = new JsonObject();
         encoded.addProperty("state", order.state().name());
         encoded.addProperty("flipId", order.flipId());
         if (order.state() == CompanionDefaultState.HERO) {
            // orElseThrow: a HERO order without its place would read back as a damaged file, so it is not written.
            HeroGuardTether.AnchorPosition position = order.anchor().position().orElseThrow();
            JsonObject at = new JsonObject();
            at.addProperty("dimension", order.anchor().dimension().orElseThrow());
            at.addProperty("x", position.x());
            at.addProperty("y", position.y());
            at.addProperty("z", position.z());
            encoded.add("anchor", at);
         }
         json.add("order", encoded);
      }
      return json.toString().getBytes(StandardCharsets.UTF_8);
   }

   /** A flip id that is missing or is not a text reads as {@link AutonomyPolicy#INITIAL_FLIP_ID}. */
   private static String flipId(JsonElement element) {
      return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
            ? element.getAsString() : AutonomyPolicy.INITIAL_FLIP_ID;
   }

   private static String text(JsonElement element) {
      if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
         throw new IllegalStateException("not a text");
      }
      return element.getAsString();
   }

   /** Null for anything that is not a JSON number. */
   private static BigDecimal number(JsonElement element) {
      return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()
            ? element.getAsBigDecimal() : null;
   }

   /** The path and a fixed phrase only: nothing from the file reaches a log or a prompt. */
   private static CompanionAutonomy unusable(Path file, CompanionAutonomy.State state, String why) {
      if (WARNED.add(file)) {
         Debug.logWarning("Autonomy: %s %s; autonomous mode is off for this companion", file, why);
      }
      return new CompanionAutonomy(null, null, null, state);
   }

   private static CompanionAutonomy unreadable() {
      return new CompanionAutonomy(null, null, null, CompanionAutonomy.State.UNREADABLE);
   }

   private static CompanionAutonomy missing() {
      return new CompanionAutonomy(null, null, null, CompanionAutonomy.State.MISSING);
   }
}
