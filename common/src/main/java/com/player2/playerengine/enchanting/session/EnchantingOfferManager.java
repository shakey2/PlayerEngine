package com.player2.playerengine.enchanting.session;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingSnapshot;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingStatePort;
import com.player2.playerengine.enchanting.EnchantingOffer;
import com.player2.playerengine.enchanting.EnchantingPlatform;
import com.player2.playerengine.player2api.Event;
import com.player2.playerengine.tasks.enchanting.EnchantApplyTask;
import com.player2.playerengine.tasks.enchanting.EnchantPreviewTask;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import com.player2.playerengine.enchanting.EnchantingReloadGeneration;

/**
 * Server/controller-scoped one-generation offer authority.  Token lookup is a
 * direct map hit and all state transitions are CASed on the server thread.
 * PlayerEngine owns only this runtime session; Player2NPC owns every durable
 * spend, seed, inventory image, and post-PREPARED recovery decision.
 */
public final class EnchantingOfferManager {
    public static final int ACTIVE_OFFER_GENERATIONS_PER_KEY = 1;
    public static final int OFFER_TOKEN_RANDOM_BITS = 128;

    @FunctionalInterface
    public interface AdmissionProvider {
        Admission admit(PlayerEngineController controller);

        /** Claim-only admission revalidation; implementations retain the same safety/quarantine checks. */
        default Admission admitClaim(PlayerEngineController controller, PendingEnchantOffer expectedOffer) {
            return admit(controller);
        }
    }

