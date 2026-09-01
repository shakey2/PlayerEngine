package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Immutable NEW_BUILD before-state authority for block-to-air clears. */
public final class SchematicPrestateClearPlan {
    /**
     * Covers every distinct clear cell in the already-bounded valid site geometry: final,
     * required-air and clearance sets, every action footprint, and the complete dirt footprint.
     * Occupancy therefore adds work but cannot independently make a valid site inadmissible.
     */
    public static final int MAX_ENTRIES =
            3 * SchematicScaffoldFeasibility.MAX_EXCLUDED_CELLS
                    + SchematicScaffoldFeasibility.MAX_ACTIONS
                    * (VanillaPlacementRecipeResolver.MAX_ITEM_UNITS_PER_UNIT + 1)
                    + SchematicScaffoldFeasibility.MAX_SCAFFOLD_BLOCKS;

    private static final Comparator<BlockPos> POSITION_ORDER = Comparator
            .comparingInt((BlockPos position) -> position.getX())
            .thenComparingInt(position -> position.getY())
            .thenComparingInt(position -> position.getZ());

    /** Bounded limits for the reviewed compound-removal adapters. */
    /** At worst every clear entry is an independent singleton closure. */
    public static final int MAX_CLOSURES = MAX_ENTRIES;
    public static final int MAX_CLOSURE_MEMBERS = 16;
    public static final int MAX_CLOSURE_EDGES = 32;
    public static final int MAX_CLOSURE_FOOTPRINT = 32;

    public enum Reason {
        FINAL_CONFLICT,
        REQUIRED_AIR,
        ACTION_CLEARANCE,
        SCAFFOLD_SECONDARY
    }

    /** Stable family label for the bounded removal adapters. */
    public enum ClosureFamily {
        SINGLETON,
        DOUBLE_PLANT,
        ATTACHED_SUPPORT
    }

    /** One exact live prestate; raw block-entity NBT is never retained here. */
    public record Entry(
            BlockPos position,
            BlockState expectedState,
            String blockEntityContentSha256,
            FarmBreakToolRequirement toolRequirement,
            Reason reason,
            BlockState expectedAfterState) {
        public Entry(
                BlockPos position,
                BlockState expectedState,
                String blockEntityContentSha256,
                FarmBreakToolRequirement toolRequirement,
                Reason reason) {
            this(position, expectedState, blockEntityContentSha256, toolRequirement, reason,
                    Blocks.AIR.defaultBlockState());
        }

        public Entry {
            position = Objects.requireNonNull(position, "clear position").immutable();
            expectedState = Objects.requireNonNull(expectedState, "expected clear state");
            if (expectedState.isAir()) {
                throw new IllegalArgumentException("clear state must be non-air");
            }
            blockEntityContentSha256 = Objects.requireNonNull(
                    blockEntityContentSha256, "block-entity content hash");
            if (!blockEntityContentSha256.isEmpty()
                    && !blockEntityContentSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("block-entity content hash must be empty or SHA-256");
            }
            toolRequirement = Objects.requireNonNull(toolRequirement, "tool requirement");
            if (!expectedState.equals(toolRequirement.expectedState())) {
                throw new IllegalArgumentException("tool requirement state does not match clear state");
            }
            reason = Objects.requireNonNull(reason, "clear reason");
            expectedAfterState = Objects.requireNonNull(expectedAfterState, "expected after state");
            if (expectedAfterState.hasBlockEntity()) {
                throw new IllegalArgumentException("removal after state must not carry a block entity");
            }
        }

        public boolean hasBlockEntityContent() {
            return !blockEntityContentSha256.isEmpty();
        }

        public boolean expectsAirAfterRemoval() {
            return expectedAfterState.isAir();
        }
    }

    /** A directed edge whose first member is removed before its support member. */
    public record RemovalDependency(String dependentId, String prerequisiteId) {
        public RemovalDependency {
            dependentId = RemovalClosure.token(dependentId, "dependent member id");
            prerequisiteId = RemovalClosure.token(prerequisiteId, "prerequisite member id");
            if (dependentId.equals(prerequisiteId)) {
                throw new IllegalArgumentException("removal dependency cannot self-reference");
            }
        }

        public String dependentMemberId() {
            return dependentId;
        }

        public String supportMemberId() {
            return prerequisiteId;
        }
    }

