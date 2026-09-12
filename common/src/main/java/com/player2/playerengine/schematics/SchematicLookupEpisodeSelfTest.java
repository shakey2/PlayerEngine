package com.player2.playerengine.schematics;

/** Pure fixtures for schematic-reword-signature-v1 and the four-search episode. */
public final class SchematicLookupEpisodeSelfTest {
    private SchematicLookupEpisodeSelfTest() {
    }

    public static void run() {
        materialAndNonMaterialRewords();
        boundedEpisodeAndReset();
        totalAutomaticAttemptCap();
        automaticNoCommandTurns();
        lifecycleStateChecks();
        failureDiscriminatorLifecycle();
        inputCaps();
        exactTargetSurvivesEveryCatalogRetry();
    }

    public static void main(String[] args) {
        run();
        System.out.println("SchematicLookupEpisodeSelfTest: all checks passed");
    }

    private static void exactTargetSurvivesEveryCatalogRetry() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        SchematicLookupEpisode.BuildTarget target = new SchematicLookupEpisode.BuildTarget(-71, -24, 39, "EAST");
        check("east".equals(target.facing()), "cardinal token must normalize without bot-facing conversion");
        check(episode.begin("enchanting station", target).target().equals(target), "first explicit target must pin");
        check(episode.begin("compact enchanting station", target).searchAllowed(),
                "material reword at the identical exact target must remain eligible");
        check(episode.begin("compact enchanting station!!!", target).target().equals(target),
                "non-material reword must retain the exact target");
        check(episode.recordAutomaticNoCommand().target().equals(target),
                "automatic no-command correction must retain the exact target");
        for (SchematicLookupEpisode.BuildTarget changed : java.util.List.of(
                new SchematicLookupEpisode.BuildTarget(-70, -24, 39, "east"),
                new SchematicLookupEpisode.BuildTarget(-71, -23, 39, "east"),
                new SchematicLookupEpisode.BuildTarget(-71, -24, 40, "east"))) {
            SchematicLookupEpisode.Attempt rejected = episode.begin("oak enchanting station", changed);
            check(rejected.decision() == SchematicLookupEpisode.Decision.TARGET_CHANGED
                            && rejected.target().equals(target) && episode.searchesUsed() == 2,
                    "a changed coordinate must not search, consume material retries, or replace the target");
        }
        check(episode.begin("oak enchanting station", new SchematicLookupEpisode.BuildTarget(-71, -24, 39, "west"))
                        .decision() == SchematicLookupEpisode.Decision.EXHAUSTED,
                "target-changing attempts must share the automatic cap");
        episode.reset();
        SchematicLookupEpisode.BuildTarget replacement = new SchematicLookupEpisode.BuildTarget(9, 70, -12, "south");
        check(episode.begin("stone house", replacement).target().equals(replacement),
                "an explicit episode reset must release the old target");
        SchematicLookupEpisode.Attempt rotated = episode.begin("wood house",
                new SchematicLookupEpisode.BuildTarget(9, 70, -12, "north"));
        check(rotated.decision() == SchematicLookupEpisode.Decision.TARGET_CHANGED
                        && rotated.target().equals(replacement),
                "rotation changes must reject just like coordinate changes");
        check(episode.begin(null, null).target().equals(replacement),
                "malformed retry arguments must not erase a pinned target");
    }

    private static void materialAndNonMaterialRewords() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        SchematicLookupEpisode.Attempt initial = episode.begin("Please build a HOUSE");
        check(initial.searchAllowed() && initial.searchNumber() == 1, "initial search is allowed");
        check(episode.begin("house!!!").decision()
                        == SchematicLookupEpisode.Decision.NON_MATERIAL_REWORD,
                "case and punctuation do not consume a retry");
        check(episode.begin("house house").decision()
                        == SchematicLookupEpisode.Decision.NON_MATERIAL_REWORD,
                "duplicate multiplicity does not consume a retry");
        check(episode.begin("please make the house").decision()
                        == SchematicLookupEpisode.Decision.NON_MATERIAL_REWORD,
                "filler-only edits do not consume a retry");
        check(episode.begin("wooden cottage").searchAllowed(), "synonym reword searches");
        check(episode.begin("large wooden cottage").searchAllowed(), "size addition searches");
        check(episode.begin("pleaseplease house").searchAllowed(),
                "filler removal uses exact tokens, not substrings");
        check(episode.searchesUsed() == 4, "only material searches consume the four slots");

        SchematicLookupEpisode order = new SchematicLookupEpisode();
        check(order.begin("oak house").searchAllowed(), "ordered-token fixture starts");
        check(order.begin("  house   oak  ").decision()
                        == SchematicLookupEpisode.Decision.NON_MATERIAL_REWORD,
                "token order and duplicated whitespace are non-material");
    }

    private static void boundedEpisodeAndReset() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        check(episode.begin("enchanting setup").retriesUsed() == 0, "initial uses zero retries");
        check(episode.begin("level 30 bookshelf ring").retriesUsed() == 1, "first retry counted");
        check(episode.begin("compact level 30 shelves").retriesUsed() == 2, "second retry counted");
        SchematicLookupEpisode.Attempt last = episode.begin("two tier enchantment station");
        check(last.finalAllowedSearch() && last.retriesUsed() == 3 && last.retriesLeft() == 0,
                "third retry is the final allowed search");
        check(episode.begin("another design").decision() == SchematicLookupEpisode.Decision.EXHAUSTED,
                "a fifth search is blocked");
        episode.reset();
        check(episode.totalAttemptsUsed() == 0 && !episode.hasPendingEpisode(),
                "reset clears material and total-attempt counters");
        check(episode.begin("another design").searchNumber() == 1, "real-user reset opens a new episode");
    }

    private static void totalAutomaticAttemptCap() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        check(episode.begin("oak house").searchAllowed(), "total-cap fixture starts materially");
        SchematicLookupEpisode.Attempt terminal = null;
        for (int index = 0; index < SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS - 1; index++) {
            terminal = episode.begin(index % 2 == 0 ? "house oak" : "");
            if (index < SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS - 2) {
                check(terminal.decision() != SchematicLookupEpisode.Decision.EXHAUSTED,
                        "invalid/duplicate turns remain bounded before the cap");
            }
        }
        check(terminal != null && terminal.decision() == SchematicLookupEpisode.Decision.EXHAUSTED
                        && terminal.totalAttemptCapReached()
                        && terminal.totalAttemptsUsed() == SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS
                        && terminal.totalAttemptsLeft() == 0
                        && terminal.retriesUsed() == 0,
                "alternating invalid/duplicate turns terminally exhaust the total cap without fake retries");
        check(episode.begin("another materially different design").decision()
                        == SchematicLookupEpisode.Decision.EXHAUSTED,
                "total-cap exhaustion remains terminal");
        check(episode.hasPendingEpisode(), "total-cap exhaustion retains the open episode until reset");
        episode.reset();
        check(!episode.hasPendingEpisode() && episode.totalAttemptsUsed() == 0,
                "total-cap reset clears the episode");
    }

    private static void automaticNoCommandTurns() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        SchematicLookupEpisode.Attempt first = episode.begin("enchant station");
        String firstDiscriminator = episode.failureDiscriminator();
        SchematicLookupEpisode.Attempt missing = episode.recordAutomaticNoCommand();
        check(missing.totalAttemptsUsed() == 2
                        && missing.searchNumber() == first.searchNumber()
                        && missing.retriesUsed() == first.retriesUsed()
                        && episode.searchesUsed() == 1,
                "a missing automatic command charges only the total-attempt budget");
        check(episode.failureDiscriminator().equals(firstDiscriminator),
                "a missing automatic command preserves the private material-search identity");

        SchematicLookupEpisode.Attempt terminal = missing;
        while (!terminal.totalAttemptCapReached()) {
            terminal = episode.recordAutomaticNoCommand();
        }
        check(terminal.decision() == SchematicLookupEpisode.Decision.EXHAUSTED
                        && terminal.totalAttemptsUsed() == SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS
                        && episode.searchesUsed() == 1
                        && terminal.retriesUsed() == 0,
                "no-command turns stop at the shared cap without inventing material retries");
        check(episode.recordAutomaticNoCommand().equals(terminal)
                        && episode.totalAttemptsUsed() == SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS,
                "an already-terminal no-command transition is stable and cannot exceed the cap");
    }

    private static void lifecycleStateChecks() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        check(!episode.hasPendingEpisode(), "new episode has no pending retry state");
        check(episode.begin("oak cottage").searchAllowed(), "lifecycle fixture starts a search");
        check(episode.hasPendingEpisode(), "a material search opens a pending episode");
        check(episode.begin("cottage oak").decision()
                        == SchematicLookupEpisode.Decision.NON_MATERIAL_REWORD,
                "automatic reword does not consume or clear the pending episode");
        check(episode.hasPendingEpisode(), "automatic retry preserves the pending episode");
        episode.reset();
        check(!episode.hasPendingEpisode(), "abandonment/give-up closes the pending episode");
        check(episode.begin("new player request").searchNumber() == 1,
                "a fresh player episode starts at search one");
    }

    private static void failureDiscriminatorLifecycle() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        check(episode.failureDiscriminator().isEmpty(), "new episode has no failure discriminator");
        SchematicLookupEpisode.Attempt first = episode.begin("enchanting station");
        String firstDiscriminator = episode.failureDiscriminator();
        check(first.searchAllowed() && firstDiscriminator.equals("query:" + first.signatureSha256()),
                "a material attempt exposes only its private signature");
        check(!firstDiscriminator.contains("enchanting"),
                "the failure discriminator must not retain raw query text");
        SchematicLookupEpisode.Attempt repeat = episode.begin("enchanting station!!!");
        check(repeat.decision() == SchematicLookupEpisode.Decision.NON_MATERIAL_REWORD
                        && episode.failureDiscriminator().equals(firstDiscriminator),
                "an unchanged normalized query keeps the same private guard identity");
        SchematicLookupEpisode.Attempt second = episode.begin("compact enchanting station");
        check(second.searchAllowed() && !episode.failureDiscriminator().equals(firstDiscriminator),
                "a material reword receives a distinct private guard identity");

        episode.reset();
        episode.begin("");
        check(episode.failureDiscriminator().equals("invalid_request"),
                "invalid attempts use a fixed private guard identity");
        episode.reset();
        episode.begin("one");
        episode.begin("two");
        episode.begin("three");
        episode.begin("four");
        check(episode.begin("five").decision() == SchematicLookupEpisode.Decision.EXHAUSTED
                        && episode.failureDiscriminator().equals("exhausted"),
                "exhaustion uses a fixed private guard identity");
    }

    private static void inputCaps() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        check(episode.begin("").decision() == SchematicLookupEpisode.Decision.INVALID_REQUEST,
                "blank request is invalid");
        check(episode.hasPendingEpisode() && episode.totalAttemptsUsed() == 1,
                "invalid input still belongs to the bounded episode");
        check(episode.begin("x".repeat(SchematicLookupEpisode.MAX_QUERY_CODE_POINTS + 1)).decision()
                        == SchematicLookupEpisode.Decision.INVALID_REQUEST,
                "code-point cap is enforced");
        check(episode.begin("é".repeat(SchematicLookupEpisode.MAX_TOKEN_CODE_POINTS)).searchAllowed(),
                "bounded NFC UTF-8 content remains valid");
        check(episode.begin("z".repeat(SchematicLookupEpisode.MAX_TOKEN_CODE_POINTS + 1)).decision()
                        == SchematicLookupEpisode.Decision.INVALID_REQUEST,
                "token cap is enforced");
        check(episode.begin("x ".repeat(SchematicLookupEpisode.MAX_TOKENS) + "y").decision()
                        == SchematicLookupEpisode.Decision.INVALID_REQUEST,
                "token-count cap is enforced");
        check(episode.begin("please build a the").decision()
                        == SchematicLookupEpisode.Decision.NON_MATERIAL_REWORD,
                "empty-after-filter is non-material");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("Schematic lookup episode self-test failed: " + message);
        }
    }
}
