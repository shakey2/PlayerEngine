package com.player2.playerengine.tasks.state;

import com.player2.playerengine.state.HeroGuardTether;
import net.minecraft.world.phys.Vec3;

/** Pure HERO soft/hard boundary and cadence rules. */
public final class HeroGuardRuntimePolicy {
    public static final double SOFT_RADIUS = HeroGuardTether.SOFT_RADIUS;
    public static final double HARD_RADIUS = HeroGuardTether.HARD_RADIUS;
    public static final int SOFT_SCAN_INTERVAL_TICKS = 4;
    public static final double RETURN_PROGRESS_WINDOW_SECONDS = 6.0D;
    public static final double RETURN_MIN_PROGRESS_BLOCKS = 0.1D;
    public static final int RETURN_FAILED_WINDOW_LIMIT = 4;
    public static final long RETURN_RETRY_BACKOFF_TICKS = 100L;

    private HeroGuardRuntimePolicy() { }

    public static boolean insideSoft(HeroGuardTether.AnchorPosition anchor, Vec3 point) {
        return distanceSq(anchor, point) <= SOFT_RADIUS * SOFT_RADIUS;
    }

    public static boolean insideHard(HeroGuardTether.AnchorPosition anchor, Vec3 point) {
        return distanceSq(anchor, point) <= HARD_RADIUS * HARD_RADIUS;
    }

    public static double distanceSq(HeroGuardTether.AnchorPosition anchor, Vec3 point) {
        if (anchor == null || point == null) return Double.POSITIVE_INFINITY;
        double dx = point.x - anchor.x();
        double dy = point.y - anchor.y();
        double dz = point.z - anchor.z();
        return dx * dx + dy * dy + dz * dz;
    }
}
