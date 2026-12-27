package com.player2.playerengine.chunkloading;

import com.player2.playerengine.PlayerEngineSettings;
import com.player2.playerengine.PlayerEngineSettingsAdminService;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;

/**
 * {@code chunk_loading.json}: round trip, unset, broken, newer schema, clamped, copied on rebind.
 * {@code chunk_loading_notice.json}: the one-time lag notice.
 */
public final class ChunkLoadingStorageSelfTest {
   private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000001");
   private static final String CHARACTER = "storage-test";

   private ChunkLoadingStorageSelfTest() {
   }

   public static void main(String[] args) throws Exception {
      Path world = Files.createTempDirectory("playerengine-chunkloading-selftest-");
      try {
         roundTripAndUnset(world);
         brokenNewerAndClamped(world);
         rejectedAndFailedSaves(world);
         copiedOnRebind(world);
         engineKeys(world.resolve("engine"));
         noticeOncePerWorld(world.resolve("notices"));
      } finally {
         deleteTree(world);
      }
      System.out.println("ChunkLoadingStorageSelfTest: all checks passed");
   }

   private static void roundTripAndUnset(Path world) throws IOException {
      Path file = Player2NpcPersistencePaths.chunkLoadingFile(world, OWNER, CHARACTER);
      check(file.endsWith(Path.of("player2npc", "persistentdata", "owners", OWNER.toString(), CHARACTER,
            "chunk_loading.json")), "file location");
      check(Player2NpcPersistencePaths.chunkLoadingNoticeFile(world)
            .endsWith(Path.of("player2npc", "persistentdata", "chunk_loading_notice.json")), "notice location");
      check(read(world).isUnset(), "no file is unset");

      List<CompanionChunkSettings> published = new ArrayList<>();
      for (CompanionChunkSettings value : new CompanionChunkSettings[]{
            new CompanionChunkSettings(true, 20), new CompanionChunkSettings(false, null),
            new CompanionChunkSettings(null, 5), new CompanionChunkSettings(null, 32)}) {
         check(save(world, value, published) == CompanionChunkSettingsStore.UpdateResult.OK, "saved " + value);
         check(read(world).equals(value), "round trip " + value);
         check(published.get(published.size() - 1).equals(value), "published " + value);
      }
      check(save(world, new CompanionChunkSettings(true, 20), published)
            == CompanionChunkSettingsStore.UpdateResult.OK, "saved again");
      check("{\"schemaVersion\":1,\"enabled\":true,\"range\":20}".equals(Files.readString(file)), "file format");
      check(save(world, CompanionChunkSettings.UNSET, published)
            == CompanionChunkSettingsStore.UpdateResult.OK, "unset saved");
      check(!Files.exists(file) && read(world).isUnset(), "both unset deletes the file");
      try (var left = Files.list(file.getParent())) {
         check(left.findAny().isEmpty(), "no temporary file is left");
      }
   }

   private static void brokenNewerAndClamped(Path world) throws IOException {
      Path file = Player2NpcPersistencePaths.chunkLoadingFile(world, OWNER, CHARACTER);
      for (String broken : new String[]{"", "{", "[]", "{}", "{\"schemaVersion\":0}",
            "{\"schemaVersion\":\"1\"}", "{\"schemaVersion\":1,\"enabled\":\"yes\"}",
            "{\"schemaVersion\":1,\"range\":\"9\"}", "{\"schemaVersion\":1,\"range\":null}"}) {
         write(file, broken);
         check(read(world).isUnset(), "unreadable counts as unset: " + broken);
         check(save(world, new CompanionChunkSettings(null, 9), new ArrayList<>())
                     == CompanionChunkSettingsStore.UpdateResult.OK && read(world).range() == 9,
               "an unreadable file is replaced: " + broken);
      }

      String newer = "{\"schemaVersion\":2,\"enabled\":true,\"range\":9,\"more\":1}";
      write(file, newer);
      check(read(world).isUnset(), "a newer schema counts as unset");
      List<CompanionChunkSettings> published = new ArrayList<>();
      for (CompanionChunkSettings value : new CompanionChunkSettings[]{
            new CompanionChunkSettings(false, 6), CompanionChunkSettings.UNSET}) {
         check(save(world, value, published) == CompanionChunkSettingsStore.UpdateResult.SAVE_FAILED,
               "a newer-schema file refuses the change");
      }
      check(published.isEmpty() && newer.equals(Files.readString(file)), "a newer-schema file is never written");

      write(file, "{\"schemaVersion\":1,\"range\":4}");
      check(read(world).equals(new CompanionChunkSettings(null, 5)), "a low range is clamped");
      write(file, "{\"schemaVersion\":1,\"enabled\":false,\"range\":99999999999}");
      check(read(world).equals(new CompanionChunkSettings(false, 32)), "a high range is clamped");
      Files.delete(file);
   }

