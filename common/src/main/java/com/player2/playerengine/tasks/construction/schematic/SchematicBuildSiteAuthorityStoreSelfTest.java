package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.schematics.SchematicBlueprintCodec;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Executable restart, binding, cap, and corruption fixtures for the durable site sidecar. */
public final class SchematicBuildSiteAuthorityStoreSelfTest {
    private static final UUID OPERATION_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final String POLICY_DIGEST = "d".repeat(64);
    private static final String FIXTURE_ORIENTED = "e".repeat(64);

    private SchematicBuildSiteAuthorityStoreSelfTest() {
    }

    public static void runAll() {
        restartRoundTripAndExactRetry();
        corruptionMissingAndOversizeFailClosed();
        identityAndActionMismatchRejectBeforePublish();
        codecActionCapBoundariesRemainAligned();
        createOnlyCrashPhasesAndOrphanRecovery();
        competingWriterCannotReplacePublishedContent();
    }

    private static void restartRoundTripAndExactRetry() {
        Path root = temporaryRoot();
        try {
            SchematicCatalogEntry entry = SchematicBuildSiteSelectorSelfTest.entry();
            SchematicBuildSiteSelectionCodec.Authority authority = catalogAuthority(entry);
            SchematicBuildSiteAuthorityStore.Key key = key(authority, entry);
            SchematicBuildSiteAuthorityStore firstStore = new SchematicBuildSiteAuthorityStore(root);
            SchematicBuildSiteAuthorityStore.Reference reference =
                    firstStore.persist(key, authority, entry, key.orientedFingerprint());
            require(reference.token().length() <= 160,
                    "checkpoint reference must remain within the bounded token field");
            require(firstStore.persist(key, authority, entry, key.orientedFingerprint()).equals(reference),
                    "an exact retry must return the same immutable reference");

            SchematicBuildSiteAuthorityStore.Reference parsed =
                    SchematicBuildSiteAuthorityStore.Reference.parse(reference.token(), key);
            SchematicBuildSiteSelectionCodec.Authority restored =
                    new SchematicBuildSiteAuthorityStore(root).load(
                            parsed, entry, key.orientedFingerprint());
            require(restored.equals(authority),
                    "a fresh store instance must reconstruct the exact frozen authority");
            require(restored.selection().scaffoldPlan().actionPlans().equals(
                            authority.selection().scaffoldPlan().actionPlans()),
                    "restart must retain every resolver action identity");
        } catch (IOException failure) {
            throw new IllegalStateException("sidecar restart fixture failed", failure);
        } finally {
            deleteTree(root);
        }
    }

    private static void corruptionMissingAndOversizeFailClosed() {
        SchematicCatalogEntry entry = SchematicBuildSiteSelectorSelfTest.entry();
        SchematicBuildSiteSelectionCodec.Authority authority = catalogAuthority(entry);
        SchematicBuildSiteAuthorityStore.Key key = key(authority, entry);

        Path corruptRoot = temporaryRoot();
        try {
            SchematicBuildSiteAuthorityStore store = new SchematicBuildSiteAuthorityStore(corruptRoot);
            SchematicBuildSiteAuthorityStore.Reference reference =
                    store.persist(key, authority, entry, key.orientedFingerprint());
            Path path = store.path(reference);
            Files.write(path, new byte[] {1, 2, 3});
            expectFailure(() -> store.load(reference, entry, key.orientedFingerprint()),
                    "corrupted envelope must not load");
        } catch (IOException failure) {
            throw new IllegalStateException("corruption fixture failed", failure);
        } finally {
            deleteTree(corruptRoot);
        }

        Path missingRoot = temporaryRoot();
        try {
            SchematicBuildSiteAuthorityStore store = new SchematicBuildSiteAuthorityStore(missingRoot);
            SchematicBuildSiteAuthorityStore.Reference reference =
                    store.persist(key, authority, entry, key.orientedFingerprint());
            Files.delete(store.path(reference));
            expectFailure(() -> store.load(reference, entry, key.orientedFingerprint()),
                    "missing sidecar must not trigger reselection");
        } catch (IOException failure) {
            throw new IllegalStateException("missing fixture failed", failure);
        } finally {
            deleteTree(missingRoot);
        }

        Path oversizeRoot = temporaryRoot();
        try {
            SchematicBuildSiteAuthorityStore store = new SchematicBuildSiteAuthorityStore(oversizeRoot);
            SchematicBuildSiteAuthorityStore.Reference reference =
                    store.persist(key, authority, entry, key.orientedFingerprint());
            Files.write(store.path(reference),
                    new byte[SchematicBuildSiteAuthorityStore.MAX_SIDECAR_BYTES + 1]);
            expectFailure(() -> store.load(reference, entry, key.orientedFingerprint()),
                    "oversized sidecar must fail before allocation/decode");
        } catch (IOException failure) {
            throw new IllegalStateException("oversize fixture failed", failure);
        } finally {
            deleteTree(oversizeRoot);
        }

        Path markerRoot = temporaryRoot();
        try {
            SchematicBuildSiteAuthorityStore store = new SchematicBuildSiteAuthorityStore(markerRoot);
            SchematicBuildSiteAuthorityStore.Reference reference =
                    store.persist(key, authority, entry, key.orientedFingerprint());
            Files.write(store.markerPath(reference), new byte[] {1, 2, 3});
            expectFailure(() -> store.load(reference, entry, key.orientedFingerprint()),
                    "corrupted commit marker must not load");
        } catch (IOException failure) {
            throw new IllegalStateException("marker corruption fixture failed", failure);
        } finally {
            deleteTree(markerRoot);
        }
    }

