package com.player2.playerengine.autonomy;

import com.player2.playerengine.autonomy.AutonomyService.UpdateResult;
import com.player2.playerengine.player2api.Player2NpcOwnerSettingsReader;
import com.player2.playerengine.state.CompanionCharacterId;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.HeroGuardTether;
import com.player2.playerengine.util.Debug;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * What {@link AutonomyService} keeps for one running world: the starting value, each owner's override and setup hold,
 * and one pulse per companion. Files are read on first use and after a change, so asking costs no disk access.
 *
 * <p>An order whose write failed holds (or stays ended) in memory until the owner leaves or the server stops; the
 * write is tried again meanwhile.
 *
 * <p>It needs only the world folder, so the self-test drives it without a server. A pulse is never called while this
 * object's lock is held.
 */
final class AutonomySession {
   private record Key(UUID owner, String characterId) {
   }

   private static final class Companion {
      /** What the file says, or null until it is read. */
      private CompanionAutonomy own;
      private AutonomyPulse pulse;
      /** True while the file's order is not what counts: {@link #unsavedOrder} (null for none) counts instead. */
      private boolean unsaved;
      private AutonomyOrder unsavedOrder;
      private long retryAtNanos;
   }

   private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(5L);

   private final Path worldRoot;
   private boolean worldStart;
   private final Map<UUID, OwnerOverride> overrides = new HashMap<>();
   private final Map<UUID, Boolean> setupHolds = new HashMap<>();
   /** How often each owner's setup hold began, counted where it is set; never reset, also not when the owner leaves. */
   private final Map<UUID, Long> setupStarts = new HashMap<>();
   private final Map<Key, Companion> companions = new HashMap<>();

   AutonomySession(Path worldRoot) {
      this.worldRoot = worldRoot;
   }

   synchronized void setWorldStart(boolean value) {
      worldStart = value;
   }

   synchronized boolean worldStart() {
      return worldStart;
   }

   synchronized boolean effective(UUID owner, String characterId) {
      if (!valid(owner, characterId)) {
         return false;
      }
      return AutonomyPolicy.effective(override(owner), own(new Key(owner, characterId)), worldStart);
   }

   synchronized Optional<AutonomyOrder> order(UUID owner, String characterId) {
      if (!valid(owner, characterId)) {
         return Optional.empty();
      }
      Key key = new Key(owner, characterId);
      Companion companion = companion(key);
      if (companion.unsaved && System.nanoTime() - companion.retryAtNanos >= 0L) {
         retry(key, companion);
      }
      return effective(owner, characterId)
            ? AutonomyPolicy.activeOrder(override(owner), own(key)) : Optional.empty();
   }

   synchronized AutonomyPulse pulse(UUID owner, String characterId) {
      if (!valid(owner, characterId)) {
         return new AutonomyPulse();
      }
      Companion companion = companion(new Key(owner, characterId));
      if (companion.pulse == null) {
         companion.pulse = new AutonomyPulse();
      }
      return companion.pulse;
   }

   synchronized void reload(UUID owner, String characterId) {
      if (!valid(owner, characterId)) {
         return;
      }
      overrides.remove(owner);
      companion(new Key(owner, characterId)).own = null;
   }

   /** After the override was saved: it ends every stop and order of this owner's companions. */
   void ownerChanged(UUID owner) {
      List<AutonomyPulse> on = new ArrayList<>();
      List<AutonomyPulse> all = new ArrayList<>();
      List<AutonomyPulse> off = new ArrayList<>();
      synchronized (this) {
         overrides.remove(owner);
         companions.forEach((key, companion) -> {
            if (!key.owner().equals(owner)) {
               return;
            }
            companion.own = null;
            // The flip ended every order, saved or not.
            companion.unsaved = false;
            if (companion.pulse != null) {
               all.add(companion.pulse);
               (effective(key.owner(), key.characterId()) ? on : off).add(companion.pulse);
            }
         });
      }
      all.forEach(AutonomyPulse::resumed);
      off.forEach(AutonomyPulse::switchedOff);
      on.forEach(pulse -> pulse.enter(AutonomyPulse.Entry.SWITCHED_ON));
   }

   UpdateResult setOwn(UUID owner, String characterId, boolean value) {
      AutonomyPulse pulse;
      synchronized (this) {
         if (!valid(owner, characterId)) {
            return UpdateResult.INVALID_VALUE;
         }
         // Read now, not from memory: the flip id written with the value must be the one on disk.
         OwnerOverride current = readOverride(owner);
         if (current.unreadable()) {
            overrides.put(owner, current);
            return UpdateResult.SETTINGS_UNREADABLE;
         }
         Path file = file(owner, characterId);
         CompanionAutonomy saved = new CompanionAutonomy(value, current.flipId(), null, CompanionAutonomy.State.CURRENT);
         if (!CompanionAutonomyStore.write(file, saved)) {
            return UpdateResult.SAVE_FAILED;
         }
         overrides.put(owner, current);
         Companion companion = companion(new Key(owner, characterId));
         companion.own = saved;
         companion.unsaved = false;
         pulse = companion.pulse;
      }
      if (pulse != null) {
         pulse.resumed();
         if (value) {
            pulse.enter(AutonomyPulse.Entry.SWITCHED_ON);
         } else {
            pulse.switchedOff();
         }
      }
      return UpdateResult.OK;
   }

