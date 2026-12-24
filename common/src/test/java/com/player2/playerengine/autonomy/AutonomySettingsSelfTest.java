package com.player2.playerengine.autonomy;

import com.player2.playerengine.autonomy.AutonomyService.UpdateResult;
import com.player2.playerengine.player2api.Player2NpcOwnerSettingsReader;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.HeroGuardTether;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The settings tables of autonomous mode (masterplan/autonomous-mode-plan.md, "Settings and storage"): the rows that
 * read, and the rows that write {@code autonomy.json}. The rows that write {@code user-settings.json} are Player2NPC's
 * tests, so this one writes that file by hand in the format of the plan.
 */
public final class AutonomySettingsSelfTest {
   private static final UUID OWNER = UUID.fromString("11111111-1111-1111-1111-111111111111");
   private static final UUID OTHER = UUID.fromString("22222222-2222-2222-2222-222222222222");
   private static final HeroGuardTether PLACE = HeroGuardTether.resolved(
         "minecraft:overworld", new HeroGuardTether.AnchorPosition(0.5, 64.0, 0.5));
   private static final HeroGuardTether ELSEWHERE = HeroGuardTether.resolved(
         "minecraft:the_nether", new HeroGuardTether.AnchorPosition(10.5, 70.0, -3.5));

   private static int worlds;

   private AutonomySettingsSelfTest() {
   }

   public static void main(String[] args) throws Exception {
      Path root = Files.createTempDirectory("playerengine-autonomy-settings-");
      try {
         effectiveValueIsDecidedByTheFirstRowThatFits(root);
         aDamagedOrNewerCompanionFileIsOff(root);
         aDeletedCompanionFileFollowsTheOverride(root);
         aDamagedSettingsFileIsOffForEveryCompanion(root);
         aDeletedSettingsFileCountsAsNeverSaved(root);
         theCardSwitchSavesTheValueWithTheCurrentFlipId(root);
         anOrderIsSavedWithStateFlipIdAndPlace(root);
         anEndedOrderLeavesTheFile(root);
         aFailedWriteKeepsTheOldValue(root);
         anOrderThatCannotBeSavedHoldsInMemory(root);
         theSetupHoldIsKeptForEachOwner(root);
         autonomyThatEndsDropsAnAcceptedRunAtOnce(root);
         aFailedRemovalIsTriedAgainAtTheJobsEnd(root);
      } finally {
         deleteTree(root);
      }
      System.out.println("AutonomySettingsSelfTest: all checks passed");
   }

   private static void effectiveValueIsDecidedByTheFirstRowThatFits(Path root) throws Exception {
      Path world = world(root);
      AutonomySession session = new AutonomySession(world);
      check(!session.effective(OWNER, "bare"), "nobody set a starting value: off");
      session.setWorldStart(true);
      check(session.effective(OWNER, "bare"), "never saved: the starting value");
      session.setWorldStart(false);
      check(!session.effective(OWNER, "bare"), "never saved: the starting value, off");

      settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}");
      session = new AutonomySession(world);
      check(session.effective(OWNER, "bare"), "a saved override beats the starting value");
      autonomy(world, OWNER, "own", "{\"schemaVersion\":1,\"enabled\":false,\"enabledFlipId\":\"f1\"}");
      check(!session.effective(OWNER, "own"), "an own value of the current flip beats the override");
      autonomy(world, OWNER, "stale", "{\"schemaVersion\":1,\"enabled\":false,\"enabledFlipId\":\"f0\"}");
      check(session.effective(OWNER, "stale"), "an own value of an older flip does not count");
      check(!session.effective(OWNER, "../x") && !session.effective(null, "own"), "no usable identity: off");

