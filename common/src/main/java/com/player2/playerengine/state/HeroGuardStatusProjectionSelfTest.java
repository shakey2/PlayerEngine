package com.player2.playerengine.state;

import com.player2.playerengine.state.HeroGuardView.HeroGuardActivity;

import java.util.Map;
import java.util.Optional;

/** Pure status matrix and egress-bound checks. */
public final class HeroGuardStatusProjectionSelfTest {
    private HeroGuardStatusProjectionSelfTest() { }

    public static void runAll() {
        testAuthoritativeProjectionMatrix();
        testFlatAgentStatusEncodingAndBounds();
    }

    public static void testAuthoritativeProjectionMatrix() {
        CompanionDefaultStateView pendingUnbound = view(CompanionDefaultExecutionStatus.UNLOADED,
                HeroGuardTether.pending(), HeroGuardActivity.PENDING_ANCHOR,
                Optional.of("HERO_ANCHOR_PENDING"));
        assertProjection(pendingUnbound, HeroGuardActivity.PENDING_ANCHOR, "HERO_ANCHOR_PENDING", false);
        CompanionDefaultStateView pendingBound = view(CompanionDefaultExecutionStatus.APPLY_PENDING,
                HeroGuardTether.pending(), HeroGuardActivity.PENDING_ANCHOR,
                Optional.of("HERO_ANCHOR_PENDING"));
        assertProjection(pendingBound, HeroGuardActivity.PENDING_ANCHOR, "HERO_ANCHOR_PENDING", false);

        HeroGuardTether resolved = HeroGuardTether.resolved("minecraft:overworld",
                new HeroGuardTether.AnchorPosition(-0.1D, 64.9D, 3.2D));
        assertProjection(view(CompanionDefaultExecutionStatus.UNLOADED, resolved, HeroGuardActivity.INACTIVE,
                Optional.empty()), HeroGuardActivity.INACTIVE, null, true);
        assertProjection(view(CompanionDefaultExecutionStatus.STOPPED, resolved, HeroGuardActivity.INACTIVE,
                Optional.empty()), HeroGuardActivity.INACTIVE, null, true);
        assertProjection(view(CompanionDefaultExecutionStatus.APPLY_FAILED, resolved,
                HeroGuardActivity.APPLY_FAILED, Optional.of("POLICY_REVISION_CONFLICT")),
                HeroGuardActivity.APPLY_FAILED, "POLICY_REVISION_CONFLICT", true);
        assertProjection(view(CompanionDefaultExecutionStatus.APPLY_FAILED, resolved,
                HeroGuardActivity.APPLY_FAILED, Optional.of("LIVE_APPLY_FAILED")),
                HeroGuardActivity.APPLY_FAILED, "LIVE_APPLY_FAILED", true);
        assertProjection(view(CompanionDefaultExecutionStatus.DEFERRED_FOREGROUND, resolved,
                HeroGuardActivity.DEFERRED_FOREGROUND, Optional.empty()),
                HeroGuardActivity.DEFERRED_FOREGROUND, null, true);
        assertProjection(view(CompanionDefaultExecutionStatus.PREEMPTED_SAFETY, resolved,
                HeroGuardActivity.PREEMPTED_SAFETY, Optional.empty()),
                HeroGuardActivity.PREEMPTED_SAFETY, null, true);
        assertProjection(view(CompanionDefaultExecutionStatus.APPLY_PENDING, resolved,
                HeroGuardActivity.DIMENSION_MISMATCH, Optional.of("HERO_DIMENSION_MISMATCH")),
                HeroGuardActivity.DIMENSION_MISMATCH, "HERO_DIMENSION_MISMATCH", true);
        assertProjection(view(CompanionDefaultExecutionStatus.ACTIVE_HERO, resolved,
                HeroGuardActivity.WATCHING, Optional.empty()), HeroGuardActivity.WATCHING, null, true);
        assertProjection(view(CompanionDefaultExecutionStatus.ACTIVE_HERO, resolved,
                HeroGuardActivity.RETURNING, Optional.of("HERO_HARD_TETHER_RETURN")),
                HeroGuardActivity.RETURNING, "HERO_HARD_TETHER_RETURN", true);
        assertProjection(view(CompanionDefaultExecutionStatus.ACTIVE_HERO, resolved,
                HeroGuardActivity.RETURN_BACKOFF, Optional.of("HERO_RETURN_BLOCKED")),
                HeroGuardActivity.RETURN_BACKOFF, "HERO_RETURN_BLOCKED", true);
        CompanionDefaultStateView pursuing = view(CompanionDefaultExecutionStatus.ACTIVE_HERO, resolved,
                HeroGuardActivity.PURSUING, Optional.of("HERO_HARD_TETHER_RETURN"));
        Map<String, String> flat = HeroGuardStatusProjection.project(pursuing);
        require(flat.get("heroGuardAnchorBlock").equals("-1 64 3"), "negative/fractional block projection drifted");
        require(flat.get("heroGuardActivity").equals("PURSUING"), "activity projection drifted");
        require(flat.get("heroGuardSoftRadius").equals("16.0") && flat.get("heroGuardHardRadius").equals("24.0"),
                "fixed radius encoding drifted");

        Map<String, String> nonHero = HeroGuardStatusProjection.project(new CompanionDefaultStateView(
                CompanionDefaultState.IDLE, CompanionDefaultExecutionStatus.ACTIVE_IDLE, 4L,
                Optional.empty()));
        require(nonHero.keySet().stream().noneMatch(key -> key.startsWith("heroGuard")),
                "non-HERO projection exposed HERO fields");
    }

