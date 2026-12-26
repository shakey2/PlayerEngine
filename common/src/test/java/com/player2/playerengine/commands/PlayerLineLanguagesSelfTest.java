package com.player2.playerengine.commands;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.agentic.elliegps.WaypointReportFormatter;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.containeraccess.ScanReportFormatter.EntryFailure;
import com.player2.playerengine.containeraccess.ScanReportFormatter.EntryOutcome;
import com.player2.playerengine.containeraccess.StorageAccessCode;
import com.player2.playerengine.containeraccess.StoragePlayerText;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask;
import com.player2.playerengine.tasks.agentic.LabelChestTask;
import com.player2.playerengine.tasks.agentic.ResolveStorageChestTask;
import com.player2.playerengine.tasks.cooking.SmeltDeferredTask;
import com.player2.playerengine.tasks.cooking.SmeltResultText;
import com.player2.playerengine.tasks.smithing.SmithDeferredTask;
import com.player2.playerengine.tasks.smithing.SmithResultText;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.helpers.ItemHelper;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/** The lines a player reads about gathering, crafting, smelting and storage carry no English, and exist in all five languages. */
final class PlayerLineLanguagesSelfTest {
    private static final Map<String, JsonObject> TEXTS = new LinkedHashMap<>();

    private PlayerLineLanguagesSelfTest() {}

    static void runAll() throws Exception {
        for (String language : List.of("en_us", "fr_fr", "es_es", "es_mx", "es_cl")) {
            try (var file = PlayerLineLanguagesSelfTest.class.getResourceAsStream("/assets/playerengine/lang/" + language + ".json")) {
                TEXTS.put(language, JsonParser.parseReader(new InputStreamReader(file, StandardCharsets.UTF_8)).getAsJsonObject());
            }
        }
        everyGroupIsComplete();
        for (Item item : new Item[]{Items.IRON_INGOT, null}) {
            for (var kind : SmeltDeferredTask.OutcomeKind.values()) {
                for (String reason : new String[]{"no_furnace_in_range", "no_input_items", "some_new_code", null}) {
                    check(SmeltResultText.playerLine(new SmeltDeferredTask.Outcome(kind, item, 2, 5, null, 3, null, reason)));
                }
            }
            for (var kind : SmithDeferredTask.OutcomeKind.values()) {
                check(SmithResultText.playerLine(new SmithDeferredTask.Outcome(kind, 1, 2, "iron ingot", item, "gather stalled")));
            }
            check(ItemHelper.displayName(item));
        }
        gathering();
        for (String code : List.of("label_disabled", "label_timeout", "sign_craft_failed: no craft progress, timed out",
                "sign_craft_unavailable", "no_label_anchor", "no_storage_target_for_label", "label_skipped: place_no_callback")) {
            check(call(LabelChestTask.class, "playerReason", code));
        }
        for (String code : List.of("no_storage_chest_found", "no_chest_item", "could_not_obtain_chest_materials", "no_valid_site",
                "target_unreachable", "no_target", "timeout", "placement_failed", "placement_unverified")) {
            check(call(ResolveStorageChestTask.class, "playerReason", code));
        }
        for (String token : List.of("elliegps_disabled", "no_storage_target", "worldgen_loot", "structure_piece", "origin_unverified",
                "dimension_mismatch", "scan_failed", "registrar_exception")) {
            check(WaypointReportFormatter.autoSkippedLine(token));
        }
        storage();
        crafting();
        errors();
        System.out.println("PlayerLineLanguagesSelfTest: passed");
    }

    /** A line that stops between two of the languages would show its key in the chat. */
    private static void everyGroupIsComplete() {
        for (String key : TEXTS.get("en_us").keySet()) {
            if (key.matches("message\\.playerengine\\.(item|fuel|tool|gather|label_chest|storage_chest|craft|get|storage|smelt|smith)\\..*")) {
                exists(key);
            }
        }
    }

    private static void gathering() throws Exception {
        Class<?> phases = Class.forName(GatherLooseItemsTask.class.getName() + "$Phase");
        Class<?> causes = Class.forName(GatherLooseItemsTask.class.getName() + "$EndCause");
        Method line = GatherLooseItemsTask.class.getDeclaredMethod("resultLine", phases, causes, long.class);
        line.setAccessible(true);
        for (Object phase : phases.getEnumConstants()) {
            for (Object cause : causes.getEnumConstants()) {
                for (long count : new long[]{0, 1, 5}) check((Component) line.invoke(null, phase, cause, count));
            }
        }
    }