    /** One immutable member in a closure, retaining its exact before/after receipt. */
    public record RemovalMember(
            String memberId,
            Entry entry,
            List<String> prerequisiteIds) {
        public RemovalMember {
            memberId = RemovalClosure.token(memberId, "removal member id");
            entry = Objects.requireNonNull(entry, "removal member entry");
            if (prerequisiteIds == null || prerequisiteIds.size() > MAX_CLOSURE_EDGES) {
                throw new IllegalArgumentException("removal member dependencies are out of bounds");
            }
            Set<String> seen = new HashSet<>();
            ArrayList<String> copy = new ArrayList<>(prerequisiteIds.size());
            for (String prerequisiteId : prerequisiteIds) {
                String immutable = RemovalClosure.token(
                        prerequisiteId, "removal prerequisite id");
                if (memberId.equals(immutable) || !seen.add(immutable)) {
                    throw new IllegalArgumentException("invalid removal member dependency");
                }
                copy.add(immutable);
            }
            copy.sort(String::compareTo);
            prerequisiteIds = List.copyOf(copy);
        }

        public BlockPos position() {
            return entry.position();
        }

        public BlockState expectedState() {
            return entry.expectedState();
        }

        public String blockEntityContentSha256() {
            return entry.blockEntityContentSha256();
        }

        public BlockState expectedAfterState() {
            return entry.expectedAfterState();
        }

        public FarmBreakToolRequirement toolRequirement() {
            return entry.toolRequirement();
        }

        public Reason reason() {
            return entry.reason();
        }
    }

    /**
     * Immutable bounded compound removal authority. Member order is deterministic and always places
     * a dependent before each support it names. IDs and the digest cover the family, positions,
     * dependency edges, exact before/after states, BE hashes, tools, and reasons.
     */
    public static final class RemovalClosure {
        private final String closureId;
        private final ClosureFamily family;
        private final List<RemovalMember> members;
        private final List<RemovalDependency> dependencies;
        private final List<BlockPos> footprint;
        private final String digest;

        private RemovalClosure(
                ClosureFamily family,
                List<RemovalMember> suppliedMembers,
                List<RemovalDependency> suppliedDependencies) {
            this.family = Objects.requireNonNull(family, "closure family");
            if (suppliedMembers == null || suppliedMembers.isEmpty()
                    || suppliedMembers.size() > MAX_CLOSURE_MEMBERS
                    || family == ClosureFamily.SINGLETON && suppliedMembers.size() != 1) {
                throw new IllegalArgumentException("removal closure members are out of bounds");
            }
            Map<String, RemovalMember> byId = new HashMap<>();
            Map<BlockPos, String> byPosition = new HashMap<>();
            for (RemovalMember member : suppliedMembers) {
                RemovalMember immutable = Objects.requireNonNull(member, "removal member");
                if (byId.put(immutable.memberId(), immutable) != null
                        || byPosition.put(immutable.position(), immutable.memberId()) != null) {
                    throw new IllegalArgumentException("duplicate removal closure member");
                }
            }
            if (suppliedDependencies == null || suppliedDependencies.size() > MAX_CLOSURE_EDGES) {
                throw new IllegalArgumentException("removal closure edges are out of bounds");
            }
            Set<RemovalDependency> edgeSet = new HashSet<>();
            for (RemovalDependency dependency : suppliedDependencies) {
                RemovalDependency immutable = Objects.requireNonNull(dependency, "removal dependency");
                if (!byId.containsKey(immutable.dependentId())
                        || !byId.containsKey(immutable.prerequisiteId())
                        || !edgeSet.add(immutable)) {
                    throw new IllegalArgumentException("removal dependency is not closure-local");
                }
            }
            for (RemovalMember member : byId.values()) {
                for (String prerequisiteId : member.prerequisiteIds()) {
                    if (!edgeSet.contains(new RemovalDependency(member.memberId(), prerequisiteId))) {
                        throw new IllegalArgumentException("member dependency is not an edge");
                    }
                }
            }
            for (RemovalDependency dependency : edgeSet) {
                if (!byId.get(dependency.dependentId()).prerequisiteIds()
                        .contains(dependency.prerequisiteId())) {
                    throw new IllegalArgumentException("edge is not named by dependent member");
                }
            }
            this.dependencies = List.copyOf(edgeSet.stream()
                    .sorted(Comparator.comparing(RemovalDependency::dependentId)
                            .thenComparing(RemovalDependency::prerequisiteId))
                    .toList());
            this.members = topologicalMembers(byId, this.dependencies);
            this.footprint = this.members.stream().map(RemovalMember::position)
                    .sorted(POSITION_ORDER).toList();
            if (footprint.size() > MAX_CLOSURE_FOOTPRINT) {
                throw new IllegalArgumentException("removal closure footprint is out of bounds");
            }
            String canonicalIdentity = canonicalIdentity(this.family, this.members, this.dependencies);
            this.closureId = "closure:" + sha256(canonicalIdentity);
            this.digest = sha256(canonicalIdentity + "|" + canonicalMembers(this.members));
        }