    private static void identityAndActionMismatchRejectBeforePublish() {
        SchematicCatalogEntry entry = SchematicBuildSiteSelectorSelfTest.entry();
        SchematicBuildSiteSelectionCodec.Authority authority = catalogAuthority(entry);
        SchematicBuildSiteAuthorityStore.Key key = key(authority, entry);
        Path root = temporaryRoot();
        try {
            SchematicBuildSiteAuthorityStore store = new SchematicBuildSiteAuthorityStore(root);
            expectFailure(() -> new SchematicBuildSiteSelectionCodec.Identity(
                            authority.identity().catalogStableId(),
                            authority.identity().catalogSemanticRevision(),
                            authority.identity().catalogSemanticFingerprintSha256(),
                            authority.identity().catalogPayloadSha256(), "policy:v1"),
                    "a policy resource path must not be accepted as authority identity");
            expectFailure(() -> store.persist(key, authority, entry, null),
                    "a missing oriented fingerprint must fail closed");
            SchematicBuildSiteSelectionCodec.Identity foreignIdentity =
                    new SchematicBuildSiteSelectionCodec.Identity(
                            "foreign@1:" + "1".repeat(64), 1, "1".repeat(64),
                            entry.payloadSha256(), authority.identity().policyAuthorityToken());
            expectFailure(() -> {
                SchematicBuildSiteSelectionCodec.Authority foreignAuthority =
                        SchematicBuildSiteSelectionCodec.Authority.freeze(
                                authority.selection(), foreignIdentity, authority.dimensions(),
                                authority.orientedFingerprint());
                store.persist(key, foreignAuthority, entry, key.orientedFingerprint());
            },
                    "foreign catalog identity must reject before sidecar publish");

            BlockPos shifted = authority.selection().origin().offset(1, 0, 0);
            SchematicScaffoldFeasibility.ActionPlan shiftedAction =
                    creditedBookshelfAction(shifted);
            SchematicBuildSiteSelector.Selection shiftedSelection =
                    new SchematicBuildSiteSelector.Selection(
                            SchematicBuildSiteSelector.Status.SELECTED, authority.selection().origin(),
                            authority.selection().rotationToken(), null, 1,
                            SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(
                                    List.of(shiftedAction)));
            SchematicBuildSiteSelectionCodec.Authority shiftedAuthority =
                    SchematicBuildSiteSelectionCodec.Authority.freeze(
                            shiftedSelection, authority.identity(), authority.dimensions(),
                            authority.orientedFingerprint());
            expectFailure(() -> store.persist(key, shiftedAuthority, entry, key.orientedFingerprint()),
                    "catalog action target drift must reject before sidecar publish");

            SchematicScaffoldFeasibility.Plan clearanceDriftPlan =
                    SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(
                            authority.selection().scaffoldPlan().actionPlans(),
                            Set.of(authority.selection().origin()),
                            Set.of(authority.selection().origin().offset(1, 0, 0)),
                            Set.of(authority.selection().origin().offset(2, 0, 0)));
            SchematicBuildSiteSelector.Selection clearanceDriftSelection =
                    new SchematicBuildSiteSelector.Selection(
                            SchematicBuildSiteSelector.Status.SELECTED,
                            authority.selection().origin(), authority.selection().rotationToken(),
                            null, 1, clearanceDriftPlan);
            SchematicBuildSiteSelectionCodec.Authority clearanceDriftAuthority =
                    SchematicBuildSiteSelectionCodec.Authority.freeze(
                            clearanceDriftSelection, authority.identity(), authority.dimensions(),
                            authority.orientedFingerprint());
            expectFailure(() -> store.persist(key, clearanceDriftAuthority, entry,
                            key.orientedFingerprint()),
                    "catalog clearance input drift must reject before sidecar publish");

            SchematicBuildSiteAuthorityStore.Key foreignKey = new SchematicBuildSiteAuthorityStore.Key(
                    key.operationId(), key.catalogGeneration(), "1".repeat(64),
                    key.orientedFingerprint(), key.policyDigest());
            expectFailure(() -> store.persist(foreignKey, authority, entry,
                            foreignKey.orientedFingerprint()),
                    "payload-key drift must reject before sidecar publish");
            SchematicBuildSiteAuthorityStore.Key foreignOriented = new SchematicBuildSiteAuthorityStore.Key(
                    key.operationId(), key.catalogGeneration(), key.payloadHash(),
                    "1".repeat(64), key.policyDigest());
            expectFailure(() -> store.persist(foreignOriented, authority, entry,
                            foreignOriented.orientedFingerprint()),
                    "oriented-key drift must reject before sidecar publish");
            SchematicBuildSiteAuthorityStore.Key foreignPolicy = new SchematicBuildSiteAuthorityStore.Key(
                    key.operationId(), key.catalogGeneration(), key.payloadHash(),
                    key.orientedFingerprint(), "1".repeat(64));
            expectFailure(() -> store.persist(foreignPolicy, authority, entry,
                            foreignPolicy.orientedFingerprint()),
                    "policy-key drift must reject before sidecar publish");
            require(!Files.exists(store.path(new SchematicBuildSiteAuthorityStore.Reference(
                            key, "a".repeat(64), 1))),
                    "rejected identity/action pairs must not publish an authority file");
        } finally {
            deleteTree(root);
        }
    }

