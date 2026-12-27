package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.player2.playerengine.agentic.elliegps.FarmCropCount;
import com.player2.playerengine.agentic.elliegps.FarmWaypointData;
import com.player2.playerengine.agentic.elliegps.InventoryWaypointData;
import com.player2.playerengine.agentic.elliegps.StructureWaypointData;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointSearchResult;
import com.player2.playerengine.agentic.elliegps.WaypointSearchStatus;
import com.player2.playerengine.containeraccess.ItemCount;
import net.minecraft.core.Direction;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.player2.playerengine.agentic.elliegps.WaypointTypes.FARM;
import static com.player2.playerengine.agentic.elliegps.WaypointTypes.INVENTORY;
import static com.player2.playerengine.agentic.elliegps.WaypointTypes.IN_PROGRESS_BUILD;
import static com.player2.playerengine.agentic.elliegps.WaypointTypes.MY_STRUCTURE;

/** Server-free checks for the player-turn EllieGPS context. */
final class WaypointPromptContextSelfTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final String PLANT = "ok ellie, plant those sugarcane";
    private static final String CANARY = "PRIVATE_METADATA";
    private static final Set<String> FARMS = Set.of(FARM);
    private static final Set<String> STRUCTURES = Set.of(MY_STRUCTURE, IN_PROGRESS_BUILD);

    private WaypointPromptContextSelfTest() {}

    static void runAll() {
        onlyOwnerPlayerTurnsAreEligible();
        selectsRelevantTypes();
        filtersAndDeduplicatesFarmRecords();
        distinguishesEmptyFromUnavailable();
        promotesMatchingInventoryBeyondNearestRows();
        preservesSafeStructureNames();
        snapshotRetries();
        findsSavedHints();
    }

    private static void snapshotRetries() {
        var open = new java.util.concurrent.atomic.AtomicBoolean(true);
        var saved = new WaypointPromptContext.Snapshot(17L, "183 67 185", open::get);
        require(saved.forFollowUp(17L).equals(saved.text()), "same-turn recovery lost saved facts");
        require(saved.forFollowUp(18L).contains("unavailable"), "cross-turn recovery");
        open.set(false);
        require(saved.forFollowUp(17L).contains("unavailable"), "closed server recovery");
        require(WaypointPromptContext.types("that plant looks pretty", null, null).isEmpty(),
                "incidental mention should not query storage");
    }

    private static void findsSavedHints() {
        List<WaypointRecord> chests = new ArrayList<>();
        List<WaypointRecord> farms = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            chests.add(chest(101 + i, "minecraft:stone", 2));
            farms.add(cane(101 + i));
        }
        var keywordOnly = record(201, INVENTORY, new InventoryWaypointData(null, "chest", null));
        keywordOnly.keywords = List.of("iron", CANARY);
        chests.add(keywordOnly);
        chests.add(chest(202, "minecraft:iron_ingot", 4));
        String text = spatial("get iron from storage", Set.of(INVENTORY), chests);
        require(text.contains("201 67 185 chest (saved keyword match only")
                && text.contains("202 67 185 chest items minecraft:iron_ingot=4"), "specific saved item evidence");

        farms.add(record(301, FARM, new FarmWaypointData(4, 80, 80, List.of(), "minecraft:wheat_seeds")));
        require(spatial("plant wheat", FARMS, farms).contains("301 67 185"), "empty wheat plot restriction");
    }

    private static void onlyOwnerPlayerTurnsAreEligible() {
        UUID owner = new UUID(1, 2);
        require(WaypointPromptContext.eligible(true, new UUID(1, 2), owner), "owner turn rejected");
        require(!WaypointPromptContext.eligible(false, owner, owner), "non-player turn accepted");
        require(!WaypointPromptContext.eligible(true, new UUID(1, 3), owner), "foreign sender accepted");
        require(!WaypointPromptContext.eligible(true, null, owner), "unknown sender accepted");
        require(!WaypointPromptContext.eligible(true, owner, null), "unknown owner accepted");
        require(!WaypointPromptContext.eligible(true, null, null), "missing identities accepted");
    }

    private static void selectsRelevantTypes() {
        require(WaypointPromptContext.types(PLANT, "plant_farm", null).equals(FARMS), "weak plant hit");
        require(WaypointPromptContext.types(PLANT, null, "plant_farm").equals(FARMS), "active plant command");
        require(WaypointPromptContext.types("do that", "plant_farm", null).equals(FARMS), "local hit alone");
        require(WaypointPromptContext.types("keep going", null, "plant_farm").equals(FARMS), "active id alone");
        require(WaypointPromptContext.types("harvest the farm", "harvest_farm", null).equals(FARMS), "harvest");
        require(WaypointPromptContext.types("get iron ingots", "withdraw_from_storage", null)
                .equals(Set.of(INVENTORY)), "storage");
        for (String command : List.of("deposit", "stash", "locate_storage", "scan_storage",
                "deposit_to_storage", "deposit_storage_slot", "withdraw_storage_slot", "create_waypoint")) {
            require(WaypointPromptContext.types("do that", command, null).equals(Set.of(INVENTORY)), command);
        }
        require(WaypointPromptContext.types("get iron from the stash", "get", null)
                .equals(Set.of(INVENTORY)), "material source explicitly named");
        require(WaypointPromptContext.types("go to our recorded mine", "goto", null)
                .equals(STRUCTURES), "navigation to a named saved structure");
        require(WaypointPromptContext.types("mine iron ore", "mine", null).isEmpty(),
                "ordinary mining is not navigation");
        require(WaypointPromptContext.types("find a village", "locate_structure", null).isEmpty(),
                "world generation search is not a saved structure");
        require(WaypointPromptContext.types("repair it", "repair_structure", null)
                .equals(STRUCTURES), "repair must cover both structure states");
        require(WaypointPromptContext.types("continue", "build", null).equals(STRUCTURES), "build");
        require(WaypointPromptContext.types("show my saved places", null, null)
                .equals(Set.of(FARM, INVENTORY, MY_STRUCTURE, IN_PROGRESS_BUILD)), "saved places");
        require(WaypointPromptContext.types("check EllieGPS for chests", null, null)
                .equals(Set.of(INVENTORY)), "narrow storage query");
        require(WaypointPromptContext.types("where are my recorded farms?", null, null)
                .equals(FARMS), "narrow farm query");
        require(WaypointPromptContext.types("where are my saved structures?", null, null)
                .equals(STRUCTURES), "narrow structure query");
        require(WaypointPromptContext.types("tell me a joke", null, null).isEmpty(), "irrelevant conversation");
    }

    private static void filtersAndDeduplicatesFarmRecords() {
        WaypointRecord stale = cane(184);
        stale.stale = true;
        WaypointRecord otherDimension = cane(185);
        otherDimension.dimension = "minecraft:the_nether";
        otherDimension.id = WaypointRecord.idFor(otherDimension.dimension, otherDimension.canonicalBlockPos());
        WaypointRecord wrongType = chest(186, "minecraft:diamond", 7);
        WaypointRecord unknown = record(187, "unknown", new JsonObject());
        String text = spatial(PLANT, FARMS, List.of(stale, otherDimension, wrongType, unknown, cane(183), cane(183)));
        String center = "183 67 185";
        require(text.contains(center) && text.indexOf(center) == text.lastIndexOf(center), "expected one cane center");
        require(text.contains("sugar_cane") && text.contains("open=16"), "missing recorded cane capacity");
        require(text.contains("minecraft:sugar_cane=2"), "missing recorded crop count");
        require(text.contains("plant_farm") && text.contains("without coordinates")
                && text.contains("automatically"), "missing automatic farm selection guidance");
        for (int x = 184; x <= 187; x++) {
            require(!text.contains(x + " 67 185"), "unrelated waypoint at x=" + x);
        }
    }

    private static void distinguishesEmptyFromUnavailable() {
        String empty = spatial(PLANT, FARMS, List.of());
        require(empty.contains("No current") && !empty.contains("unavailable"), "empty successful search");

        for (WaypointSearchStatus status : WaypointSearchStatus.values()) {
            if (status == WaypointSearchStatus.AUTHORITATIVE_SPATIAL) continue;
            assertUnavailable(render(PLANT, FARMS, OVERWORLD,
                    new WaypointSearchResult(List.of(), status)), status.name());
            assertUnavailable(render(PLANT, FARMS, OVERWORLD,
                    new WaypointSearchResult(List.of(cane(183)), status)), "partial results from " + status);
        }

        JsonObject future = new JsonObject();
        future.addProperty("dataVersion", 99);
        future.addProperty("openSlots", 16);
        future.addProperty("description", CANARY);
        WaypointRecord unsupported = record(183, FARM, FarmWaypointData.fromJson(future));
        WaypointRecord malformed = cane(183);
        malformed.pos = new int[] {183, 67};
        for (WaypointRecord invalid : List.of(unsupported, malformed, record(183, FARM, null),
                record(183, FARM, new InventoryWaypointData()))) {
            assertUnavailable(spatial(PLANT, FARMS, List.of(invalid)), "untrusted farm record");
        }
    }

    private static void assertUnavailable(String text, String source) {
        require(text.contains("unavailable") && !text.contains("No current")
                && !text.contains("183 67 185") && !text.contains("open=16") && !text.contains(CANARY), source);
    }

    private static void promotesMatchingInventoryBeyondNearestRows() {
        List<WaypointRecord> rows = new ArrayList<>();
        for (int x = 101; x <= 110; x++) rows.add(chest(x, "minecraft:dirt", 3));
        rows.add(chest(190, "minecraft:iron_ingot", 47));
        String text = spatial("find an iron ingot in storage", Set.of(INVENTORY), rows);
        require(text.contains("190 67 185") && text.contains("minecraft:iron_ingot=47"),
                "specific item beyond the nearest eight containers was lost");
        long visible = rows.stream().filter(row -> text.contains(row.pos[0] + " 67 185")).count();
        require(visible == 8 && text.contains("Partial list"), "missing row limit or truncation notice");
        require(text.indexOf("190 67 185") < text.indexOf("101 67 185"), "item match should outrank distance");

        WaypointRecord invalid = chest(191, "minecraft:stone\n" + CANARY, 5);
        String safe = spatial("find my chests", Set.of(INVENTORY), List.of(invalid, rows.get(0)));
        require(safe.contains("minecraft:dirt=3") && !safe.contains("minecraft:stone"), "unsafe item id");
    }

    private static void preservesSafeStructureNames() {
        String catalogName = "Maximum-Level Enchanting Station \u2014 Compact Two-Tier";
        String text = spatial("repair my tower", STRUCTURES, List.of(
                structure(201, catalogName, true), structure(211, "South Tower", false),
                structure(221, "Tower\n" + CANARY, false)));
        require(!text.contains("221 67 185"), "unsafe structure name was accepted");
        require(text.contains(catalogName) && text.contains(MY_STRUCTURE + " at 201 67 185"),
                "completed structure identity");
        require(text.contains("South Tower") && text.contains(IN_PROGRESS_BUILD + " at 211 67 185"),
                "unfinished structure identity");
    }

    private static String render(String goal, Set<String> types, String dimension, WaypointSearchResult result) {
        return WaypointPromptContext.snapshot(17L, goal, new WaypointPromptContext.Lookup(types, false),
                dimension, result, () -> true, id -> true).orElseThrow().text();
    }

    private static String spatial(String goal, Set<String> types, List<WaypointRecord> rows) {
        String text = render(goal, types, OVERWORLD,
                new WaypointSearchResult(rows, WaypointSearchStatus.AUTHORITATIVE_SPATIAL));
        require(!text.contains(CANARY), "freeform waypoint metadata reached the prompt");
        return text;
    }

    static WaypointRecord cane(int x) {
        JsonObject extras = new JsonObject();
        extras.addProperty("note", CANARY);
        String id = FarmWaypointData.SUGAR_CANE_ITEM;
        return record(x, FARM, FarmWaypointData.sugarCane(Direction.NORTH, 18, 16,
                List.of(new FarmCropCount(id, id, 2)), extras));
    }

    static WaypointRecord chest(int x, String id, int count) {
        return record(x, INVENTORY, new InventoryWaypointData(null, "chest",
                new InventoryWaypointData.Snapshot(27, 26, List.of(new ItemCount(id, count)), 1L)));
    }

    static WaypointRecord structure(int x, String name, boolean complete) {
        String hash = "a".repeat(64);
        return record(x, complete ? MY_STRUCTURE : IN_PROGRESS_BUILD, new StructureWaypointData(
                "tower/stone", 1, hash, hash, name, "schematic.tower.name", CANARY, "schematic.tower.description",
                "operation-1", StructureWaypointData.OperationMode.NEW_BUILD,
                complete ? StructureWaypointData.Activity.COMPLETE : StructureWaypointData.Activity.ACTIVE,
                new int[] {x, 67, 184}, new int[] {x, 67, 185}, new int[] {x - 2, 67, 183},
                new int[] {x + 2, 68, 185}, new int[] {5, 2, 3}, "NORTH", 15, complete ? 15 : 0, 1L, hash, "NONE"));
    }

    static WaypointRecord record(int x, String type, Object data) {
        WaypointRecord row = new WaypointRecord();
        row.type = type;
        row.dimension = OVERWORLD;
        row.pos = new int[] {x, 67, 185};
        row.id = WaypointRecord.idFor(OVERWORLD, row.canonicalBlockPos());
        row.description = CANARY + " description";
        row.keywords = List.of(CANARY + " tag");
        row.origin = WaypointRecord.ORIGIN_BOT_PLACED;
        row.data = data;
        return row;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