        public static RemovalClosure singleton(Entry entry) {
            Objects.requireNonNull(entry, "entry");
            String memberId = memberId(ClosureFamily.SINGLETON, entry.position());
            return new RemovalClosure(ClosureFamily.SINGLETON,
                    List.of(new RemovalMember(memberId, entry, List.of())), List.of());
        }

        /**
         * Creates a closure from entries and coordinate-bearing dependency IDs. Use
         * {@link #memberId(ClosureFamily, BlockPos)} to create those IDs.
         */
        public static RemovalClosure create(
                ClosureFamily family,
                List<Entry> entries,
                List<RemovalDependency> dependencies) {
            Objects.requireNonNull(family, "closure family");
            if (entries == null || entries.isEmpty()) {
                throw new IllegalArgumentException("removal closure entries are empty");
            }
            Map<BlockPos, String> idsByPosition = new HashMap<>();
            Map<String, BlockPos> positionsById = new HashMap<>();
            ArrayList<RemovalMember> members = new ArrayList<>(entries.size());
            for (Entry entry : entries) {
                Entry immutable = Objects.requireNonNull(entry, "removal closure entry");
                String id = memberId(family, immutable.position());
                if (idsByPosition.put(immutable.position(), id) != null) {
                    throw new IllegalArgumentException("duplicate removal closure entry");
                }
                positionsById.put(id, immutable.position());
                members.add(new RemovalMember(id, immutable, List.of()));
            }
            Map<String, Set<String>> prerequisites = new HashMap<>();
            ArrayList<RemovalDependency> translated = new ArrayList<>();
            if (dependencies != null) {
                for (RemovalDependency dependency : dependencies) {
                    BlockPos dependentPosition = positionsById.get(dependency.dependentId());
                    BlockPos prerequisitePosition = positionsById.get(dependency.prerequisiteId());
                    if (dependentPosition == null || prerequisitePosition == null) {
                        throw new IllegalArgumentException("dependency is outside closure");
                    }
                    String dependent = idsByPosition.get(dependentPosition);
                    String prerequisite = idsByPosition.get(prerequisitePosition);
                    translated.add(new RemovalDependency(dependent, prerequisite));
                    prerequisites.computeIfAbsent(dependent, ignored -> new HashSet<>()).add(prerequisite);
                }
            }
            ArrayList<RemovalMember> named = new ArrayList<>(members.size());
            for (RemovalMember member : members) {
                named.add(new RemovalMember(member.memberId(), member.entry(),
                        new ArrayList<>(prerequisites.getOrDefault(member.memberId(), Set.of()))));
            }
            return new RemovalClosure(family, named, translated);
        }

        /** Creates a closure from member IDs/edges when decoding canonical bytes. */
        public static RemovalClosure fromMembers(
                ClosureFamily family,
                List<RemovalMember> members,
                List<RemovalDependency> dependencies) {
            return new RemovalClosure(family, members, dependencies);
        }

        public static String memberId(ClosureFamily family, BlockPos position) {
            Objects.requireNonNull(family, "closure family");
            Objects.requireNonNull(position, "closure position");
            return family.name().toLowerCase(java.util.Locale.ROOT) + ":"
                    + position.getX() + "," + position.getY() + "," + position.getZ();
        }

        public String closureId() { return closureId; }

        public ClosureFamily family() { return family; }

        public List<RemovalMember> members() { return members; }

        /** Dependent-before-support order used by the side-effect owner. */
        public List<RemovalMember> orderedMembers() { return members; }

