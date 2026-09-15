package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.schematics.SchematicBlueprintCodec;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.Vec3;

/**
 * Bounded, deterministic checkpoint authority for a reviewed new-build site.
 *
 * <p>The codec is intentionally self-contained and binary.  It stores the complete immutable site
 * selection rather than a digest-only summary, so a restart can reconstruct the same frozen plan
 * without selecting another site.  It never reads a level and never mutates a plan or world.</p>
 */
public final class SchematicBuildSiteSelectionCodec {
    public static final int FORMAT_VERSION = 6;
    public static final int LEGACY_FORMAT_VERSION = 5;
    public static final int MAX_AXIS = 128;
    public static final long MAX_VOLUME = 262_144L;
    /** Must match the bounded scaffold planner; checkpoint storage is the tighter byte cap. */
    public static final int MAX_ACTIONS = SchematicScaffoldFeasibility.MAX_ACTIONS;
    public static final int MAX_SCAFFOLD_ENTRIES = 512;
    public static final int MAX_STRING_BYTES = 512;
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    public static final long MAX_ABSOLUTE_COORDINATE = 30_000_000L;
    public static final String DIRT_OWNER = "dirt";

    private static final int MAGIC = 0x50455341; // PESA: PlayerEngine Site Authority
    private static final int SHA256_HEX_LENGTH = 64;
    private static final Comparator<BlockPos> POSITION_ORDER = Comparator
            .comparingInt((BlockPos position) -> position.getX())
            .thenComparingInt(position -> position.getY())
            .thenComparingInt(position -> position.getZ());

    private SchematicBuildSiteSelectionCodec() {
    }

    /** Catalog and policy identities frozen beside the site; no live catalog lookup is implicit. */
    public record Identity(
            String catalogStableId,
            int catalogSemanticRevision,
            String catalogSemanticFingerprintSha256,
            String catalogPayloadSha256,
            String policyAuthorityToken,
            boolean freeBuilding) {
        public Identity(
                String catalogStableId,
                int catalogSemanticRevision,
                String catalogSemanticFingerprintSha256,
                String catalogPayloadSha256,
                String policyAuthorityToken) {
            this(catalogStableId, catalogSemanticRevision, catalogSemanticFingerprintSha256,
                    catalogPayloadSha256, policyAuthorityToken, false);
        }

        public Identity {
            catalogStableId = token(catalogStableId, "catalogStableId");
            if (catalogSemanticRevision <= 0 || catalogSemanticRevision > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("catalog semantic revision is out of bounds");
            }
            catalogSemanticFingerprintSha256 = sha256Token(
                    catalogSemanticFingerprintSha256, "catalogSemanticFingerprintSha256");
            catalogPayloadSha256 = sha256Token(catalogPayloadSha256, "catalogPayloadSha256");
            policyAuthorityToken = sha256Token(policyAuthorityToken, "policyAuthorityToken");
            validateStableId(catalogStableId, catalogSemanticRevision, catalogSemanticFingerprintSha256);
        }

        /**
         * Builds identity from a catalog row and the caller's actual SHA-256 policy authority digest;
         * a resource path or human-readable policy label is intentionally not accepted.
         */
        public static Identity from(SchematicCatalogEntry entry, String policyAuthorityToken) {
            return from(entry, policyAuthorityToken, false);
        }

        public static Identity from(
                SchematicCatalogEntry entry, String policyAuthorityToken, boolean freeBuilding) {
            Objects.requireNonNull(entry, "entry");
            return new Identity(
                    entry.revisionKey().stableId(),
                    entry.semanticRevision(),
                    entry.semanticFingerprintSha256(),
                    entry.payloadSha256(),
                    policyAuthorityToken,
                    freeBuilding);
        }

        public boolean matches(SchematicCatalogEntry entry, String policyToken) {
            return equals(from(entry, policyToken, false));
        }

        public boolean matches(
                SchematicCatalogEntry entry, String policyToken, boolean freeBuilding) {
            return equals(from(entry, policyToken, freeBuilding));
        }

        private static void validateStableId(String stableId, int revision, String fingerprint) {
            int at = stableId.lastIndexOf('@');
            int colon = stableId.lastIndexOf(':');
            if (at <= 0 || colon <= at + 1 || colon == stableId.length() - 1) {
                throw new IllegalArgumentException("catalog stable id is malformed");
            }
            try {
                if (Integer.parseInt(stableId.substring(at + 1, colon)) != revision
                        || !stableId.substring(colon + 1).equals(fingerprint)) {
                    throw new IllegalArgumentException("catalog stable id linkage mismatch");
                }
            } catch (NumberFormatException malformed) {
                throw new IllegalArgumentException("catalog stable id revision is malformed", malformed);
            }
        }
    }

    /** One dirt position and its frozen side-effect owner.  The first release admits only dirt. */
    public record ScaffoldEntry(BlockPos position, String owner) {
        public ScaffoldEntry {
            position = checkedPosition(position, "scaffold position");
            owner = token(owner, "scaffold owner");
        }

        public static ScaffoldEntry dirt(BlockPos position) {
            return new ScaffoldEntry(position, DIRT_OWNER);
        }
    }

    /**
     * Immutable decoded authority.  Its digest covers every field except the digest itself, and its
     * scaffold entries are checked against the reconstructed feasibility plan before construction.
     */
    public record Authority(
            SchematicBuildSiteSelector.Selection selection,
            Identity identity,
            SchematicBlueprint.Dimensions dimensions,
            String orientedFingerprint,
            boolean frozenScaffoldEmpty,
            List<ScaffoldEntry> scaffold,
            String digest) {
        public Authority {
            selection = Objects.requireNonNull(selection, "selection");
            identity = Objects.requireNonNull(identity, "identity");
            dimensions = checkedDimensions(dimensions);
            orientedFingerprint = sha256Token(orientedFingerprint, "oriented fingerprint");
            validateSelection(selection);
            scaffold = immutableScaffold(scaffold);
            validateScaffold(selection, frozenScaffoldEmpty, scaffold);
            validateEnvelope(selection, scaffold);
            if (selection.scaffoldPlan().resolverPreviewDigest() != null) {
                SchematicResolverPreviewReceipt.expectedDigest(identity, orientedFingerprint,
                        selection.scaffoldPlan());
            }
            String expected = digestFor(selection, identity, dimensions, orientedFingerprint,
                    frozenScaffoldEmpty, scaffold);
            if (digest == null) {
                digest = expected;
            } else {
                digest = sha256Token(digest, "authority digest");
                if (!expected.equals(digest)) {
                    throw new IllegalArgumentException("site authority digest mismatch");
                }
            }
        }

        /** Internal fixture seam; durable callers must use the catalog-bound overload below. */
        static Authority freeze(
                SchematicBuildSiteSelector.Selection selection,
                Identity identity,
                SchematicBlueprint.Dimensions dimensions,
                String orientedFingerprint) {
            Objects.requireNonNull(selection, "selection");
            List<ScaffoldEntry> scaffold = new ArrayList<>();
            for (BlockPos position : selection.scaffoldPlan().dirtPositions()) {
                scaffold.add(ScaffoldEntry.dirt(position));
            }
            return new Authority(selection, identity, dimensions, orientedFingerprint,
                    isFrozenEmpty(selection), scaffold, null);
        }

        /** Builds an authority bound to the exact reviewed catalog row and actual policy digest. */
        public static Authority freeze(
                SchematicBuildSiteSelector.Selection selection,
                SchematicCatalogEntry entry,
                String policyAuthorityToken,
                String orientedFingerprint) {
            return freeze(selection, entry, policyAuthorityToken, orientedFingerprint, false);
        }

        /** Catalog-bound freeze carrying the operation-start Free Building authority bit. */
        public static Authority freeze(
                SchematicBuildSiteSelector.Selection selection,
                SchematicCatalogEntry entry,
                String policyAuthorityToken,
                String orientedFingerprint,
                boolean freeBuilding) {
            Objects.requireNonNull(entry, "entry");
            SchematicBlueprint.CardinalRotation rotation = SchematicBlueprint.CardinalRotation.valueOf(
                    Objects.requireNonNull(selection, "selection").rotationToken());
            Authority authority = freeze(selection, Identity.from(entry, policyAuthorityToken, freeBuilding),
                    entry.dimensions().rotated(rotation), orientedFingerprint);
            validateAgainstCatalog(authority, entry, orientedFingerprint);
            return authority;
        }

        public boolean frozenEmpty() {
            return frozenScaffoldEmpty;
        }
    }

    /** One-call checkpoint preparation for the central task/factory. */
    static byte[] encode(
            SchematicBuildSiteSelector.Selection selection,
            Identity identity,
            SchematicBlueprint.Dimensions dimensions,
            String orientedFingerprint) {
        return encode(Authority.freeze(selection, identity, dimensions, orientedFingerprint));
    }

    /** One-call catalog/policy-bound encoding for a central checkpoint factory. */
    public static byte[] encode(
            SchematicBuildSiteSelector.Selection selection,
            SchematicCatalogEntry entry,
            String policyAuthorityToken,
            String orientedFingerprint) {
        return encode(Authority.freeze(selection, entry, policyAuthorityToken, orientedFingerprint));
    }

    /** Catalog-bound encoding carrying the operation-start Free Building authority bit. */
    public static byte[] encode(
            SchematicBuildSiteSelector.Selection selection,
            SchematicCatalogEntry entry,
            String policyAuthorityToken,
            String orientedFingerprint,
            boolean freeBuilding) {
        return encode(Authority.freeze(selection, entry, policyAuthorityToken,
                orientedFingerprint, freeBuilding));
    }

    /**
     * Attaches an opaque live resolver preview receipt to the immutable site plan.  The receipt is
     * never used to select another support candidate or another site.  The resolver owner must issue
     * it through its private policy-authority bridge; this seam accepts no caller identity, oriented
     * hash, interaction list, or policy token to re-prove.
     */
    static SchematicBuildSiteSelector.Selection withResolverInteractions(
            SchematicBuildSiteSelector.Selection selection,
            SchematicResolverPreviewReceipt receipt) {
        Objects.requireNonNull(selection, "selection");
        Objects.requireNonNull(receipt, "resolver preview receipt");
        SchematicScaffoldFeasibility.Plan plan = receipt.attachTo(selection.scaffoldPlan());
        return new SchematicBuildSiteSelector.Selection(
                selection.status(), selection.origin(), selection.rotationToken(), selection.collisionAnchor(),
                selection.candidatesInspected(), plan, selection.prestateClearPlan(),
                selection.diagnostics());
    }

