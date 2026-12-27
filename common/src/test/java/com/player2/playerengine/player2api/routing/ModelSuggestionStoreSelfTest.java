package com.player2.playerengine.player2api.routing;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.player2api.routing.ModelSuggestionStore.PresetOrigin;
import com.player2.playerengine.player2api.routing.ModelSuggestionStore.State;
import com.player2.playerengine.player2api.routing.ModelSuggestionStore.SuggestionSnapshot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static com.player2.playerengine.player2api.routing.RoutingTestSupport.check;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.checkEquals;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.presetJson;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.write;

/**
 * The store: the unavailable state when the built-in resource can't be read, atomic publication of immutable
 * snapshots, the list identity (R6), a folder that can't be read, the nine reference copies (R9) and the rule that
 * the mod never writes into {@code suggestion_presets/} or {@code surge_schedule.json}. No game, no network.
 */
public final class ModelSuggestionStoreSelfTest {
    private static final Pattern IDENTITY = Pattern.compile("^[0-9a-f]{12}$");

    private ModelSuggestionStoreSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("ModelSuggestionStoreSelfTest: all checks passed");
    }

    static void runAll() throws Exception {
        BuiltinSuggestionData builtin = RoutingTestSupport.builtin();
        SuggestionSnapshot original = ModelSuggestionStore.snapshot();
        try {
            presetIdFormat();
            builtinUnavailable(builtin);
            publishesImmutableSnapshots(builtin);
            identity(builtin);
            concurrentReadersSeeWholeSnapshots(builtin);
            folderThatCannotBeRead(builtin);
            ownerFilesAreNeverWritten(builtin);
            referenceCopies(builtin);
            routingSourcesStayOffline();
        } finally {
            ModelSuggestionStore.publishForTest(original);
        }
    }

    // ---------------------------------------------------------------------------------------------------------

    private static Path root() {
        return RoutingTestSupport.tempDir("pe-store-");
    }

    private static Path presets(Path root) {
        return root.resolve(SuggestionPresetFolder.FOLDER_NAME);
    }

    private static SuggestionSnapshot build(Path root, BuiltinSuggestionData builtin) {
        return ModelSuggestionStore.build(root, builtin, SuggestionSnapshot.unavailable());
    }

    private static void presetIdFormat() {
        for (String ok : new String[] {"a", "balance-a", "a-b_c9", "z".repeat(32), "my_preset", "x-"}) {
            check(ModelSuggestionStore.PRESET_ID.matcher(ok).matches(), "valid id: " + ok);
        }
        for (String bad : new String[] {"", "A", "1a", "-a", "_a", "z".repeat(33), "a b", "a.b", "ä", "a\n", "Balance-a",
                "a/b"}) {
            check(!ModelSuggestionStore.PRESET_ID.matcher(bad).matches(), "invalid id: <" + bad.replace("\n", "\\n") + ">");
        }
        checkEquals(9, ModelSuggestionStore.BUILTIN_PRESET_IDS.size(), "nine built-in ids");
        check(ModelSuggestionStore.BUILTIN_PRESET_IDS.stream().allMatch(id -> ModelSuggestionStore.PRESET_ID.matcher(id).matches()),
                "every built-in id is a valid id");
        checkEquals("balance-a", ModelSuggestionStore.FALLBACK_PRESET_ID, "the last resort is balance-a");
        checkEquals(41, ModelSuggestionStore.MAX_LOADED_PRESETS, "9 + 32");
    }

    /** The one deliberate exception: unreadable built-in data gives an UNAVAILABLE snapshot, one ERROR, feature key only. */
    private static void builtinUnavailable(BuiltinSuggestionData builtin) throws Exception {
        Path root = root();
        try {
            // Preset files and a surge file exist, but they are not applied: every preset is based on a built-in one.
            write(presets(root).resolve("mine.json"), presetJson("Mine", "budget-a", null));
            write(root.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"rules\": []}");

            int failuresBefore = BuiltinSuggestionData.loadFailures.get();
            BuiltinSuggestionData failed = BuiltinSuggestionData.tryLoad(() -> {
                throw new IOException("simulated: the resource is missing");
            });
            check(failed == null, "an unreadable resource gives no data");
            checkEquals(failuresBefore + 1, BuiltinSuggestionData.loadFailures.get(), "exactly one ERROR for the failed load");
            BuiltinSuggestionData damaged = BuiltinSuggestionData.tryLoad(() -> BuiltinSuggestionData.parse("{"));
            check(damaged == null, "a damaged resource gives no data");
            checkEquals(failuresBefore + 2, BuiltinSuggestionData.loadFailures.get(), "one ERROR per failed load");

            SuggestionSnapshot unavailable = ModelSuggestionStore.reload(root, failed);
            checkEquals(State.UNAVAILABLE, unavailable.state(), "state");
            checkEquals(State.UNAVAILABLE, ModelSuggestionStore.state(), "published");
            check(unavailable.presets().isEmpty() && unavailable.menuEntries().isEmpty() && unavailable.presetIds().isEmpty(),
                    "no presets");
            check(unavailable.schedule().isEmpty(), "no surge rules");
            checkEquals(SuggestionPick.NONE, unavailable.listIdentity(), "no list identity");
            check(!unavailable.isLoaded("balance-a") && unavailable.preset("balance-a") == null, "balance-a is not loaded either");
            check(ModelSuggestionStore.presetIds().isEmpty(), "presetIds() is empty");

            // A chat request still goes out with the feature key, but without a suggestion.
            for (Player2Feature feature : Player2Feature.values()) {
                SuggestionPick pick = ModelSuggestionResolver.resolve(feature, RoutingTestSupport.ctx(RoutingTestSupport.PAYER, true,
                        "balance-b", true), unavailable, java.time.Instant.parse("2026-10-26T02:00:00Z"));
                checkEquals(feature.key(), pick.routing().featureKey(), "feature key present");
                check(pick.routing().suggestedModel() == null && pick.routing().nonPatronSuggestion() == null,
                        "no suggestion while the data is unavailable");
                checkEquals(java.util.Map.of("player2-resource", feature.key()), pick.routing().headers(),
                        "only the feature header is produced");
                checkEquals(SuggestionPick.UNAVAILABLE, pick.surgeOutcome(), "labelled unavailable");
            }

            // Recovery: the next reload with readable data brings everything back, folder and all.
            SuggestionSnapshot ready = ModelSuggestionStore.reload(root, builtin);
            checkEquals(State.READY, ready.state(), "ready again");
            check(ready.isLoaded("mine") && ready.isLoaded("balance-a"), "files and built-ins are loaded");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** A snapshot is built completely, published with one write, and never changes afterwards (R6). */
    private static void publishesImmutableSnapshots(BuiltinSuggestionData builtin) throws Exception {
        Path root = root();
        try {
            write(presets(root).resolve("alpha.json"), presetJson("Alpha", "budget-a", null));
            SuggestionSnapshot first = ModelSuggestionStore.reload(root, builtin);
            check(ModelSuggestionStore.snapshot() == first, "reload publishes the snapshot it returns");
            List<String> ids = first.presetIds();
            String identity = first.listIdentity();
            check(first.isLoaded("alpha") && first.preset("alpha") != null, "alpha loaded");

            write(presets(root).resolve("beta.json"), presetJson("Beta", "budget-b", null));
            write(presets(root).resolve("alpha.json"), presetJson("Alpha 2", "budget-c", null));
            SuggestionSnapshot second = ModelSuggestionStore.reload(root, builtin);
            check(second != first && ModelSuggestionStore.snapshot() == second, "a new snapshot object is published");
            check(!identity.equals(second.listIdentity()), "the identity changed with the content");
            // The earlier snapshot still describes exactly what it did.
            checkEquals(ids, first.presetIds(), "old snapshot: same ids");
            checkEquals(identity, first.listIdentity(), "old snapshot: same identity");
            checkEquals("Alpha", first.preset("alpha").name(), "old snapshot: same content");
            check(!first.isLoaded("beta"), "old snapshot: no beta");
            checkEquals("Alpha 2", second.preset("alpha").name(), "new snapshot: new content");

            boolean immutable = true;
            try {
                second.presetIds().add("x");
                immutable = false;
            } catch (UnsupportedOperationException expected) {
                // fine
            }
            try {
                second.presets().clear();
                immutable = false;
            } catch (UnsupportedOperationException expected) {
                // fine
            }
            try {
                second.menuEntries().remove(0);
                immutable = false;
            } catch (UnsupportedOperationException expected) {
                // fine
            }
            try {
                second.warnings().add("x");
                immutable = false;
            } catch (UnsupportedOperationException expected) {
                // fine
            }
            check(immutable, "snapshot collections are unmodifiable");

            // The menu entries mirror the presets, in order, with the right origins and label kinds.
            checkEquals(second.presets().size(), second.menuEntries().size(), "one menu entry per preset");
            for (int i = 0; i < second.presets().size(); i++) {
                SuggestionPreset preset = second.presets().get(i);
                ModelSuggestionStore.PresetMenuEntry entry = second.menuEntries().get(i);
                checkEquals(preset.id(), entry.id(), "entry id");
                checkEquals(preset.origin(), entry.origin(), "entry origin");
                checkEquals(preset.nameKey(), entry.nameKey(), "entry nameKey");
                checkEquals(preset.name(), entry.name(), "entry name");
                checkEquals(preset.description(), entry.description(), "entry description");
                check((entry.nameKey() == null) != (entry.name() == null), "exactly one label form");
            }
            checkEquals(PresetOrigin.NEW, second.menuEntries().get(9).origin(), "alpha is new");
            checkEquals(List.of("alpha", "beta"), second.presetIds().subList(9, 11), "extras sorted by id");
            checkEquals(0, second.skippedFiles().size(), "nothing skipped");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** R6 and test 16: the identity is a digest of the resolved content, not of time, order or local state. */
    private static void identity(BuiltinSuggestionData builtin) throws Exception {
        Path a = root();
        Path b = root();
        Path c = root();
        try {
            SuggestionSnapshot none = build(a, builtin);
            check(IDENTITY.matcher(none.listIdentity()).matches(), "12 lowercase hex characters: " + none.listIdentity());
            checkEquals(none.listIdentity(), build(b, builtin).listIdentity(), "two independent loads of the built-ins agree");
            checkEquals(none.listIdentity(), build(a, builtin).listIdentity(), "an unchanged reload keeps it");
            Files.createDirectories(presets(a));
            checkEquals(none.listIdentity(), build(a, builtin).listIdentity(), "an empty folder is the same as no folder");

            // Same files created in different orders (so a directory may list them differently): same identity.
            String[] names = {"one", "two", "three", "four", "five"};
            for (String name : names) {
                write(presets(a).resolve(name + ".json"), presetJson("Preset " + name, "balance-b", null));
            }
            for (int i = names.length - 1; i >= 0; i--) {
                write(presets(b).resolve(names[i] + ".json"), presetJson("Preset " + names[i], "balance-b", null));
            }
            String withFiles = build(a, builtin).listIdentity();
            checkEquals(withFiles, build(b, builtin).listIdentity(), "creation order does not matter");
            check(!withFiles.equals(none.listIdentity()), "files change the identity");

            // A change to one file alone changes the identity; undoing it restores it.
            write(presets(b).resolve("three.json"), presetJson("Preset three", "balance-b",
                    "{\"doing-tasks\": {\"nonPatron\": \"gpt_6_luna\"}}"));
            String changedChoice = build(b, builtin).listIdentity();
            check(!changedChoice.equals(withFiles), "a changed choice changes the identity");
            write(presets(b).resolve("three.json"), presetJson("Preset three", "balance-b", null));
            checkEquals(withFiles, build(b, builtin).listIdentity(), "restoring the content restores the identity");
            write(presets(b).resolve("three.json"), presetJson("Preset three!", "balance-b", null));
            check(!build(b, builtin).listIdentity().equals(withFiles), "a changed name changes the identity");
            write(presets(b).resolve("three.json"), presetJson("Preset three", "balance-b", null).replace("}",
                    ", \"description\": \"d\"}"));
            check(!build(b, builtin).listIdentity().equals(withFiles), "a changed description changes the identity");
            write(presets(b).resolve("three.json"), presetJson("Preset three", "balance-a", null));
            check(!build(b, builtin).listIdentity().equals(withFiles), "a changed base changes the identity");
            write(presets(b).resolve("three.json"), presetJson("Preset three", "balance-b", null));
            // Whitespace in a file is not content.
            write(presets(b).resolve("three.json"), "\n  " + presetJson("Preset three", "balance-b", null) + "\n\n");
            checkEquals(withFiles, build(b, builtin).listIdentity(), "formatting does not matter");
            // A rejected choice resolves to the base's: same resolved content, same identity (the digest is of the result).
            write(presets(c).resolve("x.json"), presetJson("X", "balance-b",
                    "{\"doing-tasks\": {\"nonPatron\": \"gemini_3_5_flash\"}}"));
            Path d = root();
            try {
                write(presets(d).resolve("x.json"), presetJson("X", "balance-b", null));
                checkEquals(build(d, builtin).listIdentity(), build(c, builtin).listIdentity(),
                        "identity digests the resolved presets");
            } finally {
                RoutingTestSupport.deleteTree(d);
            }

            // F3: the label is length-prefixed like the description, so text cannot move between the two fields.
            // name "a|9:x" + description "abcde" and name "a" + description "x|5:abcde" must not share an identity.
            Path e = root();
            Path f = root();
            try {
                write(presets(e).resolve("clash.json"), "{\"schemaVersion\": 1, \"name\": \"a|9:x\", \"basedOn\": \"balance-b\","
                        + " \"description\": \"abcde\"}");
                write(presets(f).resolve("clash.json"), "{\"schemaVersion\": 1, \"name\": \"a\", \"basedOn\": \"balance-b\","
                        + " \"description\": \"x|5:abcde\"}");
                SuggestionSnapshot clashE = build(e, builtin);
                SuggestionSnapshot clashF = build(f, builtin);
                check(clashE.presets().stream().anyMatch(p -> p.id().equals("clash")), "name/description pair E loaded");
                check(clashF.presets().stream().anyMatch(p -> p.id().equals("clash")), "name/description pair F loaded");
                check(!clashE.listIdentity().equals(clashF.listIdentity()),
                        "moving text between label and description changes the identity (" + clashE.listIdentity() + ")");
            } finally {
                RoutingTestSupport.deleteTree(e);
                RoutingTestSupport.deleteTree(f);
            }

            // The effective surge schedule is part of it; a rejected surge file is not.
            write(a.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"rules\": []}");
            checkEquals(withFiles, build(a, builtin).listIdentity(), "an empty override changes nothing");
            write(a.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"rules\": [{\"model\": \"deepseek_v4_1_flash\","
                    + " \"multiplier\": 2.0, \"target\": null, \"windowsUtc\": []}]}");
            check(!build(a, builtin).listIdentity().equals(withFiles), "a different effective schedule changes the identity");
            write(a.resolve(SurgeScheduleFile.FILE_NAME), "{ broken");
            checkEquals(withFiles, build(a, builtin).listIdentity(), "a rejected surge file leaves the identity alone");

            // Removing every file goes back to the built-in identity.
            RoutingTestSupport.deleteTree(presets(b));
            checkEquals(none.listIdentity(), build(b, builtin).listIdentity(), "no files, built-in identity");
        } finally {
            RoutingTestSupport.deleteTree(a);
            RoutingTestSupport.deleteTree(b);
            RoutingTestSupport.deleteTree(c);
        }
    }

    /** Readers racing reloads only ever see one complete, self-consistent snapshot of the two alternating contents. */
    private static void concurrentReadersSeeWholeSnapshots(BuiltinSuggestionData builtin) throws Exception {
        Path a = root();
        Path b = root();
        try {
            for (int i = 0; i < 6; i++) {
                write(presets(a).resolve("pa" + i + ".json"), presetJson("A" + i, "budget-a", null));
            }
            for (int i = 0; i < 3; i++) {
                write(presets(b).resolve("pb" + i + ".json"), presetJson("B" + i, "performance-c",
                        "{\"doing-tasks\": {\"nonPatron\": \"gpt_6_luna\"}}"));
            }
            String identityA = build(a, builtin).listIdentity();
            String identityB = build(b, builtin).listIdentity();
            check(!identityA.equals(identityB), "the two contents differ");

            AtomicBoolean stop = new AtomicBoolean();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            List<Thread> readers = new ArrayList<>();
            for (int t = 0; t < 3; t++) {
                Thread reader = new Thread(() -> {
                    try {
                        while (!stop.get()) {
                            SuggestionSnapshot snapshot = ModelSuggestionStore.snapshot();
                            if (snapshot.state() != State.READY) {
                                continue; // the initial value before the first reload
                            }
                            String id = snapshot.listIdentity();
                            if (!id.equals(identityA) && !id.equals(identityB)) {
                                throw new AssertionError("a mixed or unknown identity: " + id);
                            }
                            // Everything else in the snapshot belongs to the same load as the identity.
                            if (!ModelSuggestionStore.identity(snapshot.presets(), snapshot.schedule()).equals(id)) {
                                throw new AssertionError("identity does not describe the presets in the snapshot");
                            }
                            int expected = id.equals(identityA) ? 9 + 6 : 9 + 3;
                            if (snapshot.presets().size() != expected || snapshot.menuEntries().size() != expected) {
                                throw new AssertionError("a half-loaded list: " + snapshot.presets().size());
                            }
                            for (int i = 0; i < expected; i++) {
                                if (!snapshot.presets().get(i).id().equals(snapshot.menuEntries().get(i).id())) {
                                    throw new AssertionError("menu and presets disagree");
                                }
                            }
                        }
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                });
                reader.setDaemon(true);
                readers.add(reader);
            }
            ModelSuggestionStore.reload(a, builtin);
            readers.forEach(Thread::start);
            for (int i = 0; i < 150; i++) {
                ModelSuggestionStore.reload(i % 2 == 0 ? b : a, builtin);
            }
            stop.set(true);
            for (Thread reader : readers) {
                reader.join(10_000);
            }
            if (failure.get() != null) {
                throw new AssertionError("concurrent reader saw a bad snapshot", failure.get());
            }
        } finally {
            RoutingTestSupport.deleteTree(a);
            RoutingTestSupport.deleteTree(b);
        }
    }

    /** Test 13: a real read error keeps the previous complete list and reports it; the first start loads the built-ins. */
    private static void folderThatCannotBeRead(BuiltinSuggestionData builtin) throws Exception {
        Path root = root();
        try {
            write(presets(root).resolve("keep.json"), presetJson("Keep me", "balance-c", null));
            SuggestionSnapshot good = ModelSuggestionStore.reload(root, builtin);
            check(good.isLoaded("keep") && good.folderError() == null, "loaded without error");

            RoutingTestSupport.deleteTree(presets(root));
            write(presets(root), "a file where the folder used to be");
            SuggestionSnapshot kept = ModelSuggestionStore.reload(root, builtin);
            check(kept.folderError() != null, "the error is reported");
            check(kept.isLoaded("keep"), "the previous complete list stays");
            checkEquals(good.presetIds(), kept.presetIds(), "same ids");
            checkEquals(good.listIdentity(), kept.listIdentity(), "same identity");
            check(ModelSuggestionStore.snapshot() == kept, "published");

            // The folder comes back: a normal load, error gone, new content.
            Files.delete(presets(root));
            write(presets(root).resolve("other.json"), presetJson("Other", "balance-c", null));
            SuggestionSnapshot recovered = ModelSuggestionStore.reload(root, builtin);
            check(recovered.folderError() == null && recovered.isLoaded("other") && !recovered.isLoaded("keep"),
                    "a normal load again");

            // A missing folder is not an error; the previous list is not kept for it.
            RoutingTestSupport.deleteTree(presets(root));
            SuggestionSnapshot missing = ModelSuggestionStore.reload(root, builtin);
            check(missing.folderError() == null && missing.presetIds().equals(ModelSuggestionStore.BUILTIN_PRESET_IDS),
                    "a missing folder is the nine built-ins");

            // First start (no previous list): built-ins only, error reported.
            write(presets(root), "a file where the folder should be");
            SuggestionSnapshot first = ModelSuggestionStore.build(root, builtin, SuggestionSnapshot.unavailable());
            check(first.folderError() != null, "reported on first start");
            checkEquals(ModelSuggestionStore.BUILTIN_PRESET_IDS, first.presetIds(), "only the nine built-ins on first start");
            check(first.state() == State.READY, "ready");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 15: the mod never writes into suggestion_presets/ or surge_schedule.json (bytes and mtimes stay). */
    private static void ownerFilesAreNeverWritten(BuiltinSuggestionData builtin) throws Exception {
        Path root = root();
        try {
            write(presets(root).resolve("good.json"), presetJson("Good", "budget-a", null));
            write(presets(root).resolve("bad.json"), "{ not json");
            write(presets(root).resolve("balance-a.json"), presetJson(null, null, null));
            write(presets(root).resolve("Upper.json"), "x");
            write(root.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"rules\": []}");
            // Age the files so a rewrite could not hide behind the same millisecond.
            for (Path file : new Path[] {presets(root).resolve("good.json"), presets(root).resolve("bad.json"),
                    presets(root).resolve("balance-a.json"), presets(root).resolve("Upper.json"),
                    root.resolve(SurgeScheduleFile.FILE_NAME)}) {
                Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L));
            }
            List<String> presetsBefore = RoutingTestSupport.fingerprint(presets(root));
            List<String> surgeBefore = List.of(RoutingTestSupport.fingerprint(root).stream()
                    .filter(f -> f.startsWith(SurgeScheduleFile.FILE_NAME)).findFirst().orElseThrow());

            ModelSuggestionStore.reload(root, builtin);
            ModelSuggestionStore.reload(root, builtin);
            ModelSuggestionStore.writeReferenceCopies(root, builtin);
            ModelSuggestionStore.reload(root, builtin);

            checkEquals(presetsBefore, RoutingTestSupport.fingerprint(presets(root)), "suggestion_presets/ is untouched");
            checkEquals(surgeBefore, List.of(RoutingTestSupport.fingerprint(root).stream()
                    .filter(f -> f.startsWith(SurgeScheduleFile.FILE_NAME)).findFirst().orElseThrow()),
                    "surge_schedule.json is untouched");
            check(!Files.exists(presets(root).resolve("good.json.tmp")), "no temporary file next to the owner's files");

            // The folder is not created by a load or by writing the reference copies.
            Path bare = root();
            try {
                ModelSuggestionStore.reload(bare, builtin);
                ModelSuggestionStore.writeReferenceCopies(bare, builtin);
                check(!Files.exists(presets(bare)), "suggestion_presets/ is never created by the mod");
                check(!Files.exists(bare.resolve(SurgeScheduleFile.FILE_NAME)), "surge_schedule.json is never created by the mod");
            } finally {
                RoutingTestSupport.deleteTree(bare);
            }
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** R9: nine complete example files and the schedule's reference copy; atomic, idempotent, never read. */
    private static void referenceCopies(BuiltinSuggestionData builtin) throws Exception {
        Path root = root();
        try {
            int written = ModelSuggestionStore.writeReferenceCopies(root, builtin);
            checkEquals(10, written, "nine example files plus surge_schedule.defaults.json");
            Path examples = root.resolve(ModelSuggestionStore.EXAMPLES_FOLDER_NAME);
            Set<String> names = new TreeSet<>();
            try (var stream = Files.list(examples)) {
                stream.forEach(p -> names.add(p.getFileName().toString()));
            }
            Set<String> expectedNames = new TreeSet<>();
            for (String id : ModelSuggestionStore.BUILTIN_PRESET_IDS) {
                expectedNames.add(id + ".json");
            }
            checkEquals(expectedNames, names, "exactly the nine file names, no temporary leftovers");
            check(Files.isRegularFile(root.resolve(SurgeScheduleFile.DEFAULTS_FILE_NAME)), "defaults file written");

            for (SuggestionPreset preset : builtin.presets()) {
                JsonElement parsed = StrictJson.readFile(examples.resolve(preset.id() + ".json"));
                JsonObject object = parsed.getAsJsonObject();
                check(StrictJson.isWholeNumber(object.get("schemaVersion"), 1), preset.id() + ": schemaVersion 1");
                checkEquals(BuiltinSuggestionData.englishNameFor(preset.id()), object.get("name").getAsString(), preset.id() + ": name");
                checkEquals(preset.id(), object.get("basedOn").getAsString(), preset.id() + ": basedOn is its own id");
                JsonObject features = object.getAsJsonObject("features");
                checkEquals(7, features.size(), preset.id() + ": all seven features");
                for (Player2Feature feature : Player2Feature.values()) {
                    JsonObject entry = features.getAsJsonObject(feature.key());
                    checkEquals(preset.choice(feature).nonPatron(), entry.get("nonPatron").getAsString(), preset.id() + " np");
                    checkEquals(preset.choice(feature).patron(), entry.get("patron").getAsString(), preset.id() + " patron");
                }
            }
            SurgeScheduleFile.Result defaults = SurgeScheduleFile.read(root.resolve(SurgeScheduleFile.DEFAULTS_FILE_NAME),
                    builtin.frontierIds());
            checkEquals(SurgeScheduleFile.Status.APPLIED, defaults.status(), "the defaults file is a valid schedule file");
            checkEquals(builtin.surgeSchedule().rules(), defaults.rules(), "equal to the built-in schedule");

            // Idempotent: nothing is rewritten when the content matches.
            List<Path> exampleFiles;
            try (var listing = Files.list(examples)) {
                exampleFiles = listing.toList();
            }
            for (Path file : exampleFiles) {
                Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L));
            }
            List<String> before = RoutingTestSupport.fingerprint(root);
            checkEquals(0, ModelSuggestionStore.writeReferenceCopies(root, builtin), "second call writes nothing");
            checkEquals(before, RoutingTestSupport.fingerprint(root), "bytes and mtimes unchanged");

            // A changed file is restored; its neighbours are left alone.
            write(examples.resolve("budget-b.json"), "edited by someone");
            Files.setLastModifiedTime(examples.resolve("budget-c.json"), java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L));
            checkEquals(1, ModelSuggestionStore.writeReferenceCopies(root, builtin), "one file rewritten");
            checkEquals(ModelSuggestionStore.exampleJson(builtin.preset("budget-b")),
                    Files.readString(examples.resolve("budget-b.json")), "restored");
            checkEquals(1_700_000_000_000L, Files.getLastModifiedTime(examples.resolve("budget-c.json")).toMillis(),
                    "the neighbour was not touched");

            // The examples come from the original built-in, never from a replacement file; and are never read back.
            write(presets(root).resolve("balance-c.json"), presetJson("Different C", null,
                    "{\"doing-tasks\": {\"nonPatron\": \"gpt_6_luna\"}}"));
            write(examples.resolve("garbage-extra.json"), "{ never read");
            write(examples.resolve("balance-a.json"), presetJson("Edited A", null, "{\"doing-tasks\": {\"nonPatron\": \"gpt_6_luna\"}}"));
            SuggestionSnapshot snapshot = ModelSuggestionStore.reload(root, builtin);
            checkEquals(9, snapshot.presets().size(),
                    "example files add no presets (only balance-c is replaced)");
            checkEquals("deepseek_v4_1_flash", snapshot.preset("balance-a").choice(Player2Feature.DOING_TASKS).nonPatron(),
                    "an edited example is not read");
            ModelSuggestionStore.writeReferenceCopies(root, builtin);
            checkEquals(ModelSuggestionStore.exampleJson(builtin.preset("balance-c")),
                    Files.readString(examples.resolve("balance-c.json")), "the balance-c example is the original built-in");
            check(Files.exists(examples.resolve("garbage-extra.json")), "files with other names are left alone");

            // Copying an example into suggestion_presets/ replaces that built-in; a renamed copy is a new preset.
            Path folder = presets(root);
            Files.deleteIfExists(folder.resolve("balance-c.json"));
            Files.copy(examples.resolve("performance-b.json"), folder.resolve("performance-b.json"));
            Files.copy(examples.resolve("performance-b.json"), folder.resolve("my-copy.json"));
            SuggestionSnapshot copies = ModelSuggestionStore.reload(root, builtin);
            checkEquals(0, copies.skippedFiles().size(), "both copies load");
            SuggestionPreset replaced = copies.preset("performance-b");
            checkEquals(PresetOrigin.REPLACEMENT, replaced.origin(), "same name replaces the built-in");
            SuggestionPreset renamed = copies.preset("my-copy");
            checkEquals(PresetOrigin.NEW, renamed.origin(), "renamed copy is a new preset");
            checkEquals("performance-b", renamed.basedOn(), "based on the preset it was copied from");
            for (Player2Feature feature : Player2Feature.values()) {
                checkEquals(builtin.preset("performance-b").choice(feature), renamed.choice(feature), "a copy starts as an exact copy");
                checkEquals(builtin.preset("performance-b").choice(feature), replaced.choice(feature), "and so does a replacement");
            }
            checkEquals(0, renamed.rejectedChoices() + renamed.warnings().size(), "no rejected choice and no warning in an example");
            checkEquals("Performance (test B)", renamed.name(), "the example's name is carried as a literal name");

            // A write failure only logs a warning: block the examples folder with a file.
            Path blocked = root();
            try {
                write(blocked.resolve(ModelSuggestionStore.EXAMPLES_FOLDER_NAME), "a file in the way");
                int count = ModelSuggestionStore.writeReferenceCopies(blocked, builtin);
                checkEquals(1, count, "only the schedule copy could be written");
                check(Files.isRegularFile(blocked.resolve(ModelSuggestionStore.EXAMPLES_FOLDER_NAME)), "the blocker is untouched");
                SuggestionSnapshot after = ModelSuggestionStore.reload(blocked, builtin);
                checkEquals(State.READY, after.state(), "routing carries on");
            } finally {
                RoutingTestSupport.deleteTree(blocked);
            }
            check(ModelSuggestionStore.writeReferenceCopies(root, null) == 0, "nothing is written without built-in data");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Static guard: no routing class reaches the network, the system zone or the config reload hook. */
    private static void routingSourcesStayOffline() throws Exception {
        Path sources = null;
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 5 && dir != null && sources == null; i++, dir = dir.getParent()) {
            for (String candidate : new String[] {"common/src/main/java", "src/main/java"}) {
                Path routing = dir.resolve(candidate).resolve("com/player2/playerengine/player2api/routing");
                if (Files.isDirectory(routing)) {
                    sources = routing;
                    break;
                }
            }
        }
        if (sources == null) {
            return;
        }
        String[] forbidden = {"java.net.", "HttpURLConnection", "HttpClient", "HTTPUtils", "Player2APIService",
                "registerReload", "ConfigHelper", "ThreadLocal"};
        try (var stream = Files.list(sources)) {
            for (Path file : (Iterable<Path>) stream.filter(p -> p.toString().endsWith(".java"))::iterator) {
                String text = Files.readString(file).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
                for (String token : forbidden) {
                    check(!text.contains(token), file.getFileName() + " must not mention " + token);
                }
            }
        }
    }
}
