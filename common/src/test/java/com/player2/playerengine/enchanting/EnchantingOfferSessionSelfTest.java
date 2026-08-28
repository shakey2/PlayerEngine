package com.player2.playerengine.enchanting;

import com.player2.playerengine.enchanting.session.EnchantingContinuationReceipt;
import com.player2.playerengine.enchanting.session.EnchantingOfferManager;
import com.player2.playerengine.enchanting.session.EnchantingOutcome;
import com.player2.playerengine.enchanting.session.PendingEnchantOffer;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.EnchantChooseCommand;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingSnapshot;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingStatePort;
import com.player2.playerengine.tasks.enchanting.EnchantApplyTask;
import com.player2.playerengine.tasks.enchanting.EnchantPreviewTask;
import java.util.List;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import sun.misc.Unsafe;

/** Fast, dependency-light lifecycle checks for the runtime offer/receipt contract. */
public final class EnchantingOfferSessionSelfTest {
    private static final UUID FIXTURE_STATE_GENERATION =
            UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID FIXTURE_BODY_UUID =
            UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final IdentityHashMap<ClaimFixtureController, ClaimFixtureAuthority> CLAIM_AUTHORITIES =
            new IdentityHashMap<>();

    private EnchantingOfferSessionSelfTest() {
    }

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        tokenAndPayloadBounds();
        dispatchExpiryStartsAtActualDispatch();
        originFreezeAndSynchronousDispatchOrder();
        claimAndTerminalCallbacksAreCasOnce();
        managerReplacementDispatchFailureAndTeardown();
        terminalCallbackSeesReleasedAuthority();
        dataOnlyOfferUsesReceiptExpiryAndFreshApplyCopy();
        serverAndBodyLifecycleAreExact();
        committedPresentationFailureReachesTerminalOutcome();
        admissionAndClockFailuresAreTyped();
        persistedWorldAgeDrivesDispatchDeadlines();
        claimUsesFreshAdmissionAndTypedFailurePaths();
        staleClaimFencesInvalidateOfferOnceWithoutCrossBodyAuthority();
        malformedChooseSyntaxIsClassifiedBeforeOfferLookup();
        everyTypedOutcomeHasBoundedDualAudienceOutput();
    }

    private static void tokenAndPayloadBounds() {
        String token = "ABCDEFGHIJKLMNOPQRSTUV";
        assert EnchantingOutcome.OFFER_TOKEN_PATTERN.matcher(token).matches();
        assert !EnchantingOutcome.OFFER_TOKEN_PATTERN.matcher("short").matches();
        UUID generation = UUID.randomUUID();
        EnchantingHiddenDigest digest = zeroDigest();
        EnchantingContextFingerprint fingerprint = EnchantingContextFingerprint.capture(List.of(), 0.0F);
        EnchantingOffer offer = new EnchantingOffer(
                generation, UUID.randomUUID(), Level.OVERWORLD, new BlockPos(0, 64, 0), 0,
                new ItemStack(Items.DIAMOND_SWORD), 11, 1L, 0, 0, fingerprint, digest,
                List.of(
                        EnchantingOfferRow.unavailable(1, 0, digest),
                        EnchantingOfferRow.unavailable(2, 0, digest),
                        EnchantingOfferRow.unavailable(3, 0, digest)));
        String payload = EnchantingOutcome.offerPayload(token, offer, UUID.randomUUID());
        assert payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 1024;
        assert payload.contains("1:") && payload.contains("2:") && payload.contains("3:");
        assert payload.contains("no offer was generated; claimable=no")
                : "unavailable rows must not guess resources";
        assert payload.contains("Fuel=Lapis Lazuli")
                : "the model must receive the exact vanilla fuel item";
        assert payload.contains("TTL=6000 server ticks (~5 min) post-publish")
                : "the offer must state its actual fixed lifetime";
        assert payload.contains("gestures/slot drift don't expire")
                : "the offer must distinguish transient task state from expiry";
        assert payload.contains("enchant_choose " + token
                + " <row_1_to_3>; copy token; resources rechecked on apply.");
        EnchantingOfferRow clueOnly = new EnchantingOfferRow(
                1, 5, 1, false, "minecraft:sharpness", 1, digest);
        String fuelOnly = EnchantingOutcome.offerPayload(
                token, advisoryOffer(5, 0, clueOnly, digest), UUID.randomUUID());
        String levelOnly = EnchantingOutcome.offerPayload(
                token, advisoryOffer(0, 1, clueOnly, digest), UUID.randomUUID());
        String bothMissing = EnchantingOutcome.offerPayload(
                token, advisoryOffer(0, 0, clueOnly, digest), UUID.randomUUID());
        String sufficient = EnchantingOutcome.offerPayload(
                token, advisoryOffer(5, 1, new EnchantingOfferRow(
                        1, 5, 1, true, "minecraft:sharpness", 1, digest), digest), UUID.randomUUID());
        assert fuelOnly.contains("have=5lvl ok,0fuel missing; claimable=yes")
                : "fuel-only deficit must be explicit";
        assert levelOnly.contains("have=0lvl missing,1fuel ok; claimable=yes")
                : "level-only deficit must be explicit";
        assert bothMissing.contains("have=0lvl missing,0fuel missing; claimable=yes")
                : "combined level and fuel deficits must be explicit";
        assert sufficient.contains("have=5lvl ok,1fuel ok; claimable=yes")
                : "sufficient level and fuel must be explicit";
        EnchantingOfferRow chargeFloor = new EnchantingOfferRow(
                3, 1, 3, false, "minecraft:sharpness", 1, digest);
        String chargeLimited = EnchantingOutcome.offerPayload(
                token, advisoryOffer(2, 3, List.of(
                        EnchantingOfferRow.unavailable(1, 0, digest),
                        EnchantingOfferRow.unavailable(2, 0, digest),
                        chargeFloor), digest), UUID.randomUUID());
        assert chargeLimited.contains("need=3; pay=3lvl+3lapis")
                : "effective required level must include the row charge";
        assert chargeLimited.contains("have=2lvl missing,3fuel ok; claimable=yes")
                : "resource markers must remain advisory while the generated row stays claimable";
        for (String state : List.of(fuelOnly, levelOnly, bothMissing, sufficient, chargeLimited)) {
            assert state.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 1024;
        }
        String longestClue = "x".repeat(128);
        String worstCase = EnchantingOutcome.offerPayload(token, advisoryOffer(
                2_000_000_000, 0, List.of(
                        new EnchantingOfferRow(1, Integer.MAX_VALUE, 1, false,
                                longestClue, Integer.MAX_VALUE, digest),
                        new EnchantingOfferRow(2, Integer.MAX_VALUE, 2, false,
                                longestClue, Integer.MAX_VALUE, digest),
                        new EnchantingOfferRow(3, Integer.MAX_VALUE, 3, false,
                                longestClue, Integer.MAX_VALUE, digest)), digest), UUID.randomUUID());
        assert worstCase.contains("have=2000000000lvl missing,0fuel missing; claimable=yes")
                : "worst-case fixture must exercise the longest truthful resource markers";
        assert worstCase.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                <= EnchantingOutcome.OFFER_MODEL_MAX_UTF8_BYTES
                : "the longest valid generated offer must fit the model payload cap";
        boolean oversizedRejected = false;
        try {
            EnchantingOutcome.boundedOffer("x".repeat(EnchantingOutcome.OFFER_MODEL_MAX_UTF8_BYTES + 1));
        } catch (IllegalArgumentException expected) {
            oversizedRejected = true;
        }
        assert oversizedRejected : "oversized payload must fail before publication";
    }

    private static EnchantingOffer advisoryOffer(
            int level, int fuel, EnchantingOfferRow first, EnchantingHiddenDigest digest) {
        return advisoryOffer(level, fuel, List.of(
                first,
                EnchantingOfferRow.unavailable(2, 0, digest),
                EnchantingOfferRow.unavailable(3, 0, digest)), digest);
    }

    private static EnchantingOffer advisoryOffer(
            int level, int fuel, List<EnchantingOfferRow> rows, EnchantingHiddenDigest digest) {
        EnchantingContextFingerprint fingerprint = EnchantingContextFingerprint.capture(List.of(), 0.0F);
        return new EnchantingOffer(
                UUID.randomUUID(), UUID.randomUUID(), Level.OVERWORLD, new BlockPos(0, 64, 0), 0,
                new ItemStack(Items.DIAMOND_SWORD), 11, 1L, level, fuel, fingerprint, digest,
                rows);
    }

    private static void dispatchExpiryStartsAtActualDispatch() {
        String token = "abcdefghijklmnopqrstuv";
        EnchantingContinuationReceipt receipt = newReceipt(token, null, null);
        assert receipt.state() == EnchantingContinuationReceipt.State.PENDING_DISPATCH;
        assert receipt.markDispatched(100L);
        assert receipt.markOfferEnqueued(100L);
        assert receipt.matchesToken(token);
        assert !receipt.matchesToken("abcdefghijklmnopqrstuw");
        assert receipt.dispatchedTick() == 100L;
        assert receipt.expiryTick() == 6100L;
        assert !receipt.isOfferExpired(6099L);
        assert receipt.isOfferExpired(6100L);
        assert receipt.consumeWakeup();
        assert !receipt.consumeWakeup();
    }

    private static void originFreezeAndSynchronousDispatchOrder() {
        EnchantingContinuationReceipt receipt = newReceipt("abcdefghijklmnopqrstuv", "Alice", null);
        assert receipt.dispatchOriginTagged();
        assert "Alice".equals(receipt.dispatchOriginUsername());
        boolean overlongRejected = false;
        try {
            newReceipt("abcdefghijklmnopqrstuv", "x".repeat(65), null);
        } catch (IllegalArgumentException expected) {
            overlongRejected = true;
        }
        assert overlongRejected;
        assert receipt.markDispatched(2L);
        assert receipt.markOfferEnqueued(2L);
        List<String> order = new java.util.ArrayList<>();
        EnchantingContinuationReceipt.DispatchCallback callback = (frozen, payload) -> {
            assert frozen == receipt;
            assert frozen.state() == EnchantingContinuationReceipt.State.OFFERED;
            assert "Alice".equals(frozen.dispatchOriginUsername());
            assert payload.dispatchOriginTagged();
            assert "Alice".equals(payload.dispatchOriginUsername());
            order.add(payload.message());
        };
        assert receipt.consumeWakeup();
        callback.onDispatch(receipt, com.player2.playerengine.player2api.Event.InfoMessage
                .originTagged("bounded offer payload", "Alice"));
        order.add("finish");
        assert order.size() == 2;
        assert "bounded offer payload".equals(order.get(0));
        assert "finish".equals(order.get(1));
        assert !receipt.consumeWakeup();
    }

    private static void claimAndTerminalCallbacksAreCasOnce() {
        AtomicInteger callbacks = new AtomicInteger();
        EnchantingContinuationReceipt receipt = newReceipt(
                "0123456789abcdefghijkl", "Alice", outcome -> callbacks.incrementAndGet());
        assert receipt.markDispatched(1L);
        assert receipt.markOfferEnqueued(1L);
        assert receipt.markClaimed();
        assert !receipt.markClaimed();
        assert receipt.markApplying();
        EnchantingOutcome.Message committed =
                EnchantingOutcome.message(EnchantingOutcome.Kind.COMMITTED, 2, 2, 2);
        assert receipt.resolveTerminal(EnchantingContinuationReceipt.State.COMMITTED, committed);
        assert !receipt.resolveTerminal(EnchantingContinuationReceipt.State.COMMITTED, committed);
        assert callbacks.get() == 1;
        assert receipt.callbackResolved();

        AtomicInteger recoveryCallbacks = new AtomicInteger();
        EnchantingContinuationReceipt recovery = newReceipt(
                "ABCDEFGHIJKLMNOPQRSTUV", null, outcome -> recoveryCallbacks.incrementAndGet());
        assert recovery.markDispatched(1L);
        assert recovery.markOfferEnqueued(1L);
        assert recovery.markClaimed();
        assert recovery.markApplying();
        assert recovery.markPreparedDurable();
        assert recovery.markRecoveryPending();
        EnchantingOutcome.Message pending =
                EnchantingOutcome.message(EnchantingOutcome.Kind.RECOVERY_PENDING);
        assert recovery.resolveRecoveryCallback(pending);
        assert recovery.resolveRecoveryCallback(pending);
        assert recovery.state() == EnchantingContinuationReceipt.State.RECOVERY_PENDING;
        assert recoveryCallbacks.get() == 1 : "recovery callback must be one-shot";
    }

    private static void everyTypedOutcomeHasBoundedDualAudienceOutput() {
        for (EnchantingOutcome.Kind kind : EnchantingOutcome.Kind.values()) {
            EnchantingOutcome.Message message = switch (kind) {
                case ROW_UNAVAILABLE -> EnchantingOutcome.message(kind, 1);
                case INSUFFICIENT_LEVEL -> EnchantingOutcome.message(kind, 2, 7);
                case INSUFFICIENT_FUEL, COMMITTED -> EnchantingOutcome.message(kind, 3, 3, 3);
                default -> EnchantingOutcome.message(kind);
            };
            assert message.player() != null;
            assert message.model().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 512;
        }
        EnchantingOutcome.Message syntax = EnchantingOutcome.message(
                EnchantingOutcome.Kind.CHOOSE_SYNTAX_INVALID);
        assert syntax.model().contains("enchant_choose <offer_token> <row_1_to_3>");
        assert syntax.model().contains("current enchanting offer");
        assert EnchantingOutcome.message(EnchantingOutcome.Kind.OFFER_INVALID).model().equals(
                "Enchanting choice rejected: the token is not current or the exact item in its frozen slot, "
                        + "table context, enchantment seed, registry/reload state, companion body, or server "
                        + "no longer matches. Run enchant_preview again.");
    }

    private static void malformedChooseSyntaxIsClassifiedBeforeOfferLookup() {
        String token = "ABCDEFGHIJKLMNOPQRSTUV";
        for (String line : List.of(
                "enchant_choose",
                "enchant_choose 1",
                "enchant_choose " + token + " 1 extra",
                "enchant_choose short 1",
                "enchant_choose " + token + " 0")) {
            AtomicInteger cleanFinish = new AtomicInteger();
            AtomicReference<String> error = new AtomicReference<>();
            try {
                new EnchantChooseCommand(null).run(
                        null, line, cleanFinish::incrementAndGet,
                        failure -> error.set(failure.getMessage()));
            } catch (Exception failure) {
                throw new AssertionError("malformed choose escaped typed command feedback", failure);
            }
            assert cleanFinish.get() == 0 : "malformed choose must use the error path";
            assert error.get() != null
                    && error.get().contains("enchant_choose <offer_token> <row_1_to_3>")
                    && error.get().contains("current enchanting offer")
                    : "malformed choose must be classified before any offer lookup: " + line;
        }
    }

    private static void staleClaimFencesInvalidateOfferOnceWithoutCrossBodyAuthority() {
        MinecraftServer itemServer = detached(MinecraftServer.class);
        PlayerEngineController previewController = claimController(itemServer);
        PlayerEngineController exactController = claimController(itemServer);
        PlayerEngineController foreignController = claimController(detached(MinecraftServer.class));
        EnchantingOfferManager.Admission previewAdmission = fixtureAdmission(itemServer);
        AtomicInteger claimAdmissions = new AtomicInteger();
        EnchantingOfferManager itemManager = new EnchantingOfferManager(
                new EnchantingOfferManager.AdmissionProvider() {
                    @Override
                    public EnchantingOfferManager.Admission admit(PlayerEngineController ignored) {
                        return previewAdmission;
                    }

                    @Override
                    public EnchantingOfferManager.Admission admitClaim(
                            PlayerEngineController ignored, PendingEnchantOffer expectedOffer) {
                        claimAdmissions.incrementAndGet();
                        return EnchantingOfferManager.Admission.rejected(
                                EnchantingOutcome.Kind.OFFER_INVALID);
                    }
                });
        EnchantingReloadGeneration.onServerStarted(itemServer);
        EnchantingOfferManager.BeginResult itemBegin =
                itemManager.beginPreview(previewController, ignored -> { });
        String itemToken = itemBegin.context().token();
        EnchantingOfferManager.PublishResult itemPublished = itemManager.publish(
                itemBegin.context(), fixtureOffer(itemBegin.context().offerGeneration()));
        assert itemManager.dispatch(itemToken, 0L, (receipt, event) -> { });

        EnchantingOfferManager.Claim foreign = itemManager.claim(
                foreignController, itemToken, 1, outcome -> { });
        assert !foreign.accepted() && foreign.validation().kind() == EnchantingOutcome.Kind.OFFER_INVALID;
        assert claimAdmissions.get() == 0 : "foreign body must not reach live claim admission";
        assert itemPublished.offer().receipt().state() == EnchantingContinuationReceipt.State.OFFERED
                : "foreign body must not invalidate another body's offer";

        EnchantingOfferManager.Claim staleItem = itemManager.claim(
                exactController, itemToken, 1, outcome -> { });
        assert !staleItem.accepted()
                && staleItem.validation().kind() == EnchantingOutcome.Kind.OFFER_INVALID;
        assert claimAdmissions.get() == 1;
        assert itemPublished.offer().receipt().state()
                == EnchantingContinuationReceipt.State.INVALIDATED;
        assert itemManager.activeGenerationCount() == 0;
        assert !itemManager.claim(exactController, itemToken, 1, outcome -> { }).accepted()
                : "an authenticated stale-item failure must not be repairable by retry";

        MinecraftServer tableServer = detached(MinecraftServer.class);
        PlayerEngineController tablePreviewController = claimController(tableServer);
        PlayerEngineController tableApplyController = claimController(tableServer);
        EnchantingOfferManager.Admission tablePreviewAdmission = fixtureAdmission(tableServer);
        EnchantingOfferManager.Admission staleTableAdmission = withOfferValidator(
                fixtureAdmission(tableServer), offer -> false);
        EnchantingOfferManager tableManager = new EnchantingOfferManager(
                new EnchantingOfferManager.AdmissionProvider() {
                    @Override
                    public EnchantingOfferManager.Admission admit(PlayerEngineController ignored) {
                        return tablePreviewAdmission;
                    }

                    @Override
                    public EnchantingOfferManager.Admission admitClaim(
                            PlayerEngineController ignored, PendingEnchantOffer expectedOffer) {
                        return staleTableAdmission;
                    }
                });
        EnchantingReloadGeneration.onServerStarted(tableServer);
        EnchantingOfferManager.BeginResult tableBegin =
                tableManager.beginPreview(tablePreviewController, ignored -> { });
        String tableToken = tableBegin.context().token();
        EnchantingOfferManager.PublishResult tablePublished = tableManager.publish(
                tableBegin.context(), fixtureOffer(tableBegin.context().offerGeneration()));
        assert tableManager.dispatch(tableToken, 0L, (receipt, event) -> { });
        EnchantingOfferManager.Claim staleTable = tableManager.claim(
                tableApplyController, tableToken, 1, outcome -> { });
        assert !staleTable.accepted()
                && staleTable.validation().kind() == EnchantingOutcome.Kind.TABLE_CHANGED;
        assert tablePublished.offer().receipt().state()
                == EnchantingContinuationReceipt.State.INVALIDATED;
        assert tableManager.activeGenerationCount() == 0;
        assert !tableManager.claim(tableApplyController, tableToken, 1, outcome -> { }).accepted()
                : "an authenticated stale-table failure must not be repairable by retry";
    }

    /** Manager-level lifecycle fixture using detached controller/server identities only. */
    private static void managerReplacementDispatchFailureAndTeardown() {
        MinecraftServer server = detached(MinecraftServer.class);
        PlayerEngineController controller = detached(PlayerEngineController.class);
        EnchantingOfferManager manager = newManager(server);
        EnchantingOfferManager.BeginResult first = manager.beginPreview(controller, ignored -> { });
        assert first.accepted();
        String token = first.context().token();
        EnchantingOfferManager.PublishResult published = manager.publish(
                first.context(), fixtureOffer(first.context().offerGeneration()));
        assert published.accepted();
        assert manager.dispatch(token, 0L, (receipt, event) -> { });
        assert published.offer().receipt().state() == EnchantingContinuationReceipt.State.OFFERED;
        EnchantingOfferManager.BeginResult replacement = manager.beginPreview(controller, ignored -> { });
        assert replacement.accepted();
        assert published.offer().receipt().state() == EnchantingContinuationReceipt.State.INVALIDATED;
        assert manager.activeGenerationCount() == 1;
        assert !manager.dispatch(token, 1L, (receipt, event) -> {
            throw new AssertionError("replaced token must not dispatch");
        });

        EnchantingOfferManager reloadManager = newManager(server);
        EnchantingOfferManager.BeginResult reloadBegin = reloadManager.beginPreview(controller, ignored -> { });
        EnchantingOfferManager.PublishResult reloadPublish = reloadManager.publish(
                reloadBegin.context(), fixtureOffer(reloadBegin.context().offerGeneration()));
        reloadManager.invalidateForReload(server);
        assert reloadPublish.offer().receipt().state() == EnchantingContinuationReceipt.State.INVALIDATED;
        assert reloadManager.activeGenerationCount() == 0 : "reload must release every old offer";

        EnchantingOfferManager previewFailureManager = newManager(server, true);
        EnchantingOfferManager.BeginResult previewFailure =
                previewFailureManager.beginPreview(controller, ignored -> { });
        EnchantingOfferManager.PublishResult failedPreview = previewFailureManager.publish(
                previewFailure.context(), fixtureOffer(previewFailure.context().offerGeneration()));
        assert !failedPreview.accepted() : "preview callback failure must reject publication";
        assert previewFailure.context().receipt().state()
                == EnchantingContinuationReceipt.State.ABANDONED;
        assert previewFailureManager.activeGenerationCount() == 0;

        EnchantingOfferManager.PublishResult failedPublish = manager.publish(
                replacement.context(), fixtureOffer(replacement.context().offerGeneration()));
        assert failedPublish.accepted();
        String failedToken = replacement.context().token();
        assert !manager.dispatch(failedToken, 1L, (receipt, event) -> {
            throw new IllegalStateException("dispatch fixture");
        });
        assert failedPublish.offer().receipt().state() == EnchantingContinuationReceipt.State.ABANDONED;
        assert manager.activeGenerationCount() == 0;

        java.util.concurrent.atomic.AtomicLong delayedClock =
                new java.util.concurrent.atomic.AtomicLong(10L);
        EnchantingOfferManager delayedManager = newManager(
                server, false, delayedClock::get);
        EnchantingOfferManager.BeginResult delayed = delayedManager.beginPreview(controller, ignored -> { });
        EnchantingOfferManager.PublishResult delayedPublish = delayedManager.publish(
                delayed.context(), fixtureOffer(delayed.context().offerGeneration()));
        String delayedToken = delayed.context().token();
        assert delayedManager.dispatch(delayedToken, 10L, (receipt, event) -> { });
        delayedManager.tick(server, 6009L);
        assert delayedManager.activeGenerationCount() == 1;
        delayedManager.tick(server, 6010L);
        assert delayedManager.activeGenerationCount() == 0;
        assert delayedPublish.offer().receipt().state() == EnchantingContinuationReceipt.State.EXPIRED;

        EnchantingOfferManager preparedManager = newManager(server);
        EnchantingOfferManager.BeginResult prepared = preparedManager.beginPreview(controller, ignored -> { });
        EnchantingOfferManager.PublishResult preparedPublish = preparedManager.publish(
                prepared.context(), fixtureOffer(prepared.context().offerGeneration()));
        String preparedToken = prepared.context().token();
        assert preparedManager.dispatch(preparedToken, 20L, (receipt, event) -> { });
        PendingEnchantOffer offer = preparedPublish.offer();
        assert offer.receipt().markClaimed();
        preparedManager.tick(server, 100L);
        assert preparedManager.activeGenerationCount() == 1
                : "a claimed data-only receipt must not be expired by the offer tick";
        assert preparedManager.markApplying(offer);
        assert preparedManager.markApplying(offer) : "resume must not consume APPLYING CAS twice";
        assert preparedManager.markPrepared(offer);
        assert preparedManager.markPrepared(offer) : "prepared boundary must be idempotent";
        assert offer.isSameBody(server, offer.bodyUuid());
        assert !offer.isSameBody(server, UUID.randomUUID()) : "a different body cannot claim this offer";
        preparedManager.teardown(server);
        assert preparedManager.activeGenerationCount() == 0;
        assert offer.receipt().state() == EnchantingContinuationReceipt.State.RECOVERY_PENDING;

        EnchantingOfferManager committedManager = newManager(server);
        EnchantingOfferManager.BeginResult committed = committedManager.beginPreview(controller, ignored -> { });
        EnchantingOfferManager.PublishResult committedPublish = committedManager.publish(
                committed.context(), fixtureOffer(committed.context().offerGeneration()));
        assert committedManager.dispatch(committed.context().token(), 30L, (receipt, event) -> { });
        PendingEnchantOffer committedOffer = committedPublish.offer();
        assert committedOffer.receipt().markClaimed();
        assert committedManager.markApplying(committedOffer);
        assert committedManager.markPrepared(committedOffer);
        assert committedManager.complete(committedOffer, EnchantingOutcome.Kind.COMMITTED, 1, 1);
        assert committedOffer.receipt().state() == EnchantingContinuationReceipt.State.COMMITTED;
        assert committedManager.activeGenerationCount() == 0;

        try {
            Method claim = EnchantingOfferManager.AdmissionProvider.class.getDeclaredMethod(
                    "admitClaim", PlayerEngineController.class, PendingEnchantOffer.class);
            assert claim.getParameterCount() == 2 : "claim admission must bind one exact offer";
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("claim admission binding missing", failure);
        }
        EnchantingReloadGeneration.resetForTests();
    }

    private static void dataOnlyOfferUsesReceiptExpiryAndFreshApplyCopy() {
        MinecraftServer server = detached(MinecraftServer.class);
        AtomicLong clock = new AtomicLong();
        EnchantingOfferManager manager = newManager(server, false, clock::get);
        EnchantingOfferManager.BeginResult begin = manager.beginPreview(
                detached(PlayerEngineController.class), ignored -> { });
        EnchantingOfferManager.PublishResult published = manager.publish(
                begin.context(), fixtureOffer(begin.context().offerGeneration()));
        assert published.accepted();
        assert manager.dispatch(begin.context().token(), 100L, (receipt, event) -> { });
        clock.set(1500L); // past 1200 physical preview ticks, before 6000 offer expiry
        manager.tick(server, 1500L);
        assert manager.activeGenerationCount() == 1
                : "the data-only offer must use receipt expiry, not the preview deadline";
        PendingEnchantOffer claimedCopy = published.offer().withApplyDeadline(1500L);
        assert claimedCopy != published.offer();
        assert published.offer().applyDeadlineTick() == -1L;
        assert claimedCopy.applyDeadlineTick() == 2700L;
        assert claimedCopy.receipt() == published.offer().receipt();
        clock.set(6100L);
        manager.tick(server, 6100L);
        assert manager.activeGenerationCount() == 0;
    }

    private static void terminalCallbackSeesReleasedAuthority() {
        MinecraftServer server = detached(MinecraftServer.class);
        EnchantingOfferManager manager = newManager(server);
        EnchantingOfferManager.BeginResult begin = manager.beginPreview(
                detached(PlayerEngineController.class), ignored -> { });
        EnchantingOfferManager.PublishResult published = manager.publish(
                begin.context(), fixtureOffer(begin.context().offerGeneration()));
        assert manager.dispatch(begin.context().token(), 0L, (receipt, event) -> { });
        PendingEnchantOffer offer = published.offer();
        assert offer.receipt().markClaimed();
        AtomicInteger activeDuringCallback = new AtomicInteger(-1);
        AtomicReference<EnchantingContinuationReceipt.State> stateDuringCallback = new AtomicReference<>();
        assert offer.receipt().installTerminalCallback(outcome -> {
            activeDuringCallback.set(manager.activeGenerationCount());
            stateDuringCallback.set(offer.state());
        });
        assert manager.abortApply(offer, EnchantingOutcome.Kind.CANCELLED, 0, 0, 0);
        assert activeDuringCallback.get() == 0;
        assert stateDuringCallback.get() == EnchantingContinuationReceipt.State.ABANDONED;
    }

    private static void serverAndBodyLifecycleAreExact() {
        MinecraftServer server = detached(MinecraftServer.class);
        MinecraftServer otherServer = detached(MinecraftServer.class);
        PlayerEngineController controller = detached(PlayerEngineController.class);
        EnchantingOfferManager manager = newManager(server);
        EnchantingOfferManager.BeginResult begin = manager.beginPreview(controller, ignored -> { });
        EnchantingOfferManager.PublishResult published = manager.publish(
                begin.context(), fixtureOffer(begin.context().offerGeneration()));
        assert published.accepted();
        assert manager.dispatch(begin.context().token(), 0L, (receipt, event) -> { });
        manager.tick(otherServer, 7000L);
        manager.teardown(otherServer);
        manager.teardownBody(server, UUID.randomUUID());
        assert manager.activeGenerationCount() == 1
                : "wrong-server tick/stop and wrong-body teardown must not release this offer";
        manager.teardownBody(server, published.offer().bodyUuid());
        assert manager.activeGenerationCount() == 0;
        assert published.offer().receipt().state() == EnchantingContinuationReceipt.State.ABANDONED;
    }

    private static void committedPresentationFailureReachesTerminalOutcome() {
        MinecraftServer server = detached(MinecraftServer.class);
        EnchantingOfferManager manager = newManagerWithReleaseFailure(server);
        PlayerEngineController controller = detached(PlayerEngineController.class);
        EnchantingOfferManager.BeginResult begin = manager.beginPreview(controller, ignored -> { });
        EnchantingOfferManager.PublishResult published = manager.publish(
                begin.context(), fixtureOffer(begin.context().offerGeneration()));
        assert published.accepted();
        assert manager.dispatch(begin.context().token(), 10L, (receipt, event) -> { });
        PendingEnchantOffer offer = published.offer();
        assert offer.receipt().markClaimed();
        assert manager.markApplying(offer);
        assert manager.markPrepared(offer);
        AtomicReference<EnchantingOutcome.Message> terminal = new AtomicReference<>();
        assert offer.receipt().installTerminalCallback(terminal::set);
        assert manager.complete(offer, EnchantingOutcome.Kind.COMMITTED, 1, 1);
        assert terminal.get() != null
                && terminal.get().kind() == EnchantingOutcome.Kind.COMMITTED_VISUAL_DEGRADED;
    }

    private static void admissionAndClockFailuresAreTyped() {
        MinecraftServer server = detached(MinecraftServer.class);
        PlayerEngineController controller = detached(PlayerEngineController.class);
        EnchantingOfferManager throwingProvider = new EnchantingOfferManager(ignored -> {
            throw new IllegalStateException("provider fixture");
        });
        EnchantingOfferManager.BeginResult providerFailure = throwingProvider.beginPreview(controller, ignored -> { });
        assert !providerFailure.accepted();
        assert providerFailure.rejection().kind() == EnchantingOutcome.Kind.STATE_UNAVAILABLE;

        EnchantingOfferManager nullAdmission = new EnchantingOfferManager(ignored -> null);
        EnchantingOfferManager.BeginResult nullResult = nullAdmission.beginPreview(controller, ignored -> { });
        assert !nullResult.accepted();
        assert nullResult.rejection().kind() == EnchantingOutcome.Kind.STATE_UNAVAILABLE;

        EnchantingOfferManager clockFailure = newManager(server, false, () -> {
            throw new IllegalStateException("clock fixture");
        });
        EnchantingOfferManager.BeginResult begin = clockFailure.beginPreview(controller, ignored -> { });
        assert begin.accepted();
        EnchantingOfferManager.PublishResult publish = clockFailure.publish(
                begin.context(), fixtureOffer(begin.context().offerGeneration()));
        assert !publish.accepted();
        assert publish.outcome().kind() == EnchantingOutcome.Kind.STATE_UNAVAILABLE;
        assert begin.context().receipt().state() == EnchantingContinuationReceipt.State.ABANDONED;
        assert clockFailure.activeGenerationCount() == 0;
    }

    private static void persistedWorldAgeDrivesDispatchDeadlines() {
        MinecraftServer server = detached(MinecraftServer.class);
        AtomicLong worldAge = new AtomicLong(0L);
        EnchantingOfferManager manager = newManager(server, false, worldAge::get);
        PlayerEngineController controller = detached(PlayerEngineController.class);
        EnchantingOfferManager.BeginResult begin = manager.beginPreview(controller, ignored -> { });
        EnchantingOfferManager.PublishResult published = manager.publish(
                begin.context(), fixtureOffer(begin.context().offerGeneration()));
        worldAge.set(1000L);
        assert manager.dispatch(begin.context().token(), 0L, (receipt, event) -> { });
        assert published.offer().receipt().dispatchedTick() == 1000L
                : "dispatch must use persisted world age, not the caller's restart-local hint";
        assert published.offer().receipt().expiryTick() == 7000L;
        manager.tick(server, 6999L);
        assert manager.activeGenerationCount() == 1;
        manager.tick(server, 7000L);
        assert manager.activeGenerationCount() == 0;
    }

    private static void claimUsesFreshAdmissionAndTypedFailurePaths() {
        MinecraftServer server = detached(MinecraftServer.class);
        PlayerEngineController previewController = claimController(server);
        PlayerEngineController applyController = claimController(server);
        EnchantingOfferManager.Admission previewAdmission =
                fixtureAdmission(server, false, () -> 0L, false);
        AtomicLong claimClock = new AtomicLong(100L);
        EnchantingOfferManager.Admission baseClaimAdmission =
                fixtureAdmission(server, false, claimClock::get, false);
        AtomicReference<PlayerEngineController> committedController = new AtomicReference<>();
        AtomicReference<PlayerEngineController> recoveryController = new AtomicReference<>();
        final EnchantingOfferManager.Admission claimAdmission = withApplyPort(
                baseClaimAdmission, trackingApplyPort(
                        baseClaimAdmission.applyPort(), committedController, recoveryController));
        AtomicReference<PendingEnchantOffer> expectedOffer = new AtomicReference<>();
        EnchantingOfferManager.AdmissionProvider provider = new EnchantingOfferManager.AdmissionProvider() {
            @Override
            public EnchantingOfferManager.Admission admit(PlayerEngineController ignored) {
                return previewAdmission;
            }

            @Override
            public EnchantingOfferManager.Admission admitClaim(
                    PlayerEngineController ignored, PendingEnchantOffer expected) {
                expectedOffer.set(expected);
                return claimAdmission;
            }
        };
        EnchantingReloadGeneration.onServerStarted(server);
        EnchantingOfferManager manager = new EnchantingOfferManager(provider);
        EnchantingOfferManager.BeginResult begin = manager.beginPreview(previewController, ignored -> { });
        String token = begin.context().token();
        EnchantingOfferManager.PublishResult published = manager.publish(
                begin.context(), resourceShortFixtureOffer(begin.context().offerGeneration()));
        assert published.outcome().kind() == EnchantingOutcome.Kind.PREVIEW_READY
                : "resource-short generated rows must not be misreported as absent offers";
        assert manager.dispatch(token, 0L, (receipt, event) -> { });
        assert published.offer().offer().row(1).generated();
        assert !published.offer().offer().row(1).selectable()
                : "preview-time XP/lapis shortage is advisory, not row identity";
        EnchantingOfferManager.Claim accepted = manager.claim(
                applyController, token, 1, outcome -> { });
        assert accepted.accepted() : "a generated row must remain claimable after resources improve: "
                + accepted.validation().kind();
        assert accepted.admission() == claimAdmission
                : "claim must retain the distinct fresh admission, not preview authority";
        assert expectedOffer.get() == published.offer();
        assert accepted.offer().applyDeadlineTick() == 1300L
                : "claim clock must seed the fresh 1200-tick apply copy";
        assert manager.markApplying(accepted.offer());
        assert manager.markPrepared(accepted.offer());
        assert manager.complete(accepted.offer(), EnchantingOutcome.Kind.COMMITTED, 1, 1);
        assert committedController.get() == applyController
                : "committed presentation must use the claim-time controller";

        EnchantingOfferManager.BeginResult unavailableBegin =
                manager.beginPreview(previewController, ignored -> { });
        String unavailableToken = unavailableBegin.context().token();
        EnchantingOfferManager.PublishResult unavailablePublished = manager.publish(
                unavailableBegin.context(), unavailableFirstFixtureOffer(
                        unavailableBegin.context().offerGeneration()));
        assert unavailablePublished.accepted();
        assert manager.dispatch(unavailableToken, 101L, (receipt, event) -> { });
        EnchantingOfferManager.Claim unavailableClaim = manager.claim(
                applyController, unavailableToken, 1, outcome -> { });
        assert !unavailableClaim.accepted();
        assert unavailableClaim.validation().kind() == EnchantingOutcome.Kind.ROW_UNAVAILABLE
                : "a row with no generated clue must remain unclaimable";
        assert unavailablePublished.offer().receipt().state()
                == EnchantingContinuationReceipt.State.OFFERED
                : "no-generated row rejection must not consume the receipt claim CAS";

        MinecraftServer recoveryServer = detached(MinecraftServer.class);
        PlayerEngineController recoveryPreviewController = claimController(recoveryServer);
        PlayerEngineController recoveryApplyController = claimController(recoveryServer);
        EnchantingOfferManager.Admission recoveryPreview =
                fixtureAdmission(recoveryServer, false, () -> 0L, false);
        EnchantingOfferManager.Admission baseRecoveryClaim =
                fixtureAdmission(recoveryServer, false, () -> 200L, false);
        AtomicReference<PlayerEngineController> recoverySink = new AtomicReference<>();
        final EnchantingOfferManager.Admission recoveryClaim = withApplyPort(
                baseRecoveryClaim, trackingApplyPort(
                        baseRecoveryClaim.applyPort(), null, recoverySink));
        EnchantingReloadGeneration.onServerStarted(recoveryServer);
        EnchantingOfferManager recoveryManager = new EnchantingOfferManager(
                new EnchantingOfferManager.AdmissionProvider() {
                    @Override
                    public EnchantingOfferManager.Admission admit(PlayerEngineController ignored) {
                        return recoveryPreview;
                    }

                    @Override
                    public EnchantingOfferManager.Admission admitClaim(
                            PlayerEngineController ignored, PendingEnchantOffer expected) {
                        return recoveryClaim;
                    }
                });
        EnchantingOfferManager.BeginResult recoveryBegin =
                recoveryManager.beginPreview(recoveryPreviewController, ignored -> { });
        String recoveryToken = recoveryBegin.context().token();
        EnchantingOfferManager.PublishResult recoveryPublish = recoveryManager.publish(
                recoveryBegin.context(), fixtureOffer(recoveryBegin.context().offerGeneration()));
        assert recoveryManager.dispatch(recoveryToken, 0L, (receipt, event) -> { });
        EnchantingOfferManager.Claim recoveryClaimed = recoveryManager.claim(
                recoveryApplyController, recoveryToken, 1, outcome -> { });
        assert recoveryClaimed.accepted();
        assert recoveryManager.markApplying(recoveryClaimed.offer());
        assert recoveryManager.markPrepared(recoveryClaimed.offer());
        assert recoveryManager.complete(
                recoveryClaimed.offer(), EnchantingOutcome.Kind.RECOVERY_PENDING, 1, 1);
        assert recoverySink.get() == recoveryApplyController
                : "recovery notification must use the claim-time controller";

        MinecraftServer throwingServer = detached(MinecraftServer.class);
        PlayerEngineController throwingPreviewController = claimController(throwingServer);
        PlayerEngineController throwingApplyController = claimController(throwingServer);
        EnchantingOfferManager.Admission throwingPreview =
                fixtureAdmission(throwingServer, false, () -> 0L, false);
        EnchantingReloadGeneration.onServerStarted(throwingServer);
        EnchantingOfferManager throwingManager = new EnchantingOfferManager(
                new EnchantingOfferManager.AdmissionProvider() {
                    @Override
                    public EnchantingOfferManager.Admission admit(PlayerEngineController ignored) {
                        return throwingPreview;
                    }

                    @Override
                    public EnchantingOfferManager.Admission admitClaim(
                            PlayerEngineController ignored, PendingEnchantOffer expected) {
                        throw new IllegalStateException("claim admission fixture");
                    }
                });
        EnchantingOfferManager.BeginResult throwingBegin =
                throwingManager.beginPreview(throwingPreviewController, ignored -> { });
        String throwingToken = throwingBegin.context().token();
        EnchantingOfferManager.PublishResult throwingPublish = throwingManager.publish(
                throwingBegin.context(), fixtureOffer(throwingBegin.context().offerGeneration()));
        assert throwingManager.dispatch(throwingToken, 0L, (receipt, event) -> { });
        EnchantingOfferManager.Claim providerFailure = throwingManager.claim(
                throwingApplyController, throwingToken, 1, outcome -> { });
        assert !providerFailure.accepted();
        assert providerFailure.validation().kind() == EnchantingOutcome.Kind.STATE_UNAVAILABLE;
        assert throwingPublish.offer().receipt().state() == EnchantingContinuationReceipt.State.ABANDONED;

        MinecraftServer clockServer = detached(MinecraftServer.class);
        PlayerEngineController clockPreviewController = claimController(clockServer);
        PlayerEngineController clockApplyController = claimController(clockServer);
        EnchantingOfferManager.Admission clockPreview =
                fixtureAdmission(clockServer, false, () -> 0L, false);
        EnchantingOfferManager.Admission clockClaim =
                fixtureAdmission(clockServer, false, () -> { throw new IllegalStateException("claim clock fixture"); }, false);
        EnchantingReloadGeneration.onServerStarted(clockServer);
        EnchantingOfferManager clockManager = new EnchantingOfferManager(
                new EnchantingOfferManager.AdmissionProvider() {
                    @Override
                    public EnchantingOfferManager.Admission admit(PlayerEngineController ignored) {
                        return clockPreview;
                    }

                    @Override
                    public EnchantingOfferManager.Admission admitClaim(
                            PlayerEngineController ignored, PendingEnchantOffer expected) {
                        return clockClaim;
                    }
                });
        EnchantingOfferManager.BeginResult clockBegin =
                clockManager.beginPreview(clockPreviewController, ignored -> { });
        String clockToken = clockBegin.context().token();
        EnchantingOfferManager.PublishResult clockPublish = clockManager.publish(
                clockBegin.context(), fixtureOffer(clockBegin.context().offerGeneration()));
        assert clockManager.dispatch(clockToken, 0L, (receipt, event) -> { });
        EnchantingOfferManager.Claim clockFailure = clockManager.claim(
                clockApplyController, clockToken, 1, outcome -> { });
        assert !clockFailure.accepted();
        assert clockFailure.validation().kind() == EnchantingOutcome.Kind.STATE_UNAVAILABLE;
        assert clockPublish.offer().receipt().state() == EnchantingContinuationReceipt.State.ABANDONED;
    }

    private static EnchantingOfferManager newManager(MinecraftServer server) {
        return newManager(server, false);
    }

    private static EnchantingOfferManager newManager(MinecraftServer server, boolean previewFailure) {
        return newManager(server, previewFailure, () -> 0L);
    }

    private static EnchantingOfferManager newManager(
            MinecraftServer server, boolean previewFailure, java.util.function.LongSupplier clock) {
        EnchantingOfferManager.Admission admission = fixtureAdmission(server, previewFailure, clock, false);
        EnchantingOfferManager.AdmissionProvider provider = new EnchantingOfferManager.AdmissionProvider() {
            @Override
            public EnchantingOfferManager.Admission admit(PlayerEngineController controller) {
                return admission;
            }

            @Override
            public EnchantingOfferManager.Admission admitClaim(
                    PlayerEngineController controller, PendingEnchantOffer expectedOffer) {
                return admission;
            }
        };
        com.player2.playerengine.enchanting.EnchantingReloadGeneration.onServerStarted(server);
        return new EnchantingOfferManager(provider);
    }

    private static EnchantingOfferManager newManagerWithReleaseFailure(MinecraftServer server) {
        EnchantingOfferManager.Admission admission = fixtureAdmission(server, false, () -> 0L, true);
        EnchantingOfferManager.AdmissionProvider provider = new EnchantingOfferManager.AdmissionProvider() {
            @Override public EnchantingOfferManager.Admission admit(PlayerEngineController controller) {
                return admission;
            }
            @Override public EnchantingOfferManager.Admission admitClaim(
                    PlayerEngineController controller, PendingEnchantOffer expectedOffer) {
                return admission;
            }
        };
        com.player2.playerengine.enchanting.EnchantingReloadGeneration.onServerStarted(server);
        return new EnchantingOfferManager(provider);
    }

    private static EnchantingOfferManager.Admission fixtureAdmission(MinecraftServer server) {
        return fixtureAdmission(server, false);
    }

    private static EnchantingOfferManager.Admission fixtureAdmission(
            MinecraftServer server, boolean previewFailure) {
        return fixtureAdmission(server, previewFailure, () -> 0L);
    }

    private static EnchantingOfferManager.Admission fixtureAdmission(
            MinecraftServer server, boolean previewFailure, java.util.function.LongSupplier clock) {
        return fixtureAdmission(server, previewFailure, clock, false);
    }

    private static EnchantingOfferManager.Admission fixtureAdmission(
            MinecraftServer server, boolean previewFailure,
            java.util.function.LongSupplier clock, boolean presentationFailure) {
        UUID stateGeneration = FIXTURE_STATE_GENERATION;
        CompanionEnchantingSnapshot snapshot = new CompanionEnchantingSnapshot(
                CompanionEnchantingSnapshot.Availability.AVAILABLE,
                stateGeneration, 0L, 30, 1);
        CompanionEnchantingStatePort statePort = new CompanionEnchantingStatePort() {
            @Override
            public CompanionEnchantingSnapshot snapshot() { return snapshot; }

            @Override
            public com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitResult commit(
                    com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitRequest request) {
                return com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitResult
                        .committed(request.transactionId(), 1L, 1);
            }
        };
        EnchantingOfferManager.OfferValidator validator = offer -> true;
        EnchantingOfferManager.EnchantingPreviewPort preview = new EnchantingOfferManager.EnchantingPreviewPort() {
            @Override public EnchantPreviewTask createTask(PlayerEngineController owner,
                                                            EnchantingOfferManager.PreviewContext context) { return null; }
            @Override public void onPreviewPublished(PlayerEngineController owner,
                                                     PendingEnchantOffer offer,
                                                     EnchantingOutcome.Message outcome) {
                if (previewFailure) throw new IllegalStateException("preview fixture");
            }
        };
        EnchantingOfferManager.EnchantingApplyPort apply = new EnchantingOfferManager.EnchantingApplyPort() {
            @Override public EnchantApplyTask createTask(PlayerEngineController owner,
                                                         EnchantingOfferManager.Claim claim) { return null; }
            @Override public void onRecoveryPending(PlayerEngineController owner,
                                                    PendingEnchantOffer offer,
                                                    EnchantingOutcome.Message outcome) { }
            @Override public EnchantingOutcome.Message onCommitted(PlayerEngineController owner,
                                                                   PendingEnchantOffer offer,
                                                                   EnchantingOutcome.Message outcome) {
                if (presentationFailure) throw new IllegalStateException("presentation fixture");
                return outcome;
            }
        };
        return new EnchantingOfferManager.Admission(
                "enchanting:minecraft:overworld:00000000-0000-0000-0000-000000000001:char",
                server, UUID.fromString("00000000-0000-0000-0000-000000000001"), "char",
                 UUID.fromString("00000000-0000-0000-0000-000000000002"), Level.OVERWORLD,
                 new BlockPos(0, 64, 0), 0, new ItemStack(Items.DIAMOND_SWORD), 1L, 0L,
                 statePort, snapshot, fixturePlatform(), () -> clock.getAsLong(), validator,
                 null, preview, apply, null);
    }

    private static EnchantingOffer fixtureOffer(UUID generation) {
        EnchantingHiddenDigest digest = zeroDigest();
        EnchantingContextFingerprint fingerprint = EnchantingContextFingerprint.capture(List.of(), 0.0F);
        return new EnchantingOffer(generation, FIXTURE_STATE_GENERATION, Level.OVERWORLD,
                new BlockPos(0, 64, 0), 0, new ItemStack(Items.DIAMOND_SWORD), 1, 1L,
                3, 3,
                fingerprint, digest, List.of(
                        new EnchantingOfferRow(1, 1, 1, true, "minecraft:sharpness", 1, digest),
                        new EnchantingOfferRow(2, 2, 2, true, "minecraft:sharpness", 1, digest),
                        new EnchantingOfferRow(3, 3, 3, true, "minecraft:sharpness", 1, digest)));
    }

    private static EnchantingOffer resourceShortFixtureOffer(UUID generation) {
        EnchantingHiddenDigest digest = zeroDigest();
        EnchantingContextFingerprint fingerprint = EnchantingContextFingerprint.capture(List.of(), 0.0F);
        return new EnchantingOffer(generation, FIXTURE_STATE_GENERATION, Level.OVERWORLD,
                new BlockPos(0, 64, 0), 0, new ItemStack(Items.DIAMOND_SWORD), 1, 1L,
                0, 0, fingerprint, digest, List.of(
                new EnchantingOfferRow(1, 1, 1, false, "minecraft:sharpness", 1, digest),
                EnchantingOfferRow.unavailable(2, 0, digest),
                EnchantingOfferRow.unavailable(3, 0, digest)));
    }

    private static EnchantingOffer unavailableFirstFixtureOffer(UUID generation) {
        EnchantingHiddenDigest digest = zeroDigest();
        EnchantingContextFingerprint fingerprint = EnchantingContextFingerprint.capture(List.of(), 0.0F);
        return new EnchantingOffer(generation, FIXTURE_STATE_GENERATION, Level.OVERWORLD,
                new BlockPos(0, 64, 0), 0, new ItemStack(Items.DIAMOND_SWORD), 1, 1L,
                30, 3, fingerprint, digest, List.of(
                EnchantingOfferRow.unavailable(1, 0, digest),
                new EnchantingOfferRow(2, 2, 2, true, "minecraft:sharpness", 1, digest),
                new EnchantingOfferRow(3, 3, 3, true, "minecraft:sharpness", 1, digest)));
    }

    private static EnchantingPlatform fixturePlatform() {
        return new EnchantingPlatform() {
            @Override public ShelfObservation observeShelf(ServerLevel level, BlockPos table, BlockPos offset) {
                return new ShelfObservation(offset, ResourceLocation.withDefaultNamespace("air"), "",
                        ResourceLocation.withDefaultNamespace("air"), "", false, 0.0F);
            }
            @Override public int getEnchantmentCost(RandomSource random, int row, int power, ItemStack stack) { return 1; }
            @Override public int onEnchantmentLevelSet(ServerLevel level, BlockPos table, int row,
                                                        int power, ItemStack stack, int preHookCost) { return preHookCost; }
            @Override public List<EnchantmentCandidate> candidates(ServerLevel level, ItemStack stack) { return List.of(); }
            @Override public ItemStack applyEnchantments(ItemStack detached, List<EnchantmentInstance> enchantments) {
                return detached.copyWithCount(1);
            }
            @Override public boolean isEnchantingFuel(ItemStack stack) { return stack != null && stack.is(Items.LAPIS_LAZULI); }
        };
    }

    private static EnchantingOfferManager.Admission withApplyPort(
            EnchantingOfferManager.Admission source,
            EnchantingOfferManager.EnchantingApplyPort applyPort) {
        return new EnchantingOfferManager.Admission(
                source.canonicalKey(), source.server(), source.ownerUuid(), source.characterId(),
                source.bodyUuid(), source.dimension(), source.origin(), source.targetSlot(),
                source.targetStack(), source.reloadGeneration(), source.nowTick(), source.statePort(),
                source.snapshot(), source.platform(), source.clock(), source.offerValidator(),
                source.dispatchOriginUsername(), source.previewPort(), applyPort, source.rejection());
    }

    private static EnchantingOfferManager.Admission withOfferValidator(
            EnchantingOfferManager.Admission source,
            EnchantingOfferManager.OfferValidator validator) {
        return new EnchantingOfferManager.Admission(
                source.canonicalKey(), source.server(), source.ownerUuid(), source.characterId(),
                source.bodyUuid(), source.dimension(), source.origin(), source.targetSlot(),
                source.targetStack(), source.reloadGeneration(), source.nowTick(), source.statePort(),
                source.snapshot(), source.platform(), source.clock(), validator,
                source.dispatchOriginUsername(), source.previewPort(), source.applyPort(), source.rejection());
    }

    private static EnchantingOfferManager.EnchantingApplyPort trackingApplyPort(
            EnchantingOfferManager.EnchantingApplyPort delegate,
            AtomicReference<PlayerEngineController> committedController,
            AtomicReference<PlayerEngineController> recoveryController) {
        return new EnchantingOfferManager.EnchantingApplyPort() {
            @Override
            public EnchantApplyTask createTask(
                    PlayerEngineController owner, EnchantingOfferManager.Claim claim) {
                return delegate.createTask(owner, claim);
            }

            @Override
            public void onRecoveryPending(
                    PlayerEngineController owner, PendingEnchantOffer offer,
                    EnchantingOutcome.Message outcome) {
                if (recoveryController != null) recoveryController.set(owner);
                delegate.onRecoveryPending(owner, offer, outcome);
            }

            @Override
            public EnchantingOutcome.Message onCommitted(
                    PlayerEngineController owner, PendingEnchantOffer offer,
                    EnchantingOutcome.Message outcome) {
                if (committedController != null) committedController.set(owner);
                return delegate.onCommitted(owner, offer, outcome);
            }

            @Override
            public void startApplyLease(PlayerEngineController owner, PendingEnchantOffer offer) {
                delegate.startApplyLease(owner, offer);
            }

            @Override
            public boolean stopApplyLease(PlayerEngineController owner, PendingEnchantOffer offer) {
                return delegate.stopApplyLease(owner, offer);
            }
        };
    }

    private static PlayerEngineController claimController(MinecraftServer server) {
        ServerLevel world = detached(ServerLevel.class);
        putObject(world, ServerLevel.class, "server", server);
        putObject(world, Level.class, "dimension", Level.OVERWORLD);
        LivingEntity entity = detached(ClaimFixtureEntity.class);
        ClaimFixtureController controller = detached(ClaimFixtureController.class);
        CLAIM_AUTHORITIES.put(controller, new ClaimFixtureAuthority(world, entity));
        return controller;
    }

    private static void putObject(Object target, Class<?> owner, String fieldName, Object value) {
        try {
            Field field = owner.getDeclaredField(fieldName);
            field.setAccessible(true);
            Field unsafeField = Unsafe.class.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            Unsafe unsafe = (Unsafe) unsafeField.get(null);
            unsafe.putObject(target, unsafe.objectFieldOffset(field), value);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("fixture authority binding unavailable", failure);
        }
    }

    private static final class ClaimFixtureController extends PlayerEngineController {
        private ClaimFixtureController() {
            super(null, null, null, null);
        }

        @Override
        public ServerLevel getWorld() {
            return CLAIM_AUTHORITIES.get(this).world();
        }

        @Override
        public LivingEntity getEntity() {
            return CLAIM_AUTHORITIES.get(this).entity();
        }
    }

    private record ClaimFixtureAuthority(ServerLevel world, LivingEntity entity) {
    }

    private static final class ClaimFixtureEntity extends LivingEntity {
        private ClaimFixtureEntity() {
            super(null, null);
        }

        @Override
        public Iterable<ItemStack> getArmorSlots() {
            return List.of();
        }

        @Override
        public ItemStack getItemBySlot(EquipmentSlot slot) {
            return ItemStack.EMPTY;
        }

        @Override
        public void setItemSlot(EquipmentSlot slot, ItemStack stack) {
        }

        @Override
        public HumanoidArm getMainArm() {
            return HumanoidArm.RIGHT;
        }

        @Override
        public UUID getUUID() {
            return FIXTURE_BODY_UUID;
        }

        @Override
        public boolean isAlive() {
            return true;
        }
    }

    private static <T> T detached(Class<T> type) {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            Class<?> allocationType = type == MinecraftServer.class
                    ? net.minecraft.server.dedicated.DedicatedServer.class
                    : type;
            return type.cast(((Unsafe) field.get(null)).allocateInstance(allocationType));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("test identity allocation unavailable", failure);
        }
    }

    private static EnchantingContinuationReceipt newReceipt(
            String token, String dispatchOriginUsername,
            EnchantingContinuationReceipt.TerminalCallback callback) {
        return new EnchantingContinuationReceipt(
                UUID.randomUUID(), token, "server/world/owner/character", UUID.randomUUID(),
                dispatchOriginUsername,
                0L, callback);
    }

    private static EnchantingHiddenDigest zeroDigest() {
        return new EnchantingHiddenDigest(
                "0000000000000000000000000000000000000000000000000000000000000000");
    }
}
