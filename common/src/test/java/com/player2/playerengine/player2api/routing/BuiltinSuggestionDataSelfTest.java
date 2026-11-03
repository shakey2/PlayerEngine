package com.player2.playerengine.player2api.routing;

import com.player2.playerengine.player2api.routing.RoutingTestSupport.CatalogModel;
import com.player2.playerengine.player2api.routing.RoutingTestSupport.Provider;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.player2.playerengine.player2api.routing.RoutingTestSupport.check;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.checkEquals;

/**
 * Proves the shipped {@code builtin-suggestions.json} against the frozen catalog fixture: nine presets by seven
 * features equal the plan's 63-row table; every id exists, none is Google, no patron-only id sits in a non-patron
 * column, every base price is below 3.70; the two check lists equal the fixture's; every surge target is a cheaper
 * provider of its model and follows the target-choice procedure. Plus: a damaged resource is rejected whole.
 */
public final class BuiltinSuggestionDataSelfTest {
    private static final double FRONTIER_PRICE = 3.70;

    private BuiltinSuggestionDataSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("BuiltinSuggestionDataSelfTest: all checks passed");
    }

    static void runAll() throws Exception {
        BuiltinSuggestionData data = RoutingTestSupport.builtin();
        List<CatalogModel> catalog = RoutingTestSupport.catalog();
        Map<String, CatalogModel> byId = catalog.stream()
                .collect(Collectors.toMap(CatalogModel::id, m -> m, (a, b) -> a));
        checkEquals(50, catalog.size(), "fixture holds the 50 chat entries");

        tableMatches(data);
        valuesFollowCatalog(data, byId);
        listsMatchFixture(data, catalog);
        surgeTargets(data, byId);
        namesAndKeys(data);
        damagedResourceIsRejected();
        sharedLoadsAndFailureLogsOnce();
    }

    private static void tableMatches(BuiltinSuggestionData data) {
        checkEquals(ModelSuggestionStore.BUILTIN_PRESET_IDS, data.presets().stream().map(SuggestionPreset::id).toList(),
                "nine presets in menu order");
        int rows = 0;
        for (String[] row : RoutingTestSupport.EXPECTED_TABLE) {
            SuggestionPreset preset = data.preset(row[0]);
            check(preset != null, "preset exists: " + row[0]);
            Player2Feature feature = Player2Feature.fromKey(row[1]).orElseThrow();
            SuggestionPreset.Choice choice = preset.choice(feature);
            checkEquals(row[2], choice.nonPatron(), row[0] + "/" + row[1] + " non-patron");
            checkEquals(row[3], choice.patron(), row[0] + "/" + row[1] + " patron");
            rows++;
        }
        checkEquals(63, rows, "63 rows = 9 presets x 7 features");
        checkEquals(63, data.presets().size() * Player2Feature.values().length, "no extra rows in the data");
        for (SuggestionPreset preset : data.presets()) {
            checkEquals(ModelSuggestionStore.PresetOrigin.BUILT_IN, preset.origin(), "built-in origin");
            checkEquals(preset.id(), preset.basedOn(), "a built-in is its own base");
            check(preset.name() == null && preset.nameKey() != null, "built-in labels are translation keys");
            checkEquals(0, preset.rejectedChoices(), "no rejected built-in choice");
            checkEquals(0, preset.uncheckedChoices(), "no unchecked built-in choice");
        }
    }

    private static void valuesFollowCatalog(BuiltinSuggestionData data, Map<String, CatalogModel> byId) {
        double highest = 0;
        for (SuggestionPreset preset : data.presets()) {
            for (Player2Feature feature : Player2Feature.values()) {
                SuggestionPreset.Choice choice = preset.choice(feature);
                for (boolean patron : new boolean[] {false, true}) {
                    String id = choice.select(patron);
                    String where = preset.id() + "/" + feature.key() + (patron ? "/patron" : "/non-patron");
                    CatalogModel model = byId.get(id);
                    check(model != null, "id exists in the catalog: " + id + " at " + where);
                    check(!id.startsWith("gemini") && !id.startsWith("gemma"), "no Google id at " + where);
                    check(patron || !model.patronOnly(), "no patron-only id in a non-patron column at " + where);
                    check(model.price() < FRONTIER_PRICE, "base price below 3.70 at " + where);
                    highest = Math.max(highest, model.price());
                    check(Player2RoutingHeaders.isValidModelId(id), "valid id format at " + where);
                    check(ModelChoiceChecks.check(id, patron, data).accepted(), "passes the Model checks at " + where);
                }
            }
        }
        checkEquals(1.90, highest, "the highest built-in suggestion is 1.90 J/k");
    }

    private static void listsMatchFixture(BuiltinSuggestionData data, List<CatalogModel> catalog) {
        Set<String> patronOnly = catalog.stream().filter(CatalogModel::patronOnly).map(CatalogModel::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> frontier = catalog.stream().filter(m -> m.price() >= FRONTIER_PRICE).map(CatalogModel::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        checkEquals(33, patronOnly.size(), "fixture has 33 patron-only chat ids");
        checkEquals(9, frontier.size(), "fixture has 9 chat ids at 3.70 J/k or more");
        checkEquals(patronOnly, data.patronOnlyIds(), "patronOnlyIds equals the fixture's patron-only chat ids");
        checkEquals(frontier, data.frontierIds(), "frontierIds equals the fixture's frontier chat ids");

        int googleMade = 0;
        for (CatalogModel model : catalog) {
            boolean madeByGoogle = model.name().toLowerCase().contains("gemini")
                    || model.name().toLowerCase().contains("gemma");
            if (madeByGoogle) {
                googleMade++;
                check(model.id().startsWith("gemini") || model.id().startsWith("gemma"),
                        "a Google-made model has a gemini/gemma id: " + model.id());
            }
            check(ModelChoiceChecks.isGoogleId(model.id()) == madeByGoogle,
                    "the Google prefix test matches the maker for " + model.id());
        }
        checkEquals(10, googleMade, "ten Gemini/Gemma ids in the fixture");
    }

    private static void surgeTargets(BuiltinSuggestionData data, Map<String, CatalogModel> byId) {
        SurgeSchedule schedule = data.surgeSchedule();
        checkEquals(List.of("deepseek_v4_1_flash", "deepseek_v4_pro"),
                schedule.rules().stream().map(SurgeSchedule.Rule::model).toList(), "two built-in surge rules");
        for (SurgeSchedule.Rule rule : schedule.rules()) {
            CatalogModel model = byId.get(rule.model());
            check(model != null, "surge model exists: " + rule.model());
            checkEquals(2.0, rule.multiplier(), "surge multiplier");
            checkEquals(2, rule.windows().size(), "two UTC windows");
            check(rule.windows().get(0).startMinute() == 60 && rule.windows().get(0).endMinute() == 240
                            && rule.windows().get(1).startMinute() == 360 && rule.windows().get(1).endMinute() == 600,
                    "windows 01:00-04:00 and 06:00-10:00");
            for (SurgeSchedule.Window window : rule.windows()) {
                checkEquals(5, window.days().size(), "Monday to Friday");
                check(!window.days().contains(java.time.DayOfWeek.SATURDAY)
                        && !window.days().contains(java.time.DayOfWeek.SUNDAY), "no weekend day");
            }
            double surgePrice = model.price() * rule.multiplier();
            Provider expected = chooseTarget(model, surgePrice);
            checkEquals(expected == null ? null : expected.id(), rule.target(),
                    "target follows the documented procedure for " + rule.model());
            if (rule.target() != null) {
                Provider target = model.providers().stream().filter(p -> p.id().equals(rule.target())).findFirst()
                        .orElse(null);
                check(target != null, "target is a provider of its model: " + rule.target());
                check(target.price() < surgePrice, "target is strictly cheaper than base x multiplier");
                check(!rule.target().equals(model.id()), "target is another provider");
            }
        }
        checkEquals("deepseek_v4_1_flash__atlascloud", schedule.ruleForExactModel("deepseek_v4_1_flash").target(),
                "V4.1 Flash switches to AtlasCloud");
        checkEquals(null, schedule.ruleForExactModel("deepseek_v4_pro").target(), "V4 Pro has no cheaper provider");
        check(schedule.ruleForExactModel("deepseek_v4_1_flash__atlascloud") == null, "provider ids never match a rule");
    }

    /** The plan's target procedure: other providers, strictly cheaper, unmarked first, lowest price, catalog order. */
    private static Provider chooseTarget(CatalogModel model, double surgePrice) {
        List<Provider> candidates = new ArrayList<>();
        for (Provider provider : model.providers()) {
            if (!provider.id().equals(model.id()) && provider.price() < surgePrice) {
                candidates.add(provider);
            }
        }
        List<Provider> unmarked = candidates.stream()
                .filter(p -> !p.name().contains("FP4") && !p.name().contains("INT4")).toList();
        List<Provider> pool = unmarked.isEmpty() ? candidates : unmarked;
        Provider best = null;
        for (Provider provider : pool) {
            if (best == null || provider.price() < best.price()) {
                best = provider;
            }
        }
        return best;
    }

    private static void namesAndKeys(BuiltinSuggestionData data) {
        checkEquals("message.playerengine.suggestions.preset.budget_a", BuiltinSuggestionData.nameKeyFor("budget-a"),
                "name key uses underscores");
        checkEquals("Performance (test C)", BuiltinSuggestionData.englishNameFor("performance-c"), "English name");
        for (String id : ModelSuggestionStore.BUILTIN_PRESET_IDS) {
            check(BuiltinSuggestionData.englishNameFor(id) != null, "English name for " + id);
            check(data.preset(id).nameKey().equals(BuiltinSuggestionData.nameKeyFor(id)), "nameKey for " + id);
        }
        // Every id the data names is "mentioned", so a built-in choice is never reported as unchecked.
        check(data.mentions("gpt_6_luna") && data.mentions("deepseek_v4_1_flash__atlascloud")
                && data.mentions("claude-opus-5-5"), "mentioned ids");
        check(!data.mentions("brand_new_model"), "unknown ids are not mentioned");
    }

    private static void damagedResourceIsRejected() throws IOException {
        String text;
        try (var in = BuiltinSuggestionData.class.getClassLoader().getResourceAsStream(BuiltinSuggestionData.RESOURCE_PATH)) {
            check(in != null, "resource is on the classpath");
            text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        BuiltinSuggestionData.parse(text); // the intact text parses
        String[][] damages = {
                {"{", "truncated JSON"},
                {text.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2"), "schema version"},
                {text.replace("\"id\": \"budget-a\"", "\"id\": \"budget-z\""), "preset ids"},
                {text.replaceFirst("\"doing-tasks\": \\{ \"nonPatron\": \"gpt_6_luna\", \"patron\": \"gpt_6_luna\" \\},\n", ""),
                        "missing feature"},
                {text.replaceFirst("\"id\": \"budget-b\"", "\"id\": \"budget-a\""), "duplicate preset"},
                {text.replaceFirst("\"nonPatron\": \"gpt_6_luna\"", "\"nonPatron\": \"gpt 6\""), "bad id"},
                {text.replace("\"windowsUtc\": [", "\"windowsUtc\": 7, \"x\": ["), "bad windows"},
                {text.replaceFirst("\"schemaVersion\": 1,", "\"schemaVersion\": 1, \"schemaVersion\": 1,"), "duplicate key"},
                {"[]", "root not an object"}
        };
        for (String[] damage : damages) {
            boolean rejected = false;
            try {
                BuiltinSuggestionData.parse(damage[0]);
            } catch (IllegalArgumentException e) {
                rejected = true;
            }
            check(rejected, "damaged resource rejected: " + damage[1]);
        }
    }

    private static void sharedLoadsAndFailureLogsOnce() {
        check(BuiltinSuggestionData.shared() != null, "the jar resource loads");
        check(BuiltinSuggestionData.shared() == BuiltinSuggestionData.shared(), "the data is read once");
        int before = BuiltinSuggestionData.loadFailures.get();
        BuiltinSuggestionData failed = BuiltinSuggestionData.tryLoad(() -> {
            throw new IOException("simulated damaged jar");
        });
        check(failed == null, "an unreadable resource reports unavailable");
        checkEquals(before + 1, BuiltinSuggestionData.loadFailures.get(), "exactly one ERROR per failed load");
    }
}
