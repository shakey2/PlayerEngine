package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.AutonomyFixture.require;

import com.player2.playerengine.chains.PlayerDefenseChain;
import com.player2.playerengine.eventbus.EventBus;
import com.player2.playerengine.eventbus.events.PlayerDamageEvent;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.core.Holder;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * Playtest 1 (owner decision 2026-12-24): the companion killed its owner after one hit. The real controller's
 * PlayerDefenseChain ignores damage from its own owner, compared by player UUID, also from the new Player object of a
 * respawned owner, on the direct path and on the swing scan. Another player's hits still count as before.
 */
public final class PlayerDefenseOwnerSelfTest {
    /** Made after the bootstrap: DamageType needs the registries. */
    private static Holder<DamageType> attack;

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        attack = Holder.direct(new DamageType("player", 0.1F));
        try {
            AssertionError failures = new AssertionError("Player defense owner checks failed");
            run(failures, "direct hits", PlayerDefenseOwnerSelfTest::ownerHitsAreIgnored);
            run(failures, "swing scan", PlayerDefenseOwnerSelfTest::respawnedOwnerIsSkippedBySwingScan);
            if (failures.getSuppressed().length != 0) throw failures;
            System.out.println("PlayerDefenseOwnerSelfTest: all checks passed");
        } finally {
            com.player2.playerengine.PlayerEngine.shutdownBackgroundExecutors();
        }
    }

    private interface Check { void run() throws Exception; }

    private static void run(AssertionError failures, String id, Check check) {
        try {
            check.run();
            System.out.println("PASS " + id);
        } catch (Exception | AssertionError problem) {
            System.out.println("FAIL " + id + ": " + problem);
            failures.addSuppressed(new AssertionError(id, problem));
        }
    }

    /** Direct hits: the owner, before and after a respawn, never counts. A stranger's second hit starts the defense. */
    private static void ownerHitsAreIgnored() throws Exception {
        try (var f = new AutonomyFixture()) {
            PlayerDefenseChain defense = defense(f);
            AutonomyFixture.Person respawned = person(f, f.owner.id, "Owner", 0);
            for (int i = 0; i < 3; i++) {
                hit(f, f.owner);
                hit(f, respawned);
            }
            require(targets(defense).isEmpty() && attacking(defense) == null,
                    "the owner's hits counted: " + targets(defense).keySet() + ", attacking " + attacking(defense));
            AutonomyFixture.Person stranger = person(f, UUID.randomUUID(), "Stranger", 0);
            hit(f, stranger);
            require(targets(defense).containsKey("Stranger") && attacking(defense) == null,
                    "another player's first hit is counted and starts nothing yet");
            hit(f, stranger);
            require("Stranger".equals(attacking(defense)),
                    "another player's second hit starts the defense, attacking " + attacking(defense));
        }
    }

    /**
     * Damage without a source: the scan of nearby players skips the owner's new object after a respawn, which an
     * object comparison missed, and still blames a stranger who looks at the companion.
     */
    private static void respawnedOwnerIsSkippedBySwingScan() throws Exception {
        try (var f = new AutonomyFixture()) {
            PlayerDefenseChain defense = defense(f);
            AutonomyFixture.Person respawned = person(f, f.owner.id, "Owner", -2);
            f.server.people.online.remove(f.owner);
            f.server.people.online.add(respawned);
            require(f.controller.getOwner() != respawned, "the controller still holds the old owner object");
            hit(f, null);
            require(targets(defense).isEmpty(), "the respawned owner was blamed: " + targets(defense).keySet());
            f.server.people.online.add(person(f, UUID.randomUUID(), "Stranger", -2));
            hit(f, null);
            require(targets(defense).containsKey("Stranger") && !targets(defense).containsKey("Owner"),
                    "the scan did not blame the stranger: " + targets(defense).keySet());
        }
    }

    /** A player 0 or 2 blocks in front of the companion (south of it, facing it), so the swing scan sees them. */
    private static AutonomyFixture.Person person(AutonomyFixture f, UUID id, String name, double z) throws Exception {
        AutonomyFixture.Person person = AutonomyFixture.allocate(AutonomyFixture.Person.class);
        person.world = f.world;
        person.id = id;
        person.name = name;
        person.lines = new CopyOnWriteArrayList<>();
        AutonomyFixture.position(person);
        AutonomyFixture.set(person, "position", new Vec3(0, 64, z));
        f.people.add(person);
        return person;
    }

    /** The production event of the damage mixin; a null attacker is damage without a source entity. */
    private static void hit(AutonomyFixture f, Entity attacker) {
        EventBus.publish(new PlayerDamageEvent(f.controller.getPlayer(),
                attacker == null ? new DamageSource(attack) : new DamageSource(attack, attacker), 1.0F));
    }

    private static PlayerDefenseChain defense(AutonomyFixture f) {
        return f.controller.getTaskRunner().getTaskChainsSnapshot().stream()
                .filter(PlayerDefenseChain.class::isInstance).map(PlayerDefenseChain.class::cast)
                .findFirst().orElseThrow(() -> new AssertionError("the controller has no PlayerDefenseChain"));
    }

    private static Map<?, ?> targets(PlayerDefenseChain defense) throws Exception {
        return (Map<?, ?>) field(defense, "damageTargets");
    }

    private static String attacking(PlayerDefenseChain defense) throws Exception {
        return (String) field(defense, "currentlyAttackingPlayer");
    }

    private static Object field(PlayerDefenseChain defense, String name) throws Exception {
        Field field = PlayerDefenseChain.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(defense);
    }
}
