package com.player2.playerengine.agentic.elliegps;

/**
 * Waypoint type constants for the EllieGPS type-extensible record schema.
 *
 * <p>Known inventory, farm, and structure records are indexable. Records with unknown
 * {@code type} values are preserved verbatim on load/save (forward compatibility).
 */
public final class WaypointTypes {
    /** Inventory container waypoint — a chest/barrel/etc. with optional item snapshot. */
    public static final String INVENTORY = "inventory";

    /** Hydrated crop plot waypoint centered on its source-water block. */
    public static final String FARM = "farm";

    /** Durable structure build that is unfinished, interrupted, or awaiting promotion. */
    public static final String IN_PROGRESS_BUILD = "in_progress_build";

    /** Exact completed structure owned by the companion; passive until explicit repair. */
    public static final String MY_STRUCTURE = "my_structure";

    private WaypointTypes() {}
}