    public static void testFlatAgentStatusEncodingAndBounds() {
        require(HeroGuardStatusProjection.isAllowedReason("HERO_SCAN_UNAVAILABLE"), "known reason rejected");
        require(!HeroGuardStatusProjection.isAllowedReason("RAW_EXTERNAL_TEXT"), "unknown reason accepted");
        CompanionDefaultStateView view = view(CompanionDefaultExecutionStatus.APPLY_PENDING,
                HeroGuardTether.pending(), HeroGuardActivity.PENDING_ANCHOR,
                Optional.of("RAW_EXTERNAL_TEXT"));
        require(!HeroGuardStatusProjection.project(view).containsKey("defaultStateReason"),
                "unallowlisted reason escaped projection");
        require(HeroGuardStatusProjection.project(view).get("defaultStateRevision").equals("7"),
                "revision formatting drifted");
        require(HeroGuardStatusProjection.project(view).keySet().stream()
                        .noneMatch(key -> key.contains("Uuid") || key.contains("Name") || key.contains("Log")),
                "flat projection exposed identity or diagnostic fields");
    }

    private static CompanionDefaultStateView view(CompanionDefaultExecutionStatus status,
                                                   HeroGuardTether tether, HeroGuardActivity activity,
                                                   Optional<String> reason) {
        return new CompanionDefaultStateView(CompanionDefaultState.HERO,
                status, 7L, reason,
                Optional.of(new HeroGuardView(tether, activity, reason)));
    }

    private static void assertProjection(CompanionDefaultStateView view, HeroGuardActivity activity,
                                         String reason, boolean resolved) {
        Map<String, String> flat = HeroGuardStatusProjection.project(view);
        require(flat.get("heroGuardActivity").equals(activity.name()),
                "projection activity matrix drifted for " + activity);
        if (reason == null) {
            require(!flat.containsKey("defaultStateReason"),
                    "projection exposed a cleared runtime reason for " + activity);
        } else {
            require(flat.get("defaultStateReason").equals(reason),
                    "projection reason matrix drifted for " + activity);
        }
        require(resolved == flat.containsKey("heroGuardDimension")
                        && resolved == flat.containsKey("heroGuardAnchorBlock"),
                "projection coordinate visibility drifted for " + activity);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