    /** One-call variant for the central checkpoint owner when resolver recipes are supplied. */
    static byte[] encode(
            SchematicBuildSiteSelector.Selection selection,
            Identity identity,
            SchematicBlueprint.Dimensions dimensions,
            String orientedFingerprint,
            SchematicResolverPreviewReceipt receipt) {
        return encode(Authority.freeze(withResolverInteractions(selection, receipt), identity,
                dimensions, orientedFingerprint));
    }

    /** Encodes the already validated immutable authority in canonical field order. */
    public static byte[] encode(Authority authority) {
        Objects.requireNonNull(authority, "authority");
        try {
            byte[] core = coreBytes(authority.selection(), authority.identity(), authority.dimensions(),
                    authority.orientedFingerprint(), authority.frozenScaffoldEmpty(), authority.scaffold());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(core.length + 80);
            bytes.write(core);
            DataOutputStream output = new DataOutputStream(bytes);
            writeString(output, authority.digest());
            output.flush();
            byte[] encoded = bytes.toByteArray();
            if (encoded.length > MAX_BYTES) throw new IllegalArgumentException("site authority is too large");
            return encoded;
        } catch (IOException impossible) {
            throw new IllegalStateException("could not encode site authority", impossible);
        }
    }

    /** Package-private fixture seam for proving strict migration from the pre-v6 wire shape. */
    static byte[] encodeLegacyForSelfTest(Authority authority) {
        Objects.requireNonNull(authority, "authority");
        try {
            byte[] core = coreBytes(authority.selection(), authority.identity(), authority.dimensions(),
                    authority.orientedFingerprint(), authority.frozenScaffoldEmpty(), authority.scaffold(),
                    LEGACY_FORMAT_VERSION);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(core.length + 80);
            bytes.write(core);
            DataOutputStream output = new DataOutputStream(bytes);
            writeString(output, digestHex(core));
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("could not encode legacy site authority fixture", impossible);
        }
    }

    /**
     * Decodes and validates a frozen authority.  Every malformed, unknown, duplicate, out-of-bounds,
     * or digest-inconsistent input fails closed before a Selection is returned.
     */
    public static Authority decode(byte[] encoded) {
        if (encoded == null || encoded.length == 0 || encoded.length > MAX_BYTES) {
            throw new IllegalArgumentException("site authority bytes are out of bounds");
        }
        try {
            ByteArrayInputStream bytes = new ByteArrayInputStream(encoded);
            DataInputStream input = new DataInputStream(bytes);
            int magic = input.readInt();
            int version = input.readInt();
            if (magic != MAGIC || version != FORMAT_VERSION && version != LEGACY_FORMAT_VERSION) {
                throw new IllegalArgumentException("unknown site authority format");
            }
            boolean frozenEmpty = readBoolean(input, "frozen-empty flag");
            SchematicBuildSiteSelector.Status status = readEnum(
                    input, SchematicBuildSiteSelector.Status.values(), "selection status");
            BlockPos origin = readOptionalPosition(input, "origin");
            String rotation = readString(input, "rotation token");
            BlockPos collisionAnchor = readOptionalPosition(input, "collision anchor");
            int candidatesInspected = readBoundedInt(input, SchematicBuildSiteSelector.MAX_CANDIDATES,
                    "candidate count");
            SchematicBuildSiteSelector.SelectionDiagnostics diagnostics =
                    version >= FORMAT_VERSION ? readDiagnostics(input)
                            : SchematicBuildSiteSelector.SelectionDiagnostics.empty();
            Identity identity = new Identity(
                    readString(input, "catalog stable id"),
                    readPositiveInt(input, "catalog semantic revision"),
                    readString(input, "catalog semantic fingerprint"),
                    readString(input, "catalog payload hash"),
                    readString(input, "policy authority token"),
                    readBoolean(input, "free-building authority flag"));
            SchematicBlueprint.Dimensions dimensions = checkedDimensions(new SchematicBlueprint.Dimensions(
                    readBoundedInt(input, MAX_AXIS, "width"),
                    readBoundedInt(input, MAX_AXIS, "height"),
                    readBoundedInt(input, MAX_AXIS, "depth")));
            String orientedFingerprint = readString(input, "oriented fingerprint");
            sha256Token(orientedFingerprint, "oriented fingerprint");
            SchematicScaffoldFeasibility.Status scaffoldStatus = readEnum(
                    input, SchematicScaffoldFeasibility.Status.values(), "scaffold status");
            String plannerProof = readBoolean(input, "planner-proof flag")
                    ? readString(input, "planner proof") : null;
            String resolverPreviewDigest = readBoolean(input, "resolver-preview flag")
                    ? readString(input, "resolver preview digest") : null;
            if (plannerProof != null) sha256Token(plannerProof, "planner proof");
            if (resolverPreviewDigest != null) {
                sha256Token(resolverPreviewDigest, "resolver preview digest");
            }
            List<BlockPos> finalCells = readCanonicalPositions(input,
                    readBoundedInt(input, SchematicScaffoldFeasibility.MAX_EXCLUDED_CELLS,
                            "final-cell count"), "final cells");
            List<BlockPos> requiredAirCells = readCanonicalPositions(input,
                    readBoundedInt(input, SchematicScaffoldFeasibility.MAX_EXCLUDED_CELLS,
                            "required-air count"), "required-air cells");
            List<BlockPos> clearanceCells = readCanonicalPositions(input,
                    readBoundedInt(input, SchematicScaffoldFeasibility.MAX_EXCLUDED_CELLS,
                            "clearance count"), "clearance cells");
            SchematicPrestateClearPlan prestateClearPlan = readClearPlan(input, version);
            int actionCount = readBoundedInt(input, MAX_ACTIONS, "action count");
            List<SchematicScaffoldFeasibility.ActionPlan> actions = new ArrayList<>(actionCount);
            BlockPos priorActionTarget = null;
            for (int index = 0; index < actionCount; index++) {
                SchematicScaffoldFeasibility.ActionPlan action = readAction(input, version);
                if (priorActionTarget != null
                        && POSITION_ORDER.compare(priorActionTarget, action.target()) >= 0) {
                    throw new IllegalArgumentException("action plans are not canonical");
                }
                priorActionTarget = action.target();
                actions.add(action);
            }
            int scaffoldCount = readBoundedInt(input, MAX_SCAFFOLD_ENTRIES, "scaffold count");
            List<BlockPos> scaffoldPositions = new ArrayList<>(scaffoldCount);
            List<ScaffoldEntry> scaffold = new ArrayList<>(scaffoldCount);
            for (int index = 0; index < scaffoldCount; index++) {
                BlockPos position = readPosition(input, "scaffold position");
                String owner = readString(input, "scaffold owner");
                scaffoldPositions.add(position);
                scaffold.add(new ScaffoldEntry(position, owner));
            }
            String digest = readString(input, "authority digest");
            if (bytes.available() != 0) throw new IllegalArgumentException("trailing site authority bytes");
            SchematicScaffoldFeasibility.Plan plan = new SchematicScaffoldFeasibility.Plan(
                    scaffoldStatus, scaffoldPositions, actions);
            if (version == LEGACY_FORMAT_VERSION) {
                plan = SchematicScaffoldFeasibility.Plan.legacyFields(
                        plan.status(), plan.dirtPositions(), plan.actionPlans(), finalCells,
                        requiredAirCells, clearanceCells, plannerProof, resolverPreviewDigest);
                byte[] legacyCore = coreBytes(
                        new SchematicBuildSiteSelector.Selection(
                                status, origin, rotation, collisionAnchor, candidatesInspected,
                                plan, prestateClearPlan, diagnostics),
                        identity, dimensions, orientedFingerprint, frozenEmpty, scaffold,
                        LEGACY_FORMAT_VERSION);
                if (!digestHex(legacyCore).equals(digest)) {
                    throw new IllegalArgumentException("legacy site authority digest mismatch");
                }
                plan = SchematicScaffoldFeasibility.Plan.rehydrateLegacy(
                        plan.status(), plan.dirtPositions(), plan.actionPlans(), finalCells,
                        requiredAirCells, clearanceCells, plannerProof);
                if (resolverPreviewDigest != null) {
                    String rebound = SchematicResolverPreviewReceipt.rebindDigest(
                            identity, orientedFingerprint, plan);
                    plan = SchematicScaffoldFeasibility.Plan.rehydrate(
                            plan.status(), plan.dirtPositions(), plan.actionPlans(), finalCells,
                            requiredAirCells, clearanceCells, plan.plannerProofToken(), rebound);
                }
            } else {
                plan = SchematicScaffoldFeasibility.Plan.rehydrate(
                        plan.status(), plan.dirtPositions(), plan.actionPlans(), finalCells,
                        requiredAirCells, clearanceCells, plannerProof, resolverPreviewDigest);
            }
            SchematicBuildSiteSelector.Selection selection = new SchematicBuildSiteSelector.Selection(
                    status, origin, rotation, collisionAnchor, candidatesInspected, plan,
                    prestateClearPlan, diagnostics);
            if (version == LEGACY_FORMAT_VERSION) {
                // The old digest authenticated the pre-support-path wire shape.  It was checked
                // above before migration; durable callers receive the canonical v6 digest for the
                // rehydrated selection, never the obsolete v5 value.
                digest = digestFor(selection, identity, dimensions, orientedFingerprint,
                        frozenEmpty, scaffold);
            }
            return new Authority(selection, identity, dimensions, orientedFingerprint,
                    frozenEmpty, scaffold, digest);
        } catch (EOFException malformed) {
            throw new IllegalArgumentException("truncated site authority", malformed);
        } catch (IOException | RuntimeException malformed) {
            if (malformed instanceof IllegalArgumentException illegal) throw illegal;
            throw new IllegalArgumentException("malformed site authority", malformed);
        }
    }

    /** Returns the exact digest stored in an authority without exposing mutable encoding state. */
    public static String digest(Authority authority) {
        return Objects.requireNonNull(authority, "authority").digest();
    }

