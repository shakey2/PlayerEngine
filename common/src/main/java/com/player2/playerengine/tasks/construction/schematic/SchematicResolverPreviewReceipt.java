package com.player2.playerengine.tasks.construction.schematic;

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
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * Opaque receipt for one resolver-produced preview batch.
 *
 * <p>The constructor is private and this class deliberately exposes no generic list/hash issuance
 * factory.  The resolver passes an opaque batch with a private resolver-owned constructor only
 * after its non-mutating preview, using the loaded policy authority rather than a caller-supplied
 * digest.  The receipt binds every hit/aim field to the exact planner proof, catalog identity,
 * policy digest, and oriented identity that will be checkpointed.</p>
 */
final class SchematicResolverPreviewReceipt {
    private static final int SHA256_HEX_LENGTH = 64;
    private static final Comparator<BlockPos> POSITION_ORDER = Comparator
            .comparingInt((BlockPos position) -> position.getX())
            .thenComparingInt(position -> position.getY())
            .thenComparingInt(position -> position.getZ());

    private final SchematicBuildSiteSelectionCodec.Identity identity;
    private final String orientedFingerprint;
    private final String plannerProof;
    private final List<VanillaPlacementRecipeResolver.InteractionPlan> interactions;
    private final String digest;

    private SchematicResolverPreviewReceipt(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            String plannerProof,
            List<VanillaPlacementRecipeResolver.InteractionPlan> interactions) {
        this.identity = Objects.requireNonNull(identity, "identity");
        this.orientedFingerprint = sha256Token(orientedFingerprint, "oriented fingerprint");
        this.plannerProof = sha256Token(plannerProof, "planner proof");
        this.interactions = canonicalInteractions(interactions);
        this.digest = digestFor(identity, this.orientedFingerprint, this.plannerProof, this.interactions);
    }

    /**
     * Resolver-only construction seam.  The batch is an opaque value whose private constructor
     * is owned by {@link VanillaPlacementRecipeResolver}; callers cannot provide a list, planner
     * hash, or digest and then launder it into a site authority.
     */
    static SchematicResolverPreviewReceipt issueFromResolver(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            VanillaPlacementRecipeResolver.ResolverPreviewBatch batch) {
        Objects.requireNonNull(batch, "resolver preview batch");
        return new SchematicResolverPreviewReceipt(identity, orientedFingerprint,
                batch.plannerProof(), batch.interactions());
    }

    /** Exact digest used by the immutable plan and durable codec. */
    String digest() {
        return digest;
    }

    /** Identity check used before an interaction can be attached to a selection. */
    private boolean matches(
            SchematicBuildSiteSelectionCodec.Identity expectedIdentity,
            String expectedOrientedFingerprint,
            SchematicScaffoldFeasibility.Plan plan) {
        Objects.requireNonNull(expectedIdentity, "expected identity");
        Objects.requireNonNull(plan, "plan");
        if (!identity.equals(expectedIdentity)
                || !orientedFingerprint.equals(expectedOrientedFingerprint)
                || !plannerProof.equals(plan.plannerProofToken())) {
            return false;
        }
        return digest.equals(digestFor(identity, orientedFingerprint, plannerProof, interactions));
    }

    /** Attaches only the receipt's exact resolver interactions to the already-proven plan. */
    SchematicScaffoldFeasibility.Plan attachTo(SchematicScaffoldFeasibility.Plan plan) {
        Objects.requireNonNull(plan, "plan");
        if (!matches(identity, orientedFingerprint, plan)) {
            throw new IllegalArgumentException("resolver preview receipt is not bound to this plan");
        }
        Map<BlockPos, VanillaPlacementRecipeResolver.InteractionPlan> byTarget = new HashMap<>();
        for (VanillaPlacementRecipeResolver.InteractionPlan interaction : interactions) {
            if (byTarget.put(interaction.target(), interaction) != null) {
                throw new IllegalArgumentException("duplicate resolver preview target");
            }
        }
        Set<BlockPos> expected = new HashSet<>();
        List<SchematicScaffoldFeasibility.ActionPlan> enriched = new ArrayList<>();
        for (SchematicScaffoldFeasibility.ActionPlan action : plan.actionPlans()) {
            expected.add(action.target());
            VanillaPlacementRecipeResolver.InteractionPlan interaction = byTarget.get(action.target());
            if (interaction == null || !action.target().equals(interaction.target())
                    || !action.placementFootprint().equals(interaction.footprint())
                    || (action.requiresPlacement() && (action.supportHint() == null
                    || !action.supportHint().clickedPos().equals(interaction.clickedPos())
                    || action.supportHint().face() != interaction.face()))
                    || (!action.requiresPlacement() && action.supportHint() != null)) {
                throw new IllegalArgumentException("resolver preview recipe drift");
            }
            enriched.add(action.withInteractionPlan(interaction));
        }
        if (!expected.equals(byTarget.keySet())) {
            throw new IllegalArgumentException("resolver preview has an unknown action");
        }
        return SchematicScaffoldFeasibility.Plan.attachResolverPreview(plan, enriched, digest);
    }