    private static void codecActionCapBoundariesRemainAligned() {
        for (int count : List.of(128, 129, 256)) {
            SchematicBuildSiteSelectionCodec.Authority authority = authorityWithActions(count);
            byte[] encoded = SchematicBuildSiteSelectionCodec.encode(authority);
            SchematicBuildSiteSelectionCodec.Authority restored =
                    SchematicBuildSiteSelectionCodec.decode(encoded);
            require(restored.selection().scaffoldPlan().actionPlans().size() == count,
                    "codec must preserve action-cap boundary " + count);
        }
        expectFailure(() -> authorityWithActions(SchematicScaffoldFeasibility.MAX_ACTIONS + 1),
                "action 257 must remain outside the aligned planner/codec cap");
    }

    private static void createOnlyCrashPhasesAndOrphanRecovery() {
        SchematicCatalogEntry entry = SchematicBuildSiteSelectorSelfTest.entry();
        SchematicBuildSiteSelectionCodec.Authority authority = catalogAuthority(entry);
        SchematicBuildSiteAuthorityStore.Key key = key(authority, entry);
        for (SchematicBuildSiteAuthorityStore.PublicationPhase phase
                : SchematicBuildSiteAuthorityStore.PublicationPhase.values()) {
            Path root = temporaryRoot();
            try {
                SchematicBuildSiteAuthorityStore store = new SchematicBuildSiteAuthorityStore(root);
                expectFailure(() -> store.persist(key, authority, entry, key.orientedFingerprint(),
                                failingHook(phase)),
                        "simulated publication crash must interrupt phase " + phase);
                SchematicBuildSiteAuthorityStore.Reference reference =
                        new SchematicBuildSiteAuthorityStore.Reference(
                                key, contentDigest(authority), encodedLength(authority));
                boolean contentPublished = Files.exists(store.path(reference));
                boolean markerPublished = Files.exists(store.markerPath(reference));
                if (phase == SchematicBuildSiteAuthorityStore.PublicationPhase.BEFORE_CONTENT_STAGE_WRITE
                        || phase == SchematicBuildSiteAuthorityStore.PublicationPhase.AFTER_CONTENT_STAGE_WRITE
                        || phase == SchematicBuildSiteAuthorityStore.PublicationPhase.BEFORE_CONTENT_PUBLISH) {
                    require(!contentPublished && !markerPublished,
                            "pre-content crash must publish neither content nor marker");
                } else if (phase == SchematicBuildSiteAuthorityStore.PublicationPhase.COMMIT_MARKER_PUBLISHED) {
                    require(contentPublished && markerPublished,
                            "post-marker crash must leave both durable artifacts");
                } else {
                    require(contentPublished && !markerPublished,
                            "pre-marker crash must leave forced content without its binding marker");
                }
                if (!markerPublished) {
                    expectFailure(() -> store.load(reference, entry, key.orientedFingerprint()),
                            "content without its commit marker must remain invisible to restart");
                    byte[] contentBeforeRecovery = contentPublished
                            ? readFixture(store.path(reference)) : null;
                    require(store.recoverOrphanStaging() == 0,
                            "failed publication must clean its bounded staging file");
                    if (contentPublished) {
                        require(java.util.Arrays.equals(contentBeforeRecovery,
                                        readFixture(store.path(reference))),
                                "recovery between content and marker publication must preserve final content");
                    } else {
                        require(!Files.exists(store.path(reference)),
                                "recovery before content publication must not invent final content");
                    }
                }
                SchematicBuildSiteAuthorityStore.Reference retried =
                        store.persist(key, authority, entry, key.orientedFingerprint());
                require(retried.equals(reference),
                        "retry after publication crash must preserve the same reference");
                require(store.load(retried, entry, key.orientedFingerprint()).equals(authority),
                        "retry after publication crash must load the same authority");
            } catch (IOException failure) {
                throw new IllegalStateException("create-only crash fixture failed at " + phase, failure);
            } finally {
                deleteTree(root);
            }
        }

        Path orphanRoot = temporaryRoot();
        try {
            SchematicBuildSiteAuthorityStore store = new SchematicBuildSiteAuthorityStore(orphanRoot);
            Path directory = orphanRoot.resolve(SchematicBuildSiteAuthorityStore.DIRECTORY_NAME);
            Files.createDirectories(directory);
            Path orphan = directory.resolve("." + "a".repeat(64) + ".stage-fixture.tmp");
            Files.write(orphan, new byte[] {1});
            require(store.recoverOrphanStaging() == 1 && !Files.exists(orphan),
                    "restart must recover orphan staging files under the per-key lock");
            Path poisonContent = store.path(new SchematicBuildSiteAuthorityStore.Reference(
                    key(authority, entry), "f".repeat(64), 3));
            Path poisonMarker = store.markerPath(new SchematicBuildSiteAuthorityStore.Reference(
                    key(authority, entry), "f".repeat(64), 3));
            Files.write(poisonContent, new byte[] {1, 2, 3});
            Files.write(poisonMarker, new byte[] {4, 5, 6});
            require(store.recoverOrphanStaging() == 0
                            && Files.exists(poisonContent) && Files.exists(poisonMarker),
                    "recovery must never delete malformed final poison");
            expectFailure(() -> store.persist(key(authority, entry), authority, entry,
                            key(authority, entry).orientedFingerprint()),
                    "retry must not rebind a malformed final artifact");
            require(Files.exists(poisonContent) && Files.exists(poisonMarker),
                    "terminal poison must remain available for diagnosis");
        } catch (IOException failure) {
            throw new IllegalStateException("orphan staging fixture failed", failure);
        } finally {
            deleteTree(orphanRoot);
        }

        Path markerWithoutContentRoot = temporaryRoot();
        try {
            SchematicBuildSiteAuthorityStore store = new SchematicBuildSiteAuthorityStore(
                    markerWithoutContentRoot);
            SchematicBuildSiteAuthorityStore.Reference reference =
                    store.persist(key, authority, entry, key.orientedFingerprint());
            Files.delete(store.path(reference));
            require(store.recoverOrphanStaging() == 0 && Files.exists(store.markerPath(reference)),
                    "recovery must not delete a valid marker whose content is missing");
            expectFailure(() -> store.persist(key, authority, entry, key.orientedFingerprint()),
                    "retry must not reopen a valid marker without exact content");
            require(Files.exists(store.markerPath(reference)),
                    "valid marker poison must remain bound after failed retry");
        } catch (IOException failure) {
            throw new IllegalStateException("marker/content interleaving fixture failed", failure);
        } finally {
            deleteTree(markerWithoutContentRoot);
        }
    }