        public List<RemovalDependency> dependencies() { return dependencies; }

        public List<BlockPos> footprint() { return footprint; }

        public String digest() { return digest; }

        public boolean compound() {
            return members.size() > 1 || !dependencies.isEmpty();
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof RemovalClosure closure
                    && closureId.equals(closure.closureId)
                    && family == closure.family
                    && members.equals(closure.members)
                    && dependencies.equals(closure.dependencies)
                    && footprint.equals(closure.footprint)
                    && digest.equals(closure.digest);
        }

        @Override
        public int hashCode() {
            return Objects.hash(closureId, family, members, dependencies, footprint, digest);
        }

        private static List<RemovalMember> topologicalMembers(
                Map<String, RemovalMember> byId, List<RemovalDependency> dependencies) {
            Map<String, Integer> dependentCount = new HashMap<>();
            Map<String, List<String>> prerequisites = new HashMap<>();
            for (String id : byId.keySet()) dependentCount.put(id, 0);
            for (RemovalDependency dependency : dependencies) {
                dependentCount.merge(dependency.prerequisiteId(), 1, Integer::sum);
                prerequisites.computeIfAbsent(dependency.dependentId(), ignored -> new ArrayList<>())
                        .add(dependency.prerequisiteId());
            }
            ArrayList<RemovalMember> ready = new ArrayList<>();
            for (RemovalMember member : byId.values()) {
                if (dependentCount.get(member.memberId()) == 0) ready.add(member);
            }
            ready.sort(Comparator.comparing(RemovalMember::position, POSITION_ORDER));
            ArrayList<RemovalMember> ordered = new ArrayList<>(byId.size());
            Set<String> emitted = new HashSet<>();
            while (!ready.isEmpty()) {
                RemovalMember current = ready.remove(0);
                if (!emitted.add(current.memberId())) continue;
                ordered.add(current);
                for (String prerequisite : prerequisites.getOrDefault(current.memberId(), List.of())) {
                    int remaining = dependentCount.merge(prerequisite, -1, Integer::sum);
                    if (remaining == 0) {
                        ready.add(byId.get(prerequisite));
                        ready.sort(Comparator.comparing(RemovalMember::position, POSITION_ORDER));
                    }
                }
            }
            if (ordered.size() != byId.size()) {
                throw new IllegalArgumentException("removal closure dependencies contain a cycle");
            }
            return List.copyOf(ordered);
        }

        private static String canonicalIdentity(
                ClosureFamily family,
                List<RemovalMember> members,
                List<RemovalDependency> dependencies) {
            StringBuilder canonical = new StringBuilder(family.name()).append('|');
            members.stream().map(RemovalMember::position).sorted(POSITION_ORDER)
                    .forEach(position -> canonical.append(position.getX()).append(',')
                            .append(position.getY()).append(',').append(position.getZ()).append(';'));
            canonical.append('|');
            dependencies.stream()
                    .sorted(Comparator.comparing(RemovalDependency::dependentId)
                            .thenComparing(RemovalDependency::prerequisiteId))
                    .forEach(dependency -> canonical.append(dependency.dependentId()).append('>')
                            .append(dependency.prerequisiteId()).append(';'));
            return canonical.toString();
        }

        private static String canonicalMembers(List<RemovalMember> members) {
            StringBuilder canonical = new StringBuilder();
            for (RemovalMember member : members) {
                Entry entry = member.entry();
                canonical.append(member.memberId()).append('|').append(entry.position()).append('|')
                        .append(entry.expectedState()).append('|').append(entry.blockEntityContentSha256())
                        .append('|').append(entry.toolRequirement()).append('|')
                        .append(entry.reason()).append('|').append(entry.expectedAfterState()).append(';');
            }
            return canonical.toString();
        }

        private static String token(String value, String field) {
            if (value == null || value.isBlank() || value.length() > 128
                    || !value.matches("[A-Za-z0-9_.:,@>-]+")) {
                throw new IllegalArgumentException(field + " is out of bounds");
            }
            return value;
        }

        private static String sha256(String value) {
            try {
                byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                StringBuilder result = new StringBuilder(64);
                for (byte entry : digest) {
                    int unsigned = entry & 0xff;
                    result.append(Character.forDigit(unsigned >>> 4, 16));
                    result.append(Character.forDigit(unsigned & 0x0f, 16));
                }
                return result.toString();
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 unavailable", impossible);
            }
        }
    }

