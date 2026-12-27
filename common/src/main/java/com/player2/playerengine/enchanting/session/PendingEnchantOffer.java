package com.player2.playerengine.enchanting.session;

import com.player2.playerengine.enchanting.EnchantingOffer;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * Immutable runtime proof for one published offer.
 *
 * <p>The open offer owns no posture, scheduler, task, observer lease, or
 * nonce state.  Receipt state remains the manager's CAS authority; the only
 * value that changes between preview and apply is represented by a new
 * immutable copy carrying the fresh apply deadline.</p>
 */
public final class PendingEnchantOffer {
    public static final long PHYSICAL_TASK_DEADLINE_TICKS = 1200L;

    private final String canonicalKey;
    private final UUID offerGeneration;
    private final UUID receiptId;
    private final MinecraftServer server;
    private final UUID ownerUuid;
    private final String characterId;
    private final UUID bodyUuid;
    private final ResourceKey<Level> dimension;
    private final BlockPos tablePosition;
    private final Vec3 interactionAnchor;
    private final float facingYaw;
    private final float facingPitch;
    private final int targetSlot;
    private final ItemStack targetStack;
    private final EnchantingOffer offer;
    private final EnchantingContinuationReceipt receipt;
    private final boolean previewPresentationDegraded;
    private final long applyDeadlineTick;

    public PendingEnchantOffer(
            String canonicalKey,
            String token,
            UUID offerGeneration,
            UUID receiptId,
            MinecraftServer server,
            UUID ownerUuid,
            String characterId,
            UUID bodyUuid,
            ResourceKey<Level> dimension,
            BlockPos tablePosition,
            Vec3 interactionAnchor,
            float facingYaw,
            float facingPitch,
            int targetSlot,
            ItemStack targetStack,
            EnchantingOffer offer,
            EnchantingContinuationReceipt receipt) {
        this(canonicalKey, token, offerGeneration, receiptId, server, ownerUuid, characterId,
                bodyUuid, dimension, tablePosition, interactionAnchor, facingYaw, facingPitch,
                targetSlot, targetStack, offer, receipt, false, -1L);
    }

    public PendingEnchantOffer(
            String canonicalKey,
            String token,
            UUID offerGeneration,
            UUID receiptId,
            MinecraftServer server,
            UUID ownerUuid,
            String characterId,
            UUID bodyUuid,
            ResourceKey<Level> dimension,
            BlockPos tablePosition,
            Vec3 interactionAnchor,
            float facingYaw,
            float facingPitch,
            int targetSlot,
            ItemStack targetStack,
            EnchantingOffer offer,
            EnchantingContinuationReceipt receipt,
            boolean previewPresentationDegraded) {
        this(canonicalKey, token, offerGeneration, receiptId, server, ownerUuid, characterId,
                bodyUuid, dimension, tablePosition, interactionAnchor, facingYaw, facingPitch,
                targetSlot, targetStack, offer, receipt, previewPresentationDegraded, -1L);
    }

    /** Compatibility overload for the pre-amendment manager call site; the receipt owns creation/expiry. */
    public PendingEnchantOffer(
            String canonicalKey,
            String token,
            UUID offerGeneration,
            UUID receiptId,
            MinecraftServer server,
            UUID ownerUuid,
            String characterId,
            UUID bodyUuid,
            ResourceKey<Level> dimension,
            BlockPos tablePosition,
            Vec3 interactionAnchor,
            float facingYaw,
            float facingPitch,
            int targetSlot,
            ItemStack targetStack,
            EnchantingOffer offer,
            long ignoredCreatedTick,
            EnchantingContinuationReceipt receipt) {
        this(canonicalKey, token, offerGeneration, receiptId, server, ownerUuid, characterId,
                bodyUuid, dimension, tablePosition, interactionAnchor, facingYaw, facingPitch,
                targetSlot, targetStack, offer, receipt);
    }