    private static void competingWriterCannotReplacePublishedContent() {
        SchematicCatalogEntry entry = SchematicBuildSiteSelectorSelfTest.entry();
        SchematicBuildSiteSelectionCodec.Authority authority = catalogAuthority(entry);
        SchematicBuildSiteAuthorityStore.Key key = key(authority, entry);
        Path root = temporaryRoot();
        try {
            SchematicBuildSiteAuthorityStore store = new SchematicBuildSiteAuthorityStore(root);
            SchematicBuildSiteAuthorityStore.Reference reference =
                    store.persist(key, authority, entry, key.orientedFingerprint());
            byte[] contentBefore = readFixture(store.path(reference));
            byte[] markerBefore = readFixture(store.markerPath(reference));
            SchematicBuildSiteSelectionCodec.Authority different = authorityWithCandidates(
                    entry, authority.selection().candidatesInspected() + 1);
            SchematicBuildSiteAuthorityStore competing = new SchematicBuildSiteAuthorityStore(root);
            expectFailure(() -> competing.persist(key, different, entry, key.orientedFingerprint()),
                    "a competing authority for one key must be rejected");
            require(java.util.Arrays.equals(contentBefore, readFixture(store.path(reference)))
                            && java.util.Arrays.equals(markerBefore, readFixture(store.markerPath(reference))),
                    "a competing writer must not replace committed content or marker");
        } catch (IOException failure) {
            throw new IllegalStateException("competing writer fixture failed", failure);
        } finally {
            deleteTree(root);
        }
    }

