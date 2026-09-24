package com.player2.playerengine.retrieval.locale;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import com.player2.playerengine.retrieval.SeedToolMetadata;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Canonical/seed identity subset used before the strict runtime resource gate. */
public final class RetrievalLocaleCoverageSelfTest {
    private RetrievalLocaleCoverageSelfTest() {}

    public static void runAll() {
        Set<String> retrievable = CanonicalCommandContracts.retrievableIds();
        Set<String> registeredNonRetrievable = CanonicalCommandContracts.registeredNonRetrievableIds();
        Set<String> metadataOnly = CanonicalCommandContracts.metadataOnlyIds();
        Set<String> expectedLive = CanonicalCommandContracts.expectedLiveIds();
        Set<String> seedIds = SeedToolMetadata.allIds();
        Set<String> seedRetrievableIds = SeedToolMetadata.retrievableIds();
        Set<String> seedNonRetrievableIds = SeedToolMetadata.nonRetrievableIds();
        LinkedHashSet<String> expectedSeedIds = new LinkedHashSet<>(expectedLive);
        expectedSeedIds.addAll(metadataOnly);

        require(retrievable.size() == 48, "canonical retrievable count changed");
        require(CanonicalCommandContracts.canonicalCommandSetHash()
                        .equals("4af9eb413116d0837211ea59bd01e8a567f89cdeceacfb9011fe92bc83f5bdb9"),
                "canonical command-set hash changed");
        require(registeredNonRetrievable.equals(Set.of("enchant_choose")),
                "registered-non-retrievable set changed");
        require(metadataOnly.equals(Set.of("explore", "mine_block", "stash")),
                "metadata-only set changed");
        require(expectedLive.size() == 49 && expectedLive.containsAll(retrievable)
                        && expectedLive.containsAll(registeredNonRetrievable),
                "expected live set is not the retrievable union");
        require(expectedSeedIds.size() == 52 && seedIds.size() == 52
                        && seedIds.equals(expectedSeedIds),
                "seed IDs are not the exact unique 52-command union");
        require(SeedToolMetadata.retrievable().size() == 48 && seedRetrievableIds.size() == 48
                        && seedRetrievableIds.equals(retrievable),
                "seed retrievable projection is not the exact 48-command set");
        require(SeedToolMetadata.nonRetrievable().size() == 4
                        && seedNonRetrievableIds.equals(Set.of(
                                "enchant_choose", "explore", "mine_block", "stash")),
                "seed non-retrievable projection changed");
        require(seedRetrievableIds.size() + seedNonRetrievableIds.size() == seedIds.size()
                        && seedRetrievableIds.stream().noneMatch(seedNonRetrievableIds::contains),
                "seed retrieval projections overlap");
        require(!retrievable.contains("enchant_choose")
                        && !SeedToolMetadata.retrievable().stream()
                                .anyMatch(document -> document.id().equals("enchant_choose")),
                "continuation entered retrieval authority");
        require(CanonicalCommandContracts.isRegisteredNonRetrievable("enchant_choose")
                        && !CanonicalCommandContracts.isMetadataOnly("enchant_choose"),
                "continuation classification collapsed");
        require(CanonicalCommandContracts.isMetadataOnly("explore")
                        && !CanonicalCommandContracts.isRegisteredNonRetrievable("explore"),
                "metadata-only classification collapsed");
        assertPreviewContract();
        assertContinuationContract();
        assertSchematicContracts();
        assertRegistrationFailures(expectedLive);
        missingCanonicalSlotFailsClosed();
    }

    private static void assertPreviewContract() {
        CanonicalCommandContracts.Intent preview = CanonicalCommandContracts.require("enchant_preview");
        require(preview.sourceIntentRevision() == 1, "preview revision changed");
        require(preview.canonicalSlots().isEmpty(), "preview unexpectedly gained slots");
        require(preview.registrationClass().equals("EnchantPreviewCommand"),
                "preview registration class changed");
        require(preview.canonicalContractHash()
                        .equals("7f5668510eb7fdd82fd576aa3d5b893d1471e9f04d277be4f4ae60365e6a0246"),
                "preview row hash changed");
    }