    private static SchematicScaffoldFeasibility.ActionPlan readAction(
            DataInputStream input, int formatVersion)
            throws IOException {
        BlockPos target = readPosition(input, "action target");
        BlockState desired = readState(input);
        String payloadSemanticSha256 = readBoolean(input, "payload-digest-present flag")
                ? readString(input, "payload semantic digest") : null;
        boolean requiresPlacement = readBoolean(input, "placement-required flag");
        VanillaPlacementRecipeResolver.SupportHint support = null;
        if (readBoolean(input, "support-present flag")) {
            support = new VanillaPlacementRecipeResolver.SupportHint(
                    readPosition(input, "support click"), readDirection(input, "support face"));
        }
        VanillaPlacementRecipeResolver.InteractionPlan interaction = null;
        if (readBoolean(input, "interaction-present flag")) {
            BlockPos interactionTarget = readPosition(input, "interaction target");
            BlockPos clicked = readPosition(input, "interaction click");
            Direction face = readDirection(input, "interaction face");
            Vec3 hit = new Vec3(input.readDouble(), input.readDouble(), input.readDouble());
            float yaw = input.readFloat();
            float pitch = input.readFloat();
            boolean secondary = readBoolean(input, "secondary-use flag");
            int interactionFootprintCount = readBoundedInt(input, 4, "interaction footprint count");
            List<BlockPos> interactionFootprint = readPositions(input, interactionFootprintCount,
                    "interaction footprint");
            interaction = new VanillaPlacementRecipeResolver.InteractionPlan(
                    interactionTarget, clicked, face, hit, yaw, pitch, secondary, interactionFootprint);
            if (readBoolean(input, "typed-interaction-present flag")) {
                interaction = interaction.withHostHandoff(readHostInteraction(input, interaction));
            }
        }
        int footprintCount = readBoundedInt(input, 4, "action footprint count");
        List<BlockPos> footprint = readPositions(input, footprintCount, "action footprint");
        List<SchematicScaffoldFeasibility.SupportPathStep> supportPath = List.of();
        if (formatVersion >= FORMAT_VERSION) {
            int supportPathCount = readBoundedInt(input,
                    SchematicScaffoldFeasibility.MAX_VERTICAL_DEPTH + 1,
                    "support path count");
            ArrayList<SchematicScaffoldFeasibility.SupportPathStep> path =
                    new ArrayList<>(supportPathCount);
            for (int index = 0; index < supportPathCount; index++) {
                path.add(new SchematicScaffoldFeasibility.SupportPathStep(
                        readPosition(input, "support path position"),
                        readState(input),
                        optionalSha256Token(readString(input, "support path block-entity hash"),
                                "support path block-entity hash"),
                        readPosition(input, "support path dependent action"),
                        readEnum(input, SchematicScaffoldFeasibility.SupportLifetime.values(),
                                "support path lifetime")));
            }
            supportPath = List.copyOf(path);
        }
        return new SchematicScaffoldFeasibility.ActionPlan(
                target, desired, support, interaction, footprint, requiresPlacement,
                payloadSemanticSha256, supportPath);
    }

