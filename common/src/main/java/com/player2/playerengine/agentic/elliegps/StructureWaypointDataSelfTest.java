package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;

/** Focused schema, fingerprint, lifecycle-field, and forward-compatibility checks. */
public final class StructureWaypointDataSelfTest {
    private static final String HASH = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private StructureWaypointDataSelfTest() {}

    public static void runAll() {
        supportedPayloadRoundTripsCatalogIdentityAndUnknownFields();
        futurePayloadRemainsOpaque();
        boundsAndIdentityAreDefensive();
    }

    private static void supportedPayloadRoundTripsCatalogIdentityAndUnknownFields() {
        JsonObject json = sample().toJson();
        json.addProperty("futureField", "retained");
        StructureWaypointData parsed = StructureWaypointData.fromJson(json);
        require(parsed.isSupportedVersion(), "v1 structure payload was not supported");
        require(parsed.catalogId().equals("maximum_level_enchanting_station/compact_two_tier"),
                "catalog entry id lost its slash-qualified identity");
        require(parsed.toJson().get("futureField").getAsString().equals("retained"),
                "unknown structure payload field was lost");
        require(parsed.semanticFingerprintSha256().equals(HASH), "semantic fingerprint changed");
        require(parsed.orientedFingerprintSha256().equals(HASH), "oriented fingerprint changed");
    }

    private static void futurePayloadRemainsOpaque() {
        JsonObject future = JsonParser.parseString("{\"dataVersion\":99,\"catalogId\":\"future/x\",\"cells\":7}")
                .getAsJsonObject();
        StructureWaypointData parsed = StructureWaypointData.fromJson(future);
        require(!parsed.isSupportedVersion(), "future structure payload became mutation-eligible");
        require(parsed.toJson().equals(future), "future structure payload was rewritten");
    }

    private static void boundsAndIdentityAreDefensive() {
        StructureWaypointData data = sample();
        int[] origin = data.origin();
        origin[0] = 99;
        require(data.origin()[0] == 0, "origin escaped through a mutable array");
        require(data.sameImmutableIdentity(data.copy()), "copied identity did not compare equal");
        requireThrows(() -> new StructureWaypointData(
                "bad catalog id!", 1, HASH, HASH, "name", "key", "description", "description.key",
                "operation", StructureWaypointData.OperationMode.NEW_BUILD,
                StructureWaypointData.Activity.ACTIVE, new int[] {0, 0, 0}, new int[] {0, 0, 0},
                new int[] {0, 0, 0}, new int[] {4, 2, 3}, new int[] {5, 2, 3}, "NORTH", 15, 0, 0L,
                HASH, "NONE"), "invalid catalog identity was accepted");
    }

    static StructureWaypointData sample() {
        return new StructureWaypointData(
                "maximum_level_enchanting_station/compact_two_tier", 1, HASH, HASH,
                "Maximum-Level Enchanting Station — Compact Two-Tier",
                "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.name",
                StructureWaypointService.IN_PROGRESS_DESCRIPTION,
                StructureWaypointService.IN_PROGRESS_DESCRIPTION_KEY,
                "operation-1", StructureWaypointData.OperationMode.NEW_BUILD,
                StructureWaypointData.Activity.ACTIVE,
                new int[] {0, 64, 0}, new int[] {0, 64, 1}, new int[] {-2, 64, -1},
                new int[] {2, 65, 1}, new int[] {5, 2, 3}, "NORTH", 15, 0, 0L, HASH,
                StructureWaypointService.NONE_REASON);
    }

    private static void requireThrows(Runnable action, String message) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