    private PendingEnchantOffer(
            String canonicalKey,
            String token,
            UUID offerGeneration,
            UUID receiptId,
            MinecraftServer server,
            UUID ownerUuid,
            String characterId,
            UUID bodyUuid,
            ResourceKey<Level> dimension,
            BlockPos tablePosition,
            Vec3 interactionAnchor,
            float facingYaw,
            float facingPitch,
            int targetSlot,
            ItemStack targetStack,
            EnchantingOffer offer,
            EnchantingContinuationReceipt receipt,
            boolean previewPresentationDegraded,
            long applyDeadlineTick) {
        this.canonicalKey = bounded(canonicalKey, "canonicalKey", 256);
        this.offerGeneration = Objects.requireNonNull(offerGeneration, "offerGeneration");
        this.receiptId = Objects.requireNonNull(receiptId, "receiptId");
        this.server = Objects.requireNonNull(server, "server");
        this.ownerUuid = Objects.requireNonNull(ownerUuid, "ownerUuid");
        this.characterId = bounded(characterId, "characterId", 128);
        this.bodyUuid = Objects.requireNonNull(bodyUuid, "bodyUuid");
        this.dimension = Objects.requireNonNull(dimension, "dimension");
        this.tablePosition = Objects.requireNonNull(tablePosition, "tablePosition").immutable();
        this.interactionAnchor = Objects.requireNonNull(interactionAnchor, "interactionAnchor");
        if (!Double.isFinite(interactionAnchor.x) || !Double.isFinite(interactionAnchor.y)
                || !Double.isFinite(interactionAnchor.z)) {
            throw new IllegalArgumentException("interaction anchor must be finite");
        }
        if (!Float.isFinite(facingYaw) || !Float.isFinite(facingPitch)) {
            throw new IllegalArgumentException("facing must be finite");
        }
        this.facingYaw = facingYaw;
        this.facingPitch = facingPitch;
        if (targetSlot < 0) throw new IllegalArgumentException("targetSlot must be non-negative");
        this.targetSlot = targetSlot;
        Objects.requireNonNull(targetStack, "targetStack");
        if (targetStack.isEmpty() || targetStack.getCount() <= 0
                || targetStack.getCount() > targetStack.getMaxStackSize()) {
            throw new IllegalArgumentException("targetStack must be a valid non-empty copy");
        }
        this.targetStack = targetStack.copy();
        this.offer = Objects.requireNonNull(offer, "offer");
        this.receipt = Objects.requireNonNull(receipt, "receipt");
        this.previewPresentationDegraded = previewPresentationDegraded;
        if (!offerGeneration.equals(offer.offerGeneration())
                || !receiptId.equals(receipt.receiptId())) {
            throw new IllegalArgumentException("offer, receipt, and token generation must agree");
        }
        if (token != null && (!EnchantingOutcome.OFFER_TOKEN_PATTERN.matcher(token).matches()
                || !receipt.matchesToken(token))) {
            throw new IllegalArgumentException("token must match the receipt's 22-character token");
        }
        if (token == null && applyDeadlineTick < 0L) {
            throw new IllegalArgumentException("an unpublished offer requires its publication token");
        }
        if (applyDeadlineTick < -1L
                || (applyDeadlineTick >= 0L
                && applyDeadlineTick > Long.MAX_VALUE - PHYSICAL_TASK_DEADLINE_TICKS)) {
            throw new IllegalArgumentException("apply deadline is outside its bounded range");
        }
        this.applyDeadlineTick = applyDeadlineTick;
    }

    /** Returns a copy with the fresh 1,200-tick apply deadline; the source remains unchanged. */
    public PendingEnchantOffer withApplyDeadline(long nowTick) {
        if (applyDeadlineTick >= 0L) return this;
        if (nowTick < 0L || nowTick > Long.MAX_VALUE - PHYSICAL_TASK_DEADLINE_TICKS) {
            throw new IllegalArgumentException("apply start tick is outside deadline range");
        }
        return new PendingEnchantOffer(canonicalKey, null, offerGeneration, receiptId, server, ownerUuid,
                characterId, bodyUuid, dimension, tablePosition, interactionAnchor, facingYaw, facingPitch,
                targetSlot, targetStack, offer, receipt, previewPresentationDegraded,
                nowTick + PHYSICAL_TASK_DEADLINE_TICKS);
    }

    public String canonicalKey() { return canonicalKey; }
    /** Plaintext exists only until synchronous publication; the receipt retains only its digest afterward. */
    public String token() { return receipt.token(); }
    public UUID offerGeneration() { return offerGeneration; }
    public UUID receiptId() { return receiptId; }
    public MinecraftServer server() { return server; }
    public UUID ownerUuid() { return ownerUuid; }
    public String characterId() { return characterId; }
    public UUID bodyUuid() { return bodyUuid; }
    public ResourceKey<Level> dimension() { return dimension; }
    public BlockPos tablePosition() { return tablePosition; }
    public Vec3 interactionAnchor() { return interactionAnchor; }
    public float facingYaw() { return facingYaw; }
    public float facingPitch() { return facingPitch; }
    public int targetSlot() { return targetSlot; }
    public ItemStack targetStack() { return targetStack.copy(); }
    public EnchantingOffer offer() { return offer; }
    public EnchantingContinuationReceipt receipt() { return receipt; }
    public boolean previewPresentationDegraded() { return previewPresentationDegraded; }
    public long dispatchDeadlineTick() { return receipt.dispatchDeadlineTick(); }
    public long offerExpiryTick() { return receipt.expiryTick(); }
    public long applyDeadlineTick() { return applyDeadlineTick; }

    /** Receipt-derived state is exposed for diagnostics without storing a second mutable state machine. */
    public EnchantingContinuationReceipt.State state() { return receipt.state(); }

    public boolean isSameBody(MinecraftServer activeServer, UUID body) {
        return server == activeServer && bodyUuid.equals(body);
    }

    private static String bounded(String value, String field, int max) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || value.length() > max) {
            throw new IllegalArgumentException(field + " is outside its bounded range");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7e) throw new IllegalArgumentException(field + " must be printable ASCII");
        }
        return value;
    }
}
