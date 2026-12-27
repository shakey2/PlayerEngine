package com.player2.playerengine.schematics;

import java.util.List;

/** Deterministic matching and abstention fixtures for schematic-match-v1. */
public final class SchematicMatchPolicySelfTest {
    private SchematicMatchPolicySelfTest() {
    }

    public static void main(String[] args) throws Exception {
        SchematicCatalogService service = SchematicCatalogSelfTest.loadPackagedForMatchTest();
        SchematicCatalogEntry entry = service.entries().get(0);
        require(service.match("Maximum-Level Enchanting Station — Compact Two-Tier").kind()
                        == SchematicCatalogService.MatchKind.EXACT_CANONICAL,
                "canonical name wins exactly");
        for (String alias : entry.aliases()) {
            require(service.match(alias).kind() == SchematicCatalogService.MatchKind.EXACT_ALIAS,
                    "every reviewed alias wins exactly: " + alias);
        }
        require(service.match("maximum_level_enchanting_station").kind()
                        == SchematicCatalogService.MatchKind.FAMILY_DEFAULT,
                "family selects only its reviewed default");
        for (String request : List.of(
                "enchanting setup",
                "enchant station",
                "enchanting station",
                "fresh enchanting setup",
                "please build maximum level enchanting station",
                "maximum level enchanting station please",
                "maximum station enchanting level",
                "COMPACT, TWO-TIER enchanting setup",
                "compact maximum enchanting station",
                "compact enchanting setup",
                "enchant setup",
                "enchantment station",
                "basic bookshelf-surrounded enchanting table",
                "straightforward enchanting area with a table and bookshelves",
                "compact enchanting table setup",
                "enchantng setup")) {
            require(service.match(request).matched(),
                    "natural request uniquely matches: " + request);
        }
        for (String request : List.of(
                "compact design", "compact two-tier design", "compact one", "stable station", "oak enchanting setup",
                "large enchanting setup", "modern enchanting setup", "bookshelf", "table", "simple 3x3 platform",
                "unrelated structure", "please make this for me")) {
            require(!service.match(request).matched(), "weak or unrelated request abstains: " + request);
        }
        for (String request : List.of(
                "enchant my item", "enchanting my item", "enchantment my item", "Locating A Table!!!",
                "compact find an enchanting table", "please build enchanting table", "enchanting table",
                "enchantment table", "compact enchanting table", "two-tier enchanting table",
                "ENCHANTING TABLE?", "library", "WALL")) {
            require(service.match(request).kind() == SchematicCatalogService.MatchKind.NEGATIVE,
                    "negative/confusable remains negative: " + request);
        }
        for (String request : List.of(
                "single layer max enchanting setup", "1-layer maximum enchanting station", "tier 1 enchanting setup",
                "four layer enchanting setup", "two layers and one tier enchanting setup")) {
            require(!service.match(request).matched(), "incompatible layer constraint abstains: " + request);
        }
        require(service.match("x".repeat(SchematicCatalogService.MAX_QUERY_CODE_POINTS + 1)).kind()
                        == SchematicCatalogService.MatchKind.NO_MATCH,
                "over-cap request is rejected before normalization");
        require(SchematicCatalogService.validQueryBounds("x".repeat(512)),
                "the frozen code-point query boundary is accepted");
        require(SchematicCatalogService.validQueryBounds("😀".repeat(512)),
                "the frozen UTF-8 query boundary is accepted");
        require(!SchematicCatalogService.validQueryBounds("😀".repeat(513)),
                "a request over both frozen query bounds is rejected");
        require(SchematicCatalogService.classifyScored(
                        SchematicCatalogService.MIN_MATCH_SCORE - 1.0e-12d, 0.0d, false)
                        == SchematicCatalogService.MatchKind.NO_MATCH,
                "score immediately below the frozen threshold abstains");
        require(SchematicCatalogService.classifyScored(
                        SchematicCatalogService.MIN_MATCH_SCORE, 0.0d, false)
                        == SchematicCatalogService.MatchKind.SCORED,
                "score exactly at the frozen threshold is accepted");
        require(SchematicCatalogService.classifyScored(
                        SchematicCatalogService.MIN_MATCH_SCORE + 1.0e-12d, 0.0d, false)
                        == SchematicCatalogService.MatchKind.SCORED,
                "score immediately above the frozen threshold is accepted");
        require(SchematicCatalogService.classifyScored(1.0d,
                        1.0d - SchematicCatalogService.MIN_RUNNER_UP_MARGIN + 1.0e-12d, true)
                        == SchematicCatalogService.MatchKind.AMBIGUOUS,
                "margin immediately below the frozen margin abstains");
        require(SchematicCatalogService.classifyScored(1.0d,
                        1.0d - SchematicCatalogService.MIN_RUNNER_UP_MARGIN, true)
                        == SchematicCatalogService.MatchKind.SCORED,
                "margin exactly at the frozen margin is accepted");
        require(SchematicCatalogService.classifyScored(1.0d,
                        1.0d - SchematicCatalogService.MIN_RUNNER_UP_MARGIN - 1.0e-12d, true)
                        == SchematicCatalogService.MatchKind.SCORED,
                "margin immediately above the frozen margin is accepted");
        require(SchematicCatalogService.classifyScored(1.0d, 1.0d, true)
                        == SchematicCatalogService.MatchKind.AMBIGUOUS,
                "an exact tie abstains");
        require(!SchematicCatalogService.hasNegativeCollision(
                        SchematicCatalogService.NEAR_NEGATIVE_THRESHOLD - 1.0e-12d),
                "negative similarity immediately below the gate does not collide");
        require(SchematicCatalogService.hasNegativeCollision(
                        SchematicCatalogService.NEAR_NEGATIVE_THRESHOLD),
                "negative similarity exactly at the gate collides");
        require(SchematicCatalogService.hasNegativeCollision(
                        SchematicCatalogService.NEAR_NEGATIVE_THRESHOLD + 1.0e-12d),
                "negative similarity immediately above the gate collides");

        List<SchematicCatalogService.MatchCandidate> variants = List.of(
                new SchematicCatalogService.MatchCandidate(
                        "compact", "Maximum Enchanting Station", "maximum_enchanting_station", "compact",
                        List.of("compact enchanting station"), "A compact enchanting station.",
                        List.of("two construction layers")),
                new SchematicCatalogService.MatchCandidate(
                        "large", "Maximum Enchanting Station", "maximum_enchanting_station", "large",
                        List.of("large enchanting station"), "A large enchanting station.",
                        List.of("one construction layer")));
        SchematicCatalogService.CandidateDecision variant =
                SchematicCatalogService.evaluateCandidates("compact enchanting station", variants);
        require(variant.kind() == SchematicCatalogService.MatchKind.SCORED
                        && variant.candidateId().equals("compact"),
                "explicit variant facet selects the compatible candidate");
        require(SchematicCatalogService.evaluateCandidates("enchanting setup", null).kind()
                        == SchematicCatalogService.MatchKind.NO_MATCH,
                "null synthetic candidates abstain safely");
        require(SchematicCatalogService.evaluateCandidates(
                        "enchanting setup",
                        java.util.Collections.nCopies(SchematicCatalogService.MAX_ENTRIES + 1,
                                new SchematicCatalogService.MatchCandidate(
                                        "candidate", "Candidate", "candidate", "default", List.of(),
                                        "A candidate.", List.of()))).kind() == SchematicCatalogService.MatchKind.NO_MATCH,
                "over-cap synthetic candidates abstain safely");

        List<SchematicCatalogService.MatchCandidate> facets = List.of(
                new SchematicCatalogService.MatchCandidate(
                        "oak", "Oak Modern Large Bridge", "bridge", "oak_modern_large",
                        List.of("oak bridge", "modern bridge", "large bridge"),
                        "An oak modern large bridge.", List.of()),
                new SchematicCatalogService.MatchCandidate(
                        "stone", "Stone Rustic Compact Bridge", "bridge", "stone_rustic_compact",
                        List.of("stone bridge", "rustic bridge", "compact bridge"),
                        "A stone rustic compact bridge.", List.of()));
        for (String request : List.of("oak bridge", "modern bridge", "large bridge")) {
            require(SchematicCatalogService.evaluateCandidates(request, facets).candidateId().equals("oak"),
                    "supported oak/modern/large facet selects oak candidate: " + request);
        }
        for (String request : List.of("stone bridge", "rustic bridge", "compact bridge")) {
            require(SchematicCatalogService.evaluateCandidates(request, facets).candidateId().equals("stone"),
                    "supported stone/rustic/compact facet selects stone candidate: " + request);
        }
        for (String request : List.of("birch bridge", "purple bridge", "oak stone bridge", "large compact bridge")) {
            require(!SchematicCatalogService.evaluateCandidates(request, facets).kind().equals(
                            SchematicCatalogService.MatchKind.SCORED),
                    "unknown or conflicting facet abstains: " + request);
        }

        SchematicCatalogService.MatchCandidate noLayer = new SchematicCatalogService.MatchCandidate(
                "plain", "Plain Bridge", "bridge", "default", List.of("plain bridge"),
                "A plain bridge.", List.of());
        require(SchematicCatalogService.evaluateCandidates("plain bridge", List.of(noLayer)).kind()
                        == SchematicCatalogService.MatchKind.SCORED,
                "a candidate without a layer facet still matches unconstrained identity");
        require(SchematicCatalogService.evaluateCandidates("plain bridge one layer", List.of(noLayer)).kind()
                        != SchematicCatalogService.MatchKind.SCORED,
                "a requested layer count cannot match a candidate with no layer facet");

        SchematicCatalogService.ExactCandidate exactTarget = new SchematicCatalogService.ExactCandidate(
                "target", entry.canonicalName(), entry.familyId(), entry.defaultVariant(), entry.aliases());
        SchematicCatalogService.ExactCandidate unrelated = new SchematicCatalogService.ExactCandidate(
                "unrelated", "Unrelated Structure", "unrelated_structure", true, List.of("unrelated alias"));
        List<SchematicCatalogService.ExactCandidate> exactBase = List.of(exactTarget);
        List<SchematicCatalogService.ExactCandidate> exactWithUnrelated = List.of(exactTarget, unrelated);
        for (String request : List.of(
                entry.canonicalName(), entry.aliases().get(0), entry.familyId())) {
            SchematicCatalogService.ExactMatch before =
                    SchematicCatalogService.exactCandidate(request, exactBase);
            SchematicCatalogService.ExactMatch after =
                    SchematicCatalogService.exactCandidate(request, exactWithUnrelated);
            require(before.matched() && after.matched()
                            && before.kind() == after.kind()
                            && before.id().equals(after.id()),
                    "unrelated future entry cannot change exact match: " + request);
        }

        List<SchematicCatalogService.MatchCandidate> tie = List.of(
                new SchematicCatalogService.MatchCandidate(
                        "north", "Garden Bridge", "garden_bridge", "north", List.of(),
                        "A garden bridge.", List.of()),
                new SchematicCatalogService.MatchCandidate(
                        "south", "Garden Bridge", "garden_bridge", "south", List.of(),
                        "A garden bridge.", List.of()));
        require(SchematicCatalogService.evaluateCandidates("garden bridge", tie).kind()
                        == SchematicCatalogService.MatchKind.AMBIGUOUS,
                "an exact synthetic tie abstains");

        List<SchematicCatalogService.MatchCandidate> near = List.of(
                new SchematicCatalogService.MatchCandidate(
                        "bridge", "Garden Bridge", "garden_bridge", "default", List.of(),
                        "A garden bridge.", List.of()),
                new SchematicCatalogService.MatchCandidate(
                        "bridgex", "Garden Bridgex", "garden_bridge", "alternate", List.of(),
                        "A garden bridgex.", List.of()));
        require(SchematicCatalogService.evaluateCandidates("garden bridge", near).kind()
                        == SchematicCatalogService.MatchKind.AMBIGUOUS,
                "a near synthetic runner-up abstains");

        List<SchematicCatalogService.MatchCandidate> clear = List.of(
                new SchematicCatalogService.MatchCandidate(
                        "watchtower", "Amber Watchtower", "amber_watchtower", "default", List.of(),
                        "A watchtower.", List.of()),
                new SchematicCatalogService.MatchCandidate(
                        "house", "Amber House", "amber_house", "default", List.of(),
                        "A house.", List.of()));
        SchematicCatalogService.CandidateDecision winner =
                SchematicCatalogService.evaluateCandidates("amber watchtower", clear);
        require(winner.kind() == SchematicCatalogService.MatchKind.SCORED
                        && winner.candidateId().equals("watchtower"),
                "a clear synthetic winner is selected");
        require(entry.availableForNewBuild(), "active revision is buildable");
        require(entry.revisionKey().stableId().contains(entry.semanticFingerprintSha256()),
                "match result freezes the exact semantic revision");
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
