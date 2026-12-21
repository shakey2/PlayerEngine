package com.player2.playerengine.player2api.status;

import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitRequest;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitResult;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingSnapshot;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingStatePort;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Pure projection checks for the bounded enchanting level status field. */
public final class AgentStatusSelfTest {
    private static final UUID STATE_GENERATION =
            UUID.fromString("00000000-0000-0000-0000-000000000011");

    private AgentStatusSelfTest() {
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("AgentStatusSelfTest: all checks passed");
    }

    public static void runAll() {
        assert "16".equals(AgentStatus.projectEnchantingExperienceLevel(Optional.of(
                port(new CompanionEnchantingSnapshot(
                        CompanionEnchantingSnapshot.Availability.AVAILABLE,
                        STATE_GENERATION, 3L, 16, 7)))));
        assert "unavailable".equals(AgentStatus.projectEnchantingExperienceLevel(Optional.empty()));
        assert "unavailable".equals(AgentStatus.projectEnchantingExperienceLevel(Optional.of(
                port(CompanionEnchantingSnapshot.unavailable()))));
        assert "unavailable".equals(AgentStatus.projectEnchantingExperienceLevel(Optional.of(
                port(new CompanionEnchantingSnapshot(
                        CompanionEnchantingSnapshot.Availability.RECOVERY_PENDING,
                        null, 4L, 16, 7)))));
        assert "unavailable".equals(AgentStatus.projectEnchantingExperienceLevel(Optional.of(
                new CompanionEnchantingStatePort() {
                    @Override
                    public CompanionEnchantingSnapshot snapshot() {
                        throw new IllegalStateException("fixture failure");
                    }

                    @Override
                    public CompanionEnchantingCommitResult commit(CompanionEnchantingCommitRequest request) {
                        return CompanionEnchantingCommitResult.rejected(
                                STATE_GENERATION, CompanionEnchantingCommitResult.FailureReason.UNAVAILABLE);
                    }
                })));
        assert "17".equals(AgentStatus.projectEnchantingExperienceLevel(Optional.of(
                port(new CompanionEnchantingSnapshot(
                        CompanionEnchantingSnapshot.Availability.AVAILABLE,
                        STATE_GENERATION, 5L, 17, 8)))));
        activeEffectsOmittedWhenNone();
        activeEffectsStableOrder();
        activeEffectsCappedToLimit();
        secondsRounding();
    }

    private static AgentStatus.EffectView effect(String id, int ticks) {
        return new AgentStatus.EffectView(id, ticks, false);
    }

    private static void activeEffectsOmittedWhenNone() {
        assert AgentStatus.projectActiveEffects(List.of()).isEmpty();
        assert AgentStatus.projectActiveEffects(null).isEmpty();
    }

    private static void activeEffectsStableOrder() {
        AgentStatus.EffectView speed = effect("minecraft:speed", 600);
        AgentStatus.EffectView poison = effect("minecraft:poison", 80);
        AgentStatus.EffectView absorption = new AgentStatus.EffectView("minecraft:absorption", -1, true);
        String expected = "minecraft:absorption infinite, minecraft:poison 4s, minecraft:speed 30s";
        assert expected.equals(AgentStatus.projectActiveEffects(List.of(speed, poison, absorption)).orElse(null));
        assert expected.equals(AgentStatus.projectActiveEffects(List.of(absorption, speed, poison)).orElse(null));
    }

    private static void activeEffectsCappedToLimit() {
        List<AgentStatus.EffectView> twelve = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            twelve.add(effect("minecraft:e" + (char) ('a' + i), 100));
        }
        String capped = AgentStatus.projectActiveEffects(twelve).orElseThrow();
        assert capped.endsWith(", +4 more") : capped;
        assert capped.length() <= AgentStatus.MAX_ACTIVE_EFFECTS_CHARS;
        assert capped.split(", ").length == 9 : capped;

        String longId = "modid:" + "x".repeat(194);
        String cut = AgentStatus.projectActiveEffects(List.of(effect(longId, 20))).orElseThrow();
        assert cut.equals(longId.substring(0, AgentStatus.MAX_EFFECT_ID_CHARS) + " 1s") : cut;

        List<AgentStatus.EffectView> longIds = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            longIds.add(effect("m" + i + ":" + "y".repeat(80), 600));
        }
        String bounded = AgentStatus.projectActiveEffects(longIds).orElseThrow();
        assert bounded.length() <= AgentStatus.MAX_ACTIVE_EFFECTS_CHARS : bounded.length();
        int listed = bounded.substring(0, bounded.indexOf(", +")).split(", ").length;
        assert bounded.endsWith(", +" + (8 - listed) + " more") : bounded;
        assert listed < 8;
    }

    private static void secondsRounding() {
        assert "minecraft:speed 1s".equals(AgentStatus.projectActiveEffects(List.of(effect("minecraft:speed", 1))).orElse(null));
        assert "minecraft:speed 1s".equals(AgentStatus.projectActiveEffects(List.of(effect("minecraft:speed", 20))).orElse(null));
        assert "minecraft:speed 2s".equals(AgentStatus.projectActiveEffects(List.of(effect("minecraft:speed", 21))).orElse(null));
    }

    private static CompanionEnchantingStatePort port(CompanionEnchantingSnapshot snapshot) {
        return new CompanionEnchantingStatePort() {
            @Override
            public CompanionEnchantingSnapshot snapshot() {
                return snapshot;
            }

            @Override
            public CompanionEnchantingCommitResult commit(CompanionEnchantingCommitRequest request) {
                return CompanionEnchantingCommitResult.rejected(
                        STATE_GENERATION, CompanionEnchantingCommitResult.FailureReason.UNAVAILABLE);
            }
        };
    }
}
