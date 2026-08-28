package com.player2.playerengine.player2api.status;

import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitRequest;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitResult;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingSnapshot;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingStatePort;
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
