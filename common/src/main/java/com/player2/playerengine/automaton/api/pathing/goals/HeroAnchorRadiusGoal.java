package com.player2.playerengine.automaton.api.pathing.goals;

import com.player2.playerengine.state.HeroGuardTether;
import com.player2.playerengine.tasks.state.HeroGuardGeometry;
import net.minecraft.core.BlockPos;

import java.util.Objects;

/** Exact-anchor return goal; node admission uses the shared 3D bottom-center metric. */
public final class HeroAnchorRadiusGoal implements Goal {
    private final HeroGuardTether.AnchorPosition anchor;
    private final double radius;

    public HeroAnchorRadiusGoal(HeroGuardTether.AnchorPosition anchor, double radius) {
        this.anchor = Objects.requireNonNull(anchor, "anchor");
        if (!Double.isFinite(radius) || radius < 0.0D) throw new IllegalArgumentException("radius");
        this.radius = radius;
    }

    public HeroGuardTether.AnchorPosition anchor() { return this.anchor; }
    public double radius() { return this.radius; }

    @Override
    public boolean isInGoal(int x, int y, int z) {
        return HeroGuardGeometry.returnDistanceSq(this.anchor, new BlockPos(x, y, z)) <= this.radius * this.radius;
    }

    @Override
    public double heuristic(int x, int y, int z) {
        return HeroGuardGeometry.returnDistanceSq(this.anchor, new BlockPos(x, y, z));
    }
}
