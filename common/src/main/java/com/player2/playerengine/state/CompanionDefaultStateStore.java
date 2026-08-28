package com.player2.playerengine.state;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.resources.ResourceLocation;

/** Filesystem authority for schema-v2 {@code behavior.json}. All callers serialize through the service. */
public final class CompanionDefaultStateStore {
    public static final int SCHEMA_VERSION = 2;

    private static final Set<String> TOP_LEVEL_KEYS = Set.of(
            "schemaVersion", "ownerUuid", "characterId", "desiredState", "revision", "heroGuard");
    private static final Set<String> V1_TOP_LEVEL_KEYS = Set.of(
            "schemaVersion", "ownerUuid", "characterId", "desiredState", "revision");
    private static final Set<String> HERO_GUARD_KEYS = Set.of(
            "anchorState", "dimension", "position", "softRadius", "hardRadius");
    private static final Set<String> POSITION_KEYS = Set.of("x", "y", "z");

    public enum LoadStatus {
        MISSING,
        VALID,
        CORRUPT,
        NEWER_SCHEMA
    }

    public record LoadResult(LoadStatus status, CompanionDefaultStateView view) {
        public LoadResult {
            status = Objects.requireNonNull(status, "status");
            view = Objects.requireNonNull(view, "view");
        }

        public CompanionDefaultStatePolicy policy() {
            return new CompanionDefaultStatePolicy(view.desiredState(), view.persistenceRevision(),
                    view.heroGuardView().map(HeroGuardView::tether));
        }
    }

    public record SaveResult(boolean saved, CompanionDefaultStateView view, Optional<String> reasonToken) {
        public SaveResult {
            view = Objects.requireNonNull(view, "view");
            reasonToken = reasonToken == null ? Optional.empty() : reasonToken;
        }
    }

    @FunctionalInterface
    interface PromotionStrategy {
        void promote(Path staged, Path target) throws IOException;
    }

    private final Path worldRoot;
    private final PromotionStrategy promotionStrategy;

    public CompanionDefaultStateStore(Path worldRoot) {
        this(worldRoot, CompanionDefaultStateStore::promoteAtomicallyWithFallback);
    }

    CompanionDefaultStateStore(Path worldRoot, PromotionStrategy promotionStrategy) {
        this.worldRoot = Objects.requireNonNull(worldRoot, "worldRoot").toAbsolutePath().normalize();
        this.promotionStrategy = Objects.requireNonNull(promotionStrategy, "promotionStrategy");
    }

    public Path behaviorPath(UUID ownerUuid, CompanionCharacterId characterId) {
        return Player2NpcPersistencePaths.behaviorFile(this.worldRoot,
                Objects.requireNonNull(ownerUuid, "ownerUuid"),
                Objects.requireNonNull(characterId, "characterId")).toAbsolutePath().normalize();
    }

    public LoadResult load(UUID ownerUuid, CompanionCharacterId characterId) {
        Path target = behaviorPath(ownerUuid, characterId);
        if (!Files.isRegularFile(target)) {
            return missingView();
        }
        return parse(target, ownerUuid, characterId);
    }

    /** One-time, representable-only migration. Arbitrary legacy commands are never executed. */
    public LoadResult loadOrMigrate(UUID ownerUuid, CompanionCharacterId characterId,
                                    String legacyIdleCommand, String stableOwnerName) {
        LoadResult loaded = load(ownerUuid, characterId);
        if (loaded.status() != LoadStatus.MISSING) return loaded;

        Migration migration = migrateLegacy(legacyIdleCommand, stableOwnerName);
        SaveResult saved = save(ownerUuid, characterId,
                policyFor(migration.state(), 1L, Optional.empty()));
        if (!saved.saved()) {
            return new LoadResult(LoadStatus.MISSING,
                    new CompanionDefaultStateView(migration.state(),
                            CompanionDefaultExecutionStatus.APPLY_FAILED, 0L,
                            Optional.of("MIGRATION_SAVE_FAILED"), migration.state() == CompanionDefaultState.HERO
                                    ? Optional.of(new HeroGuardView(HeroGuardTether.pending(),
                                    HeroGuardView.HeroGuardActivity.PENDING_ANCHOR,
                                    Optional.of("MIGRATION_SAVE_FAILED")))
                                    : Optional.empty()));
        }
        CompanionDefaultStateView view = migration.degraded()
                ? withReason(saved.view(), "MIGRATION_UNREPRESENTABLE")
                : saved.view();
        return new LoadResult(LoadStatus.VALID, view);
    }

