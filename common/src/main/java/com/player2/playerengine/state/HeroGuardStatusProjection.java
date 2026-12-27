package com.player2.playerengine.state;

import net.minecraft.core.BlockPos;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Bounded flat status projection; no identity, diagnostics, files, or raw external text. */
public final class HeroGuardStatusProjection {
    private static final Set<String> ALLOWED_REASONS = Set.of(
            "MISSING_STATE", "CORRUPT_STATE", "NEWER_SCHEMA", "SAVE_FAILED", "SERVICE_CLOSED",
            "IDENTITY_CONFLICT", "MIGRATION_UNREPRESENTABLE", "MIGRATION_SAVE_FAILED", "STALE_REVISION",
            "NO_CANONICAL_BINDING", "BINDING_MISMATCH", "BINDING_PRESENT", "LIVE_APPLY_FAILED",
            "LIVE_APPLY_PENDING", "POLICY_REVISION_CONFLICT", "WRONG_THREAD_RETRY_REQUIRED",
            "WRONG_THREAD_RETRY_QUEUED", "WRONG_THREAD_RETRY_FAILED", "REVISION_EXHAUSTED",
            "HERO_ANCHOR_PENDING", "HERO_PENDING_SAVE_RETRY", "HERO_ANCHOR_INVALID",
            "HERO_DIMENSION_MISMATCH", "HERO_SCAN_WRONG_THREAD", "HERO_SCAN_UNAVAILABLE",
            "HERO_TARGET_LOST", "HERO_TARGET_UNREACHABLE", "HERO_HARD_TETHER_RETURN", "HERO_RETURN_BLOCKED");

    private HeroGuardStatusProjection() { }

    public static Map<String, String> project(CompanionDefaultStateView view) {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        result.put("desiredDefaultState", view.desiredState().name());
        result.put("defaultStateExecution", view.executionStatus().name());
        result.put("defaultStateRevision", Long.toString(Math.max(0L, view.persistenceRevision())));
        view.controlledReasonToken().filter(ALLOWED_REASONS::contains)
                .ifPresent(reason -> result.put("defaultStateReason", reason));
        if (view.desiredState() != CompanionDefaultState.HERO || view.heroGuardView().isEmpty()) return result;
        HeroGuardView hero = view.heroGuardView().orElseThrow();
        if (!result.containsKey("defaultStateReason")) {
            hero.controlledReasonToken().filter(ALLOWED_REASONS::contains)
                    .ifPresent(reason -> result.put("defaultStateReason", reason));
        }
        HeroGuardTether tether = hero.tether();
        result.put("heroGuardAnchorState", tether.anchorState().name());
        result.put("heroGuardSoftRadius", "16.0");
        result.put("heroGuardHardRadius", "24.0");
        result.put("heroGuardActivity", hero.activity().name());
        if (tether.anchorState() == HeroGuardTether.AnchorState.RESOLVED) {
            result.put("heroGuardDimension", tether.dimension().orElseThrow());
            HeroGuardTether.AnchorPosition position = tether.position().orElseThrow();
            BlockPos block = BlockPos.containing(position.x(), position.y(), position.z());
            result.put("heroGuardAnchorBlock", block.getX() + " " + block.getY() + " " + block.getZ());
        }
        return result;
    }

    public static boolean isAllowedReason(String token) {
        return token != null && ALLOWED_REASONS.contains(token);
    }
}