   UpdateResult giveOrder(UUID owner, String characterId, CompanionDefaultState state, HeroGuardTether anchor,
                          AutonomyRun by) {
      AutonomyPulse pulse;
      UpdateResult result = UpdateResult.OK;
      synchronized (this) {
         if (!valid(owner, characterId) || state == null || by == null
               || state == CompanionDefaultState.HERO
               && (anchor == null || anchor.anchorState() != HeroGuardTether.AnchorState.RESOLVED)) {
            return UpdateResult.INVALID_VALUE;
         }
         OwnerOverride current = readOverride(owner);
         if (current.unreadable()) {
            overrides.put(owner, current);
            return UpdateResult.SETTINGS_UNREADABLE;
         }
         Key key = new Key(owner, characterId);
         Companion companion = companion(key);
         CompanionAutonomy disk = CompanionAutonomyStore.read(file(owner, characterId));
         // A damaged file is replaced by the switch only: an order here would drop it and could switch autonomy on.
         if (disk.state() == CompanionAutonomy.State.UNREADABLE || disk.state() == CompanionAutonomy.State.NEWER) {
            companion.own = disk;
            return UpdateResult.SAVE_FAILED;
         }
         companion.own = disk;
         Optional<AutonomyOrder> active = AutonomyPolicy.activeOrder(current, own(key));
         // The same order again changes nothing, so a guard keeps its place.
         AutonomyOrder order = active.isPresent() && active.get().state() == state ? active.get()
               : new AutonomyOrder(state, current.flipId(), state == CompanionDefaultState.HERO ? anchor : null);
         if (!order.equals(disk.order()) && !save(key, companion, disk, order)) {
            result = UpdateResult.SAVE_FAILED;
         } else {
            companion.unsaved = false;
         }
         overrides.put(owner, current);
         pulse = pulse(owner, characterId);
      }
      pulse.ordered(by);
      return result;
   }

   /** A job ended the order hold of this pulse's companion: the order leaves its file, without an entry. */
   synchronized void removeOrderOf(AutonomyPulse pulse) {
      List<Key> keys = new ArrayList<>();
      companions.forEach((key, companion) -> {
         if (companion.pulse == pulse) {
            keys.add(key);
         }
      });
      keys.forEach(key -> removeOrder(key.owner(), key.characterId()));
   }

   void endOrder(UUID owner, String characterId) {
      AutonomyPulse pulse;
      synchronized (this) {
         if (!removeOrder(owner, characterId)) {
            return;
         }
         pulse = companion(new Key(owner, characterId)).pulse;
      }
      if (pulse != null) {
         pulse.enter(AutonomyPulse.Entry.HOLD_ENDED);
      }
   }

   /** True if there was an order and it no longer counts. Other values in the file stay. */
   synchronized boolean removeOrder(UUID owner, String characterId) {
      if (!valid(owner, characterId)) {
         return false;
      }
      Key key = new Key(owner, characterId);
      Companion companion = companion(key);
      CompanionAutonomy disk = CompanionAutonomyStore.read(file(owner, characterId));
      companion.own = disk;
      if (own(key).order() == null) {
         return false;
      }
      if (disk.state() == CompanionAutonomy.State.UNREADABLE || disk.state() == CompanionAutonomy.State.NEWER) {
         // Never write over such a file here; the order is over in memory only.
         companion.unsaved = true;
         companion.unsavedOrder = null;
         companion.retryAtNanos = System.nanoTime() + RETRY_NANOS;
      } else if (disk.order() == null) {
         companion.unsaved = false;
      } else {
         save(key, companion, disk, null);
      }
      return true;
   }

   /** Writes the file with this order; on failure the order counts from memory and false is returned. */
   private boolean save(Key key, Companion companion, CompanionAutonomy disk, AutonomyOrder order) {
      CompanionAutonomy after = new CompanionAutonomy(disk.enabled(), disk.enabledFlipId(), order,
            CompanionAutonomy.State.CURRENT);
      if (CompanionAutonomyStore.write(file(key.owner(), key.characterId()), after)) {
         companion.own = after;
         companion.unsaved = false;
         return true;
      }
      companion.unsaved = true;
      companion.unsavedOrder = order;
      companion.retryAtNanos = System.nanoTime() + RETRY_NANOS;
      return false;
   }