    public SaveResult save(UUID ownerUuid, CompanionCharacterId characterId,
                           CompanionDefaultState desiredState, long revision) {
        return save(ownerUuid, characterId, policyFor(Objects.requireNonNull(desiredState, "desiredState"),
                revision, Optional.empty()));
    }

    /** Stages and promotes desired state plus the complete HERO tether as one revision. */
    public SaveResult save(UUID ownerUuid, CompanionCharacterId characterId,
                           CompanionDefaultStatePolicy policy) {
        Objects.requireNonNull(policy, "policy");
        if (policy.persistenceRevision() < 1L) throw new IllegalArgumentException("revision must be positive");
        Path target = behaviorPath(ownerUuid, characterId);
        Path parent = target.getParent();
        Path staged = parent.resolve("behavior.json.tmp-" + UUID.randomUUID());
        CompanionDefaultStateView intended = viewForPolicy(policy);
        try {
            Files.createDirectories(parent);
            byte[] encoded = encode(ownerUuid, characterId, policy)
                    .getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            LoadResult stagedLoad = parse(staged, ownerUuid, characterId);
            if (stagedLoad.status() != LoadStatus.VALID || !stagedLoad.policy().equals(policy)) {
                throw new IOException("staged behavior validation failed");
            }
            this.promotionStrategy.promote(staged, target);
            return new SaveResult(true, intended, Optional.empty());
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException ignored) {
                // Stale temporary files are ignored on load; behavior.json remains authoritative.
            }
            LoadResult authoritative = load(ownerUuid, characterId);
            return new SaveResult(false, authoritative.view(), Optional.of("SAVE_FAILED"));
        }
    }

    public boolean delete(UUID ownerUuid, CompanionCharacterId characterId) throws IOException {
        return Files.deleteIfExists(behaviorPath(ownerUuid, characterId));
    }

    private static LoadResult parse(Path source, UUID ownerUuid, CompanionCharacterId characterId) {
        try (Reader reader = Files.newBufferedReader(source, StandardCharsets.UTF_8)) {
            JsonElement root = JsonParser.parseReader(reader);
            if (!root.isJsonObject()) throw new IllegalArgumentException("object required");
            JsonObject json = root.getAsJsonObject();
            int version = requiredInt(json, "schemaVersion");
            if (version > SCHEMA_VERSION) {
                return fallback(LoadStatus.NEWER_SCHEMA, "NEWER_SCHEMA");
            }
            if (version == 1) {
                return parseVirtualV1(json, ownerUuid, characterId);
            }
            if (version != SCHEMA_VERSION) {
                return fallback(LoadStatus.CORRUPT, "CORRUPT_STATE");
            }
            requireExactKeys(json, TOP_LEVEL_KEYS);
            UUID storedOwner = UUID.fromString(requiredString(json, "ownerUuid"));
            String storedCharacter = requiredString(json, "characterId");
            CompanionDefaultState desired = CompanionDefaultState.valueOf(requiredString(json, "desiredState"));
            long revision = requiredLong(json, "revision");
            if (!ownerUuid.equals(storedOwner) || !characterId.value().equals(storedCharacter)
                    || revision < 1L) {
                return fallback(LoadStatus.CORRUPT, "CORRUPT_STATE");
            }
            HeroGuardTether tether = parseHeroGuard(json.get("heroGuard"), desired);
            return new LoadResult(LoadStatus.VALID, viewForPolicy(new CompanionDefaultStatePolicy(
                    desired, revision, Optional.ofNullable(tether))));
        } catch (IOException | RuntimeException malformed) {
            return fallback(LoadStatus.CORRUPT, "CORRUPT_STATE");
        }
    }

    private static LoadResult parseVirtualV1(JsonObject json, UUID ownerUuid, CompanionCharacterId characterId) {
        requireExactKeys(json, V1_TOP_LEVEL_KEYS);
        UUID storedOwner = UUID.fromString(requiredString(json, "ownerUuid"));
        String storedCharacter = requiredString(json, "characterId");
        CompanionDefaultState desired = CompanionDefaultState.valueOf(requiredString(json, "desiredState"));
        long revision = requiredLong(json, "revision");
        if (!ownerUuid.equals(storedOwner) || !characterId.value().equals(storedCharacter) || revision < 1L) {
            throw new IllegalArgumentException("identity/revision");
        }
        Optional<HeroGuardTether> tether = desired == CompanionDefaultState.HERO
                ? Optional.of(HeroGuardTether.pending()) : Optional.empty();
        return new LoadResult(LoadStatus.VALID, viewForPolicy(new CompanionDefaultStatePolicy(
                desired, revision, tether)));
    }

    private static HeroGuardTether parseHeroGuard(JsonElement element, CompanionDefaultState desired) {
        if (desired != CompanionDefaultState.HERO) {
            if (element == null || !element.isJsonNull()) throw new IllegalArgumentException("non-HERO heroGuard");
            return null;
        }
        if (element == null || !element.isJsonObject()) throw new IllegalArgumentException("heroGuard object");
        JsonObject json = element.getAsJsonObject();
        HeroGuardTether.AnchorState state = HeroGuardTether.AnchorState.valueOf(requiredString(json, "anchorState"));
        Set<String> expectedKeys = state == HeroGuardTether.AnchorState.PENDING
                ? Set.of("anchorState", "softRadius", "hardRadius") : HERO_GUARD_KEYS;
        requireExactKeys(json, expectedKeys);
        double soft = requiredDouble(json, "softRadius");
        double hard = requiredDouble(json, "hardRadius");
        if (soft != HeroGuardTether.SOFT_RADIUS || hard != HeroGuardTether.HARD_RADIUS) {
            throw new IllegalArgumentException("radii");
        }
        JsonElement dimensionElement = json.get("dimension");
        JsonElement positionElement = json.get("position");
        if (state == HeroGuardTether.AnchorState.PENDING) {
            if (dimensionElement != null || positionElement != null) throw new IllegalArgumentException("pending union");
            return HeroGuardTether.pending();
        }
        String dimension = requiredString(json, "dimension");
        if (dimension.length() > HeroGuardTether.MAX_DIMENSION_TOKEN_CHARS
                || ResourceLocation.tryParse(dimension) == null) throw new IllegalArgumentException("dimension");
        if (positionElement == null || !positionElement.isJsonObject()) throw new IllegalArgumentException("position");
        JsonObject position = positionElement.getAsJsonObject();
        requireExactKeys(position, POSITION_KEYS);
        return HeroGuardTether.resolved(dimension, new HeroGuardTether.AnchorPosition(
                requiredDouble(position, "x"), requiredDouble(position, "y"), requiredDouble(position, "z")));
    }

    private static String encode(UUID ownerUuid, CompanionCharacterId characterId,
                                 CompanionDefaultStatePolicy policy) {
        JsonObject json = new JsonObject();
        json.addProperty("schemaVersion", SCHEMA_VERSION);
        json.addProperty("ownerUuid", ownerUuid.toString());
        json.addProperty("characterId", characterId.value());
        json.addProperty("desiredState", policy.desiredState().name());
        json.addProperty("revision", policy.persistenceRevision());
        if (policy.heroGuard().isEmpty()) {
            json.add("heroGuard", null);
        } else {
            HeroGuardTether tether = policy.heroGuard().orElseThrow();
            JsonObject hero = new JsonObject();
            hero.addProperty("anchorState", tether.anchorState().name());
            if (tether.anchorState() == HeroGuardTether.AnchorState.RESOLVED) {
                hero.addProperty("dimension", tether.dimension().orElseThrow());
                HeroGuardTether.AnchorPosition position = tether.position().orElseThrow();
                JsonObject coordinates = new JsonObject();
                coordinates.addProperty("x", position.x());
                coordinates.addProperty("y", position.y());
                coordinates.addProperty("z", position.z());
                hero.add("position", coordinates);
            }
            hero.addProperty("softRadius", tether.softRadius());
            hero.addProperty("hardRadius", tether.hardRadius());
            json.add("heroGuard", hero);
        }
        return json.toString() + System.lineSeparator();
    }

    private static void requireExactKeys(JsonObject json, Set<String> expected) {
        if (!new LinkedHashSet<>(json.keySet()).equals(expected)) {
            throw new IllegalArgumentException("unknown or missing fields");
        }
    }

    private static int requiredInt(JsonObject json, String key) {
        long value = Long.parseLong(requiredIntegralNumberToken(json, key));
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) throw new IllegalArgumentException(key);
        return (int) value;
    }

    private static long requiredLong(JsonObject json, String key) {
        return Long.parseLong(requiredIntegralNumberToken(json, key));
    }

    private static String requiredIntegralNumberToken(JsonObject json, String key) {
        if (!json.has(key) || !json.get(key).isJsonPrimitive()
                || !json.getAsJsonPrimitive(key).isNumber()) {
            throw new IllegalArgumentException(key);
        }
        String token = json.getAsJsonPrimitive(key).getAsString();
        if (!token.matches("-?(0|[1-9][0-9]*)")) throw new IllegalArgumentException(key);
        return token;
    }

    private static double requiredDouble(JsonObject json, String key) {
        if (!json.has(key) || !json.get(key).isJsonPrimitive()
                || !json.getAsJsonPrimitive(key).isNumber()) throw new IllegalArgumentException(key);
        String token = json.getAsJsonPrimitive(key).getAsString();
        if (token.length() > 64 || token.equalsIgnoreCase("nan") || token.equalsIgnoreCase("infinity")) {
            throw new IllegalArgumentException(key);
        }
        double value = Double.parseDouble(token);
        if (!Double.isFinite(value)) throw new IllegalArgumentException(key);
        return value;
    }

    private static String requiredString(JsonObject json, String key) {
        if (!json.has(key) || !json.get(key).isJsonPrimitive()
                || !json.getAsJsonPrimitive(key).isString()) {
            throw new IllegalArgumentException(key);
        }
        return json.get(key).getAsString();
    }

    private static LoadResult missingView() {
        return new LoadResult(LoadStatus.MISSING,
                new CompanionDefaultStateView(CompanionDefaultState.IDLE,
                        CompanionDefaultExecutionStatus.UNLOADED, 0L, Optional.of("MISSING_STATE"), Optional.empty()));
    }

    private static LoadResult fallback(LoadStatus status, String reason) {
        return new LoadResult(status,
                new CompanionDefaultStateView(CompanionDefaultState.IDLE,
                        CompanionDefaultExecutionStatus.UNLOADED, 0L, Optional.of(reason), Optional.empty()));
    }

    static CompanionDefaultStateView viewForPolicy(CompanionDefaultStatePolicy policy) {
        Optional<String> reason = policy.heroGuard()
                .filter(tether -> tether.anchorState() == HeroGuardTether.AnchorState.PENDING)
                .map(ignored -> "HERO_ANCHOR_PENDING");
        return new CompanionDefaultStateView(policy.desiredState(), CompanionDefaultExecutionStatus.UNLOADED,
                policy.persistenceRevision(), reason, policy.heroGuard().map(tether ->
                        new HeroGuardView(tether,
                                tether.anchorState() == HeroGuardTether.AnchorState.PENDING
                                        ? HeroGuardView.HeroGuardActivity.PENDING_ANCHOR
                                        : HeroGuardView.HeroGuardActivity.INACTIVE,
                                reason)));
    }

    private static CompanionDefaultStateView withReason(CompanionDefaultStateView view, String reason) {
        return new CompanionDefaultStateView(view.desiredState(), view.executionStatus(), view.persistenceRevision(),
                Optional.of(reason), view.heroGuardView());
    }

    private static CompanionDefaultStatePolicy policyFor(CompanionDefaultState desired, long revision,
                                                         Optional<HeroGuardTether> tether) {
        Optional<HeroGuardTether> resolved = desired == CompanionDefaultState.HERO
                ? Optional.of(tether.orElseGet(HeroGuardTether::pending)) : Optional.empty();
        return new CompanionDefaultStatePolicy(desired, revision, resolved);
    }

    private static Migration migrateLegacy(String legacyIdleCommand, String stableOwnerName) {
        String raw = legacyIdleCommand == null ? "" : legacyIdleCommand.strip();
        String normalized = raw.toLowerCase(Locale.ROOT);
        if (normalized.isBlank() || normalized.equals("idle")) {
            return new Migration(CompanionDefaultState.IDLE, false);
        }
        if (normalized.equals("hero")) {
            return new Migration(CompanionDefaultState.HERO, false);
        }
        if (normalized.equals("follow")) {
            return new Migration(CompanionDefaultState.FOLLOW_OWNER, false);
        }
        if (raw.regionMatches(true, 0, "follow ", 0, "follow ".length())
                && stableOwnerName != null
                && raw.substring("follow ".length()).equals(stableOwnerName)) {
            return new Migration(CompanionDefaultState.FOLLOW_OWNER, false);
        }
        return new Migration(CompanionDefaultState.IDLE, true);
    }

    private static void promoteAtomicallyWithFallback(Path staged, Path target) throws IOException {
        try {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            // Same-directory replace is the documented safe fallback on filesystems without atomic move.
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private record Migration(CompanionDefaultState state, boolean degraded) {}
}