    private static void storage() {
        for (StorageAccessCode code : StorageAccessCode.values()) {
            check(StoragePlayerText.reason(code));
            for (boolean taking : new boolean[]{true, false}) {
                check(StoragePlayerText.reason(new EntryFailure(code, "oak_planks", "container has no oak_planks"), taking));
            }
        }
        check(StoragePlayerText.where(null, null));
        check(StoragePlayerText.where(null, new BlockPos(1, -60, 3)));
        check(StoragePlayerText.items(List.of()));
        Component items = StoragePlayerText.items(List.of(new EntryOutcome("dirt", 64, 64, 64, ""),
                new EntryOutcome("stone", 0, 5, 0, "none carried"), new EntryOutcome("minecraft:oak_planks", 30, 64, 30, "container full")));
        check(items);
        require(items.getSiblings().size() == 3, "two kinds were moved: " + items);
        same("too_few", true, new EntryOutcome("dirt", 0, 5, 0, "none in container"));
        same("too_few", true, new EntryOutcome("dirt", 3, 5, 3, "container held only 3"));
        same("no_room_in_bag", true, new EntryOutcome("dirt", 3, 5, 9, "bot inventory full"));
        same("no_room", false, new EntryOutcome("dirt", 3, 5, 9, "container full"));
        same("not_allowed", false, new EntryOutcome("dirt", 0, 5, 9, "item not allowed in shulker_box"));
        require(StoragePlayerText.partialReason(StorageAccessCode.CONTAINER_CHANGED, List.of(), true)
                .equals(StoragePlayerText.reason(StorageAccessCode.CONTAINER_CHANGED)), "the container changed");
    }

    private static void same(String reason, boolean taking, EntryOutcome outcome) {
        Component line = StoragePlayerText.partialReason(StorageAccessCode.OK, List.of(outcome), taking);
        check(line);
        require(line.equals(Component.translatable("message.playerengine.storage.reason." + reason)), reason + ": " + line);
    }

    private static void crafting() throws Exception {
        Class<?> texts = Class.forName("com.player2.playerengine.tasks.crafting.CraftFailureText");
        Method needed = texts.getDeclaredMethod("stillNeeded", Item.class, List.class);
        needed.setAccessible(true);
        Component missing = (Component) needed.invoke(null, Items.CHEST, List.of(new ItemTarget(ItemHelper.LOG, 2),
                new ItemTarget(ItemHelper.PLANKS, 1), new ItemTarget(Items.IRON_INGOT, 3)));
        check(missing);
        String shown = missing.toString();
        require(shown.contains("item.any_log") && shown.contains("item.any_planks") && shown.contains("item.minecraft.iron_ingot"),
                "all that is missing is named: " + shown);
        Component unknown = (Component) needed.invoke(null, Items.CHEST, List.of());
        check(unknown);
        require(unknown.equals(Component.translatable("message.playerengine.craft.no_source", ItemHelper.displayName(Items.CHEST))),
                "nothing known to be missing: " + unknown);
    }

    /** An error's own line wins, also when another error was wrapped around it; the message stays English for the AI. */
    private static void errors() {
        Component general = Component.translatable("message.playerengine.get.specify_item");
        Component own = Component.translatable("message.playerengine.commands.unknown_item", "xyzzy");
        CommandException error = new CommandException("Item xyzzy does not exist.").withPlayerLine(own);
        require(error.forPlayer(general) == own && error.getMessage().equals("Item xyzzy does not exist."), "its own line");
        require(new CommandException("wrapped", error).forPlayer(general) == own, "through a wrapper");
        require(new CommandException("other").forPlayer(general) == general, "the general line");
    }

    private static Component call(Class<?> owner, String name, String code) throws Exception {
        Method method = owner.getDeclaredMethod(name, String.class);
        method.setAccessible(true);
        return (Component) method.invoke(null, code);
    }

    /** Every part is a translated text, a number or a position. */
    private static void check(Component line) {
        if (line.getContents() instanceof TranslatableContents text) {
            if (text.getKey().startsWith("message.")) {
                int wanted = exists(text.getKey());
                require(wanted == text.getArgs().length, text.getKey() + " has " + wanted + " places for " + text.getArgs().length + " values");
            }
            for (Object arg : text.getArgs()) {
                if (arg instanceof Component part) check(part);
                else require(String.valueOf(arg).matches("[-0-9 ]+"), text.getKey() + " shows untranslated text: " + arg);
            }
        } else {
            String plain = line.plainCopy().getString();
            require(plain.isBlank() || plain.equals(", "), "untranslated text: " + plain);
        }
        line.getSiblings().forEach(PlayerLineLanguagesSelfTest::check);
    }

    /** The number of values the text shows, the same in every language. */
    private static int exists(String key) {
        List<String> english = null;
        for (var language : TEXTS.entrySet()) {
            // A text without words, like "%1$s x %2$s", is only written once; the lang gate refuses copies of it.
            if (english != null && !language.getValue().has(key) && wordless(key)) continue;
            require(language.getValue().has(key), key + " is missing in " + language.getKey());
            List<String> places = new ArrayList<>(Pattern.compile("%(\\d\\$)?s").matcher(language.getValue().get(key).getAsString())
                    .results().map(MatchResult::group).sorted().toList());
            if (english == null) english = places;
            require(english.equals(places), key + " shows other values in " + language.getKey());
        }
        return english.size();
    }

    private static boolean wordless(String key) {
        return TEXTS.get("en_us").get(key).getAsString().replaceAll("%(\\d\\$)?s", "").matches("[ x:]*");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
