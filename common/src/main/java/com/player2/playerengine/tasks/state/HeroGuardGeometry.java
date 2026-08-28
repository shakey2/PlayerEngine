package com.player2.playerengine.tasks.state;

import com.player2.playerengine.state.HeroGuardTether;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** One exact persisted-anchor/path-node distance metric shared by HERO and its return goal. */
public final class HeroGuardGeometry {
    private HeroGuardGeometry() { }

    public static double returnDistanceSq(HeroGuardTether.AnchorPosition anchor, BlockPos node) {
        if (anchor == null || node == null) return Double.POSITIVE_INFINITY;
        return returnDistanceSq(anchor, Vec3.atBottomCenterOf(node));
    }

    public static double returnDistanceSq(HeroGuardTether.AnchorPosition anchor, Vec3 node) {
        if (anchor == null || node == null) return Double.POSITIVE_INFINITY;
        double dx = node.x - anchor.x();
        double dy = node.y - anchor.y();
        double dz = node.z - anchor.z();
        return dx * dx + dy * dy + dz * dz;
    }

    public static boolean beginReturn(HeroGuardTether.AnchorPosition anchor, BlockPos node) {
        return returnDistanceSq(anchor, node) > 25.0D;
    }

    public static boolean arrived(HeroGuardTether.AnchorPosition anchor, BlockPos node) {
        return returnDistanceSq(anchor, node) <= 9.0D;
    }
}