   private void retry(Key key, Companion companion) {
      CompanionAutonomy disk = CompanionAutonomyStore.read(file(key.owner(), key.characterId()));
      if (disk.state() == CompanionAutonomy.State.UNREADABLE || disk.state() == CompanionAutonomy.State.NEWER) {
         companion.retryAtNanos = System.nanoTime() + RETRY_NANOS;
         return;
      }
      save(key, companion, disk, companion.unsavedOrder);
   }

   /** A job of this pulse's companion ended: a write that failed before is tried again, without waiting. */
   synchronized void retryUnsavedOf(AutonomyPulse pulse) {
      companions.forEach((key, companion) -> {
         if (companion.unsaved && companion.pulse == pulse) {
            retry(key, companion);
         }
      });
   }

   /** The last try for what could not be written, before it is forgotten. */
   synchronized void flushUnsaved(UUID owner) {
      companions.forEach((key, companion) -> {
         if (companion.unsaved && (owner == null || key.owner().equals(owner))) {
            retry(key, companion);
         }
      });
   }

   synchronized boolean setupHeld(UUID owner) {
      return owner != null && setupHolds.containsKey(owner);
   }

   /**
    * How often the owner's setup hold has begun (round 5). A change between two moments means it held in between, also
    * when it opened and closed between two pulse ticks.
    */
   synchronized long setupStarts(UUID owner) {
      return owner == null ? 0L : setupStarts.getOrDefault(owner, 0L);
   }

   void setSetupHold(UUID owner, boolean held) {
      List<AutonomyPulse> released = new ArrayList<>();
      synchronized (this) {
         if (owner == null) {
            return;
         }
         if (held) {
            if (setupHolds.put(owner, Boolean.TRUE) == null) {
               setupStarts.merge(owner, 1L, Long::sum);
            }
         } else if (setupHolds.remove(owner) != null) {
            companions.forEach((key, companion) -> {
               if (key.owner().equals(owner) && companion.pulse != null) {
                  released.add(companion.pulse);
               }
            });
         }
      }
      released.forEach(pulse -> pulse.enter(AutonomyPulse.Entry.HOLD_ENDED));
   }

   void forget(UUID owner, String characterId) {
      Companion removed;
      synchronized (this) {
         if (owner == null || characterId == null) {
            return;
         }
         removed = companions.remove(new Key(owner, characterId));
      }
      if (removed != null && removed.pulse != null) {
         removed.pulse.switchedOff();
      }
   }

   void ownerLeft(UUID owner) {
      List<AutonomyPulse> removed;
      synchronized (this) {
         if (owner == null) {
            return;
         }
         flushUnsaved(owner);
         overrides.remove(owner);
         setupHolds.remove(owner);
         removed = removeCompanions(owner);
      }
      removed.forEach(AutonomyPulse::switchedOff);
   }

   /** The world stops: the last try for what could not be written, then every pulse is removed. */
   void close() {
      List<AutonomyPulse> removed;
      synchronized (this) {
         flushUnsaved(null);
         removed = removeCompanions(null);
      }
      removed.forEach(AutonomyPulse::switchedOff);
   }

   /** Takes out this owner's companions, or all for null, and returns their pulses. */
   private List<AutonomyPulse> removeCompanions(UUID owner) {
      List<AutonomyPulse> pulses = new ArrayList<>();
      companions.entrySet().removeIf(entry -> {
         if (owner != null && !entry.getKey().owner().equals(owner)) {
            return false;
         }
         if (entry.getValue().pulse != null) {
            pulses.add(entry.getValue().pulse);
         }
         return true;
      });
      return pulses;
   }

   private static boolean valid(UUID owner, String characterId) {
      return owner != null && CompanionCharacterId.isValid(characterId);
   }

   private OwnerOverride override(UUID owner) {
      return overrides.computeIfAbsent(owner, this::readOverride);
   }

   private OwnerOverride readOverride(UUID owner) {
      return Player2NpcOwnerSettingsReader.autonomyOverride(worldRoot, owner);
   }

   private Companion companion(Key key) {
      return companions.computeIfAbsent(key, ignored -> new Companion());
   }

   /** What counts for this companion: the file, with an unsaved order or removal on top. */
   private CompanionAutonomy own(Key key) {
      Companion companion = companion(key);
      if (companion.own == null) {
         companion.own = CompanionAutonomyStore.read(file(key.owner(), key.characterId()));
      }
      CompanionAutonomy disk = companion.own;
      return companion.unsaved
            ? new CompanionAutonomy(disk.enabled(), disk.enabledFlipId(), companion.unsavedOrder, disk.state())
            : disk;
   }

   private Path file(UUID owner, String characterId) {
      return CompanionAutonomyStore.fileOrNull(worldRoot, owner, characterId);
   }
}