    private static SchematicPrestateClearPlan readClearPlan(
            DataInputStream input, int formatVersion)
            throws IOException {
        int count = readBoundedInt(input, SchematicPrestateClearPlan.MAX_ENTRIES,
                "prestate clear count");
        ArrayList<SchematicPrestateClearPlan.Entry> entries = new ArrayList<>(count);
        Set<BlockPos> seen = new HashSet<>();
        BlockPos prior = null;
        for (int index = 0; index < count; index++) {
            BlockPos position = readPosition(input, "prestate clear position");
            if (!seen.add(position)) {
                throw new IllegalArgumentException("duplicate prestate clear position");
            }
            if (prior != null && POSITION_ORDER.compare(prior, position) >= 0) {
                throw new IllegalArgumentException("prestate clear positions are not canonical");
            }
            BlockState expectedState = readState(input);
            String blockEntityContentSha256 = readString(input, "block-entity content hash");
            optionalSha256Token(blockEntityContentSha256, "block-entity content hash");
            FarmBreakToolRequirement toolRequirement = readToolRequirement(input);
            if (!expectedState.equals(toolRequirement.expectedState())) {
                throw new IllegalArgumentException("prestate clear tool/state mismatch");
            }
            SchematicPrestateClearPlan.Reason reason = readEnum(
                    input, SchematicPrestateClearPlan.Reason.values(), "prestate clear reason");
            BlockState expectedAfterState = formatVersion >= FORMAT_VERSION
                    ? readState(input) : net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
            entries.add(new SchematicPrestateClearPlan.Entry(
                    position, expectedState, blockEntityContentSha256, toolRequirement, reason,
                    expectedAfterState));
            prior = position;
        }
        if (formatVersion < FORMAT_VERSION) return new SchematicPrestateClearPlan(entries);
        int closureCount = readBoundedInt(input, SchematicPrestateClearPlan.MAX_CLOSURES,
                "removal closure count");
        ArrayList<SchematicPrestateClearPlan.RemovalClosure> closures =
                new ArrayList<>(closureCount);
        String priorClosureId = null;
        for (int index = 0; index < closureCount; index++) {
            SchematicPrestateClearPlan.ClosureFamily family = readEnum(
                    input, SchematicPrestateClearPlan.ClosureFamily.values(), "removal closure family");
            String closureId = readString(input, "removal closure ID");
            String closureDigest = readString(input, "removal closure digest");
            if (!closureId.startsWith("closure:") || closureId.length() != "closure:".length() + 64) {
                throw new IllegalArgumentException("removal closure ID is malformed");
            }
            sha256Token(closureId.substring("closure:".length()),
                    "removal closure ID digest");
            sha256Token(closureDigest, "removal closure digest");
            if (priorClosureId != null && priorClosureId.compareTo(closureId) >= 0) {
                throw new IllegalArgumentException("removal closures are not canonical");
            }
            int memberCount = readBoundedInt(input, SchematicPrestateClearPlan.MAX_CLOSURE_MEMBERS,
                    "closure member count");
            ArrayList<SchematicPrestateClearPlan.RemovalMember> members =
                    new ArrayList<>(memberCount);
            for (int memberIndex = 0; memberIndex < memberCount; memberIndex++) {
                String memberId = readString(input, "removal member ID");
                BlockPos position = readPosition(input, "removal member position");
                List<String> prerequisiteIds = readStringList(input,
                        SchematicPrestateClearPlan.MAX_CLOSURE_EDGES, "member prerequisite IDs");
                SchematicPrestateClearPlan.Entry entry = entries.stream()
                        .filter(candidate -> candidate.position().equals(position))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException(
                        "removal member omits clear entry"));
                if (!memberId.equals(SchematicPrestateClearPlan.RemovalClosure.memberId(
                        family, position))) {
                    throw new IllegalArgumentException("removal member ID is not canonical");
                }
                members.add(new SchematicPrestateClearPlan.RemovalMember(
                        memberId, entry, prerequisiteIds));
            }
            int edgeCount = readBoundedInt(input, SchematicPrestateClearPlan.MAX_CLOSURE_EDGES,
                    "closure edge count");
            ArrayList<SchematicPrestateClearPlan.RemovalDependency> dependencies =
                    new ArrayList<>(edgeCount);
            for (int edgeIndex = 0; edgeIndex < edgeCount; edgeIndex++) {
                dependencies.add(new SchematicPrestateClearPlan.RemovalDependency(
                        readString(input, "dependent member ID"),
                        readString(input, "prerequisite member ID")));
            }
            int footprintCount = readBoundedInt(input,
                    SchematicPrestateClearPlan.MAX_CLOSURE_FOOTPRINT, "closure footprint count");
            List<BlockPos> footprint = readCanonicalPositions(input, footprintCount,
                    "removal closure footprint");
            SchematicPrestateClearPlan.RemovalClosure closure =
                    SchematicPrestateClearPlan.RemovalClosure.fromMembers(
                        family, members, dependencies);
            if (!members.equals(closure.orderedMembers())
                    || !dependencies.equals(closure.dependencies())) {
                throw new IllegalArgumentException("removal closure order is not canonical");
            }
            if (!closure.closureId().equals(closureId)
                    || !closure.digest().equals(closureDigest)
                    || !closure.footprint().equals(footprint)) {
                throw new IllegalArgumentException("removal closure digest or footprint mismatch");
            }
            closures.add(closure);
            priorClosureId = closureId;
        }
        String closureDigest = sha256Token(readString(input, "removal closure plan digest"),
                "removal closure plan digest");
        SchematicPrestateClearPlan plan = new SchematicPrestateClearPlan(entries, closures);
        if (!plan.closureDigest().equals(closureDigest)) {
            throw new IllegalArgumentException("removal closure plan digest mismatch");
        }
        return plan;
    }

    private static FarmBreakToolRequirement readToolRequirement(DataInputStream input)
            throws IOException {
        FarmBreakToolRequirement.Kind kind = readEnum(
                input, FarmBreakToolRequirement.Kind.values(), "prestate clear tool kind");
        FarmBreakToolRequirement.Family family = null;
        FarmBreakToolRequirement.StandardTier minimumTier = null;
        if (kind == FarmBreakToolRequirement.Kind.STANDARD) {
            family = readEnum(input, FarmBreakToolRequirement.Family.values(),
                    "prestate clear tool family");
            minimumTier = readEnum(input, FarmBreakToolRequirement.StandardTier.values(),
                    "prestate clear tool tier");
        }
        BlockState expectedState = readState(input);
        return new FarmBreakToolRequirement(kind, family, minimumTier, expectedState);
    }

    private static void writeHostInteraction(
            DataOutputStream output,
            VanillaPlacementRecipeResolver.HostInteractionPlan host) throws IOException {
        writeString(output, host.reconciliationVerifier());
        if (host.isPotted()) {
            output.writeByte(1);
            VanillaPlacementRecipeResolver.PottedInsertPlan value = host.potted();
            writeState(output, value.expectedHost());
            writeState(output, value.expectedFinal());
            writeItem(output, value.inputItem());
            output.writeInt(value.inputUnits());
            output.writeBoolean(value.requiresFlowerPotUse());
            return;
        }
        if (host.isCauldron()) {
            output.writeByte(2);
            VanillaPlacementRecipeResolver.CauldronInteractionPlan value = host.cauldron();
            writeState(output, value.action().observedState());
            writeState(output, value.action().resultingState());
            writeTransfer(output, value.action().transfer());
            writeItem(output, value.inputItem());
            output.writeBoolean(value.requiresCauldronUse());
            return;
        }
        if (host.isFluid()) {
            output.writeByte(3);
            VanillaPlacementRecipeResolver.FluidSourcePlan value = host.fluid();
            writeState(output, value.expectedObserved());
            writeState(output, value.expectedFinal());
            writeItem(output, value.inputItem());
            writeTransfer(output, value.transfer());
            writePositions(output, value.mutationFootprint());
            output.writeBoolean(value.requiresBucketEmptyContents());
            return;
        }
        if (host.isCrop()) {
            output.writeByte(4);
            VanillaPlacementRecipeResolver.CropOperatorMutationPlan value = host.crop();
            writeState(output, value.expectedObserved());
            writeState(output, value.desiredState());
            writePositions(output, value.mutationFootprint());
            output.writeBoolean(value.freeBuilding());
            output.writeLong(value.operationId().getMostSignificantBits());
            output.writeLong(value.operationId().getLeastSignificantBits());
            writeString(output, value.siteAuthorityDigest());
            writeString(output, value.policyAuthorityToken());
            writeResourceKey(output, value.pristineItemKey());
            writeString(output, value.authorityContract().contractId());
            writeString(output, value.authorization());
            output.writeInt(value.debitUnits());
            return;
        }
        if (host.isCompound()) {
            output.writeByte(5);
            VanillaPlacementRecipeResolver.CompoundCauldronPlan value = host.compound();
            writeString(output, value.recipeId());
            writeString(output, value.contractId());
            writeState(output, value.desiredState());
            output.writeInt(value.nextStepIndex());
            output.writeInt(value.totalInputUnits());
            output.writeInt(value.steps().size());
            for (VanillaPlacementRecipeResolver.CompoundCauldronStep step : value.steps()) {
                output.writeInt(step.order());
                writeState(output, step.observedState());
                writeState(output, step.resultingState());
                writeItem(output, step.inputItem());
                writeString(output, step.inputVariant());
                writeItem(output, step.outputItem());
                output.writeInt(step.outputCount());
                writeString(output, step.outputVariant());
                writeString(output, step.kind().name());
            }
            return;
        }
        throw new IllegalArgumentException("host interaction has no typed variant");
    }

    private static VanillaPlacementRecipeResolver.HostInteractionPlan readHostInteraction(
            DataInputStream input,
            VanillaPlacementRecipeResolver.InteractionPlan geometry) throws IOException {
        String verifier = readString(input, "host reconciliation verifier");
        int kind = input.readUnsignedByte();
        return switch (kind) {
            case 1 -> new VanillaPlacementRecipeResolver.HostInteractionPlan(
                    geometry,
                    new VanillaPlacementRecipeResolver.PottedInsertPlan(
                            geometry.target(), readState(input), readState(input), readItem(input),
                            readBoundedInt(input, 1, "potted input units"),
                            readBoolean(input, "potted use flag")),
                    null, null, verifier);
            case 2 -> new VanillaPlacementRecipeResolver.HostInteractionPlan(
                    geometry, null,
                    new VanillaPlacementRecipeResolver.CauldronInteractionPlan(
                            geometry.target(), new VanillaPlacementRecipeResolver.CauldronActionPlan(
                                    readState(input), readState(input), readTransfer(input)), readItem(input),
                            readBoolean(input, "cauldron use flag")),
                    null, verifier);
            case 3 -> new VanillaPlacementRecipeResolver.HostInteractionPlan(
                    geometry, null, null,
                    new VanillaPlacementRecipeResolver.FluidSourcePlan(
                            geometry.target(), readState(input), readState(input), readItem(input),
                            readTransfer(input), readPositions(input,
                                    readBoundedInt(input, SchematicScaffoldFeasibility.MAX_ACTIONS + 1,
                                            "fluid mutation footprint count"), "fluid mutation footprint"),
                            readBoolean(input, "fluid empty-contents flag")), verifier);
            case 4 -> readCropHostInteraction(input, geometry, verifier);
            case 5 -> readCompoundHostInteraction(input, geometry, verifier);
            default -> throw new IllegalArgumentException("unknown typed interaction variant");
        };
    }

    private static VanillaPlacementRecipeResolver.HostInteractionPlan readCropHostInteraction(
            DataInputStream input,
            VanillaPlacementRecipeResolver.InteractionPlan geometry,
            String verifier) throws IOException {
        BlockState expectedObserved = readState(input);
        BlockState desired = readState(input);
        List<BlockPos> footprint = readPositions(input,
                readBoundedInt(input, SchematicScaffoldFeasibility.MAX_ACTIONS + 1,
                        "crop mutation footprint count"), "crop mutation footprint");
        boolean freeBuilding = readBoolean(input, "crop Free Building authority flag");
        UUID operationId = new UUID(input.readLong(), input.readLong());
        String siteDigest = readString(input, "crop site digest");
        String policyDigest = readString(input, "crop policy digest");
        ResourceKey pristineKey = readResourceKey(input);
        String contractId = readString(input, "crop contract id");
        String authorization = readString(input, "crop authorization");
        int debitUnits = input.readInt();
        VanillaPlacementRecipeResolver.CropOperatorMutationPlan crop =
                VanillaPlacementRecipeResolver.rehydrateCropOperatorMutationPlan(
                        geometry.target(), desired, expectedObserved, footprint, operationId,
                        siteDigest, policyDigest, pristineKey, contractId, authorization, debitUnits,
                        freeBuilding)
                        .orElseThrow(() -> new IllegalArgumentException("invalid crop handoff"));
        return new VanillaPlacementRecipeResolver.HostInteractionPlan(
                geometry, null, null, null, crop, null, verifier);
    }

    private static VanillaPlacementRecipeResolver.HostInteractionPlan readCompoundHostInteraction(
            DataInputStream input,
            VanillaPlacementRecipeResolver.InteractionPlan geometry,
            String verifier) throws IOException {
        String recipeId = readString(input, "compound recipe id");
        String contractId = readString(input, "compound contract id");
        BlockState desired = readState(input);
        int nextStepIndex = input.readInt();
        int totalInputUnits = input.readInt();
        int stepCount = readBoundedInt(input, SchematicScaffoldFeasibility.MAX_ACTIONS,
                "compound step count");
        ArrayList<VanillaPlacementRecipeResolver.CompoundCauldronStep> steps = new ArrayList<>(stepCount);
        for (int index = 0; index < stepCount; index++) {
            int order = input.readInt();
            steps.add(new VanillaPlacementRecipeResolver.CompoundCauldronStep(
                    order, readState(input), readState(input), readItem(input),
                    readString(input, "compound input variant"), readItem(input),
                    readBoundedInt(input, 1, "compound output count"),
                    readString(input, "compound output variant"),
                    VanillaPlacementRecipeResolver.CompoundStepKind.valueOf(
                            readString(input, "compound step kind"))));
        }
        VanillaPlacementRecipeResolver.CompoundCauldronPlan compound =
                new VanillaPlacementRecipeResolver.CompoundCauldronPlan(
                        geometry.target(), desired, recipeId, contractId, steps,
                        nextStepIndex, totalInputUnits);
        return new VanillaPlacementRecipeResolver.HostInteractionPlan(
                geometry, null, null, null, null, compound, verifier);
    }

    private static void writeTransfer(
            DataOutputStream output, VanillaPlacementRecipeResolver.ActionTransfer transfer)
            throws IOException {
        writeString(output, transfer.inputItemId());
        output.writeInt(transfer.inputCount());
        writeString(output, transfer.outputItemId());
        output.writeInt(transfer.outputCount());
        writeString(output, transfer.inputVariant());
        writeString(output, transfer.outputVariant());
    }

    private static VanillaPlacementRecipeResolver.ActionTransfer readTransfer(DataInputStream input)
            throws IOException {
        return new VanillaPlacementRecipeResolver.ActionTransfer(
                readString(input, "transfer input item"),
                readBoundedInt(input, 1, "transfer input count"),
                readString(input, "transfer output item"),
                readBoundedInt(input, 1, "transfer output count"),
                readString(input, "transfer input variant"),
                readString(input, "transfer output variant"));
    }

    private static void writeItem(DataOutputStream output, Item item) throws IOException {
        ResourceLocation id = item == null ? null : BuiltInRegistries.ITEM.getKey(item);
        if (id == null) throw new IllegalArgumentException("unregistered typed item");
        writeString(output, id.toString());
    }

    private static Item readItem(DataInputStream input) throws IOException {
        ResourceLocation id = ResourceLocation.tryParse(readString(input, "typed item"));
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
            throw new IllegalArgumentException("unknown typed item");
        }
        return BuiltInRegistries.ITEM.get(id);
    }

    private static void writeResourceKey(DataOutputStream output, ResourceKey key) throws IOException {
        writeString(output, key.registryId());
        writeString(output, key.resourceId());
        output.writeInt(key.componentFingerprint().entries().size());
        for (com.player2.playerengine.agentic.resume.ComponentFingerprint.Entry entry
                : key.componentFingerprint().entries()) {
            writeString(output, entry.componentId());
            writeString(output, entry.valueDigest());
        }
    }

    private static ResourceKey readResourceKey(DataInputStream input) throws IOException {
        String registryId = readString(input, "resource-key registry");
        String resourceId = readString(input, "resource-key id");
        int count = readBoundedInt(input, 64, "resource-key component count");
        ArrayList<com.player2.playerengine.agentic.resume.ComponentFingerprint.Entry> entries =
                new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            entries.add(new com.player2.playerengine.agentic.resume.ComponentFingerprint.Entry(
                    readString(input, "component id"), readString(input, "component digest")));
        }
        return new ResourceKey(registryId, resourceId,
                new com.player2.playerengine.agentic.resume.ComponentFingerprint(entries));
    }

    private static List<BlockPos> readPositions(
            DataInputStream input, int count, String field) throws IOException {
        ArrayList<BlockPos> positions = new ArrayList<>(count);
        Set<BlockPos> seen = new HashSet<>();
        for (int index = 0; index < count; index++) {
            BlockPos position = readPosition(input, field + " position");
            if (!seen.add(position)) throw new IllegalArgumentException("duplicate " + field + " position");
            positions.add(position);
        }
        return List.copyOf(positions);
    }

    private static List<BlockPos> readCanonicalPositions(
            DataInputStream input, int count, String field) throws IOException {
        List<BlockPos> positions = readPositions(input, count, field);
        BlockPos prior = null;
        for (BlockPos position : positions) {
            if (prior != null && POSITION_ORDER.compare(prior, position) >= 0) {
                throw new IllegalArgumentException(field + " are not canonical");
            }
            prior = position;
        }
        return positions;
    }

    private static List<String> readStringList(
            DataInputStream input, int maximum, String field) throws IOException {
        int count = readBoundedInt(input, maximum, field + " count");
        ArrayList<String> values = new ArrayList<>(count);
        String prior = null;
        for (int index = 0; index < count; index++) {
            String value = token(readString(input, field + " value"), field + " value");
            if (prior != null && prior.compareTo(value) >= 0) {
                throw new IllegalArgumentException(field + " are not canonical");
            }
            values.add(value);
            prior = value;
        }
        return List.copyOf(values);
    }

    private static void writeDiagnostics(
            DataOutputStream output,
            SchematicBuildSiteSelector.SelectionDiagnostics diagnostics) throws IOException {
        Objects.requireNonNull(diagnostics, "selector diagnostics");
        output.writeBoolean(diagnostics.dominantCategory() != null);
        if (diagnostics.dominantCategory() != null) {
            writeString(output, diagnostics.dominantCategory().name());
        }
        writeIntBounded(output, diagnostics.histogram().size(),
                SchematicBuildSiteSelector.RejectionReason.values().length,
                "selector histogram size");
        for (SchematicBuildSiteSelector.RejectionReason reason
                : SchematicBuildSiteSelector.RejectionReason.values()) {
            Integer count = diagnostics.histogram().get(reason);
            if (count == null) continue;
            writeString(output, reason.name());
            writeIntBounded(output, count, SchematicBuildSiteSelector.MAX_CANDIDATES,
                    "selector histogram count");
            String representative = diagnostics.representatives().get(reason);
            output.writeBoolean(representative != null && !representative.isBlank());
            if (representative != null && !representative.isBlank()) {
                writeString(output, boundedToken(representative,
                        SchematicBuildSiteSelector.MAX_DIAGNOSTIC_DETAIL_CHARS));
            }
        }
        writeString(output, diagnostics.allowedNextAction().name());
    }

    private static SchematicBuildSiteSelector.SelectionDiagnostics readDiagnostics(
            DataInputStream input) throws IOException {
        SchematicBuildSiteSelector.RejectionReason dominant = readBoolean(
                input, "dominant selector category present")
                ? readEnum(input, SchematicBuildSiteSelector.RejectionReason.values(),
                        "dominant selector category") : null;
        int count = readBoundedInt(input,
                SchematicBuildSiteSelector.RejectionReason.values().length,
                "selector histogram size");
        Map<SchematicBuildSiteSelector.RejectionReason, Integer> histogram =
                new java.util.EnumMap<>(SchematicBuildSiteSelector.RejectionReason.class);
        Map<SchematicBuildSiteSelector.RejectionReason, String> representatives =
                new java.util.EnumMap<>(SchematicBuildSiteSelector.RejectionReason.class);
        int priorOrdinal = -1;
        for (int index = 0; index < count; index++) {
            SchematicBuildSiteSelector.RejectionReason reason = readEnum(
                    input, SchematicBuildSiteSelector.RejectionReason.values(),
                    "selector histogram category");
            if (reason.ordinal() <= priorOrdinal) {
                throw new IllegalArgumentException("selector histogram is not canonical");
            }
            priorOrdinal = reason.ordinal();
            if (histogram.put(reason, readBoundedInt(input,
                    SchematicBuildSiteSelector.MAX_CANDIDATES,
                    "selector histogram count")) != null) {
                throw new IllegalArgumentException("duplicate selector histogram category");
            }
            if (readBoolean(input, "selector representative present")) {
                String representative = readString(input, "selector representative");
                if (representative.isBlank()
                        || !representative.equals(boundedToken(representative,
                        SchematicBuildSiteSelector.MAX_DIAGNOSTIC_DETAIL_CHARS))) {
                    throw new IllegalArgumentException("selector representative is not canonical");
                }
                representatives.put(reason, representative);
            }
        }
        SchematicBuildSiteSelector.NextAction next = readEnum(
                input, SchematicBuildSiteSelector.NextAction.values(),
                "selector allowed next action");
        return new SchematicBuildSiteSelector.SelectionDiagnostics(
                dominant, histogram, representatives, next);
    }

    private static String boundedToken(String value, int maximum) {
        String safe = value == null ? "" : value.replace('\n', ' ').replace('\r', ' ');
        return safe.length() <= maximum ? safe : safe.substring(0, maximum);
    }

    private static byte[] coreBytes(
            SchematicBuildSiteSelector.Selection selection,
            Identity identity,
            SchematicBlueprint.Dimensions dimensions,
            String authorityOrientedFingerprint,
            boolean frozenEmpty,
            List<ScaffoldEntry> scaffold) {
        return coreBytes(selection, identity, dimensions, authorityOrientedFingerprint,
                frozenEmpty, scaffold, FORMAT_VERSION);
    }

    private static byte[] coreBytes(
            SchematicBuildSiteSelector.Selection selection,
            Identity identity,
            SchematicBlueprint.Dimensions dimensions,
            String authorityOrientedFingerprint,
            boolean frozenEmpty,
            List<ScaffoldEntry> scaffold,
            int formatVersion) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(bytes);
            output.writeInt(MAGIC);
            output.writeInt(formatVersion);
            output.writeBoolean(frozenEmpty);
            writeString(output, selection.status().name());
            writeOptionalPosition(output, selection.origin());
            writeString(output, selection.rotationToken());
            writeOptionalPosition(output, selection.collisionAnchor());
            output.writeInt(selection.candidatesInspected());
            if (formatVersion >= FORMAT_VERSION) {
                writeDiagnostics(output, selection.diagnostics());
            }
            writeString(output, identity.catalogStableId());
            output.writeInt(identity.catalogSemanticRevision());
            writeString(output, identity.catalogSemanticFingerprintSha256());
            writeString(output, identity.catalogPayloadSha256());
            writeString(output, identity.policyAuthorityToken());
            output.writeBoolean(identity.freeBuilding());
            output.writeInt(dimensions.width());
            output.writeInt(dimensions.height());
            output.writeInt(dimensions.depth());
            writeString(output, sha256Token(authorityOrientedFingerprint, "oriented fingerprint"));
            writeString(output, selection.scaffoldPlan().status().name());
            String plannerProof = selection.scaffoldPlan().plannerProofToken();
            output.writeBoolean(plannerProof != null);
            if (plannerProof != null) writeString(output, plannerProof);
            String resolverPreviewDigest = selection.scaffoldPlan().resolverPreviewDigest();
            output.writeBoolean(resolverPreviewDigest != null);
            if (resolverPreviewDigest != null) writeString(output, resolverPreviewDigest);
            writePositions(output, selection.scaffoldPlan().finalCells());
            writePositions(output, selection.scaffoldPlan().requiredAirCells());
            writePositions(output, selection.scaffoldPlan().clearanceCells());
            writeClearPlan(output, selection.prestateClearPlan(), formatVersion);
            List<SchematicScaffoldFeasibility.ActionPlan> actions = selection.scaffoldPlan().actionPlans();
            output.writeInt(actions.size());
            for (SchematicScaffoldFeasibility.ActionPlan action : actions) {
                writeAction(output, action, formatVersion);
            }
            output.writeInt(scaffold.size());
            for (ScaffoldEntry entry : scaffold) {
                writePosition(output, entry.position());
                writeString(output, entry.owner());
            }
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("could not encode site authority core", impossible);
        }
    }

    private static void writeAction(
            DataOutputStream output,
            SchematicScaffoldFeasibility.ActionPlan action,
            int formatVersion) throws IOException {
        writePosition(output, action.target());
        writeState(output, action.desired());
        output.writeBoolean(action.payloadSemanticSha256() != null);
        if (action.payloadSemanticSha256() != null) {
            writeString(output, action.payloadSemanticSha256());
        }
        output.writeBoolean(action.requiresPlacement());
        output.writeBoolean(action.supportHint() != null);
        if (action.supportHint() != null) {
            writePosition(output, action.supportHint().clickedPos());
            writeString(output, action.supportHint().face().name());
        }
        output.writeBoolean(action.interactionPlan() != null);
        if (action.interactionPlan() != null) {
            VanillaPlacementRecipeResolver.InteractionPlan interaction = action.interactionPlan();
            writePosition(output, interaction.target());
            writePosition(output, interaction.clickedPos());
            writeString(output, interaction.face().name());
            output.writeDouble(interaction.hitLocation().x);
            output.writeDouble(interaction.hitLocation().y);
            output.writeDouble(interaction.hitLocation().z);
            output.writeFloat(interaction.yaw());
            output.writeFloat(interaction.pitch());
            output.writeBoolean(interaction.secondaryUse());
            output.writeInt(interaction.footprint().size());
            for (BlockPos position : interaction.footprint()) writePosition(output, position);
            output.writeBoolean(interaction.hostHandoff() != null);
            if (interaction.hostHandoff() != null) {
                writeHostInteraction(output, interaction.hostHandoff());
            }
        }
        output.writeInt(action.placementFootprint().size());
        for (BlockPos position : action.placementFootprint()) writePosition(output, position);
        if (formatVersion >= FORMAT_VERSION) {
            output.writeInt(action.supportPath().size());
            for (SchematicScaffoldFeasibility.SupportPathStep step : action.supportPath()) {
                writePosition(output, step.position());
                writeState(output, step.expectedPrestate());
                writeString(output, optionalSha256Token(
                        step.expectedBlockEntitySha256(), "support path block-entity hash"));
                writePosition(output, step.dependentAction());
                writeString(output, step.lifetime().name());
            }
        }
    }

    private static void writePositions(DataOutputStream output, List<BlockPos> positions)
            throws IOException {
        if (positions.size() > SchematicScaffoldFeasibility.MAX_EXCLUDED_CELLS) {
            throw new IllegalArgumentException("site input set is out of bounds");
        }
        output.writeInt(positions.size());
        for (BlockPos position : positions) writePosition(output, position);
    }

    private static void writeIntBounded(
            DataOutputStream output, int value, int maximum, String field) throws IOException {
        if (value < 0 || value > maximum) throw new IllegalArgumentException(field + " is out of bounds");
        output.writeInt(value);
    }

    private static void writeStringList(
            DataOutputStream output, List<String> values, int maximum, String field)
            throws IOException {
        if (values == null || values.size() > maximum) {
            throw new IllegalArgumentException(field + " are out of bounds");
        }
        output.writeInt(values.size());
        String prior = null;
        for (String value : values) {
            String token = token(value, field);
            if (prior != null && prior.compareTo(token) >= 0) {
                throw new IllegalArgumentException(field + " are not canonical");
            }
            writeString(output, token);
            prior = token;
        }
    }

    private static void writeClearPlan(
            DataOutputStream output, SchematicPrestateClearPlan plan, int formatVersion) throws IOException {
        Objects.requireNonNull(plan, "prestate clear plan");
        List<SchematicPrestateClearPlan.Entry> entries = plan.entries();
        if (entries.size() > SchematicPrestateClearPlan.MAX_ENTRIES) {
            throw new IllegalArgumentException("prestate clear authority is out of bounds");
        }
        output.writeInt(entries.size());
        BlockPos prior = null;
        Set<BlockPos> seen = new HashSet<>();
        for (SchematicPrestateClearPlan.Entry entry : entries) {
            Objects.requireNonNull(entry, "prestate clear entry");
            if (!seen.add(entry.position())) {
                throw new IllegalArgumentException("duplicate prestate clear position");
            }
            if (prior != null && POSITION_ORDER.compare(prior, entry.position()) >= 0) {
                throw new IllegalArgumentException("prestate clear positions are not canonical");
            }
            writePosition(output, entry.position());
            writeState(output, entry.expectedState());
            writeString(output, optionalSha256Token(
                    entry.blockEntityContentSha256(), "block-entity content hash"));
            writeToolRequirement(output, entry.toolRequirement());
            writeString(output, entry.reason().name());
            if (formatVersion >= FORMAT_VERSION) {
                writeState(output, entry.expectedAfterState());
            }
            prior = entry.position();
        }
        if (formatVersion >= FORMAT_VERSION) {
            writeIntBounded(output, plan.closures().size(),
                    SchematicPrestateClearPlan.MAX_CLOSURES, "removal closure count");
            for (SchematicPrestateClearPlan.RemovalClosure closure : plan.closures()) {
                writeString(output, closure.family().name());
                writeString(output, closure.closureId());
                writeString(output, closure.digest());
                writeIntBounded(output, closure.members().size(),
                        SchematicPrestateClearPlan.MAX_CLOSURE_MEMBERS, "closure member count");
                for (SchematicPrestateClearPlan.RemovalMember member : closure.orderedMembers()) {
                    writeString(output, member.memberId());
                    writePosition(output, member.position());
                    writeStringList(output, member.prerequisiteIds(),
                            SchematicPrestateClearPlan.MAX_CLOSURE_EDGES, "member prerequisite IDs");
                }
                writeIntBounded(output, closure.dependencies().size(),
                        SchematicPrestateClearPlan.MAX_CLOSURE_EDGES, "closure edge count");
                for (SchematicPrestateClearPlan.RemovalDependency dependency : closure.dependencies()) {
                    writeString(output, dependency.dependentId());
                    writeString(output, dependency.prerequisiteId());
                }
                writeIntBounded(output, closure.footprint().size(),
                        SchematicPrestateClearPlan.MAX_CLOSURE_FOOTPRINT, "closure footprint count");
                for (BlockPos position : closure.footprint()) writePosition(output, position);
            }
            writeString(output, plan.closureDigest());
        }
    }

    private static void writeToolRequirement(
            DataOutputStream output, FarmBreakToolRequirement requirement) throws IOException {
        Objects.requireNonNull(requirement, "prestate clear tool requirement");
        writeString(output, requirement.kind().name());
        if (requirement.kind() == FarmBreakToolRequirement.Kind.STANDARD) {
            writeString(output, requirement.family().name());
            writeString(output, requirement.minimumTier().name());
        }
        writeState(output, requirement.expectedState());
    }

    private static void writeState(DataOutputStream output, BlockState state) throws IOException {
        Block block = state.getBlock();
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        if (id == null || !BuiltInRegistries.BLOCK.getOptional(id).filter(block::equals).isPresent()) {
            throw new IllegalArgumentException("unregistered desired block state");
        }
        writeString(output, id.toString());
        List<Map.Entry<Property<?>, Comparable<?>>> properties = new ArrayList<>(state.getValues().entrySet());
        properties.sort(Comparator.comparing(entry -> entry.getKey().getName()));
        output.writeInt(properties.size());
        String prior = null;
        for (Map.Entry<Property<?>, Comparable<?>> property : properties) {
            String name = property.getKey().getName();
            if (name.equals(prior)) throw new IllegalArgumentException("duplicate state property");
            prior = name;
            writeString(output, name);
            writeString(output, propertyName(property.getKey(), property.getValue()));
        }
    }

    private static BlockState readState(DataInputStream input) throws IOException {
        String rawId = readString(input, "desired block id");
        ResourceLocation id = ResourceLocation.tryParse(rawId);
        if (id == null || !rawId.equals(id.toString())) {
            throw new IllegalArgumentException("unknown desired block id");
        }
        Block block = BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
        if (block == null || !id.equals(BuiltInRegistries.BLOCK.getKey(block))) {
            throw new IllegalArgumentException("unregistered desired block id");
        }
        int propertyCount = readBoundedInt(input, 64, "state property count");
        if (propertyCount != block.getStateDefinition().getProperties().size()) {
            throw new IllegalArgumentException("incomplete desired block state");
        }
        BlockState state = block.defaultBlockState();
        String prior = null;
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < propertyCount; index++) {
            String name = readString(input, "state property name");
            String value = readString(input, "state property value");
            if (prior != null && name.compareTo(prior) <= 0 || !seen.add(name)) {
                throw new IllegalArgumentException("duplicate or unsorted state property");
            }
            prior = name;
            Property<?> property = block.getStateDefinition().getProperty(name);
            if (property == null) throw new IllegalArgumentException("unknown desired state property");
            state = setProperty(state, property, value);
        }
        return state;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static BlockState setProperty(BlockState state, Property<?> property, String value) {
        return property.getValue(value)
                .map(parsed -> state.setValue((Property) property, (Comparable) parsed))
                .orElseThrow(() -> new IllegalArgumentException("invalid desired state property value"));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static String propertyName(Property<?> property, Comparable<?> value) {
        return ((Property) property).getName((Comparable) value);
    }

    private static String digestFor(
            SchematicBuildSiteSelector.Selection selection,
            Identity identity,
            SchematicBlueprint.Dimensions dimensions,
            String orientedFingerprint,
            boolean frozenEmpty,
            List<ScaffoldEntry> scaffold) {
        return digestHex(coreBytes(selection, identity, dimensions, orientedFingerprint,
                frozenEmpty, scaffold));
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            int unsigned = value & 0xff;
            result.append(Character.forDigit(unsigned >>> 4, 16));
            result.append(Character.forDigit(unsigned & 0x0f, 16));
        }
        return result.toString();
    }

    private static void validateSelection(SchematicBuildSiteSelector.Selection selection) {
        if (selection.status() == SchematicBuildSiteSelector.Status.SELECTED && !selection.selected()) {
            throw new IllegalArgumentException("selected authority has no origin");
        }
        if (selection.status() != SchematicBuildSiteSelector.Status.SELECTED
                && selection.origin() != null) {
            throw new IllegalArgumentException("rejected authority carries an origin");
        }
        if (selection.collisionAnchor() != null) {
            throw new IllegalArgumentException("site authority carries a retired collision anchor");
        }
        try {
            SchematicBlueprint.CardinalRotation.valueOf(selection.rotationToken());
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("unknown selection rotation", invalid);
        }
        SchematicScaffoldFeasibility.Plan plan = selection.scaffoldPlan();
        if (!selection.selected() && (!plan.dirtPositions().isEmpty() || !plan.actionPlans().isEmpty())) {
            throw new IllegalArgumentException("rejected selection carries mutation authority");
        }
        if (plan.actionPlans().size() > MAX_ACTIONS) {
            throw new IllegalArgumentException("action plan is out of bounds");
        }
        SchematicPrestateClearPlan clearPlan = selection.prestateClearPlan();
        if (clearPlan.entries().size() > SchematicPrestateClearPlan.MAX_ENTRIES) {
            throw new IllegalArgumentException("prestate clear authority is out of bounds");
        }
        Set<BlockPos> clearPositions = new HashSet<>();
        BlockPos priorClearPosition = null;
        for (SchematicPrestateClearPlan.Entry entry : clearPlan.entries()) {
            if (!clearPositions.add(entry.position())) {
                throw new IllegalArgumentException("duplicate prestate clear position");
            }
            if (priorClearPosition != null
                    && POSITION_ORDER.compare(priorClearPosition, entry.position()) >= 0) {
                throw new IllegalArgumentException("prestate clear positions are not canonical");
            }
            checkCoordinate(entry.position());
            optionalSha256Token(entry.blockEntityContentSha256(), "block-entity content hash");
            if (!entry.expectedState().equals(entry.toolRequirement().expectedState())) {
                throw new IllegalArgumentException("prestate clear tool/state mismatch");
            }
            priorClearPosition = entry.position();
        }
        Set<BlockPos> targets = new HashSet<>();
        for (SchematicScaffoldFeasibility.ActionPlan action : plan.actionPlans()) {
            if (!targets.add(action.target())) throw new IllegalArgumentException("duplicate action target");
            if (action.interactionPlan() == null) {
                throw new IllegalArgumentException("action lacks frozen resolver interaction");
            }
            if (!action.requiresPlacement() && action.supportHint() != null) {
                throw new IllegalArgumentException("credited action carries support authority");
            }
            VanillaPlacementRecipeResolver.InteractionPlan interaction = action.interactionPlan();
            validateInteraction(interaction);
            if (!interaction.target().equals(action.target())
                    || !interaction.footprint().equals(action.placementFootprint())
                    || (action.requiresPlacement() && (action.supportHint() == null
                    || !interaction.clickedPos().equals(action.supportHint().clickedPos())
                    || interaction.face() != action.supportHint().face()))) {
                throw new IllegalArgumentException("action interaction geometry mismatch");
            }
            validateTypedDesiredState(action, interaction);
        }
    }

    /**
     * Verifies that a decoded/frozen selection is the geometry and recipe plan of one exact catalog
     * revision.  Durable sidecar writes call this before publishing bytes; it prevents a caller from
     * pairing an arbitrary Selection with a merely well-formed Identity.
     */
    public static void validateAgainstCatalog(
            Authority authority,
            SchematicCatalogEntry entry,
            String expectedOrientedFingerprint) {
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(entry, "entry");
        sha256Token(expectedOrientedFingerprint, "oriented fingerprint");
        if (!authority.orientedFingerprint().equals(expectedOrientedFingerprint)) {
            throw new IllegalArgumentException("site authority oriented identity mismatch");
        }
        SchematicBuildSiteSelector.Selection selection = authority.selection();
        if (!selection.selected()) throw new IllegalArgumentException("site authority is not selected");
        if (!SchematicBuildSiteSelector.uninspectedBuild(selection)
                && !selection.scaffoldPlan().plannerProven()) {
            throw new IllegalArgumentException("site authority lacks feasibility proof");
        }
        if (!authority.identity().equals(
                Identity.from(entry, authority.identity().policyAuthorityToken(),
                        authority.identity().freeBuilding()))) {
            throw new IllegalArgumentException("site authority catalog identity mismatch");
        }
        SchematicBlueprint.CardinalRotation rotation;
        try {
            rotation = SchematicBlueprint.CardinalRotation.valueOf(selection.rotationToken());
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("site authority rotation mismatch", invalid);
        }
        if (!entry.allowedRotations().contains(rotation)
                || !authority.dimensions().equals(entry.dimensions().rotated(rotation))) {
            throw new IllegalArgumentException("site authority catalog geometry mismatch");
        }
        String catalogOrientedFingerprint = SchematicBlueprintCodec.orientedFingerprintSha256(
                entry.blueprint(), rotation);
        if (!catalogOrientedFingerprint.equals(expectedOrientedFingerprint)) {
            throw new IllegalArgumentException("site authority oriented catalog mismatch");
        }

        // New builds freeze catalog identity and coordinates, not a forecast of the world.
        // The live construction root checkpoints each actual action separately.
        if (SchematicBuildSiteSelector.uninspectedBuild(selection)) return;

        Map<BlockPos, ExpectedCell> expected = new HashMap<>();
        for (SchematicBlueprint.Cell cell : entry.blueprint().cells()) {
            BlockPos target = SchematicBuildSiteSelector.transformed(
                    selection.origin(), cell.position(), selection.rotationToken());
            BlockState desired = SchematicBuildSiteSelector.rotateState(
                    SchematicBuildSiteSelector.stateOf(cell), selection.rotationToken());
            String payloadDigest = payloadDigest(cell, rotation);
            if (expected.putIfAbsent(target, new ExpectedCell(desired, payloadDigest)) != null) {
                throw new IllegalArgumentException("catalog geometry has duplicate transformed action");
            }
        }
        if (expected.size() != selection.scaffoldPlan().actionPlans().size()) {
            throw new IllegalArgumentException("site authority action count mismatch");
        }
        Set<BlockPos> forbiddenScaffold = new HashSet<>(expected.keySet());
        Set<BlockPos> requiredAirAndClearance = new HashSet<>();
        for (SchematicBlueprint.Point point : entry.blueprint().requiredAirCells()) {
            BlockPos requiredAir = SchematicBuildSiteSelector.transformed(
                    selection.origin(), point, selection.rotationToken());
            if (expected.containsKey(requiredAir)) {
                throw new IllegalArgumentException("catalog required-air overlaps an action");
            }
            forbiddenScaffold.add(requiredAir);
            requiredAirAndClearance.add(requiredAir);
        }
        for (SchematicBlueprint.Point point : entry.blueprint().actionClearanceCells()) {
            BlockPos clearance = SchematicBuildSiteSelector.transformed(
                    selection.origin(), point, selection.rotationToken());
            if (expected.containsKey(clearance)) {
                throw new IllegalArgumentException("catalog clearance overlaps an action");
            }
            forbiddenScaffold.add(clearance);
            requiredAirAndClearance.add(clearance);
        }
        SchematicScaffoldFeasibility.Plan plan = selection.scaffoldPlan();
        if (!new HashSet<>(plan.finalCells()).equals(expected.keySet())) {
            throw new IllegalArgumentException("site authority final target input mismatch");
        }
        Set<BlockPos> expectedRequiredAir = new HashSet<>();
        Set<BlockPos> expectedClearance = new HashSet<>();
        for (SchematicBlueprint.Point point : entry.blueprint().requiredAirCells()) {
            expectedRequiredAir.add(SchematicBuildSiteSelector.transformed(
                    selection.origin(), point, selection.rotationToken()));
        }
        for (SchematicBlueprint.Point point : entry.blueprint().actionClearanceCells()) {
            expectedClearance.add(SchematicBuildSiteSelector.transformed(
                    selection.origin(), point, selection.rotationToken()));
        }
        if (!new HashSet<>(plan.requiredAirCells()).equals(expectedRequiredAir)
                || !new HashSet<>(plan.clearanceCells()).equals(expectedClearance)) {
            throw new IllegalArgumentException("site authority required-air/clearance input mismatch");
        }
        for (SchematicScaffoldFeasibility.ActionPlan action
                : plan.actionPlans()) {
            ExpectedCell expectedCell = expected.remove(action.target());
            if (expectedCell == null || !expectedCell.state().equals(action.desired())
                    || !Objects.equals(expectedCell.payloadDigest(), action.payloadSemanticSha256())) {
                throw new IllegalArgumentException("site authority action state/target mismatch");
            }
            List<BlockPos> resolverFootprint = VanillaPlacementRecipeResolver.footprint(
                    action.target(), action.desired());
            if (!resolverFootprint.equals(action.placementFootprint())) {
                throw new IllegalArgumentException("site authority resolver footprint mismatch");
            }
            if (resolverFootprint.stream().anyMatch(requiredAirAndClearance::contains)) {
                throw new IllegalArgumentException("site authority resolver footprint violates air/clearance");
            }
            forbiddenScaffold.addAll(action.placementFootprint());
            VanillaPlacementRecipeResolver.InteractionPlan interaction = action.interactionPlan();
            if (interaction == null) {
                throw new IllegalArgumentException("site authority action lacks frozen interaction recipe");
            }
            validateTypedDesiredState(action, interaction);
            addTypedFootprint(forbiddenScaffold, interaction);
            if (action.supportHint() != null
                    && !VanillaPlacementRecipeResolver.supportHints(
                            action.target(), action.desired()).contains(action.supportHint())) {
                throw new IllegalArgumentException("site authority support recipe mismatch");
            }
            if (action.requiresPlacement()) {
                if (action.supportHint() == null
                        || !interaction.target().equals(action.target())
                        || !interaction.clickedPos().equals(action.supportHint().clickedPos())
                        || interaction.face() != action.supportHint().face()
                        || !interaction.footprint().equals(resolverFootprint)) {
                    throw new IllegalArgumentException("site authority interaction recipe mismatch");
                }
            } else if (action.supportHint() != null) {
                throw new IllegalArgumentException("credited action carries support authority");
            }
        }
        if (!expected.isEmpty()) throw new IllegalArgumentException("site authority omits catalog actions");
        if (plan.resolverPreviewDigest() == null) {
            throw new IllegalArgumentException("site authority lacks opaque resolver preview receipt");
        }
        SchematicResolverPreviewReceipt.expectedDigest(authority.identity(),
                expectedOrientedFingerprint, plan);
        for (ScaffoldEntry scaffold : authority.scaffold()) {
            if (!scaffold.owner().equals(DIRT_OWNER) || forbiddenScaffold.contains(scaffold.position())) {
                throw new IllegalArgumentException("site authority scaffold geometry mismatch");
            }
        }
    }

    private static String payloadDigest(
            SchematicBlueprint.Cell cell, SchematicBlueprint.CardinalRotation rotation) {
        if (cell.blockEntityPayload() == null) return null;
        BlockEntityPayloadBridge.Payload rotated = BlockEntityPayloadBridge.rotate(
                cell.blockEntityPayload(), rotation);
        return BlockEntityPayloadBridge.semanticPayloadSha256(rotated);
    }

    private record ExpectedCell(BlockState state, String payloadDigest) {
    }

    private static void validateInteraction(VanillaPlacementRecipeResolver.InteractionPlan interaction) {
        Vec3 hit = interaction.hitLocation();
        if (Math.abs(hit.x) > MAX_ABSOLUTE_COORDINATE
                || Math.abs(hit.y) > MAX_ABSOLUTE_COORDINATE
                || Math.abs(hit.z) > MAX_ABSOLUTE_COORDINATE
                || Math.abs(interaction.yaw()) > 360.0f
                || Math.abs(interaction.pitch()) > 90.0f) {
            throw new IllegalArgumentException("resolver aim is out of bounds");
        }
    }

    private static void validateTypedDesiredState(
            SchematicScaffoldFeasibility.ActionPlan action,
            VanillaPlacementRecipeResolver.InteractionPlan interaction) {
        VanillaPlacementRecipeResolver.HostInteractionPlan host = interaction.hostHandoff();
        if (host == null) return;
        BlockState typedDesired = host.isPotted() ? host.potted().expectedFinal()
                : host.isCauldron() ? host.cauldron().action().resultingState()
                : host.isFluid() ? host.fluid().expectedFinal()
                : host.isCrop() ? host.crop().desiredState()
                : host.compound().desiredState();
        if (!action.desired().equals(typedDesired)) {
            throw new IllegalArgumentException("typed handoff desired-state mismatch");
        }
    }

    private static void validateScaffold(
            SchematicBuildSiteSelector.Selection selection,
            boolean frozenEmpty,
            List<ScaffoldEntry> scaffold) {
        List<BlockPos> expected = selection.scaffoldPlan().dirtPositions();
        if (scaffold.size() != expected.size()) {
            throw new IllegalArgumentException("scaffold authority does not match the plan");
        }
        BlockPos prior = null;
        Set<BlockPos> seen = new HashSet<>();
        for (int index = 0; index < scaffold.size(); index++) {
            ScaffoldEntry entry = scaffold.get(index);
            if (!entry.owner().equals(DIRT_OWNER)) {
                throw new IllegalArgumentException("unknown scaffold owner");
            }
            if (!entry.position().equals(expected.get(index)) || !seen.add(entry.position())) {
                throw new IllegalArgumentException("scaffold order or ownership drift");
            }
            if (prior != null && POSITION_ORDER.compare(prior, entry.position()) >= 0) {
                throw new IllegalArgumentException("scaffold positions are not canonical");
            }
            prior = entry.position();
        }
        boolean expectedFrozenEmpty = isFrozenEmpty(selection);
        if (frozenEmpty != expectedFrozenEmpty) {
            throw new IllegalArgumentException("frozen-empty flag is inconsistent");
        }
    }

    private static boolean isFrozenEmpty(SchematicBuildSiteSelector.Selection selection) {
        return selection.selected()
                && selection.scaffoldPlan().status() == SchematicScaffoldFeasibility.Status.NOT_NEEDED
                && selection.scaffoldPlan().dirtPositions().isEmpty();
    }

    private static List<ScaffoldEntry> immutableScaffold(List<ScaffoldEntry> source) {
        if (source == null || source.size() > MAX_SCAFFOLD_ENTRIES) {
            throw new IllegalArgumentException("scaffold authority is out of bounds");
        }
        ArrayList<ScaffoldEntry> copy = new ArrayList<>(source.size());
        for (ScaffoldEntry entry : source) copy.add(Objects.requireNonNull(entry, "scaffold entry"));
        return List.copyOf(copy);
    }

    private static void validateEnvelope(
            SchematicBuildSiteSelector.Selection selection,
            List<ScaffoldEntry> scaffold) {
        ArrayList<BlockPos> positions = new ArrayList<>();
        addPosition(positions, selection.origin());
        addPosition(positions, selection.collisionAnchor());
        for (SchematicScaffoldFeasibility.ActionPlan action : selection.scaffoldPlan().actionPlans()) {
            addPosition(positions, action.target());
            if (action.supportHint() != null) addPosition(positions, action.supportHint().clickedPos());
            if (action.interactionPlan() != null) {
                addPosition(positions, action.interactionPlan().target());
                addPosition(positions, action.interactionPlan().clickedPos());
                addTypedPositions(positions, action.interactionPlan());
            }
            positions.addAll(action.placementFootprint());
            for (SchematicScaffoldFeasibility.SupportPathStep step : action.supportPath()) {
                addPosition(positions, step.position());
                addPosition(positions, step.dependentAction());
            }
        }
        positions.addAll(selection.scaffoldPlan().finalCells());
        positions.addAll(selection.scaffoldPlan().requiredAirCells());
        positions.addAll(selection.scaffoldPlan().clearanceCells());
        for (SchematicPrestateClearPlan.Entry entry : selection.prestateClearPlan().entries()) {
            addPosition(positions, entry.position());
        }
        for (SchematicPrestateClearPlan.RemovalClosure closure
                : selection.prestateClearPlan().closures()) {
            positions.addAll(closure.footprint());
        }
        for (ScaffoldEntry entry : scaffold) addPosition(positions, entry.position());
        if (positions.isEmpty()) return;
        long minX = Long.MAX_VALUE;
        long minY = Long.MAX_VALUE;
        long minZ = Long.MAX_VALUE;
        long maxX = Long.MIN_VALUE;
        long maxY = Long.MIN_VALUE;
        long maxZ = Long.MIN_VALUE;
        for (BlockPos position : positions) {
            checkCoordinate(position);
            minX = Math.min(minX, position.getX());
            minY = Math.min(minY, position.getY());
            minZ = Math.min(minZ, position.getZ());
            maxX = Math.max(maxX, position.getX());
            maxY = Math.max(maxY, position.getY());
            maxZ = Math.max(maxZ, position.getZ());
        }
        long width = maxX - minX + 1L;
        long height = maxY - minY + 1L;
        long depth = maxZ - minZ + 1L;
        if (width > MAX_AXIS || height > MAX_AXIS || depth > MAX_AXIS
                || width * height * depth > MAX_VOLUME) {
            throw new IllegalArgumentException("site authority envelope is out of bounds");
        }
    }

    private static void addPosition(List<BlockPos> positions, BlockPos position) {
        if (position != null) positions.add(position);
    }

    private static void addTypedPositions(
            List<BlockPos> positions,
            VanillaPlacementRecipeResolver.InteractionPlan interaction) {
        VanillaPlacementRecipeResolver.HostInteractionPlan host = interaction.hostHandoff();
        if (host == null) return;
        if (host.isFluid()) positions.addAll(host.fluid().mutationFootprint());
        if (host.isCrop()) positions.addAll(host.crop().mutationFootprint());
        if (host.isCompound()) addPosition(positions, host.compound().target());
    }

    private static void addTypedFootprint(
            Set<BlockPos> positions,
            VanillaPlacementRecipeResolver.InteractionPlan interaction) {
        VanillaPlacementRecipeResolver.HostInteractionPlan host = interaction.hostHandoff();
        if (host == null) return;
        if (host.isFluid()) positions.addAll(host.fluid().mutationFootprint());
        if (host.isCrop()) positions.addAll(host.crop().mutationFootprint());
        if (host.isCompound()) positions.add(host.compound().target());
    }

    private static SchematicBlueprint.Dimensions checkedDimensions(SchematicBlueprint.Dimensions dimensions) {
        Objects.requireNonNull(dimensions, "dimensions");
        if (dimensions.width() < 1 || dimensions.width() > MAX_AXIS
                || dimensions.height() < 1 || dimensions.height() > MAX_AXIS
                || dimensions.depth() < 1 || dimensions.depth() > MAX_AXIS) {
            throw new IllegalArgumentException("dimensions exceed checkpoint caps");
        }
        try {
            if (dimensions.checkedVolume() > MAX_VOLUME) {
                throw new IllegalArgumentException("dimensions exceed checkpoint volume cap");
            }
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("dimensions volume overflow", overflow);
        }
        return dimensions;
    }

    private static BlockPos checkedPosition(BlockPos position, String field) {
        Objects.requireNonNull(position, field);
        checkCoordinate(position);
        return position.immutable();
    }

    private static void checkCoordinate(BlockPos position) {
        if (Math.abs((long) position.getX()) > MAX_ABSOLUTE_COORDINATE
                || Math.abs((long) position.getY()) > MAX_ABSOLUTE_COORDINATE
                || Math.abs((long) position.getZ()) > MAX_ABSOLUTE_COORDINATE) {
            throw new IllegalArgumentException("position is outside checkpoint coordinate bounds");
        }
    }

    private static void writeOptionalPosition(DataOutputStream output, BlockPos position) throws IOException {
        output.writeBoolean(position != null);
        if (position != null) writePosition(output, position);
    }

    private static BlockPos readOptionalPosition(DataInputStream input, String field) throws IOException {
        return readBoolean(input, field + " present") ? readPosition(input, field) : null;
    }

    private static void writePosition(DataOutputStream output, BlockPos position) throws IOException {
        writeIntCoordinate(output, position.getX());
        writeIntCoordinate(output, position.getY());
        writeIntCoordinate(output, position.getZ());
    }

    private static void writeIntCoordinate(DataOutputStream output, int value) throws IOException {
        if (Math.abs((long) value) > MAX_ABSOLUTE_COORDINATE) {
            throw new IllegalArgumentException("position is outside checkpoint coordinate bounds");
        }
        output.writeInt(value);
    }

    private static BlockPos readPosition(DataInputStream input, String field) throws IOException {
        int x = input.readInt();
        int y = input.readInt();
        int z = input.readInt();
        try {
            return checkedPosition(new BlockPos(x, y, z), field);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(field + " is out of bounds", invalid);
        }
    }

    private static void writeString(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_STRING_BYTES) throw new IllegalArgumentException("string is too large");
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static String readString(DataInputStream input, String field) throws IOException {
        int length = input.readInt();
        if (length < 0 || length > MAX_STRING_BYTES) {
            throw new IllegalArgumentException(field + " length is out of bounds");
        }
        byte[] bytes = input.readNBytes(length);
        if (bytes.length != length) throw new EOFException("truncated " + field);
        try {
            CharBuffer decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return decoded.toString();
        } catch (CharacterCodingException malformed) {
            throw new IllegalArgumentException("invalid UTF-8 in " + field, malformed);
        }
    }

    private static Direction readDirection(DataInputStream input, String field) throws IOException {
        String name = readString(input, field);
        try {
            return Direction.valueOf(name);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("unknown " + field, invalid);
        }
    }

    private static <T extends Enum<T>> T readEnum(
            DataInputStream input, T[] values, String field) throws IOException {
        String name = readString(input, field);
        for (T value : values) {
            if (value.name().equals(name)) return value;
        }
        throw new IllegalArgumentException("unknown " + field);
    }

    private static boolean readBoolean(DataInputStream input, String field) throws IOException {
        int value = input.readUnsignedByte();
        if (value > 1) throw new IllegalArgumentException("malformed " + field);
        return value == 1;
    }

    private static int readBoundedInt(DataInputStream input, int maximum, String field) throws IOException {
        int value = input.readInt();
        if (value < 0 || value > maximum) throw new IllegalArgumentException(field + " is out of bounds");
        return value;
    }

    private static int readPositiveInt(DataInputStream input, String field) throws IOException {
        int value = input.readInt();
        if (value <= 0) throw new IllegalArgumentException(field + " is out of bounds");
        return value;
    }

    private static String token(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || value.length() > MAX_STRING_BYTES
                || value.chars().anyMatch(character -> Character.isISOControl(character)
                        || Character.isWhitespace(character))) {
            throw new IllegalArgumentException(field + " is not a bounded token");
        }
        return value;
    }

    private static String sha256Token(String value, String field) {
        token(value, field);
        if (value.length() != SHA256_HEX_LENGTH || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " is not a lowercase SHA-256");
        }
        return value;
    }

    private static String optionalSha256Token(String value, String field) {
        Objects.requireNonNull(value, field);
        return value.isEmpty() ? value : sha256Token(value, field);
    }

    private static String digestHex(byte[] bytes) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