   private static void rejectedAndFailedSaves(Path world) throws IOException {
      List<CompanionChunkSettings> published = new ArrayList<>();
      for (int range : new int[]{4, 33}) {
         check(save(world, new CompanionChunkSettings(true, range), published)
               == CompanionChunkSettingsStore.UpdateResult.INVALID_VALUE, "a write rejects range " + range);
      }
      check(CompanionChunkSettingsStore.update(world, OWNER, "../escape",
                  new CompanionChunkSettings(true, 9), published::add)
            == CompanionChunkSettingsStore.UpdateResult.INVALID_VALUE, "an unsafe character id is rejected");
      check(published.isEmpty() && read(world).isUnset(), "a rejected write changes nothing");

      // A non-empty directory where the file belongs can neither be read nor replaced.
      Path file = Player2NpcPersistencePaths.chunkLoadingFile(world, OWNER, CHARACTER);
      Files.createDirectories(file.resolve("occupied"));
      check(save(world, new CompanionChunkSettings(true, 9), published)
            == CompanionChunkSettingsStore.UpdateResult.SAVE_FAILED, "a failed save is reported");
      check(published.isEmpty(), "a failed save leaves the old value live");
      deleteTree(file);
   }

   /**
    * The rebind copies the entity-folder file to the owner's folder only when none is there, as
    * {@code AIPersistantData.rebindOwnerPersistenceIfChanged} does for the additional prompt. The rebind itself needs
    * a live controller; this pins the two files' formats and the read after the copy.
    */
   private static void copiedOnRebind(Path world) throws Exception {
      Path fallback = Player2NpcPersistencePaths.persistentDataRoot(world)
            .resolve(UUID.randomUUID().toString()).resolve(CHARACTER)
            .resolve(Player2NpcPersistencePaths.CHUNK_LOADING_FILE_NAME);
      Path owned = Player2NpcPersistencePaths.chunkLoadingFile(world, OWNER, CHARACTER);
      write(fallback, "{\"schemaVersion\":1,\"enabled\":false}");
      var copy = com.player2.playerengine.player2api.AIPersistantData.class
            .getDeclaredMethod("copyFileIfTargetMissing", Path.class, Path.class);
      copy.setAccessible(true);
      copy.invoke(null, fallback, owned);
      check(CompanionChunkSettingsStore.read(owned).equals(new CompanionChunkSettings(false, null)), "copied");
      write(fallback, "{\"schemaVersion\":1,\"enabled\":true}");
      copy.invoke(null, fallback, owned);
      check(Boolean.FALSE.equals(CompanionChunkSettingsStore.read(owned).enabled()), "the owner's file wins");
   }

   /** The three engine keys: defaults, the empty string for an unset switch, bounds, saved file, globals. */
   private static void engineKeys(Path root) throws IOException {
      SharedConstants.tryDetectVersion();
      Bootstrap.bootStrap();
      System.setProperty("playerengine.selftest.paths", "true");
      System.setProperty("playerengine.selftest.root", root.toString());
      Map<String, String> values = PlayerEngineSettingsAdminService.snapshot();
      check("".equals(values.get("chunkLoadingEnabled")) && "12".equals(values.get("chunkLoadingRange"))
            && "false".equals(values.get("chunkLoadingGlobalOverride")), "engine key defaults");
      check(ChunkLoadingGlobals.current().equals(new ChunkLoadingPolicy.Global(null, 12, false)),
            "globals before a publication");
      for (String bad : new String[]{"4", "33", "", "x"}) {
         check(PlayerEngineSettingsAdminService.update("chunkLoadingRange", bad, null)
               == PlayerEngineSettingsAdminService.UpdateResult.INVALID_VALUE, "range rejects: " + bad);
      }
      for (String[] change : new String[][]{{"chunkLoadingEnabled", "false"}, {"chunkLoadingRange", "32"},
            {"chunkLoadingGlobalOverride", "true"}}) {
         check(PlayerEngineSettingsAdminService.update(change[0], change[1], null)
               == PlayerEngineSettingsAdminService.UpdateResult.OK, "engine key saved: " + change[0]);
      }
      values = PlayerEngineSettingsAdminService.snapshot();
      check("false".equals(values.get("chunkLoadingEnabled")) && "32".equals(values.get("chunkLoadingRange"))
            && "true".equals(values.get("chunkLoadingGlobalOverride")), "engine keys read back from disk");

      check(ChunkLoadingGlobals.current().equals(new ChunkLoadingPolicy.Global(false, 32, true)),
            "saved engine keys are live at once, also without a controller");
      ChunkLoadingGlobals.publish(new PlayerEngineSettings());
      ChunkLoadingGlobals.publish(null);
      check(ChunkLoadingGlobals.current().equals(new ChunkLoadingPolicy.Global(null, 12, false)),
            "published defaults");
   }

