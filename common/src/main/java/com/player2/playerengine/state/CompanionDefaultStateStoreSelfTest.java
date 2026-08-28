package com.player2.playerengine.state;

import com.player2.playerengine.state.CompanionDefaultStateStore.LoadStatus;
import com.player2.playerengine.state.CompanionDefaultStateTransitionResult.Outcome;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Pure filesystem/CAS checks; run from a dev harness without a Minecraft server. */
public final class CompanionDefaultStateStoreSelfTest {
    private CompanionDefaultStateStoreSelfTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("CompanionDefaultStateStoreSelfTest: all checks passed");
    }

    public static void runAll() throws Exception {
        testCharacterIdGrammarAndContainment();
        testMigrationAndSchemaOutcomes();
        testV1VirtualMigrationAndBytePreservation();
        testV2UnionBoundsUnknownFieldsAndRevisionExhaustion();
        testAtomicPromotionAndAuthoritativeFailure();
        testServiceCasDedupRepairCloseAndDelete();
        testExplicitUnbindIdentityRule();
        testFailedPromotionPreservesAuthority();
    }

    private static void testCharacterIdGrammarAndContainment() throws Exception {
        require(CompanionCharacterId.isValid("Ellie-α"), "valid unicode token rejected");
        require(!CompanionCharacterId.isValid("a/b"), "slash accepted");
        require(!CompanionCharacterId.isValid("a\\b"), "backslash accepted");
        require(!CompanionCharacterId.isValid("a..b"), "dot-dot substring accepted");
        require(!CompanionCharacterId.isValid("CON.txt"), "Windows device name accepted");
        require(!CompanionCharacterId.isValid("name."), "trailing dot accepted");
        require(!CompanionCharacterId.isValid("bad\u0000id"), "NUL accepted");
        require(!CompanionCharacterId.isValid("x".repeat(129)), "overlong ID accepted");

        Path temp = Files.createTempDirectory("companion-id-selftest-");
        List<Path> createdDirectoryLinks = new ArrayList<>();
        try {
            Path trustedRoot = Files.createDirectories(temp.resolve("trusted-world"));
            Path owner = Files.createDirectories(trustedRoot.resolve("owners").resolve("owner"));
            require(CompanionCharacterId.requireContainedDirectory(trustedRoot, owner)
                            .equals(owner.toAbsolutePath().normalize()),
                    "contained directory validator changed the normalized owner path");
            Path missingSuffix = trustedRoot.resolve("future").resolve("missing");
            require(CompanionCharacterId.requireContainedDirectory(trustedRoot, missingSuffix)
                            .equals(missingSuffix.toAbsolutePath().normalize()),
                    "contained directory validator rejected a safe missing suffix");
            Path child = CompanionCharacterId.of("safe")
                    .resolveContainedChild(trustedRoot, owner);
            require(child.getParent().equals(owner.toAbsolutePath().normalize()), "child escaped owner");
            Path outside = Files.createDirectories(temp.resolve("outside"));
            createDirectoryLink(owner.resolve("linked"), outside, createdDirectoryLinks);
            boolean rejected = false;
            try {
                CompanionCharacterId.of("linked").resolveContainedChild(trustedRoot, owner);
            } catch (IOException expected) {
                rejected = true;
            }
            require(rejected, "existing directory-link escape accepted");

            UUID ancestorOwner = UUID.randomUUID();
            Path ancestorWorld = Files.createDirectories(temp.resolve("ancestor-world"));
            Path persistentData = Files.createDirectories(ancestorWorld
                    .resolve("player2npc").resolve("persistentdata"));
            Path externalOwners = Files.createDirectories(temp.resolve("external-owners"));
            Path linkedOwners = persistentData.resolve("owners");
            createDirectoryLink(linkedOwners, externalOwners, createdDirectoryLinks);
            requireDirectoryRejected(ancestorWorld, linkedOwners,
                    "linked owners directory passed pre-list validation");
            requireCharacterPathRejected(ancestorWorld, ancestorOwner,
                    CompanionCharacterId.of("ancestor-child"),
                    "linked owners ancestor was accepted");

            UUID linkedOwner = UUID.randomUUID();
            CompanionCharacterId missingChild = CompanionCharacterId.of("nonexistent-child");
            Path ownerWorld = Files.createDirectories(temp.resolve("owner-link-world"));
            Path owners = Files.createDirectories(ownerWorld
                    .resolve("player2npc").resolve("persistentdata").resolve("owners"));
            Path externalOwner = Files.createDirectories(temp.resolve("external-owner"));
            Path sentinel = externalOwner.resolve("sentinel.txt");
            Files.writeString(sentinel, "unchanged", StandardCharsets.UTF_8);
            Path linkedOwnerDirectory = owners.resolve(linkedOwner.toString());
            createDirectoryLink(linkedOwnerDirectory, externalOwner, createdDirectoryLinks);
            requireDirectoryRejected(ownerWorld, linkedOwnerDirectory,
                    "linked owner directory passed pre-list validation");

            boolean saveRejected = false;
            try {
                new CompanionDefaultStateStore(ownerWorld).save(
                        linkedOwner, missingChild, CompanionDefaultState.HERO, 1L);
            } catch (IllegalArgumentException expected) {
                saveRejected = true;
            }
            require(saveRejected,
                    "linked owner with nonexistent child reached save resolution");
            require(Files.readString(sentinel, StandardCharsets.UTF_8).equals("unchanged"),
                    "external sentinel changed during rejected save");
            require(!Files.exists(externalOwner.resolve(missingChild.value())
                            .resolve("behavior.json")),
                    "rejected save wrote through the linked owner");
            require(createdDirectoryLinks.size() == 3,
                    "not all containment directory-link checks executed");
            System.out.println("CompanionDefaultStateStoreSelfTest: containment directory-link checks passed: 3");
        } finally {
            unlinkDirectoryLinks(createdDirectoryLinks);
            deleteTree(temp);
        }
    }

    private static void createDirectoryLink(Path link, Path target, List<Path> createdLinks)
            throws IOException {
        Exception symlinkFailure;
        try {
            Files.createSymbolicLink(link, target);
            createdLinks.add(link);
            return;
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            symlinkFailure = unavailable;
        }

        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")) {
            IOException unavailable = new IOException("directory links unavailable for containment test");
            unavailable.addSuppressed(symlinkFailure);
            throw unavailable;
        }

        Process junction = null;
        try {
            junction = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
                    link.toString(), target.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!junction.waitFor(5, TimeUnit.SECONDS)) {
                junction.destroyForcibly();
                junction.waitFor(1, TimeUnit.SECONDS);
                throw new IOException("directory junction creation timed out");
            }
            if (junction.exitValue() != 0) {
                throw new IOException("directory junction creation failed: exit=" + junction.exitValue());
            }
            createdLinks.add(link);
        } catch (InterruptedException interrupted) {
            if (junction != null) junction.destroyForcibly();
            Thread.currentThread().interrupt();
            IOException failure = new IOException("directory junction creation interrupted", interrupted);
            failure.addSuppressed(symlinkFailure);
            throw failure;
        } catch (IOException junctionFailure) {
            if (Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && !createdLinks.contains(link)) {
                createdLinks.add(link);
            }
            junctionFailure.addSuppressed(symlinkFailure);
            throw junctionFailure;
        }
    }

    private static void unlinkDirectoryLinks(List<Path> createdLinks) throws IOException {
        IOException failure = null;
        for (int index = createdLinks.size() - 1; index >= 0; index--) {
            try {
                Files.deleteIfExists(createdLinks.get(index));
            } catch (IOException unlinkFailure) {
                if (failure == null) {
                    failure = new IOException("failed to unlink containment-test directory links");
                }
                failure.addSuppressed(unlinkFailure);
            }
        }
        if (failure != null) throw failure;
    }

    private static void requireCharacterPathRejected(Path worldRoot, UUID ownerUuid,
                                                     CompanionCharacterId characterId,
                                                     String message) {
        boolean rejected = false;
        try {
            Player2NpcPersistencePaths.characterDirectory(worldRoot, ownerUuid, characterId);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        require(rejected, message);
    }

    private static void requireDirectoryRejected(Path worldRoot, Path candidateDirectory,
                                                  String message) {
        boolean rejected = false;
        try {
            CompanionCharacterId.requireContainedDirectory(worldRoot, candidateDirectory);
        } catch (IOException expected) {
            rejected = true;
        }
        require(rejected, message);
    }

    public static void testV1VirtualMigrationAndBytePreservation() throws Exception {
        Path root = Files.createTempDirectory("companion-v1-virtual-selftest-");
        UUID owner = UUID.randomUUID();
        CompanionCharacterId id = CompanionCharacterId.of("v1-hero");
        try {
            CompanionDefaultStateStore store = new CompanionDefaultStateStore(root);
            Path behavior = store.behaviorPath(owner, id);
            Files.createDirectories(behavior.getParent());
            String legacy = json(owner, id, CompanionDefaultState.HERO, 7L);
            Files.writeString(behavior, legacy, StandardCharsets.UTF_8);
            byte[] before = Files.readAllBytes(behavior);
            CompanionDefaultStateStore.LoadResult loaded = store.load(owner, id);
            require(loaded.status() == LoadStatus.VALID
                            && loaded.policy().heroGuard().orElseThrow().anchorState()
                            == HeroGuardTether.AnchorState.PENDING,
                    "v1 HERO must be a virtual pending tether");
            require(java.util.Arrays.equals(before, Files.readAllBytes(behavior)),
                    "v1 virtual load must not rewrite bytes");
            require(store.save(owner, id, loaded.policy()).saved(),
                    "explicit v2 promotion of a v1 policy failed");
            String promoted = Files.readString(behavior, StandardCharsets.UTF_8);
            require(promoted.contains("\"schemaVersion\":2")
                            && promoted.contains("\"anchorState\":\"PENDING\""),
                    "explicit v2 promotion did not encode the pending union");
        } finally {
            deleteTree(root);
        }
    }

    public static void testV2UnionBoundsUnknownFieldsAndRevisionExhaustion() throws Exception {
        Path root = Files.createTempDirectory("companion-v2-union-selftest-");
        UUID owner = UUID.randomUUID();
        CompanionCharacterId id = CompanionCharacterId.of("v2-union");
        try {
            CompanionDefaultStateStore store = new CompanionDefaultStateStore(root);
            Path behavior = store.behaviorPath(owner, id);
            Files.createDirectories(behavior.getParent());
            Files.writeString(behavior, v2Json(owner, id, "HERO", 4L,
                    "{\"anchorState\":\"PENDING\",\"softRadius\":16.0,\"hardRadius\":24.0}"),
                    StandardCharsets.UTF_8);
            require(store.load(owner, id).status() == LoadStatus.VALID,
                    "valid v2 pending union rejected");

            String maxDimension = "minecraft:" + "a".repeat(
                    HeroGuardTether.MAX_DIMENSION_TOKEN_CHARS - "minecraft:".length());
            Files.writeString(behavior, resolvedV2Json(owner, id, 4L, maxDimension,
                    HeroGuardTether.MAX_ABS_ANCHOR_COORDINATE,
                    -HeroGuardTether.MAX_ABS_ANCHOR_COORDINATE,
                    HeroGuardTether.MAX_ABS_ANCHOR_COORDINATE), StandardCharsets.UTF_8);
            require(maxDimension.length() == HeroGuardTether.MAX_DIMENSION_TOKEN_CHARS
                            && store.load(owner, id).status() == LoadStatus.VALID,
                    "exact dimension/coordinate upper bounds were rejected");

            Files.writeString(behavior, v2Json(owner, id, "HERO", 4L,
                    "{\"anchorState\":\"PENDING\",\"dimension\":\"minecraft:overworld\",\"softRadius\":16.0,\"hardRadius\":24.0}"),
                    StandardCharsets.UTF_8);
            require(store.load(owner, id).status() == LoadStatus.CORRUPT,
                    "pending union accepted a forbidden dimension");
            Files.writeString(behavior, v2Json(owner, id, "HERO", 4L,
                    "{\"anchorState\":\"RESOLVED\",\"dimension\":\"minecraft:overworld\",\"position\":{\"x\":30000001.0,\"y\":0.0,\"z\":0.0},\"softRadius\":16.0,\"hardRadius\":24.0}"),
                    StandardCharsets.UTF_8);
            require(store.load(owner, id).status() == LoadStatus.CORRUPT,
                    "resolved coordinate bound was not enforced");
            for (String nonFinite : List.of("NaN", "Infinity", "-Infinity")) {
                Files.writeString(behavior, resolvedV2Json(owner, id, 4L, "minecraft:overworld",
                        nonFinite, "0.0", "0.0"), StandardCharsets.UTF_8);
                require(store.load(owner, id).status() == LoadStatus.CORRUPT,
                        "non-finite coordinate token was accepted: " + nonFinite);
            }
            Files.writeString(behavior, v2Json(owner, id, "HERO", 4L,
                    "{\"anchorState\":\"RESOLVED\",\"dimension\":\"minecraft:overworld\",\"position\":{\"x\":0.0,\"y\":64.0,\"z\":0.0,\"w\":1.0},\"softRadius\":16.0,\"hardRadius\":24.0}"),
                    StandardCharsets.UTF_8);
            require(store.load(owner, id).status() == LoadStatus.CORRUPT,
                    "unknown position field was accepted");
            Files.writeString(behavior, v2Json(owner, id, "HERO", 4L,
                    "{\"anchorState\":\"RESOLVED\",\"dimension\":\"minecraft:overworld\",\"position\":{\"x\":0.0,\"y\":64.0,\"z\":0.0},\"softRadius\":16.0,\"hardRadius\":24.0,\"extra\":false}"),
                    StandardCharsets.UTF_8);
            require(store.load(owner, id).status() == LoadStatus.CORRUPT,
                    "unknown heroGuard field was accepted");
            Files.writeString(behavior, v2Json(owner, id, "IDLE", 4L, "null")
                            .replaceFirst("}$", ",\"unexpected\":1}"), StandardCharsets.UTF_8);
            require(store.load(owner, id).status() == LoadStatus.CORRUPT,
                    "unknown top-level field was accepted");

            Files.writeString(behavior, v2Json(owner, id, "IDLE", Long.MAX_VALUE, "null"),
                    StandardCharsets.UTF_8);
            CompanionDefaultStateService service = new CompanionDefaultStateService(root);
            CompanionDefaultStateTransitionResult exhausted = service.transitionExpectingNoBinding(
                    new CompanionDefaultStateTransitionRequest(owner, id, CompanionDefaultState.HERO,
                            OptionalLong.empty(), "selftest", UUID.randomUUID()));
            require(exhausted.outcome() == Outcome.REJECTED
                            && exhausted.newRevision() == Long.MAX_VALUE
                            && exhausted.controlledReasonToken().orElse("").equals("REVISION_EXHAUSTED"),
                    "revision exhaustion did not fence overflow");
            service.close();
        } finally {
            deleteTree(root);
        }
    }

    public static void testAtomicPromotionAndAuthoritativeFailure() throws Exception {
        testFailedPromotionPreservesAuthority();
    }

    private static String v2Json(UUID owner, CompanionCharacterId id, String state,
                                  long revision, String heroGuard) {
        return "{\"schemaVersion\":2,\"ownerUuid\":\"" + owner
                + "\",\"characterId\":\"" + id.value() + "\",\"desiredState\":\""
                + state + "\",\"revision\":" + revision + ",\"heroGuard\":" + heroGuard + "}";
    }

    private static String resolvedV2Json(UUID owner, CompanionCharacterId id, long revision,
                                         String dimension, double x, double y, double z) {
        return resolvedV2Json(owner, id, revision, dimension, Double.toString(x),
                Double.toString(y), Double.toString(z));
    }

    private static String resolvedV2Json(UUID owner, CompanionCharacterId id, long revision,
                                         String dimension, String x, String y, String z) {
        return v2Json(owner, id, "HERO", revision,
                "{\"anchorState\":\"RESOLVED\",\"dimension\":\"" + dimension
                        + "\",\"position\":{\"x\":" + x + ",\"y\":" + y + ",\"z\":" + z
                        + "},\"softRadius\":16.0,\"hardRadius\":24.0}");
    }

    private static void testMigrationAndSchemaOutcomes() throws Exception {
        Path root = Files.createTempDirectory("companion-store-selftest-");
        UUID owner = UUID.randomUUID();
        CompanionCharacterId id = CompanionCharacterId.of("character-a");
        try {
            CompanionDefaultStateStore store = new CompanionDefaultStateStore(root);
            CompanionCharacterId blankId = CompanionCharacterId.of("migration-blank");
            require(store.load(owner, blankId).status() == LoadStatus.MISSING, "missing file not reported");
            assertMigration(store, owner, blankId, "   ", "Owner",
                    CompanionDefaultState.IDLE, null);
            assertMigration(store, owner, CompanionCharacterId.of("migration-hero"), "hero", "Owner",
                    CompanionDefaultState.HERO, "HERO_ANCHOR_PENDING");
            assertMigration(store, owner, CompanionCharacterId.of("migration-follow-bare"), "follow", "Owner",
                    CompanionDefaultState.FOLLOW_OWNER, null);
            assertMigration(store, owner, CompanionCharacterId.of("migration-follow-owner"),
                    "follow Owner", "Owner", CompanionDefaultState.FOLLOW_OWNER, null);
            assertMigration(store, owner, CompanionCharacterId.of("migration-follow-token-case"),
                    "FoLlOw Owner", "Owner", CompanionDefaultState.FOLLOW_OWNER, null);
            assertMigration(store, owner, CompanionCharacterId.of("migration-follow-owner-case"),
                    "Follow owner", "Owner", CompanionDefaultState.IDLE,
                    "MIGRATION_UNREPRESENTABLE");
            assertMigration(store, owner, CompanionCharacterId.of("migration-arbitrary"),
                    "say arbitrary legacy text", "Owner", CompanionDefaultState.IDLE,
                    "MIGRATION_UNREPRESENTABLE");

            CompanionDefaultStateView migrated = store.loadOrMigrate(owner, id, "follow Owner", "Owner").view();
            require(migrated.desiredState() == CompanionDefaultState.FOLLOW_OWNER
                    && migrated.persistenceRevision() == 1L, "representable migration failed");
            require(store.load(owner, id).status() == LoadStatus.VALID, "valid save did not load");

            Path behavior = store.behaviorPath(owner, id);
            Files.writeString(behavior, "{broken", StandardCharsets.UTF_8);
            require(store.load(owner, id).status() == LoadStatus.CORRUPT, "corrupt file not preserved/fallback");

            Files.writeString(behavior, "{\"schemaVersion\":3}", StandardCharsets.UTF_8);
            byte[] newerBytes = Files.readAllBytes(behavior);
            require(store.load(owner, id).status() == LoadStatus.NEWER_SCHEMA, "newer schema not detected");
            require(java.util.Arrays.equals(newerBytes, Files.readAllBytes(behavior)), "newer file was rewritten");

            String[] invalidNumericJson = {
                    jsonWithNumericTokens(owner, id, CompanionDefaultState.IDLE, "\"1\"", "1"),
                    jsonWithNumericTokens(owner, id, CompanionDefaultState.IDLE, "1.5", "1"),
                    jsonWithNumericTokens(owner, id, CompanionDefaultState.IDLE, "2147483648", "1"),
                    jsonWithNumericTokens(owner, id, CompanionDefaultState.IDLE, "1", "\"1\""),
                    jsonWithNumericTokens(owner, id, CompanionDefaultState.IDLE, "1", "1.5"),
                    jsonWithNumericTokens(owner, id, CompanionDefaultState.IDLE, "1", "9223372036854775808")
            };
            for (String invalid : invalidNumericJson) {
                Files.writeString(behavior, invalid, StandardCharsets.UTF_8);
                require(store.load(owner, id).status() == LoadStatus.CORRUPT,
                        "non-integral/string/overflow numeric field was accepted");
            }

            Files.writeString(behavior, json(UUID.randomUUID(), id, CompanionDefaultState.IDLE, 1L),
                    StandardCharsets.UTF_8);
            require(store.load(owner, id).status() == LoadStatus.CORRUPT, "owner mismatch accepted");
        } finally {
            deleteTree(root);
        }
    }

    private static void testServiceCasDedupRepairCloseAndDelete() throws Exception {
        Path root = Files.createTempDirectory("companion-service-selftest-");
        UUID owner = UUID.randomUUID();
        CompanionCharacterId id = CompanionCharacterId.of("character-b");
        try {
            CompanionDefaultStateService service = new CompanionDefaultStateService(root);
            CompanionDefaultStateView initial = service.loadOrMigrate(owner, id, "idle", "Owner");
            require(initial.persistenceRevision() == 1L, "initial migration revision wrong");
            require(service.claimMigrationNotice(owner, id, "MIGRATION_UNREPRESENTABLE"),
                    "first migration notice claim was rejected");
            require(!service.claimMigrationNotice(owner, id, "MIGRATION_UNREPRESENTABLE"),
                    "same path/reason migration notice claimed twice");
            require(service.claimMigrationNotice(owner, id, "MIGRATION_SAVE_FAILED"),
                    "distinct reason on the same path was not independent");
            require(!service.claimMigrationNotice(owner, id, "ARBITRARY_REASON"),
                    "unbounded migration reason was accepted");

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            List<CompanionDefaultStateTransitionResult> concurrent =
                    java.util.Collections.synchronizedList(new ArrayList<>());
            Thread first = transitionThread(service, owner, id, CompanionDefaultState.HERO, ready, go, concurrent);
            Thread second = transitionThread(service, owner, id, CompanionDefaultState.FOLLOW_OWNER, ready, go, concurrent);
            first.start();
            second.start();
            ready.await();
            go.countDown();
            first.join();
            second.join();
            require(concurrent.stream().filter(r -> r.outcome() == Outcome.STALE_REVISION).count() == 1L,
                    "CAS did not reject exactly one stale writer");
            require(concurrent.stream().filter(r -> r.newRevision() == 2L).count() == 2L,
                    "CAS current revision was not monotonic");

            CompanionDefaultStateTransitionRequest duplicateRequest =
                    new CompanionDefaultStateTransitionRequest(owner, id, CompanionDefaultState.IDLE,
                            OptionalLong.empty(), "selftest", UUID.randomUUID());
            CompanionDefaultStateTransitionResult duplicateA = service.transition(duplicateRequest);
            CompanionDefaultStateTransitionResult duplicateB = service.transition(duplicateRequest);
            require(duplicateA.equals(duplicateB), "duplicate action did not replay exact result");
            CompanionDefaultStateTransitionResult duplicateMismatch = service.transition(
                    new CompanionDefaultStateTransitionRequest(owner, id, CompanionDefaultState.HERO,
                            OptionalLong.empty(), "selftest", duplicateRequest.actionId()));
            require(duplicateMismatch.outcome() == Outcome.REJECTED
                            && duplicateMismatch.controlledReasonToken().orElse("")
                            .equals("DUPLICATE_ACTION_MISMATCH"),
                    "same-path duplicate action mismatch was not rejected");

            CompanionCharacterId secondId = CompanionCharacterId.of("character-b-2");
            service.loadOrMigrate(owner, secondId, "idle", "Owner");
            require(service.claimMigrationNotice(owner, secondId, "MIGRATION_UNREPRESENTABLE"),
                    "same migration reason on a distinct path was not independent");
            UUID reusedAcrossPaths = UUID.randomUUID();
            CountDownLatch crossReady = new CountDownLatch(2);
            CountDownLatch crossGo = new CountDownLatch(1);
            List<CompanionDefaultStateTransitionResult> crossPath =
                    java.util.Collections.synchronizedList(new ArrayList<>());
            Thread crossFirst = transitionThread(service, owner, id, CompanionDefaultState.HERO,
                    3L, reusedAcrossPaths, crossReady, crossGo, crossPath);
            Thread crossSecond = transitionThread(service, owner, secondId, CompanionDefaultState.HERO,
                    1L, reusedAcrossPaths, crossReady, crossGo, crossPath);
            crossFirst.start();
            crossSecond.start();
            crossReady.await();
            crossGo.countDown();
            crossFirst.join();
            crossSecond.join();
            require(crossPath.size() == 2 && crossPath.stream()
                            .allMatch(result -> result.outcome() == Outcome.SAVED_APPLY_PENDING),
                    "path-scoped action ID reuse did not mutate both character authorities");

            Path behavior = new CompanionDefaultStateStore(root).behaviorPath(owner, id);
            Files.writeString(behavior, "{broken", StandardCharsets.UTF_8);
            CompanionDefaultStateTransitionResult repaired = service.transition(
                    new CompanionDefaultStateTransitionRequest(owner, id, CompanionDefaultState.HERO,
                            OptionalLong.of(0L), "selftest", UUID.randomUUID()));
            require(repaired.newRevision() == 1L && repaired.desiredState() == CompanionDefaultState.HERO,
                    "explicit corrupt repair did not restart at revision 1");

            Files.writeString(behavior, "{\"schemaVersion\":3}", StandardCharsets.UTF_8);
            CompanionDefaultStateTransitionResult newerRejected = service.transition(
                    new CompanionDefaultStateTransitionRequest(owner, id, CompanionDefaultState.IDLE,
                            OptionalLong.empty(), "selftest", UUID.randomUUID()));
            require(newerRejected.outcome() == Outcome.REJECTED
                    && newerRejected.controlledReasonToken().orElse("").equals("NEWER_SCHEMA"),
                    "newer schema transition was not read-only");

            Files.writeString(behavior, json(owner, id, CompanionDefaultState.IDLE, 4L),
                    StandardCharsets.UTF_8);
            service.close();
            require(!service.claimMigrationNotice(owner, id, "MIGRATION_SAVE_FAILED"),
                    "closed service accepted a migration notice claim");
            CompanionDefaultStateView closedView = service.view(owner, id);
            require(closedView.executionStatus() == CompanionDefaultExecutionStatus.STOPPED
                            && closedView.controlledReasonToken().orElse("").equals("SERVICE_CLOSED"),
                    "view after close did not return the stopped service fallback");
            CompanionDefaultStateService reopened = new CompanionDefaultStateService(root);
            require(reopened.view(owner, id).persistenceRevision() == 4L, "close/reopen lost authority");
            require(reopened.claimMigrationNotice(owner, id, "MIGRATION_UNREPRESENTABLE"),
                    "new service lifetime inherited stale migration notice claims");
            require(reopened.delete(owner, id), "lock-safe delete failed");
            require(reopened.view(owner, id).persistenceRevision() == 0L, "deleted state still loaded");
            reopened.close();
        } finally {
            deleteTree(root);
        }
    }

    private static void testExplicitUnbindIdentityRule() {
        Object firstController = new Object();
        Object secondController = new Object();
        require(!CompanionDefaultStateService.differentControllerRemainsBound(null, firstController),
                "empty binding rejected the first controller");
        require(!CompanionDefaultStateService.differentControllerRemainsBound(
                        firstController, firstController),
                "same-controller idempotent bind was rejected");
        require(CompanionDefaultStateService.differentControllerRemainsBound(
                        firstController, secondController),
                "different second body was allowed to replace a still-bound controller");
        require(!CompanionDefaultStateService.differentControllerRemainsBound(null, secondController),
                "explicitly unbound path did not admit the replacement controller");
    }

    private static void testFailedPromotionPreservesAuthority() throws Exception {
        Path root = Files.createTempDirectory("companion-promotion-selftest-");
        UUID owner = UUID.randomUUID();
        CompanionCharacterId id = CompanionCharacterId.of("character-c");
        try {
            CompanionDefaultStateStore good = new CompanionDefaultStateStore(root);
            require(good.save(owner, id, CompanionDefaultState.IDLE, 1L).saved(), "seed save failed");
            CompanionDefaultStateStore failing = new CompanionDefaultStateStore(root,
                    (staged, target) -> { throw new IOException("injected promotion failure"); });
            require(!failing.save(owner, id, CompanionDefaultState.HERO, 2L).saved(),
                    "injected failed promotion reported success");
            CompanionDefaultStateView authoritative = good.load(owner, id).view();
            require(authoritative.desiredState() == CompanionDefaultState.IDLE
                    && authoritative.persistenceRevision() == 1L,
                    "failed promotion changed authority");
        } finally {
            deleteTree(root);
        }
    }

    private static Thread transitionThread(CompanionDefaultStateService service, UUID owner,
                                           CompanionCharacterId id, CompanionDefaultState state,
                                           CountDownLatch ready, CountDownLatch go,
                                           List<CompanionDefaultStateTransitionResult> results) {
        return new Thread(() -> {
            ready.countDown();
            try {
                go.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            results.add(service.transitionExpectingNoBinding(new CompanionDefaultStateTransitionRequest(owner, id, state,
                    OptionalLong.of(1L), "selftest", UUID.randomUUID())));
        });
    }

    private static Thread transitionThread(CompanionDefaultStateService service, UUID owner,
                                           CompanionCharacterId id, CompanionDefaultState state,
                                           long expectedRevision, UUID actionId,
                                           CountDownLatch ready, CountDownLatch go,
                                           List<CompanionDefaultStateTransitionResult> results) {
        return new Thread(() -> {
            ready.countDown();
            try {
                go.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            results.add(service.transitionExpectingNoBinding(new CompanionDefaultStateTransitionRequest(
                    owner, id, state, OptionalLong.of(expectedRevision), "selftest", actionId)));
        });
    }

    private static String json(UUID owner, CompanionCharacterId id,
                               CompanionDefaultState state, long revision) {
        return "{\"schemaVersion\":1,\"ownerUuid\":\"" + owner + "\",\"characterId\":\""
                + id.value() + "\",\"desiredState\":\"" + state + "\",\"revision\":" + revision + "}";
    }

    private static String jsonWithNumericTokens(UUID owner, CompanionCharacterId id,
                                                CompanionDefaultState state,
                                                String schemaVersionToken,
                                                String revisionToken) {
        return "{\"schemaVersion\":" + schemaVersionToken + ",\"ownerUuid\":\"" + owner
                + "\",\"characterId\":\"" + id.value() + "\",\"desiredState\":\"" + state
                + "\",\"revision\":" + revisionToken + "}";
    }

    private static void assertMigration(CompanionDefaultStateStore store, UUID owner,
                                        CompanionCharacterId id, String legacyCommand,
                                        String stableOwnerName, CompanionDefaultState expectedState,
                                        String expectedReason) {
        CompanionDefaultStateStore.LoadResult migrated =
                store.loadOrMigrate(owner, id, legacyCommand, stableOwnerName);
        require(migrated.status() == LoadStatus.VALID
                        && migrated.view().desiredState() == expectedState
                        && migrated.view().persistenceRevision() == 1L,
                "legacy migration matrix mismatch for " + id.value());
        String actualReason = migrated.view().controlledReasonToken().orElse(null);
        require(java.util.Objects.equals(actualReason, expectedReason),
                "legacy migration reason mismatch for " + id.value());

        String conflictingLegacy = expectedState == CompanionDefaultState.HERO ? "" : "hero";
        CompanionDefaultStateStore.LoadResult later =
                store.loadOrMigrate(owner, id, conflictingLegacy, stableOwnerName);
        require(later.status() == LoadStatus.VALID
                        && later.view().desiredState() == expectedState
                        && later.view().persistenceRevision() == 1L,
                "written behavior file did not win on later load for " + id.value());
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