    private final List<Entry> entries;
    private final List<RemovalClosure> closures;
    private final String closureDigest;

    public SchematicPrestateClearPlan(List<Entry> entries) {
        this(entries, null);
    }

    public SchematicPrestateClearPlan(List<Entry> entries, List<RemovalClosure> closures) {
        if (entries == null || entries.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("prestate clear entries are out of bounds");
        }
        ArrayList<Entry> copy = new ArrayList<>(entries.size());
        Set<BlockPos> positions = new HashSet<>();
        for (Entry entry : entries) {
            Entry immutable = Objects.requireNonNull(entry, "clear entry");
            if (!positions.add(immutable.position())) {
                throw new IllegalArgumentException("duplicate prestate clear position");
            }
            copy.add(immutable);
        }
        copy.sort(Comparator.comparing(Entry::position, POSITION_ORDER));
        this.entries = List.copyOf(copy);
        this.closures = canonicalClosures(this.entries, closures);
        this.closureDigest = digestClosures(this.closures);
    }

    public static SchematicPrestateClearPlan none() {
        return new SchematicPrestateClearPlan(List.of());
    }

    public List<Entry> entries() {
        return entries;
    }

    /** Stable x/y/z order used by later authority codecs and hard-lease construction. */
    public List<BlockPos> positions() {
        return entries.stream().map(Entry::position).toList();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public boolean contains(BlockPos position) {
        return position != null && entries.stream().anyMatch(entry -> entry.position().equals(position));
    }

    /** Immutable compound-removal units, canonicalized by closure ID. */
    public List<RemovalClosure> closures() {
        return closures;
    }

    /** All closure members in deterministic dependent-before-support order. */
    public List<RemovalMember> orderedClosureMembers() {
        ArrayList<RemovalMember> result = new ArrayList<>();
        for (RemovalClosure closure : closures) result.addAll(closure.orderedMembers());
        return List.copyOf(result);
    }

    /** All directed dependent-before-support edges in stable closure/member order. */
    public List<RemovalDependency> dependencyEdges() {
        ArrayList<RemovalDependency> result = new ArrayList<>();
        for (RemovalClosure closure : closures) result.addAll(closure.dependencies());
        return List.copyOf(result);
    }

    public String closureDigest() {
        return closureDigest;
    }

    public boolean hasCompoundClosure() {
        return closures.stream().anyMatch(RemovalClosure::compound);
    }

    private static List<RemovalClosure> canonicalClosures(
            List<Entry> entries, List<RemovalClosure> supplied) {
        ArrayList<RemovalClosure> copy = new ArrayList<>();
        if (supplied == null) {
            for (Entry entry : entries) copy.add(RemovalClosure.singleton(entry));
        } else {
            if (supplied.size() > MAX_CLOSURES) {
                throw new IllegalArgumentException("removal closure count is out of bounds");
            }
            copy.addAll(supplied);
        }
        Set<BlockPos> covered = new HashSet<>();
        for (RemovalClosure closure : copy) {
            Objects.requireNonNull(closure, "removal closure");
            for (RemovalMember member : closure.members()) {
                Entry expected = entries.stream()
                        .filter(entry -> entry.position().equals(member.position()))
                        .findFirst().orElse(null);
                if (expected == null || !expected.equals(member.entry()) || !covered.add(member.position())) {
                    throw new IllegalArgumentException("removal closure does not cover clear entries exactly");
                }
            }
        }
        if (covered.size() != entries.size()) {
            throw new IllegalArgumentException("removal closure omits clear entries");
        }
        copy.sort(Comparator.comparing(RemovalClosure::closureId));
        return List.copyOf(copy);
    }

    private static String digestClosures(List<RemovalClosure> closures) {
        StringBuilder canonical = new StringBuilder();
        for (RemovalClosure closure : closures) {
            canonical.append(closure.closureId()).append('|').append(closure.digest()).append(';');
        }
        return RemovalClosure.sha256(canonical.toString());
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof SchematicPrestateClearPlan plan
                && entries.equals(plan.entries) && closures.equals(plan.closures);
    }

    @Override
    public int hashCode() {
        return Objects.hash(entries, closures);
    }
}
