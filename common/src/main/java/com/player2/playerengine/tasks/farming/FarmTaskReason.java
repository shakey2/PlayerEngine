package com.player2.playerengine.tasks.farming;

import java.util.Locale;

/** Shared bounded failure vocabulary for setup and harvest operations. */
public enum FarmTaskReason {
    NONE,
    ELLIEGPS_DISABLED,
    STORE_UNAVAILABLE,
    TYPE_CONFLICT,
    NO_SUITABLE_SITE,
    /** Cane-site search: the best site was safe except the source water could freeze. */
    NO_SITE_FREEZE_RISK,
    /** Cane-site search: soil, floor or nearby blocks were unsafe for the trench. */
    NO_SITE_UNSAFE_GROUND,
    /** Cane-site search: a container, unbreakable block or loose falling block was in the way. */
    NO_SITE_UNSAFE_OBSTRUCTION,
    /** Cane-site search: blocks above the cane rows could not be cleared. */
    NO_SITE_BLOCKED_HEADROOM,
    /** Cane-site search: other water or lava was in the way. */
    NO_SITE_WATER_CONFLICT,
    /** Cane-site search: every spot was inside a protected build or waypoint. */
    NO_SITE_PROTECTED,
    /** A light for a cold cane site could not be placed or did not light the water source. */
    LIGHT_NOT_PLACED,
    WATER_EVAPORATES,
    EXACT_SITE_UNSAFE_SUPPORT,
    EXACT_SITE_UNSAFE_OBSTRUCTION,
    EXACT_SITE_FLUID_CONFLICT,
    EXACT_SITE_CROP_CONFLICT,
    EXACT_SITE_REPAIR_LIMIT_EXCEEDED,
    EXACT_SITE_NO_SAFE_STANCE,
    EXACT_SITE_FREEZE_RISK,
    FREEZE_RISK,
    RESOURCE_TIMEOUT,
    RESOURCE_RETURN_FAILED,
    BUCKET_UNAVAILABLE,
    HOE_UNAVAILABLE,
    REPAIR_TOOL_UNAVAILABLE,
    DIRT_UNAVAILABLE,
    HOE_REACQUIRE_FAILED,
    WATER_SOURCE_NOT_FOUND,
    MANIFEST_DRIFT,
    CANE_RECOVERY_CONFLICT,
    INTERACTION_DENIED,
    WAYPOINT_JSON_FAILURE,
    FARM_NOT_FOUND,
    STALE_CENTER,
    SEARCH_SCAN_LIMIT,
    PARTIAL_DENIED,
    ALL_DENIED,
    SETUP_TIMEOUT,
    HARVEST_TIMEOUT,
    CHUNK_UNLOADED,
    DIMENSION_CHANGED,
    CANCELLED_OPERATOR,
    UNSUPPORTED_DATA,
    INTERNAL_CONTRACT_FAILURE;

    /**
     * Maps a {@link SugarCaneSitePlanner} rejection token to the reason reported to the player and
     * the model. Unknown or generic tokens keep the original {@link #NO_SUITABLE_SITE}.
     */
    public static FarmTaskReason forCaneSiteToken(String token) {
        if (token == null) {
            return NO_SUITABLE_SITE;
        }
        return switch (token) {
            case "freeze_risk" -> NO_SITE_FREEZE_RISK;
            case "unsafe_soil", "unsafe_floor" -> NO_SITE_UNSAFE_GROUND;
            case "unsafe_site" -> NO_SITE_UNSAFE_OBSTRUCTION;
            case "unsafe_headroom" -> NO_SITE_BLOCKED_HEADROOM;
            case "blocked_flow" -> NO_SITE_WATER_CONFLICT;
            case "protected" -> NO_SITE_PROTECTED;
            case "ultra_warm" -> WATER_EVAPORATES;
            case "unloaded" -> CHUNK_UNLOADED;
            case "protection_unavailable" -> STORE_UNAVAILABLE;
            default -> NO_SUITABLE_SITE;
        };
    }

    public String controlledReason() {
        return name().toLowerCase(Locale.ROOT);
    }
}
