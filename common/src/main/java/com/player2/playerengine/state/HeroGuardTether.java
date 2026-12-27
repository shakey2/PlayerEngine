package com.player2.playerengine.state;

import net.minecraft.resources.ResourceLocation;

import java.util.Objects;
import java.util.Optional;

/** Durable HERO guard anchor.  This record is deliberately independent of runtime activity. */
public record HeroGuardTether(
        AnchorState anchorState,
        Optional<String> dimension,
        Optional<AnchorPosition> position,
        double softRadius,
        double hardRadius) {

    public static final double SOFT_RADIUS = 16.0D;
    public static final double HARD_RADIUS = 24.0D;
    public static final int MAX_DIMENSION_TOKEN_CHARS = 256;
    public static final double MAX_ABS_ANCHOR_COORDINATE = 30_000_000.0D;

    public enum AnchorState { PENDING, RESOLVED }

    public record AnchorPosition(double x, double y, double z) {
        public AnchorPosition {
            requireCoordinate(x, "x");
            requireCoordinate(y, "y");
            requireCoordinate(z, "z");
        }

        public boolean equalsExact(AnchorPosition other) {
            return other != null && Double.doubleToLongBits(this.x) == Double.doubleToLongBits(other.x)
                    && Double.doubleToLongBits(this.y) == Double.doubleToLongBits(other.y)
                    && Double.doubleToLongBits(this.z) == Double.doubleToLongBits(other.z);
        }

        private static void requireCoordinate(double value, String name) {
            if (!Double.isFinite(value) || Math.abs(value) > MAX_ABS_ANCHOR_COORDINATE) {
                throw new IllegalArgumentException("invalid HERO anchor " + name);
            }
        }
    }

    public HeroGuardTether {
        anchorState = Objects.requireNonNull(anchorState, "anchorState");
        dimension = dimension == null ? Optional.empty() : dimension;
        position = position == null ? Optional.empty() : position;
        if (softRadius != SOFT_RADIUS || hardRadius != HARD_RADIUS) {
            throw new IllegalArgumentException("HERO radii are fixed for schema v2");
        }
        if (anchorState == AnchorState.PENDING) {
            if (dimension.isPresent() || position.isPresent()) {
                throw new IllegalArgumentException("PENDING HERO tether cannot contain an anchor");
            }
        } else {
            String token = dimension.orElseThrow(() -> new IllegalArgumentException("RESOLVED dimension missing"));
            if (token.length() > MAX_DIMENSION_TOKEN_CHARS || ResourceLocation.tryParse(token) == null) {
                throw new IllegalArgumentException("invalid HERO dimension");
            }
            position.orElseThrow(() -> new IllegalArgumentException("RESOLVED position missing"));
        }
    }

    public static HeroGuardTether pending() {
        return new HeroGuardTether(AnchorState.PENDING, Optional.empty(), Optional.empty(),
                SOFT_RADIUS, HARD_RADIUS);
    }

    public static HeroGuardTether resolved(String dimension, AnchorPosition position) {
        return new HeroGuardTether(AnchorState.RESOLVED, Optional.of(Objects.requireNonNull(dimension, "dimension")),
                Optional.of(Objects.requireNonNull(position, "position")), SOFT_RADIUS, HARD_RADIUS);
    }

    private static void requireCoordinate(double value, String name) {
        AnchorPosition.requireCoordinate(value, name);
    }
}