    /** Recomputes the receipt digest from decoded immutable authority fields for load validation. */
    static String expectedDigest(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            SchematicScaffoldFeasibility.Plan plan) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(plan, "plan");
        orientedFingerprint = sha256Token(orientedFingerprint, "oriented fingerprint");
        String previewDigest = plan.resolverPreviewDigest();
        if (previewDigest == null) return null;
        if (!plan.plannerProven()) throw new IllegalArgumentException("resolver preview lacks planner proof");
        List<VanillaPlacementRecipeResolver.InteractionPlan> interactions = new ArrayList<>();
        for (SchematicScaffoldFeasibility.ActionPlan action : plan.actionPlans()) {
            if (action.interactionPlan() == null) {
                throw new IllegalArgumentException("catalog action lacks resolver preview");
            }
            interactions.add(action.interactionPlan());
        }
        String expected = digestFor(identity, orientedFingerprint, plan.plannerProofToken(), interactions);
        if (!expected.equals(previewDigest)) {
            throw new IllegalArgumentException("resolver preview digest mismatch");
        }
        return expected;
    }

    /** Re-issues the opaque receipt digest after a strict legacy planner-proof migration. */
    static String rebindDigest(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            SchematicScaffoldFeasibility.Plan plan) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(plan, "plan");
        if (!plan.plannerProven()) throw new IllegalArgumentException("resolver preview lacks planner proof");
        List<VanillaPlacementRecipeResolver.InteractionPlan> interactions = new ArrayList<>();
        for (SchematicScaffoldFeasibility.ActionPlan action : plan.actionPlans()) {
            if (action.interactionPlan() == null) {
                throw new IllegalArgumentException("catalog action lacks resolver preview");
            }
            interactions.add(action.interactionPlan());
        }
        return digestFor(identity, sha256Token(orientedFingerprint, "oriented fingerprint"),
                plan.plannerProofToken(), interactions);
    }

    private static List<VanillaPlacementRecipeResolver.InteractionPlan> canonicalInteractions(
            List<VanillaPlacementRecipeResolver.InteractionPlan> source) {
        if (source == null || source.isEmpty()
                || source.size() > SchematicScaffoldFeasibility.MAX_ACTIONS) {
            throw new IllegalArgumentException("resolver preview interactions are out of bounds");
        }
        ArrayList<VanillaPlacementRecipeResolver.InteractionPlan> copy = new ArrayList<>(source.size());
        Set<BlockPos> seenTargets = new HashSet<>();
        for (VanillaPlacementRecipeResolver.InteractionPlan interaction : source) {
            VanillaPlacementRecipeResolver.InteractionPlan value =
                    Objects.requireNonNull(interaction, "resolver interaction");
            if (!seenTargets.add(value.target())) {
                throw new IllegalArgumentException("duplicate resolver preview target");
            }
            validateInteraction(value);
            copy.add(value);
        }
        copy.sort(Comparator.comparing(
                VanillaPlacementRecipeResolver.InteractionPlan::target, POSITION_ORDER));
        return List.copyOf(copy);
    }

    private static void validateInteraction(
            VanillaPlacementRecipeResolver.InteractionPlan interaction) {
        Vec3 hit = interaction.hitLocation();
        if (!Float.isFinite(interaction.yaw()) || !Float.isFinite(interaction.pitch())
                || !Double.isFinite(hit.x) || !Double.isFinite(hit.y) || !Double.isFinite(hit.z)
                || Math.abs(interaction.yaw()) > 360.0f || Math.abs(interaction.pitch()) > 90.0f) {
            throw new IllegalArgumentException("resolver preview aim is out of bounds");
        }
    }

    private static String digestFor(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            String plannerProof,
            List<VanillaPlacementRecipeResolver.InteractionPlan> interactions) {
        StringBuilder canonical = new StringBuilder(512);
        canonical.append(identity.catalogStableId()).append('|')
                .append(identity.catalogSemanticRevision()).append('|')
                .append(identity.catalogSemanticFingerprintSha256()).append('|')
                .append(identity.catalogPayloadSha256()).append('|')
                .append(identity.policyAuthorityToken()).append('|')
                .append(orientedFingerprint).append('|').append(plannerProof).append('|')
                .append(interactions.size()).append('|');
        for (VanillaPlacementRecipeResolver.InteractionPlan interaction : interactions) {
            canonical.append(interaction.target()).append('|').append(interaction.clickedPos())
                    .append('|').append(interaction.face()).append('|').append(interaction.hitLocation())
                    .append('|').append(interaction.yaw()).append('|').append(interaction.pitch())
                    .append('|').append(interaction.secondaryUse()).append('|')
                    .append(interaction.footprint()).append('|')
                    .append(VanillaPlacementRecipeResolver.hostHandoffDigestToken(
                            interaction.hostHandoff())).append(';');
        }
        try {
            return hex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String sha256Token(String value, String field) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be lowercase SHA-256");
        }
        return value;
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(SHA256_HEX_LENGTH);
        for (byte value : bytes) {
            int unsigned = value & 0xff;
            result.append(Character.forDigit(unsigned >>> 4, 16));
            result.append(Character.forDigit(unsigned & 0x0f, 16));
        }
        return result.toString();
    }
}
