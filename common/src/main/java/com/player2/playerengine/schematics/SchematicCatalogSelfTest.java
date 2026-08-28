package com.player2.playerengine.schematics;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

/** Focused executable contract for strict catalog publication and immutable launch authority. */
public final class SchematicCatalogSelfTest {
    private static final HolderLookup.Provider TEST_REGISTRIES =
            RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    private static final ResourceLocation FIXTURE = ResourceLocation.fromNamespaceAndPath(
            "playerengine", "structure/maximum_level_enchanting_station/compact_two_tier.nbt");
    private static final String SEMANTIC_SHA =
            "00dcb8b3c5be64c5bb9cec47c99fb5962d4adaec65f64cae2cdaa748a4bb6098";

    private SchematicCatalogSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        byte[] manifest = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/catalog.json");
        byte[] fixture = resourceBytes(
                "/data/playerengine/structure/maximum_level_enchanting_station/compact_two_tier.nbt");
        byte[] ledger = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/published-revisions.json");
        byte[] blockEntityPolicy = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/vanilla-block-entity-policy.json");
        byte[] placementPolicy = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/vanilla-placement-policy.json");
        byte[] vectors = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/blueprint-v1-reference-vectors.json");

        CountingResources resources = new CountingResources(
                manifest, fixture, ledger, blockEntityPolicy, placementPolicy, vectors);
        SchematicCatalogService service = new SchematicCatalogService();
        SchematicCatalogService.CatalogOutcome loaded = service.reload(TEST_REGISTRIES, resources);
        require(loaded.available(), "valid generation loads");
        require(service.state() == SchematicCatalogService.CatalogState.AVAILABLE,
                "available state published");
        require(service.entries().size() == 1, "exact manifest row count");
        require(resources.catalogOpens.get() == 1, "manifest opened once");
        require(resources.fixtureOpens.get() == 1, "payload opened once");
        require(resources.ledgerOpens.get() == 1, "approved ledger opened once");
        require(resources.blockEntityPolicyOpens.get() == 1, "block-entity policy opened once");
        require(resources.placementPolicyOpens.get() == 1, "placement policy opened once");
        require(resources.vectorOpens.get() == 1, "reference vectors opened once");

        SchematicCatalogEntry frozen = service.entries().get(0);
        require(SEMANTIC_SHA.equals(
                        SchematicBlueprintCodec.semanticFingerprintSha256(frozen.blueprint())),
                "semantic fingerprint is launch authority");
        require(service.byRevision(frozen.revisionKey()).orElseThrow() == frozen,
                "revision lookup preserves immutable row");
        require(service.match("level 30 enchanting setup").matched(), "reviewed alias matches");
        require(service.match("enchant my item").kind()
                        == SchematicCatalogService.MatchKind.NEGATIVE,
                "non-intent abstains");
        require(!service.match("unreviewed castle tower").matched(),
                "unreviewed request abstains");

        byte[] invalidManifest = new String(manifest, java.nio.charset.StandardCharsets.UTF_8)
                .replace("\"schemaVersion\": 1", "\"schemaVersion\": 2")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        SchematicCatalogService.CatalogOutcome invalid = service.reload(TEST_REGISTRIES,
                new CountingResources(
                        invalidManifest, fixture, ledger, blockEntityPolicy, placementPolicy, vectors));
        require(invalid.state() == SchematicCatalogService.CatalogState.CATALOG_INVALID,
                "bad generation quarantined");
        require(service.entries().isEmpty(), "invalid generation publishes no partial rows");
        require(SEMANTIC_SHA.equals(
                        SchematicBlueprintCodec.semanticFingerprintSha256(frozen.blueprint())),
                "already frozen operation remains immutable after reload failure");

        byte[] tamperedManifest = new String(
                        manifest, java.nio.charset.StandardCharsets.UTF_8)
                .replace("Compact Two-Tier", "Compact Two-Tier Resource Override")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        require(service.reload(TEST_REGISTRIES, new CountingResources(
                        tamperedManifest, fixture, ledger, blockEntityPolicy,
                        placementPolicy, vectors)).state()
                        == SchematicCatalogService.CatalogState.CATALOG_INVALID,
                "resource-pack manifest override is quarantined");