    private static SchematicBuildSiteAuthorityStore.PublicationHook failingHook(
            SchematicBuildSiteAuthorityStore.PublicationPhase phase) {
        return actual -> {
            if (actual == phase) throw new IllegalStateException("simulated crash at " + phase);
        };
    }

    private static String contentDigest(SchematicBuildSiteSelectionCodec.Authority authority) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] bytes = SchematicBuildSiteSelectionCodec.encode(authority);
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest.digest(bytes)) {
                result.append(Character.forDigit((value >>> 4) & 0xf, 16));
                result.append(Character.forDigit(value & 0xf, 16));
            }
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static int encodedLength(SchematicBuildSiteSelectionCodec.Authority authority) {
        return SchematicBuildSiteSelectionCodec.encode(authority).length;
    }

    private static byte[] readFixture(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size <= 0 || size > SchematicBuildSiteAuthorityStore.MAX_SIDECAR_BYTES) {
                throw new IOException("fixture file is out of bounds");
            }
            ByteBuffer buffer = ByteBuffer.allocate((int) size);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) throw new IOException("fixture file truncated");
            }
            buffer.flip();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            return bytes;
        }
    }

    private static SchematicBuildSiteSelectionCodec.Authority catalogAuthority(
            SchematicCatalogEntry entry) {
        VanillaPlacementRecipeResolver.ApprovedPreviewFixture fixture =
                new VanillaPlacementRecipeResolver().approvedPreviewFixture().orElseThrow(
                        () -> new IllegalStateException("approved catalog preview fixture unavailable"));
        if (!fixture.entry().revisionKey().equals(entry.revisionKey())
                || !fixture.entry().payloadSha256().equals(entry.payloadSha256())) {
            throw new IllegalStateException("approved catalog preview fixture identity drift");
        }
        SchematicBuildSiteSelector.Selection selection =
                SchematicBuildSiteSelectionCodec.withResolverInteractions(
                        fixture.selection(), fixture.receipt());
        return SchematicBuildSiteSelectionCodec.Authority.freeze(
                selection, fixture.entry(), fixture.identity().policyAuthorityToken(),
                fixture.orientedFingerprint());
    }

    private static SchematicBuildSiteSelectionCodec.Authority authorityWithCandidates(
            SchematicCatalogEntry entry, int candidatesInspected) {
        SchematicBuildSiteSelectionCodec.Authority authority = catalogAuthority(entry);
        SchematicBuildSiteSelector.Selection selection = authority.selection();
        SchematicBuildSiteSelector.Selection changed = new SchematicBuildSiteSelector.Selection(
                selection.status(), selection.origin(), selection.rotationToken(),
                selection.collisionAnchor(), candidatesInspected, selection.scaffoldPlan());
        return SchematicBuildSiteSelectionCodec.Authority.freeze(
                changed, authority.identity(), authority.dimensions(), authority.orientedFingerprint());
    }

    private static SchematicBuildSiteAuthorityStore.Key key(
            SchematicBuildSiteSelectionCodec.Authority authority,
            SchematicCatalogEntry entry) {
        String oriented = SchematicBlueprintCodec.orientedFingerprintSha256(
                entry.blueprint(), SchematicBlueprint.CardinalRotation.NORTH);
        return SchematicBuildSiteAuthorityStore.Key.forAuthority(
                OPERATION_ID, "catalog-generation-1", authority, entry, oriented);
    }

    private static SchematicBuildSiteSelectionCodec.Authority authorityWithActions(int count) {
        List<SchematicScaffoldFeasibility.ActionPlan> actions = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            BlockPos target = new BlockPos(index / 16, 64, index % 16);
            actions.add(creditedBookshelfAction(target));
        }
        SchematicBuildSiteSelector.Selection selection = new SchematicBuildSiteSelector.Selection(
                SchematicBuildSiteSelector.Status.SELECTED, new BlockPos(0, 64, 0), "NORTH", null, 1,
                SchematicScaffoldFeasibility.Plan.withoutScaffold(actions));
        SchematicBuildSiteSelectionCodec.Identity identity =
                new SchematicBuildSiteSelectionCodec.Identity(
                        "cap@1:" + "a".repeat(64), 1, "a".repeat(64), "b".repeat(64),
                        POLICY_DIGEST);
        return SchematicBuildSiteSelectionCodec.Authority.freeze(
                selection, identity, new SchematicBlueprint.Dimensions(16, 1, 16), FIXTURE_ORIENTED);
    }

    private static SchematicScaffoldFeasibility.ActionPlan creditedBookshelfAction(
            BlockPos target) {
        BlockPos clicked = target.below();
        VanillaPlacementRecipeResolver.InteractionPlan interaction =
                new VanillaPlacementRecipeResolver.InteractionPlan(
                        target, clicked, Direction.UP, Vec3.atCenterOf(clicked).add(0.0, 0.5, 0.0),
                        0.0F, 0.0F, false, List.of(target));
        return new SchematicScaffoldFeasibility.ActionPlan(
                target, Blocks.BOOKSHELF.defaultBlockState(), null,
                interaction, List.of(target), false);
    }

    private static Path temporaryRoot() {
        try {
            return Files.createTempDirectory("playerengine-site-authority-");
        } catch (IOException failure) {
            throw new IllegalStateException("could not create sidecar fixture root", failure);
        }
    }

    private static void deleteTree(Path root) {
        if (root == null) return;
        try {
            if (!Files.exists(root)) return;
            try (var paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException failure) {
                        throw new IllegalStateException("could not clean sidecar fixture", failure);
                    }
                });
            }
        } catch (IOException failure) {
            throw new IllegalStateException("could not enumerate sidecar fixture", failure);
        }
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }

    private static void expectFailure(ThrowingAction action, String message) {
        try {
            action.run();
        } catch (Exception expected) {
            return;
        }
        throw new IllegalStateException(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