   private static void noticeOncePerWorld(Path worlds) throws IOException {
      List<Component> sent = new ArrayList<>();
      Object server = new Object();
      Path record = Player2NpcPersistencePaths.chunkLoadingNoticeFile(worlds.resolve("first"));

      check(!ChunkLoadingNotice.onJoin(server, record, false, sent::add) && sent.isEmpty() && !Files.exists(record),
            "a player who can't manage the world changes nothing");
      check(ChunkLoadingNotice.onJoin(server, record, true, sent::add) && sent.size() == 1,
            "the first host or operator gets the notice, also after another player joined");
      check(sent.get(0).equals(Component.translatable("message.playerengine.chunk_loading.lag_notice")
            .withStyle(ChatFormatting.YELLOW)), "one yellow keyed line");
      check("{\"schemaVersion\":1,\"shown\":true}".equals(Files.readString(record)), "notice record format");
      check(!ChunkLoadingNotice.onJoin(server, record, true, sent::add), "not for a second operator");
      ChunkLoadingNotice.serverStopping(server);
      check(!ChunkLoadingNotice.onJoin(new Object(), record, true, sent::add) && sent.size() == 1,
            "never again in this world, also after a restart");

      // A second world in the same game; its record can't be written, because a file stands where its folder belongs.
      Object second = new Object();
      Path blocked = Player2NpcPersistencePaths.chunkLoadingNoticeFile(worlds.resolve("second"));
      write(blocked.getParent(), "in the way");
      check(ChunkLoadingNotice.onJoin(second, blocked, true, sent::add) && sent.size() == 2,
            "another world gets its own notice, also when the record can't be saved");
      check(!Files.exists(blocked), "the failed save left no record");
      check(!ChunkLoadingNotice.onJoin(second, blocked, true, sent::add), "a failed save doesn't repeat it at once");
      ChunkLoadingNotice.serverStopping(second);
      check(ChunkLoadingNotice.onJoin(second, blocked, true, sent::add) && sent.size() == 3,
            "after a failed save it comes again after a restart");
      ChunkLoadingNotice.serverStopping(second);

      // A send that fails is not remembered, so the next manager still gets the notice.
      Path third = Player2NpcPersistencePaths.chunkLoadingNoticeFile(worlds.resolve("third"));
      try {
         ChunkLoadingNotice.onJoin(second, third, true, line -> {
            throw new IllegalStateException("not sent");
         });
         throw new AssertionError("the failing sender was not called");
      } catch (IllegalStateException expected) {
         check(!Files.exists(third) && ChunkLoadingNotice.onJoin(second, third, true, sent::add),
               "sent before it is remembered and written");
      }
      ChunkLoadingNotice.serverStopping(second);
   }

   private static CompanionChunkSettings read(Path world) {
      return CompanionChunkSettingsStore.read(world, OWNER, CHARACTER);
   }

   private static CompanionChunkSettingsStore.UpdateResult save(
         Path world, CompanionChunkSettings value, List<CompanionChunkSettings> published) {
      return CompanionChunkSettingsStore.update(world, OWNER, CHARACTER, value, published::add);
   }

   private static void write(Path file, String content) throws IOException {
      Files.createDirectories(file.getParent());
      Files.writeString(file, content, StandardCharsets.UTF_8);
   }

   private static void deleteTree(Path root) throws IOException {
      try (var paths = Files.walk(root)) {
         for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
            Files.delete(path);
         }
      }
   }

   private static void check(boolean condition, String message) {
      if (!condition) {
         throw new AssertionError("Chunk loading storage self-test failed: " + message);
      }
   }
}