    private static void assertSchematicContracts() {
        CanonicalCommandContracts.Intent build = CanonicalCommandContracts.require("build");
        require(build.sourceIntentRevision() == 5
                        && build.registrationClass().equals("SchematicBuildCommand")
                        && build.canonicalSlots().equals(List.of("facing", "what", "x", "y", "z"))
                        && build.canonicalContractHash().equals(
                                "5b3d45c40bb0b71ee4d5aa233f3210b77e3c5f526612c24358bb0fbc5aafd9d4"),
                "build revision-5 AI-only site contract changed");

        CanonicalCommandContracts.Intent repair = CanonicalCommandContracts.require("repair_structure");
        require(repair.sourceIntentRevision() == 2
                        && repair.registrationClass().equals("SchematicRepairCommand")
                        && repair.canonicalSlots().equals(List.of("what"))
                        && repair.canonicalContractHash().equals(
                                "00978efed165a8b23c180691cf76694c693ff39ebf72d29c01facd046ca858a0"),
                "repair_structure contract changed");

        CanonicalCommandContracts.Intent locate = CanonicalCommandContracts.require("locate_waypoints");
        require(locate.sourceIntentRevision() == 2
                        && locate.canonicalSlots().equals(List.of("query"))
                        && locate.canonicalContractHash().equals(
                                "6c5a0383458173ad9ecebfee5269f023076f3e83f174b5b76ca12d970b72dc0e"),
                "locate_waypoints revision-2 contract changed");
    }

    private static void assertContinuationContract() {
        CanonicalCommandContracts.RegisteredNonRetrievable descriptor =
                CanonicalCommandContracts.registeredNonRetrievable().get("enchant_choose");
        require(descriptor != null, "continuation descriptor missing");
        require(descriptor.registrationClass().equals("EnchantChooseCommand"),
                "continuation registration class changed");
        require(descriptor.syntax().equals("enchant_choose <offer_token> <row_1_to_3>"),
                "continuation syntax changed");
        require(descriptor.rationale().equals("server-issued continuation only"),
                "continuation rationale changed");
        require(descriptor.contractSources().equals(List.of(
                        "common/src/main/java/com/player2/playerengine/PlayerEngineCommands.java",
                        "common/src/main/java/com/player2/playerengine/commands/EnchantChooseCommand.java")),
                "continuation source paths changed");
        CanonicalCommandContracts.SlotValidator token = descriptor.slotValidators().get("offer_token");
        require(token != null && token.pattern().equals("[A-Za-z0-9_-]{22}")
                        && token.allowedValues().isEmpty(), "offer token bounds changed");
        CanonicalCommandContracts.SlotValidator row = descriptor.slotValidators().get("row_1_to_3");
        require(row != null && row.pattern().equals("(?:1|2|3)")
                        && row.allowedValues().equals(List.of("1", "2", "3")),
                "continuation row bounds changed");
    }

    private static void assertRegistrationFailures(Set<String> expectedLive) {
        LinkedHashSet<String> missing = new LinkedHashSet<>(expectedLive);
        missing.remove("enchant_choose");
        require(!RetrievalLocaleCoverageVerifier.verify(missing, null).success(),
                "missing live executor was accepted");

        LinkedHashSet<String> extra = new LinkedHashSet<>(expectedLive);
        extra.add("explore");
        require(!RetrievalLocaleCoverageVerifier.verify(extra, null).success(),
                "extra metadata executor was accepted");

        LinkedHashSet<String> misclassified = new LinkedHashSet<>(
                CanonicalCommandContracts.retrievableIds());
        misclassified.remove("enchant_preview");
        misclassified.add("enchant_choose");
        require(!RetrievalLocaleCoverageVerifier.verify(misclassified, null).success(),
                "misclassified continuation executor was accepted");
    }

    private static void missingCanonicalSlotFailsClosed() {
        String path = "data/playerengine/command_retrieval/v2/locales/fr_fr.json";
        byte[] bytes = ProductionLocaleCatalogLoaderSelfTest.read(
                RetrievalLocaleCoverageSelfTest.class.getClassLoader(), path);
        JsonObject root = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        JsonArray commands = root.getAsJsonArray("commands");
        boolean removed = false;
        for (int index = 0; index < commands.size(); index++) {
            JsonArray slots = commands.get(index).getAsJsonObject().getAsJsonArray("slots");
            if (slots.size() > 0) {
                slots.remove(0);
                removed = true;
                break;
            }
        }
        if (!removed) throw new AssertionError("slot mutation fixture had no canonical slot");
        try {
            RetrievalLocaleCatalog.parseV2(root.toString(), CanonicalCommandContracts.retrievableIds());
            throw new AssertionError("pack missing a canonical slot was accepted");
        } catch (RetrievalLocaleCatalog.LocaleResourceException expected) {
            if (!"PACK_STALE_INTENT".equals(expected.getMessage())) {
                throw new AssertionError("missing slot used the wrong bounded reason", expected);
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