        require(service.reload(TEST_REGISTRIES, ResourceManager.Empty.INSTANCE).state()
                        == SchematicCatalogService.CatalogState.CATALOG_UNAVAILABLE,
                "missing generation is unavailable");

        byte[] tamperedLedger = ledger.clone();
        tamperedLedger[tamperedLedger.length - 2] ^= 1;
        require(service.reload(TEST_REGISTRIES, new CountingResources(
                        manifest, fixture, tamperedLedger, blockEntityPolicy, placementPolicy, vectors))
                        .state() == SchematicCatalogService.CatalogState.CATALOG_INVALID,
                "resource-pack ledger override is quarantined");

        byte[] tamperedPolicy = new String(
                        blockEntityPolicy, java.nio.charset.StandardCharsets.UTF_8)
                .replace("empty_payload_v1", "reviewed_payload_override_v1")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        require(service.reload(TEST_REGISTRIES, new CountingResources(
                        manifest, fixture, ledger, tamperedPolicy, placementPolicy, vectors))
                        .state() == SchematicCatalogService.CatalogState.CATALOG_INVALID,
                "normalizer policy override is quarantined");

        byte[] tamperedFixture = fixture.clone();
        tamperedFixture[0] ^= 1;
        require(service.reload(TEST_REGISTRIES, new CountingResources(
                        manifest, tamperedFixture, ledger, blockEntityPolicy, placementPolicy, vectors))
                        .state() == SchematicCatalogService.CatalogState.CATALOG_INVALID,
                "fixture override is quarantined");

        CountingResources wrongHashResources = new CountingResources(
                manifest, fixture, ledger, blockEntityPolicy, placementPolicy, vectors);
        BoundedStructureResourceLoader.LoadResult wrongHash =
                new BoundedStructureResourceLoader().load(
                        TEST_REGISTRIES, wrongHashResources, FIXTURE, "0".repeat(64));
        require(wrongHash.code() == BoundedStructureResourceLoader.Code.HASH_MISMATCH,
                "payload digest mismatch is typed");
        require(wrongHashResources.fixtureOpens.get() == 1,
                "hash validation does not reread payload");