      settings(world, OTHER, "{\"autonomousModeOverride\":false,\"autonomousModeFlipId\":\"g1\"}");
      check(!session.effective(OTHER, "own") && session.effective(OWNER, "bare"), "each owner's own override");
   }

   private static void aDamagedOrNewerCompanionFileIsOff(Path root) throws Exception {
      Path world = world(root);
      settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}");
      List<String> damaged = List.of(
            "not json",
            "[1]",
            "{}",
            "{\"schemaVersion\":0}",
            "{\"schemaVersion\":1,\"enabled\":\"yes\"}",
            "{\"schemaVersion\":1,\"enabled\":true,\"enabledFlipId\":\"f1\",\"order\":7}",
            "{\"schemaVersion\":1,\"order\":{\"state\":\"FLY\",\"flipId\":\"f1\"}}",
            "{\"schemaVersion\":1,\"order\":{\"state\":\"HERO\",\"flipId\":\"f1\"}}",
            "{\"schemaVersion\":1,\"order\":{\"state\":\"HERO\",\"flipId\":\"f1\",\"anchor\":"
                  + "{\"dimension\":\"minecraft:overworld\",\"x\":\"0\",\"y\":64,\"z\":0}}}");
      int number = 0;
      for (String content : damaged) {
         String id = "damaged" + number++;
         Path file = autonomy(world, OWNER, id, content);
         AutonomySession session = new AutonomySession(world);
         check(CompanionAutonomyStore.read(file).state() == CompanionAutonomy.State.UNREADABLE, "damaged: " + content);
         check(!session.effective(OWNER, id), "damaged is off: " + content);
         check(session.order(OWNER, id).isEmpty(), "damaged has no order: " + content);
         check(session.giveOrder(OWNER, id, CompanionDefaultState.IDLE, null, AutonomyRun.NONE)
               == UpdateResult.SAVE_FAILED, "an order does not replace a damaged file");
         check(text(file).equals(content), "a damaged file is left as it is");
      }

      AutonomySession session = new AutonomySession(world);
      check(!session.effective(OWNER, "damaged0"), "off before the switch is used");
      check(session.setOwn(OWNER, "damaged0", true) == UpdateResult.OK && session.effective(OWNER, "damaged0"),
            "the switch replaces a damaged file");

      String newer = "{\"schemaVersion\":2,\"enabled\":true,\"enabledFlipId\":\"f1\",\"future\":1}";
      Path file = autonomy(world, OWNER, "newer", newer);
      check(CompanionAutonomyStore.read(file).state() == CompanionAutonomy.State.NEWER, "newer schema");
      check(!session.effective(OWNER, "newer"), "a newer file is off");
      check(session.setOwn(OWNER, "newer", true) == UpdateResult.SAVE_FAILED, "the switch is refused");
      check(session.giveOrder(OWNER, "newer", CompanionDefaultState.IDLE, null, AutonomyRun.NONE)
            == UpdateResult.SAVE_FAILED, "an order is refused");
      check(!session.removeOrder(OWNER, "newer"), "nothing to remove");
      check(!CompanionAutonomyStore.write(file, new CompanionAutonomy(true, "f1", null,
            CompanionAutonomy.State.CURRENT)), "a newer file is never written");
      check(!CompanionAutonomyStore.write(file, new CompanionAutonomy(null, null, null,
            CompanionAutonomy.State.CURRENT)), "a newer file is never deleted");
      check(text(file).equals(newer), "the newer file is unchanged");
   }

   private static void aDeletedCompanionFileFollowsTheOverride(Path root) throws Exception {
      Path world = world(root);
      settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}");
      Path file = autonomy(world, OWNER, "c", "{\"schemaVersion\":1,\"enabled\":false,\"enabledFlipId\":\"f1\"}");
      AutonomySession session = new AutonomySession(world);
      check(!session.effective(OWNER, "c"), "own value");
      Files.delete(file);
      check(!session.effective(OWNER, "c"), "answers come from memory until the next read");
      session.reload(OWNER, "c");
      check(session.effective(OWNER, "c"), "a deleted file follows the override");
   }

   private static void aDamagedSettingsFileIsOffForEveryCompanion(Path root) throws Exception {
      Path world = world(root);
      autonomy(world, OWNER, "own", "{\"schemaVersion\":1,\"enabled\":true,\"enabledFlipId\":\"initial\","
            + "\"order\":{\"state\":\"IDLE\",\"flipId\":\"initial\"}}");
      for (String content : List.of("not json", "[]", "\"text\"",
            "{\"autonomousModeOverride\":\"true\"}", "{\"autonomousModeOverride\":1}",
            "{\"autonomousModeOverride\":null}")) {
         Path file = settings(world, OWNER, content);
         AutonomySession session = new AutonomySession(world);
         session.setWorldStart(true);
         check(Player2NpcOwnerSettingsReader.autonomyOverride(world, OWNER).unreadable(), "unreadable: " + content);
         check(!session.effective(OWNER, "own") && !session.effective(OWNER, "bare"),
               "off, also with an own value: " + content);
         check(session.order(OWNER, "own").isEmpty(), "no order: " + content);
         check(session.setOwn(OWNER, "bare", true) == UpdateResult.SETTINGS_UNREADABLE, "switch refused");
         check(session.giveOrder(OWNER, "bare", CompanionDefaultState.IDLE, null, AutonomyRun.NONE)
               == UpdateResult.SETTINGS_UNREADABLE, "order refused");
         check(text(file).equals(content), "reading never rewrites the settings");
      }

      settings(world, OWNER, "{\"autoRespawn\":[1],\"autonomousModeOverride\":true}");
      OwnerOverride read = Player2NpcOwnerSettingsReader.autonomyOverride(world, OWNER);
      check(!read.unreadable() && read.value() && read.flipId().equals("initial"),
            "a bad value of another key does not damage the override; a missing flip id reads as initial");
      settings(world, OWNER, "{\"autonomousModeFlipId\":5}");
      read = Player2NpcOwnerSettingsReader.autonomyOverride(world, OWNER);
      check(!read.unreadable() && read.value() == null && read.flipId().equals("initial"),
            "a flip id that is not a text reads as initial");
   }

   private static void aDeletedSettingsFileCountsAsNeverSaved(Path root) throws Exception {
      Path world = world(root);
      Path file = settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}");
      autonomy(world, OWNER, "c", "{\"schemaVersion\":1,\"enabled\":true,\"enabledFlipId\":\"initial\"}");
      AutonomySession session = new AutonomySession(world);
      check(session.effective(OWNER, "c") && session.effective(OWNER, "bare"), "override on");
      Files.delete(file);
      session.reload(OWNER, "bare");
      check(!session.effective(OWNER, "bare"), "never saved again: the starting value");
      check(session.effective(OWNER, "c"), "an own value from before the first flip counts again");
   }

   private static void theCardSwitchSavesTheValueWithTheCurrentFlipId(Path root) throws Exception {
      Path world = world(root);
      String settings = "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}";
      Path settingsFile = settings(world, OWNER, settings);
      AutonomySession session = new AutonomySession(world);
      check(session.giveOrder(OWNER, "c", CompanionDefaultState.HERO, PLACE, AutonomyRun.NONE) == UpdateResult.OK,
            "order");
      check(session.setOwn(OWNER, "c", false) == UpdateResult.OK, "switch off");
      CompanionAutonomy saved = CompanionAutonomyStore.read(world, OWNER, "c");
      check(Boolean.FALSE.equals(saved.enabled()) && "f1".equals(saved.enabledFlipId()) && saved.order() == null,
            "enabled with the current flip id, the order removed");
      check(!session.effective(OWNER, "c"), "the own value counts at once");
      check(!new AutonomySession(world).effective(OWNER, "c"), "and after a restart");
      check(text(settingsFile).equals(settings), "the switch does not write the settings");
      check(session.setOwn(OWNER, "../c", true) == UpdateResult.INVALID_VALUE
            && session.setOwn(null, "c", true) == UpdateResult.INVALID_VALUE, "no usable target");
   }

   private static void anOrderIsSavedWithStateFlipIdAndPlace(Path root) throws Exception {
      Path world = world(root);
      settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}");
      AutonomySession session = new AutonomySession(world);
      check(session.giveOrder(OWNER, "c", CompanionDefaultState.HERO, null, AutonomyRun.NONE)
            == UpdateResult.INVALID_VALUE, "guard needs a place");
      check(session.giveOrder(OWNER, "c", CompanionDefaultState.HERO, PLACE, AutonomyRun.NONE) == UpdateResult.OK,
            "guard");
      AutonomyOrder order = new AutonomySession(world).order(OWNER, "c").orElse(null);
      check(order != null && order.state() == CompanionDefaultState.HERO && order.flipId().equals("f1")
            && order.anchor().equals(PLACE), "state, flip id and place survive a restart");
      try (Stream<Path> files = Files.list(Player2NpcPersistencePaths.autonomyFile(world, OWNER, "c").getParent())) {
         check(files.map(path -> path.getFileName().toString()).toList().equals(List.of("autonomy.json")),
               "an order writes autonomy.json only, never behavior.json");
      }
      check(session.giveOrder(OWNER, "c", CompanionDefaultState.HERO, ELSEWHERE, AutonomyRun.NONE)
            == UpdateResult.OK, "same order again");
      check(session.order(OWNER, "c").orElseThrow().anchor().equals(PLACE), "the guard place is kept");
      check(session.giveOrder(OWNER, "c", CompanionDefaultState.FOLLOW_OWNER, ELSEWHERE, AutonomyRun.NONE)
            == UpdateResult.OK, "follow");
      order = session.order(OWNER, "c").orElseThrow();
      check(order.state() == CompanionDefaultState.FOLLOW_OWNER && order.anchor() == null, "no place for follow");
      CompanionAutonomy saved = CompanionAutonomyStore.read(world, OWNER, "c");
      check(saved.enabled() == null && saved.order() != null, "enabled and order are both optional");

      settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f2\"}");
      session.ownerChanged(OWNER);
      check(session.order(OWNER, "c").isEmpty(), "a flip outdates the order without touching the file");
      check(CompanionAutonomyStore.read(world, OWNER, "c").order() != null, "the file is untouched");

      check(session.giveOrder(OWNER, "d", CompanionDefaultState.IDLE, null, AutonomyRun.NONE) == UpdateResult.OK,
            "order for another companion");
      check(session.setOwn(OWNER, "d", false) == UpdateResult.OK && session.order(OWNER, "d").isEmpty(),
            "no order while autonomy is off");
   }

   private static void anEndedOrderLeavesTheFile(Path root) throws Exception {
      Path world = world(root);
      settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}");
      AutonomySession session = new AutonomySession(world);
      Path file = Player2NpcPersistencePaths.autonomyFile(world, OWNER, "only");
      check(session.giveOrder(OWNER, "only", CompanionDefaultState.IDLE, null, AutonomyRun.NONE) == UpdateResult.OK,
            "order");
      check(session.removeOrder(OWNER, "only") && session.order(OWNER, "only").isEmpty(), "ended");
      check(Files.notExists(file), "a file with nothing left in it is deleted");
      check(!session.removeOrder(OWNER, "only"), "no order left to end");

      check(session.setOwn(OWNER, "both", true) == UpdateResult.OK, "own value");
      check(session.giveOrder(OWNER, "both", CompanionDefaultState.IDLE, null, AutonomyRun.NONE) == UpdateResult.OK,
            "order beside it");
      check(session.removeOrder(OWNER, "both"), "ended");
      CompanionAutonomy saved = CompanionAutonomyStore.read(world, OWNER, "both");
      check(saved.order() == null && Boolean.TRUE.equals(saved.enabled()), "the own value stays");
   }

   private static void aFailedWriteKeepsTheOldValue(Path root) throws Exception {
      Path world = world(root);
      settings(world, OWNER, "{\"autonomousModeOverride\":false,\"autonomousModeFlipId\":\"f1\"}");
      AutonomySession session = new AutonomySession(world);
      check(session.setOwn(OWNER, "c", true) == UpdateResult.OK && session.effective(OWNER, "c"), "on");
      // A folder with content where the file belongs: nothing can be moved over it.
      Path file = Player2NpcPersistencePaths.autonomyFile(world, OWNER, "c");
      Files.delete(file);
      Files.createDirectories(file);
      Files.writeString(file.resolve("x"), "x");
      check(session.setOwn(OWNER, "c", false) == UpdateResult.SAVE_FAILED, "save_failed");
      check(session.effective(OWNER, "c"), "the old value stays live");
   }

   private static void anOrderThatCannotBeSavedHoldsInMemory(Path root) throws Exception {
      Path world = world(root);
      settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}");
      AutonomySession session = new AutonomySession(world);
      // A read-only file can be read and not replaced, so the order cannot be written.
      check(session.setOwn(OWNER, "c", true) == UpdateResult.OK, "own value");
      Path kept = Player2NpcPersistencePaths.autonomyFile(world, OWNER, "c");
      check(kept.toFile().setWritable(false), "read-only");
      check(session.giveOrder(OWNER, "c", CompanionDefaultState.IDLE, null, AutonomyRun.NONE)
            == UpdateResult.SAVE_FAILED, "save_failed");
      Optional<AutonomyOrder> held = session.order(OWNER, "c");
      check(held.isPresent() && held.get().state() == CompanionDefaultState.IDLE, "the order holds anyway");
      session.reload(OWNER, "c");
      check(session.order(OWNER, "c").isPresent(), "also after the files are read again");
      check(kept.toFile().setWritable(true), "writable again");
      session.flushUnsaved(null);
      check(CompanionAutonomyStore.read(world, OWNER, "c").order() != null, "the write is tried again");

      check(session.setOwn(OWNER, "d", true) == UpdateResult.OK, "own value");
      Path other = Player2NpcPersistencePaths.autonomyFile(world, OWNER, "d");
      check(other.toFile().setWritable(false), "read-only");
      session.giveOrder(OWNER, "d", CompanionDefaultState.IDLE, null, AutonomyRun.NONE);
      check(session.order(OWNER, "d").isPresent(), "held in memory");
      session.ownerLeft(OWNER);
      check(session.order(OWNER, "d").isEmpty(), "until the owner leaves");
      check(other.toFile().setWritable(true), "writable again");

      // An order whose removal cannot be saved is over at once all the same.
      check(session.giveOrder(OWNER, "e", CompanionDefaultState.IDLE, null, AutonomyRun.NONE) == UpdateResult.OK,
            "order");
      Path file = Player2NpcPersistencePaths.autonomyFile(world, OWNER, "e");
      check(file.toFile().setWritable(false), "read-only");
      check(session.removeOrder(OWNER, "e"), "ended");
      session.reload(OWNER, "e");
      check(session.order(OWNER, "e").isEmpty(), "the old order does not come back");
      check(file.toFile().setWritable(true), "writable again");
      session.flushUnsaved(null);
      check(Files.notExists(file), "and the file follows");
   }

   private static void theSetupHoldIsKeptForEachOwner(Path root) throws Exception {
      AutonomySession session = new AutonomySession(world(root));
      check(!session.setupHeld(OWNER), "not held");
      session.setSetupHold(OWNER, true);
      session.setSetupHold(OWNER, true);
      check(session.setupHeld(OWNER) && !session.setupHeld(OTHER), "held before any companion, for that owner only");
      session.setSetupHold(OWNER, false);
      check(!session.setupHeld(OWNER), "one release is enough");
      session.setSetupHold(OWNER, true);
      session.ownerLeft(OWNER);
      check(!session.setupHeld(OWNER), "the owner leaving ends it");

      AutonomyPulse first = session.pulse(OWNER, "c");
      check(session.pulse(OWNER, "c") == first && session.pulse(OWNER, "d") != first, "one pulse per companion");
      session.forget(OWNER, "c");
      check(session.pulse(OWNER, "c") != first, "a deleted companion's pulse is gone");
      first = session.pulse(OWNER, "c");
      session.ownerLeft(OWNER);
      check(session.pulse(OWNER, "c") != first, "a returning owner gets a new pulse");
   }

   /** No tick runs between the change and {@code start}. */
   private static void autonomyThatEndsDropsAnAcceptedRunAtOnce(Path root) throws Exception {
      Path world = world(root);
      settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}");
      settings(world, OTHER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"g1\"}");

      AutonomySession session = new AutonomySession(world);
      Accepted card = accepted(session, OWNER, "card");
      check(session.setOwn(OWNER, "card", false) == UpdateResult.OK, "switch off");
      check(!card.pulse().start(card.own()), "card switch off: the accepted run does not start");
      check(card.pulse().start(card.asked()), "card switch off: a player's run still starts");

      Accepted first = accepted(session, OWNER, "first");
      Accepted second = accepted(session, OWNER, "second");
      Accepted other = accepted(session, OTHER, "first");
      settings(world, OWNER, "{\"autonomousModeOverride\":false,\"autonomousModeFlipId\":\"f2\"}");
      session.ownerChanged(OWNER);
      for (Accepted companion : List.of(first, second)) {
         check(!companion.pulse().start(companion.own()), "override off: the accepted run does not start");
         check(companion.pulse().start(companion.asked()), "override off: a player's run still starts");
      }
      check(other.pulse().start(other.own()), "the other owner's companion is left alone");

      Accepted deleted = accepted(session, OWNER, "deleted");
      Accepted kept = accepted(session, OWNER, "kept");
      session.forget(OWNER, "deleted");
      check(!deleted.pulse().start(deleted.own()), "forget: the accepted run does not start");
      check(kept.pulse().start(kept.own()), "forget leaves the other companions alone");

      Accepted left = accepted(session, OWNER, "left");
      Accepted stays = accepted(session, OTHER, "stays");
      session.ownerLeft(OWNER);
      check(!left.pulse().start(left.own()), "owner left: the accepted run does not start");
      check(stays.pulse().start(stays.own()), "another owner leaving changes nothing");

      Accepted mine = accepted(session, OWNER, "stopped");
      Accepted theirs = accepted(session, OTHER, "stopped");
      session.close();
      check(!mine.pulse().start(mine.own()) && !theirs.pulse().start(theirs.own()),
            "server stopped: no accepted run starts");
   }

   /** The order ends when a newer job is installed; only {@link AutonomyService} is asked to report the job's end. */
   private static void aFailedRemovalIsTriedAgainAtTheJobsEnd(Path root) throws Exception {
      Path world = world(root);
      settings(world, OWNER, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"f1\"}");
      AutonomySession session = new AutonomySession(world);
      AutonomyService.register(session);
      try {
         AutonomyPulse pulse = session.pulse(OWNER, "c");
         pulse.attach(new Object(), "minecraft:overworld");
         pulse.tick(0L, true, AutonomyHold.NONE, false, true);
         // An own value beside the order, so that ending the order rewrites the file, which read-only blocks.
         check(session.setOwn(OWNER, "c", true) == UpdateResult.OK, "own value");
         check(session.giveOrder(OWNER, "c", CompanionDefaultState.IDLE, null, playerRun(pulse)) == UpdateResult.OK,
               "order");
         Path file = Player2NpcPersistencePaths.autonomyFile(world, OWNER, "c");
         check(file.toFile().setWritable(false), "read-only");

         AutonomyRun job = playerRun(pulse);
         check(pulse.start(job), "the newer job starts");
         AutonomyService.jobInstalled(job);
         check(session.order(OWNER, "c").isEmpty(), "the order is over in memory");
         check(CompanionAutonomyStore.read(world, OWNER, "c").order() != null, "and still in the file");

         check(file.toFile().setWritable(true), "writable again");
         // Nothing asks for the order from here on, so the 5-second retry cannot be what writes the file.
         AutonomyService.ended(job, new CommandNote("mine dirt 3", OWNER, 20L, CommandNote.Result.DONE, ""));
         CompanionAutonomy saved = CompanionAutonomyStore.read(world, OWNER, "c");
         check(saved.order() == null && Boolean.TRUE.equals(saved.enabled()), "gone from the file at the job's end");
         check(new AutonomySession(world).order(OWNER, "c").isEmpty(), "also after a restart");

         // Written by hand, so a write by the session would show.
         String untouched = "{ \"schemaVersion\": 1, \"enabled\": true, \"enabledFlipId\": \"f1\" }";
         autonomy(world, OWNER, "c", untouched);
         AutonomyRun next = playerRun(pulse);
         AutonomyService.ended(next, new CommandNote("mine dirt 3", OWNER, 0L, CommandNote.Result.DONE, ""));
         AutonomyService.ended(AutonomyRun.NONE, null);
         check(text(file).equals(untouched), "no failed write, or no run: the file is left alone");
      } finally {
         AutonomyService.serverStopped(null);
      }
   }

   private static AutonomyRun playerRun(AutonomyPulse pulse) {
      return pulse.accept("mine dirt 3", OTHER, "B", "B", pulse.newRequest(), AutonomyPulse.TurnKind.PLAYER);
   }

   private record Accepted(AutonomyPulse pulse, AutonomyRun own, AutonomyRun asked) {
   }

   /** A companion that acts on its own, with a command of its own and one of a player, both accepted only. */
   private static Accepted accepted(AutonomySession session, UUID owner, String characterId) {
      AutonomyPulse pulse = session.pulse(owner, characterId);
      pulse.attach(new Object(), "minecraft:overworld");
      pulse.tick(0L, true, AutonomyHold.NONE, false, true);
      AutonomyRun own = pulse.accept("mine dirt 3", null, null, "A", 0L, AutonomyPulse.TurnKind.AUTONOMY);
      AutonomyRun asked = pulse.accept("mine dirt 3", owner, "B", "B", pulse.newRequest(),
            AutonomyPulse.TurnKind.PLAYER);
      check(!own.dropped() && !asked.dropped(), "both accepted");
      return new Accepted(pulse, own, asked);
   }

   private static Path world(Path root) throws IOException {
      return Files.createDirectory(root.resolve("world" + worlds++));
   }

   private static Path settings(Path world, UUID owner, String content) throws IOException {
      return write(Player2NpcPersistencePaths.userSettingsFile(world, owner), content);
   }

   private static Path autonomy(Path world, UUID owner, String characterId, String content) throws IOException {
      return write(Player2NpcPersistencePaths.autonomyFile(world, owner, characterId), content);
   }

   private static Path write(Path file, String content) throws IOException {
      Files.createDirectories(file.getParent());
      return Files.writeString(file, content, StandardCharsets.UTF_8);
   }

   private static String text(Path file) throws IOException {
      return Files.readString(file, StandardCharsets.UTF_8);
   }

   private static void deleteTree(Path root) throws IOException {
      try (Stream<Path> paths = Files.walk(root)) {
         for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
            path.toFile().setWritable(true);
            Files.deleteIfExists(path);
         }
      }
   }

   private static void check(boolean condition, String message) {
      if (!condition) {
         throw new AssertionError(message);
      }
   }
}