    /** Narrow integration port for exact body identity and platform/kernel access. */
    public record Admission(
            String canonicalKey,
            MinecraftServer server,
            UUID ownerUuid,
            String characterId,
            UUID bodyUuid,
            ResourceKey<Level> dimension,
            BlockPos origin,
            int targetSlot,
            ItemStack targetStack,
            long reloadGeneration,
            long nowTick,
            CompanionEnchantingStatePort statePort,
            CompanionEnchantingSnapshot snapshot,
            EnchantingPlatform platform,
            LongSupplier clock,
            OfferValidator offerValidator,
            String dispatchOriginUsername,
            EnchantingPreviewPort previewPort,
            EnchantingApplyPort applyPort,
            EnchantingOutcome.Kind rejection) {
        public Admission {
            if (rejection == null) {
                canonicalKey = bounded(canonicalKey, "canonicalKey", 256);
                Objects.requireNonNull(server, "server");
                Objects.requireNonNull(ownerUuid, "ownerUuid");
                characterId = bounded(characterId, "characterId", 128);
                Objects.requireNonNull(bodyUuid, "bodyUuid");
                Objects.requireNonNull(dimension, "dimension");
                origin = Objects.requireNonNull(origin, "origin").immutable();
                if (targetSlot < 0) throw new IllegalArgumentException("targetSlot must be non-negative");
                Objects.requireNonNull(targetStack, "targetStack");
                if (targetStack.isEmpty() || targetStack.getCount() <= 0
                        || targetStack.getCount() > targetStack.getMaxStackSize()) {
                    throw new IllegalArgumentException("targetStack must be a valid non-empty copy");
                }
                targetStack = targetStack.copy();
                if (reloadGeneration <= 0L || nowTick < 0L) {
                    throw new IllegalArgumentException("reload/tick values are outside their bounds");
                }
                Objects.requireNonNull(statePort, "statePort");
                Objects.requireNonNull(snapshot, "snapshot");
                Objects.requireNonNull(platform, "platform");
                Objects.requireNonNull(clock, "clock");
                Objects.requireNonNull(offerValidator, "offerValidator");
                if (dispatchOriginUsername != null
                        && dispatchOriginUsername.length() > Event.MAX_DISPATCH_ORIGIN_USERNAME_LENGTH) {
                    throw new IllegalArgumentException("dispatch origin username exceeds 64 Java characters");
                }
                if (dispatchOriginUsername != null && dispatchOriginUsername.isBlank()) {
                    dispatchOriginUsername = null;
                }
                Objects.requireNonNull(previewPort, "previewPort");
                Objects.requireNonNull(applyPort, "applyPort");
            }
        }

        public static Admission rejected(EnchantingOutcome.Kind reason) {
            return new Admission(null, null, null, null, null, null, null, -1, ItemStack.EMPTY,
                    0L, 0L, null, null, null, null, null, null, null, null, reason);
        }

        private static String bounded(String value, String field, int max) {
            Objects.requireNonNull(value, field);
            if (value.isBlank() || value.length() > max) throw new IllegalArgumentException(field + " is out of bounds");
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c < 0x21 || c > 0x7e) throw new IllegalArgumentException(field + " must be printable ASCII");
            }
            return value;
        }
    }

    /** Pure live-world revalidation; it owns no scheduler, movement, or lease state. */
    @FunctionalInterface
    public interface OfferValidator {
        boolean exactBodyAndTableStillValid(PendingEnchantOffer offer);
    }

    /** Preview owns task construction/installation; no shared scheduler mutation occurs here. */
    public interface EnchantingPreviewPort {
        EnchantPreviewTask createTask(PlayerEngineController controller, PreviewContext context);

        void onPreviewPublished(PlayerEngineController controller, PendingEnchantOffer offer,
                                EnchantingOutcome.Message outcome);

        /** Preview-only lease; an OFFERED session owns no movement or observer lease. */
        default void startPreviewLease(PlayerEngineController controller, BlockPos tablePosition) { }

        /** Returns false when the task-local STOP could not be delivered/owned. */
        default boolean stopPreviewLease(PlayerEngineController controller, BlockPos tablePosition) { return true; }

        /** Samples task-local preview packet degradation after STOP and before publication. */
        default boolean previewPresentationDegraded(
                PlayerEngineController controller, BlockPos tablePosition) { return false; }
    }

    /** Apply owns task construction and post-commit presentation handoff. */
    public interface EnchantingApplyPort {
        EnchantApplyTask createTask(PlayerEngineController controller, Claim claim);

        void onRecoveryPending(PlayerEngineController controller, PendingEnchantOffer offer,
                               EnchantingOutcome.Message outcome);

        EnchantingOutcome.Message onCommitted(PlayerEngineController controller, PendingEnchantOffer offer,
                                              EnchantingOutcome.Message outcome);

        /** Fresh task-local apply lease, started after claim/revalidation. */
        default void startApplyLease(PlayerEngineController controller, PendingEnchantOffer offer) { }

        /** Returns false when the task-local STOP could not be delivered/owned. */
        default boolean stopApplyLease(PlayerEngineController controller, PendingEnchantOffer offer) { return true; }
    }

    @FunctionalInterface
    public interface PreviewCallback {
        void onPreview(EnchantingOutcome.Message outcome);
    }

    public static final class PreviewContext {
        private final PlayerEngineController controller;
        private final Admission admission;
        private volatile String token;
        private final UUID offerGeneration;
        private final UUID receiptId;
        private final EnchantingContinuationReceipt receipt;
        private final PreviewCallback callback;

        public PreviewContext(PlayerEngineController controller, Admission admission, String token,
                              UUID offerGeneration, UUID receiptId,
                              EnchantingContinuationReceipt receipt, PreviewCallback callback) {
            this.controller = Objects.requireNonNull(controller, "controller");
            this.admission = Objects.requireNonNull(admission, "admission");
            this.token = Objects.requireNonNull(token, "token");
            this.offerGeneration = Objects.requireNonNull(offerGeneration, "offerGeneration");
            this.receiptId = Objects.requireNonNull(receiptId, "receiptId");
            this.receipt = Objects.requireNonNull(receipt, "receipt");
            this.callback = callback;
        }

        public PlayerEngineController controller() { return controller; }
        public Admission admission() { return admission; }
        public String token() { return token; }
        public UUID offerGeneration() { return offerGeneration; }
        public UUID receiptId() { return receiptId; }
        public EnchantingContinuationReceipt receipt() { return receipt; }
        public PreviewCallback callback() { return callback; }
        public void clearToken() { token = null; }
    }

    public record BeginResult(PreviewContext context, EnchantingOutcome.Message rejection) {
        public boolean accepted() { return context != null; }
    }

    public record PublishResult(PendingEnchantOffer offer, EnchantingOutcome.Message outcome) {
        public boolean accepted() { return offer != null; }
    }

    public record Claim(
            PendingEnchantOffer offer,
            Admission admission,
            int oneBasedRow,
            EnchantingOutcome.Message validation) {
        public boolean accepted() { return offer != null; }
    }

    private static final class Generation {
        private final PreviewContext context;
        private final AtomicBoolean previewCallbackResolved = new AtomicBoolean(false);
        private final AtomicBoolean recoveryNotified = new AtomicBoolean(false);
        private PendingEnchantOffer offer;
        private Admission applyAdmission;
        private PlayerEngineController applyController;
        private Generation(PreviewContext context) { this.context = context; }
    }

    private final AdmissionProvider admissions;
    private final SecureRandom tokenRandom;
    private final Map<String, Generation> byKey = new HashMap<>();
    private final Map<String, Generation> byTokenDigest = new HashMap<>();

    public EnchantingOfferManager(AdmissionProvider admissions) {
        this.admissions = Objects.requireNonNull(admissions, "admissions");
        this.tokenRandom = new SecureRandom();
    }

    /** Creates a new generation, replacing only an unclaimed pre-PREPARED predecessor. */
    public synchronized BeginResult beginPreview(
            PlayerEngineController controller, PreviewCallback callback) {
        Objects.requireNonNull(controller, "controller");
        final Admission admission;
        try {
            admission = admissions.admit(controller);
        } catch (RuntimeException admissionFailure) {
            return new BeginResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
        }
        if (admission == null) {
            return new BeginResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
        }
        if (admission.rejection() != null) {
            return new BeginResult(null, EnchantingOutcome.message(admission.rejection()));
        }
        if (!EnchantingReloadGeneration.isActive(admission.server(), admission.reloadGeneration())) {
            return new BeginResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
        }
        CompanionEnchantingSnapshot admissionSnapshot = admission.snapshot();
        if (admissionSnapshot == null
                || admissionSnapshot.availability() != CompanionEnchantingSnapshot.Availability.AVAILABLE) {
            return new BeginResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
        }
        Generation predecessor = byKey.get(admission.canonicalKey());
        if (predecessor != null) {
            PendingEnchantOffer old = predecessor.offer;
            EnchantingContinuationReceipt.State state = old == null
                    ? predecessor.context.receipt().state() : old.receipt().state();
            if (state == EnchantingContinuationReceipt.State.CLAIMED
                    || state == EnchantingContinuationReceipt.State.APPLYING
                    || state == EnchantingContinuationReceipt.State.PREPARED_DURABLE
                    || state == EnchantingContinuationReceipt.State.RECOVERY_PENDING) {
                return new BeginResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.BUSY));
            }
            terminalizeLocked(predecessor, EnchantingContinuationReceipt.State.INVALIDATED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        String token = nextToken();
        UUID generationId = UUID.randomUUID();
        UUID receiptId = UUID.randomUUID();
        EnchantingContinuationReceipt receipt = new EnchantingContinuationReceipt(
                receiptId, token, admission.canonicalKey(), generationId,
                admission.dispatchOriginUsername(), admission.nowTick(), null);
        PreviewContext context = new PreviewContext(
                controller, admission, token, generationId, receiptId, receipt, callback);
        Generation generation = new Generation(context);
        byKey.put(admission.canonicalKey(), generation);
        byTokenDigest.put(receipt.tokenDigestKey(), generation);
        return new BeginResult(context, null);
    }

    /** Builds the final immutable session only after the task has frozen/reached its table. */
    public synchronized PublishResult publish(PreviewContext context, EnchantingOffer frozenOffer) {
        return publish(context, frozenOffer,
                Vec3.atCenterOf(frozenOffer.tablePosition()), 0.0F, 0.0F, false);
    }

    /** Publishes with the exact live interaction anchor/facing captured by the physical task. */
    public synchronized PublishResult publish(
            PreviewContext context,
            EnchantingOffer frozenOffer,
            Vec3 interactionAnchor,
            float facingYaw,
            float facingPitch) {
        return publish(context, frozenOffer, interactionAnchor, facingYaw, facingPitch, false);
    }

    /** Publishes a data-only offer with any preview-task presentation degradation frozen into it. */
    public synchronized PublishResult publish(
            PreviewContext context,
            EnchantingOffer frozenOffer,
            Vec3 interactionAnchor,
            float facingYaw,
            float facingPitch,
            boolean previewPresentationDegraded) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(frozenOffer, "frozenOffer");
        Generation generation = byTokenDigest.get(context.receipt().tokenDigestKey());
        if (generation == null || generation.context != context || generation.offer != null
                || context.receipt().state() != EnchantingContinuationReceipt.State.PENDING_DISPATCH) {
            return new PublishResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        Admission a = context.admission();
        final long nowTick;
        try {
            nowTick = a.clock().getAsLong();
        } catch (RuntimeException clockFailure) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
            return new PublishResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
        }
        if (nowTick < 0L || nowTick >= context.receipt().dispatchDeadlineTick()) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.EXPIRED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.NO_TABLE));
            return new PublishResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.NO_TABLE));
        }
        CompanionEnchantingSnapshot admissionSnapshot = a.snapshot();
        if (!EnchantingReloadGeneration.isActive(a.server(), a.reloadGeneration())
                || !frozenOffer.offerGeneration().equals(context.offerGeneration())
                || admissionSnapshot == null
                || !frozenOffer.stateGeneration().equals(admissionSnapshot.stateGeneration())
                || frozenOffer.reloadGeneration() != a.reloadGeneration()
                || !frozenOffer.dimension().equals(a.dimension())
                || !ItemStack.matches(frozenOffer.targetStack(), a.targetStack())) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.INVALIDATED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.TABLE_CHANGED));
            return new PublishResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.TABLE_CHANGED));
        }
        PendingEnchantOffer pending = new PendingEnchantOffer(
                a.canonicalKey(), context.token(), context.offerGeneration(), context.receiptId(),
                a.server(), a.ownerUuid(), a.characterId(), a.bodyUuid(), a.dimension(),
                frozenOffer.tablePosition(), Objects.requireNonNull(interactionAnchor, "interactionAnchor"),
                facingYaw, facingPitch, a.targetSlot(), a.targetStack(),
                 frozenOffer, context.receipt(), previewPresentationDegraded);
        generation.offer = pending;
        boolean allUnavailable = frozenOffer.rows().stream().noneMatch(row -> row.generated());
        EnchantingOutcome.Message outcome = EnchantingOutcome.message(
                allUnavailable ? EnchantingOutcome.Kind.NO_ROWS : EnchantingOutcome.Kind.PREVIEW_READY);
        try {
            a.previewPort().onPreviewPublished(context.controller(), pending, outcome);
        } catch (RuntimeException failure) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.DISPATCH_FAILED));
            return new PublishResult(null, EnchantingOutcome.message(EnchantingOutcome.Kind.DISPATCH_FAILED));
        }
        // The ordinary event enqueue is the publication seam; report the
        // preview callback only after that seam accepts the immutable offer.
        resolvePreviewCallback(generation, outcome);
        return new PublishResult(pending, outcome);
    }

    /** Dispatches exactly once; offer TTL begins at the actual dispatch CAS tick. */
    public synchronized boolean dispatch(
            String token, long nowTick, EnchantingContinuationReceipt.DispatchCallback callback) {
        Generation generation = generationForToken(token);
        if (generation == null || generation.offer == null) return false;
        PendingEnchantOffer pending = generation.offer;
        EnchantingContinuationReceipt receipt = pending.receipt();
        // Construct and bound the complete model event before the publication CAS;
        // a malformed payload must never become an OFFERED receipt.
        final String payload;
        final Event.InfoMessage boundedEvent;
        try {
            payload = EnchantingOutcome.offerPayload(token, pending.offer(), pending.receiptId());
            boundedEvent = Event.InfoMessage.originTagged(payload, receipt.dispatchOriginUsername());
        } catch (RuntimeException malformedPayload) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.DISPATCH_FAILED));
            return false;
        }
        final long persistedTick;
        try {
            persistedTick = generation.context.admission().clock().getAsLong();
        } catch (RuntimeException clockFailure) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
            return false;
        }
        if (persistedTick < 0L) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
            return false;
        }
        // The caller's hint is accepted only as an API compatibility parameter;
        // persisted world gameTime is the sole deadline clock.
        nowTick = persistedTick;
        if (!receipt.markDispatched(nowTick)) {
            if (receipt.isDispatchExpired(nowTick)) {
                terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                        EnchantingOutcome.message(EnchantingOutcome.Kind.DISPATCH_FAILED));
            }
            return false;
        }
        if (!receipt.consumeWakeup()) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.DISPATCH_FAILED));
            return false;
        }
        try {
            callback.onDispatch(receipt, boundedEvent);
            if (!receipt.markOfferEnqueued(nowTick)) {
                terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                        EnchantingOutcome.message(EnchantingOutcome.Kind.DISPATCH_FAILED));
                return false;
            }
            receipt.clearPublicationToken();
            generation.context.clearToken();
            return true;
        } catch (RuntimeException failure) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.DISPATCH_FAILED));
            return false;
        }
    }

    /** Constant-time token/generation claim and fresh apply-root creation. */
    public synchronized Claim claim(
            PlayerEngineController invokingController,
            String token, int oneBasedRow, EnchantingContinuationReceipt.TerminalCallback applyCallback) {
        if (invokingController == null || invokingController.getWorld() == null
                || invokingController.getEntity() == null) {
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        if (token == null || !EnchantingOutcome.OFFER_TOKEN_PATTERN.matcher(token).matches()
                || oneBasedRow < 1 || oneBasedRow > 3) {
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        Generation generation = generationForToken(token);
        if (generation == null || generation.offer == null) {
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        PendingEnchantOffer offer = generation.offer;
        if (!offer.receipt().matchesToken(token)) {
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        // A caller that merely possesses a token must never be able to
        // invalidate another body's offer. Authenticate the frozen runtime
        // identity before any live-fence failure is allowed to terminalize it.
        if (!offer.bodyUuid().equals(invokingController.getEntity().getUUID())
                || invokingController.getWorld().getServer() != offer.server()
                || !invokingController.getWorld().dimension().equals(offer.dimension())) {
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        final Admission invokingAdmission;
        try {
            invokingAdmission = admissions.admitClaim(invokingController, offer);
        } catch (RuntimeException admissionFailure) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
        }
        if (invokingAdmission == null) {
            EnchantingOutcome.Message unavailable =
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE);
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED, unavailable);
            return new Claim(null, null, oneBasedRow, unavailable);
        }
        if (invokingAdmission.rejection() != null) {
            EnchantingOutcome.Kind kind = invokingAdmission.rejection();
            EnchantingOutcome.Message rejection = EnchantingOutcome.message(kind);
            EnchantingContinuationReceipt.State terminalState =
                    kind == EnchantingOutcome.Kind.OFFER_INVALID
                            || kind == EnchantingOutcome.Kind.TABLE_CHANGED
                    ? EnchantingContinuationReceipt.State.INVALIDATED
                    : EnchantingContinuationReceipt.State.ABANDONED;
            terminalizeLocked(generation, terminalState, rejection);
            return new Claim(null, null, oneBasedRow, rejection);
        }
        if (invokingAdmission.server() != offer.server()
                || !invokingAdmission.canonicalKey().equals(offer.canonicalKey())
                || !invokingAdmission.bodyUuid().equals(offer.bodyUuid())) {
            EnchantingOutcome.Message invalid =
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID);
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.INVALIDATED, invalid);
            return new Claim(null, null, oneBasedRow, invalid);
        }
        if (offer.receipt().state() != EnchantingContinuationReceipt.State.OFFERED) {
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        if (!offer.offerGeneration().equals(generation.context.offerGeneration())
                || invokingAdmission.reloadGeneration()
                    != EnchantingReloadGeneration.current(offer.server())) {
            EnchantingOutcome.Message invalid =
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID);
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.INVALIDATED, invalid);
            return new Claim(null, null, oneBasedRow, invalid);
        }
        try {
            if (!invokingAdmission.offerValidator().exactBodyAndTableStillValid(offer)) {
                EnchantingOutcome.Message changed =
                        EnchantingOutcome.message(EnchantingOutcome.Kind.TABLE_CHANGED);
                terminalizeLocked(generation, EnchantingContinuationReceipt.State.INVALIDATED, changed);
                return new Claim(null, null, oneBasedRow, changed);
            }
        } catch (RuntimeException invalidBinding) {
            EnchantingOutcome.Message changed =
                    EnchantingOutcome.message(EnchantingOutcome.Kind.TABLE_CHANGED);
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.INVALIDATED, changed);
            return new Claim(null, null, oneBasedRow, changed);
        }
        final long nowTick;
        try {
            nowTick = invokingAdmission.clock().getAsLong();
        } catch (RuntimeException clockFailure) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
        }
        if (nowTick < 0L) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.STATE_UNAVAILABLE));
        }
        if (offer.receipt().isOfferExpired(nowTick)) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.EXPIRED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_EXPIRED));
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_EXPIRED));
        }
        if (offer.receipt().state() != EnchantingContinuationReceipt.State.OFFERED) {
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        if (!offer.offer().row(oneBasedRow).generated()) {
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.ROW_UNAVAILABLE, oneBasedRow));
        }
        if (applyCallback == null || !offer.receipt().markClaimed()) {
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        if (!offer.receipt().installTerminalCallback(applyCallback)) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.INVALIDATED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        final PendingEnchantOffer claimedOffer;
        try {
            claimedOffer = offer.withApplyDeadline(nowTick);
        } catch (RuntimeException invalidDeadline) {
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.INVALIDATED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
            return new Claim(null, null, oneBasedRow,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID));
        }
        generation.applyAdmission = invokingAdmission;
        generation.applyController = invokingController;
        generation.offer = claimedOffer;
        return new Claim(claimedOffer, invokingAdmission, oneBasedRow,
                EnchantingOutcome.message(EnchantingOutcome.Kind.PREVIEW_READY));
    }

    public synchronized boolean markApplying(PendingEnchantOffer offer) {
        if (offer == null) return false;
        Generation generation = generationForOffer(offer);
        return generation != null && generation.offer == offer && offer.receipt().markApplying();
    }

    public synchronized boolean markPrepared(PendingEnchantOffer offer) {
        if (offer == null) return false;
        Generation generation = generationForOffer(offer);
        return generation != null && generation.offer == offer && offer.receipt().markPreparedDurable();
    }

    public synchronized void markRecoveryPending(PendingEnchantOffer offer) {
        if (offer == null) return;
        Generation generation = generationForOffer(offer);
        if (generation != null && generation.offer == offer) offer.receipt().markRecoveryPending();
    }

    public synchronized boolean complete(
            PendingEnchantOffer offer, EnchantingOutcome.Kind kind, int row, int charge) {
        if (offer == null) return false;
        Generation generation = generationForOffer(offer);
        if (generation == null || generation.offer != offer) return false;
        EnchantingOutcome.Message message = EnchantingOutcome.message(kind, row, row, charge);
        if (kind == EnchantingOutcome.Kind.RECOVERY_PENDING) {
            boolean entered = offer.receipt().markRecoveryPending();
            EnchantingOutcome.Message recovery = EnchantingOutcome.message(kind, row, row, charge);
            boolean notify = entered && generation.recoveryNotified.compareAndSet(false, true);
            releaseGenerationLocked(generation);
            if (notify) notifyRecovery(generation, offer, recovery);
            boolean callback = offer.receipt().resolveRecoveryCallback(recovery);
            return entered || callback;
        }
        if (offer.receipt().state() != EnchantingContinuationReceipt.State.PREPARED_DURABLE) {
            return false;
        }
        if (!offer.receipt().markTerminal(EnchantingContinuationReceipt.State.COMMITTED)) return false;
        EnchantingOutcome.Message presentation = message;
        // Mark the session consumed and remove PE authority before invoking
        // either presentation or model/command callbacks.  The latter can
        // synchronously re-enter ordinary scheduling.
        releaseGenerationLocked(generation);
        try {
            Admission terminalAdmission = generation.applyAdmission != null
                    ? generation.applyAdmission : generation.context.admission();
            PlayerEngineController terminalController = generation.applyController != null
                    ? generation.applyController : generation.context.controller();
            EnchantingOutcome.Message candidate = terminalAdmission.applyPort().onCommitted(
                    terminalController, offer, presentation);
            if (candidate != null) presentation = candidate;
        } catch (RuntimeException ignored) {
            presentation = EnchantingOutcome.message(EnchantingOutcome.Kind.COMMITTED_VISUAL_DEGRADED);
        }
        if (presentation.kind() != EnchantingOutcome.Kind.COMMITTED
                && presentation.kind() != EnchantingOutcome.Kind.COMMITTED_VISUAL_DEGRADED) {
            presentation = EnchantingOutcome.message(EnchantingOutcome.Kind.COMMITTED_VISUAL_DEGRADED);
        }
        offer.receipt().resolveTerminalCallback(presentation);
        return true;
    }

    /** Terminal pre-PREPARED apply rejection; no Player2NPC resource mutation occurred. */
    public synchronized boolean abortApply(
            PendingEnchantOffer offer, EnchantingOutcome.Kind kind, int row, int required, int charge) {
        if (offer == null || kind == null) return false;
        Generation generation = generationForOffer(offer);
        if (generation == null || generation.offer != offer) return false;
        EnchantingOutcome.Message message = EnchantingOutcome.message(kind, row, required, charge);
        terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED, message);
        return true;
    }

    public synchronized void tick(MinecraftServer server, long nowTick) {
        if (server == null) return;
        for (Generation generation : Map.copyOf(byKey).values()) {
            if (generation.context.admission().server() != server) continue;
            PendingEnchantOffer offer = generation.offer;
            if (offer == null) continue;
            if (offer.receipt().isDispatchExpired(nowTick)) {
                terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                        EnchantingOutcome.message(EnchantingOutcome.Kind.DISPATCH_FAILED));
            } else if (offer.receipt().isOfferExpired(nowTick)) {
                terminalizeLocked(generation, EnchantingContinuationReceipt.State.EXPIRED,
                        EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_EXPIRED));
            }
        }
    }

    public synchronized void teardown(MinecraftServer server) {
        if (server == null) return;
        for (Generation generation : Map.copyOf(byKey).values()) {
            if (generation.context.admission().server() != server) continue;
            PendingEnchantOffer offer = generation.offer;
            EnchantingContinuationReceipt.State state = offer == null
                    ? generation.context.receipt().state() : offer.receipt().state();
            if (offer != null && (state == EnchantingContinuationReceipt.State.PREPARED_DURABLE
                    || state == EnchantingContinuationReceipt.State.RECOVERY_PENDING)) {
                complete(offer, EnchantingOutcome.Kind.RECOVERY_PENDING, 0, 0);
            } else {
                terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                        EnchantingOutcome.message(EnchantingOutcome.Kind.CANCELLED));
            }
        }
    }

    /** Releases only generations owned by one exact live body on one exact server. */
    public synchronized void teardownBody(MinecraftServer server, UUID bodyUuid) {
        if (server == null || bodyUuid == null) return;
        for (Generation generation : Map.copyOf(byKey).values()) {
            Admission admission = generation.context.admission();
            if (admission.server() != server || !admission.bodyUuid().equals(bodyUuid)) continue;
            PendingEnchantOffer offer = generation.offer;
            EnchantingContinuationReceipt.State state = offer == null
                    ? generation.context.receipt().state() : offer.receipt().state();
            if (offer != null && (state == EnchantingContinuationReceipt.State.PREPARED_DURABLE
                    || state == EnchantingContinuationReceipt.State.RECOVERY_PENDING)) {
                complete(offer, EnchantingOutcome.Kind.RECOVERY_PENDING, 0, 0);
            } else {
                terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                        EnchantingOutcome.message(EnchantingOutcome.Kind.CANCELLED));
            }
        }
    }

    public synchronized int activeGenerationCount() { return byKey.size(); }

    /** Called immediately after a reload epoch increments; every old offer is released. */
    public synchronized void invalidateForReload(MinecraftServer server) {
        for (Generation generation : Map.copyOf(byKey).values()) {
            if (generation.context.admission().server() != server) continue;
            terminalizeLocked(generation, EnchantingContinuationReceipt.State.INVALIDATED,
                    EnchantingOutcome.message(EnchantingOutcome.Kind.TABLE_CHANGED));
        }
    }

    /** Terminalizes a preview root before any durable side effect exists. */
    public synchronized boolean abandonPreview(PreviewContext context, EnchantingOutcome.Kind kind) {
        if (context == null || kind == null) return false;
        Generation generation = byTokenDigest.get(context.receipt().tokenDigestKey());
        if (generation == null || generation.context != context || generation.offer != null) return false;
        terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                EnchantingOutcome.message(kind));
        return true;
    }

    /** Genuine foreground replacement terminalizes an already-published offer exactly once. */
    public synchronized boolean cancelPublishedOffer(
            PendingEnchantOffer offer, EnchantingOutcome.Kind kind) {
        if (offer == null || kind == null) return false;
        Generation generation = generationForOffer(offer);
        if (generation == null || generation.offer != offer) return false;
        terminalizeLocked(generation, EnchantingContinuationReceipt.State.ABANDONED,
                EnchantingOutcome.message(kind));
        return true;
    }

    private void terminalizeLocked(
            Generation generation,
            EnchantingContinuationReceipt.State receiptState,
        EnchantingOutcome.Message outcome) {
        PendingEnchantOffer offer = generation.offer;
        if (offer == null) {
            if (!generation.context.receipt().markTerminal(receiptState)) return;
            releaseGenerationLocked(generation);
            generation.context.receipt().resolveTerminalCallback(outcome);
            // A publication failure can occur before the preview callback is
            // acknowledged; resolve that foreground root only after authority
            // maps and runtime references are gone.
            resolvePreviewCallback(generation, outcome);
            return;
        } else if (offer.receipt().state() == EnchantingContinuationReceipt.State.PREPARED_DURABLE
                || offer.receipt().state() == EnchantingContinuationReceipt.State.RECOVERY_PENDING) {
            markRecoveryPending(offer);
            EnchantingOutcome.Message recovery = EnchantingOutcome.message(EnchantingOutcome.Kind.RECOVERY_PENDING);
            boolean notify = generation.recoveryNotified.compareAndSet(false, true);
            releaseGenerationLocked(generation);
            if (notify) notifyRecovery(generation, offer, recovery);
            offer.receipt().resolveRecoveryCallback(recovery);
            return;
        }
        if (!offer.receipt().markTerminal(receiptState)) return;
        releaseGenerationLocked(generation);
        offer.receipt().resolveTerminalCallback(outcome);
        // Resolve the original foreground callback last so re-entry observes
        // terminal state, released task resources, and no live generation authority.
        resolvePreviewCallback(generation, outcome);
    }

    private void notifyRecovery(Generation generation, PendingEnchantOffer offer,
                                EnchantingOutcome.Message outcome) {
        try {
            Admission terminalAdmission = generation.applyAdmission != null
                    ? generation.applyAdmission : generation.context.admission();
            PlayerEngineController terminalController = generation.applyController != null
                    ? generation.applyController : generation.context.controller();
            terminalAdmission.applyPort().onRecoveryPending(
                    terminalController, offer, outcome);
        } catch (RuntimeException ignored) {
            // Recovery remains fail-closed in the session/receipt state.
        }
    }

    private void releaseGenerationLocked(Generation generation) {
        if (generation == null) return;
        byTokenDigest.remove(generation.context.receipt().tokenDigestKey(), generation);
        byKey.remove(generation.context.admission().canonicalKey(), generation);
        generation.context.clearToken();
    }

    private boolean resolvePreviewCallback(Generation generation, EnchantingOutcome.Message outcome) {
        PreviewCallback callback = generation.context.callback();
        if (callback == null || !generation.previewCallbackResolved.compareAndSet(false, true)) return true;
        try {
            callback.onPreview(outcome);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private String nextToken() {
        byte[] random = new byte[OFFER_TOKEN_RANDOM_BITS / 8];
        do {
            tokenRandom.nextBytes(random);
        } while (byTokenDigest.containsKey(digestKey(random)));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    private Generation generationForToken(String token) {
        if (token == null || !EnchantingOutcome.OFFER_TOKEN_PATTERN.matcher(token).matches()) return null;
        return byTokenDigest.get(digestKey(token.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }

    private Generation generationForOffer(PendingEnchantOffer offer) {
        return offer == null ? null : byTokenDigest.get(offer.receipt().tokenDigestKey());
    }

    private static String digestKey(byte[] tokenBytes) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(tokenBytes);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new ExceptionInInitializerError(impossible);
        }
    }
}