        require(BoundedStructureResourceLoader.coordinateWithinDeclaredBounds(
                        new SchematicBlueprint.Point(-2, 0, 0), 5, 2, 3),
                "signed negative coordinate remains valid");
        require(!BoundedStructureResourceLoader.coordinateWithinDeclaredBounds(
                        new SchematicBlueprint.Point(100, 0, 0), 5, 2, 3),
                "positive coordinate offset is rejected");
        require(BoundedStructureResourceLoader.coordinateWithinDeclaredBounds(
                        new SchematicBlueprint.Point(4, 1, 2), 5, 2, 3),
                "declared max-minus-one coordinate is valid");
        require(!BoundedStructureResourceLoader.coordinateWithinDeclaredBounds(
                        new SchematicBlueprint.Point(5, 1, 2), 5, 2, 3),
                "declared max boundary is rejected");
    }

    public static SchematicCatalogService loadPackagedForMatchTest() throws Exception {
        byte[] manifest = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/catalog.json");
        byte[] fixture = resourceBytes(
                "/data/playerengine/structure/maximum_level_enchanting_station/compact_two_tier.nbt");
        byte[] ledger = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/published-revisions.json");
        byte[] blockEntityPolicy = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/vanilla-block-entity-policy.json");
        byte[] placementPolicy = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/vanilla-placement-policy.json");
        byte[] vectors = resourceBytes(
                "/data/playerengine/schematic_catalog/v1/blueprint-v1-reference-vectors.json");
        SchematicCatalogService service = new SchematicCatalogService();
        SchematicCatalogService.CatalogOutcome outcome = service.reload(TEST_REGISTRIES,
                new CountingResources(
                        manifest, fixture, ledger, blockEntityPolicy, placementPolicy, vectors));
        require(outcome.available(),
                "packaged catalog loads for match fixtures: " + outcome.controlledReason()
                        + " normalizer=" + BlockEntityPayloadBridge.normalizerDigest());
        return service;
    }

    private static byte[] resourceBytes(String path) throws IOException {
        try (InputStream input = SchematicCatalogSelfTest.class.getResourceAsStream(path)) {
            require(input != null, "packaged resource: " + path);
            return input.readAllBytes();
        }
    }

    private static Resource resource(byte[] bytes, AtomicInteger opens) {
        return new Resource((PackResources) null, () -> {
            opens.incrementAndGet();
            return new ByteArrayInputStream(bytes);
        });
    }

    private static void require(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }

    private static final class CountingResources implements ResourceManager {
        private final Map<ResourceLocation, Resource> resources;
        private final AtomicInteger catalogOpens = new AtomicInteger();
        private final AtomicInteger fixtureOpens = new AtomicInteger();
        private final AtomicInteger ledgerOpens = new AtomicInteger();
        private final AtomicInteger blockEntityPolicyOpens = new AtomicInteger();
        private final AtomicInteger placementPolicyOpens = new AtomicInteger();
        private final AtomicInteger vectorOpens = new AtomicInteger();

        private CountingResources(
                byte[] manifest,
                byte[] fixture,
                byte[] ledger,
                byte[] blockEntityPolicy,
                byte[] placementPolicy,
                byte[] vectors) {
            LinkedHashMap<ResourceLocation, Resource> values = new LinkedHashMap<>();
            values.put(SchematicCatalogService.CATALOG_RESOURCE,
                    resource(manifest, catalogOpens));
            values.put(FIXTURE, resource(fixture, fixtureOpens));
            values.put(SchematicCatalogService.PUBLISHED_REVISIONS_RESOURCE,
                    resource(ledger, ledgerOpens));
            values.put(SchematicCatalogService.BLOCK_ENTITY_POLICY_RESOURCE,
                    resource(blockEntityPolicy, blockEntityPolicyOpens));
            values.put(SchematicCatalogService.PLACEMENT_POLICY_RESOURCE,
                    resource(placementPolicy, placementPolicyOpens));
            values.put(SchematicCatalogService.BLUEPRINT_VECTORS_RESOURCE,
                    resource(vectors, vectorOpens));
            resources = Map.copyOf(values);
        }

        @Override
        public Set<String> getNamespaces() {
            return Set.of("playerengine");
        }

        @Override
        public Optional<Resource> getResource(ResourceLocation location) {
            return Optional.ofNullable(resources.get(location));
        }

        @Override
        public List<Resource> getResourceStack(ResourceLocation location) {
            Resource value = resources.get(location);
            return value == null ? List.of() : List.of(value);
        }

        @Override
        public Map<ResourceLocation, Resource> listResources(
                String path, Predicate<ResourceLocation> filter) {
            LinkedHashMap<ResourceLocation, Resource> result = new LinkedHashMap<>();
            for (Map.Entry<ResourceLocation, Resource> entry : resources.entrySet()) {
                if (entry.getKey().getPath().startsWith(path) && filter.test(entry.getKey())) {
                    result.put(entry.getKey(), entry.getValue());
                }
            }
            return Map.copyOf(result);
        }

        @Override
        public Map<ResourceLocation, List<Resource>> listResourceStacks(
                String path, Predicate<ResourceLocation> filter) {
            LinkedHashMap<ResourceLocation, List<Resource>> result = new LinkedHashMap<>();
            for (Map.Entry<ResourceLocation, Resource> entry : listResources(path, filter).entrySet()) {
                result.put(entry.getKey(), List.of(entry.getValue()));
            }
            return Map.copyOf(result);
        }

        @Override
        public Stream<PackResources> listPacks() {
            return Stream.empty();
        }
    }
}
