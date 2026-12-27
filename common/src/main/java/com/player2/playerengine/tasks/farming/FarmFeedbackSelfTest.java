package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.agentic.elliegps.WaypointMutationResult;
import com.player2.playerengine.agentic.elliegps.WaypointMutationStatus;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import net.minecraft.core.BlockPos;

/** Pure feedback/direct-completion matrix for bounded harvest outcomes. */
public final class FarmFeedbackSelfTest {
    private static final BlockPos CENTER = new BlockPos(12, 64, -8);

    private FarmFeedbackSelfTest() {
    }

    public static void runAll() {
        completeAndNoMature();
        raceAndDenials();
        pickupAndPersistence();
        staleCancelTimeout();
        boundedOpaqueWaypointData();
        sugarCaneFeedback();
    }

    private static void completeAndNoMature() {
        HarvestFarmOutcome complete = success(4, 4, 0, 0, 0, false,
                WaypointMutationStatus.COMMITTED);
        assertCompletion(complete, FarmFeedback.HarvestCompletion.INFO,
                "phase=done", "waypoint=committed", "harvested=4");
        check("message.playerengine.farming.harvest.success".equals(
                        FarmFeedback.harvestBasePlayerKey(complete)),
                "complete player result uses success key");

        HarvestFarmOutcome noMature = success(0, 0, 0, 0, 0, false,
                WaypointMutationStatus.NO_CHANGE);
        assertCompletion(noMature, FarmFeedback.HarvestCompletion.INFO,
                "mature=0", "waypoint=no_change");
    }

    private static void raceAndDenials() {
        HarvestFarmOutcome race = success(2, 1, 1, 0, 0, false,
                WaypointMutationStatus.NO_CHANGE);
        assertCompletion(race, FarmFeedback.HarvestCompletion.NOTE,
                "raceSkipped=1");

        HarvestFarmOutcome partial = failure(
                FarmTaskReason.PARTIAL_DENIED, FarmTaskPhase.HARVEST_BREAK,
                3, 1, 1, 1, 0, false, WaypointMutationStatus.COMMITTED);
        assertCompletion(partial, FarmFeedback.HarvestCompletion.ERROR,
                "phase=harvest_break", "denied=1", "partial denied");

        HarvestFarmOutcome all = failure(
                FarmTaskReason.ALL_DENIED, FarmTaskPhase.HARVEST_BREAK,
                2, 0, 0, 2, 0, false, WaypointMutationStatus.NO_CHANGE);
        assertCompletion(all, FarmFeedback.HarvestCompletion.ERROR,
                "denied=2", "all denied");
    }

    private static void pickupAndPersistence() {
        HarvestFarmOutcome pickup = success(1, 1, 0, 0, 23, true,
                WaypointMutationStatus.NO_CHANGE);
        assertCompletion(pickup, FarmFeedback.HarvestCompletion.NOTE,
                "at least 23", "additional new drop entities");

        HarvestFarmOutcome json = failure(
                FarmTaskReason.WAYPOINT_JSON_FAILURE, FarmTaskPhase.COMMIT,
                1, 1, 0, 0, 0, false, WaypointMutationStatus.FAILED_JSON_COMMIT);
        assertCompletion(json, FarmFeedback.HarvestCompletion.ERROR,
                "phase=commit", "waypoint=failed_json_commit", "waypoint json failure");

        for (WaypointMutationStatus status : new WaypointMutationStatus[]{
                WaypointMutationStatus.COMMITTED_INDEX_DEGRADED,
                WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED}) {
            HarvestFarmOutcome degraded = success(1, 1, 0, 0, 0, false, status);
            assertCompletion(degraded, FarmFeedback.HarvestCompletion.NOTE,
                    "waypoint=" + status.name().toLowerCase(java.util.Locale.ROOT),
                    "indexing is degraded");
        }

        HarvestFarmOutcome missing = failure(
                FarmTaskReason.FARM_NOT_FOUND, FarmTaskPhase.COMMIT,
                1, 1, 0, 0, 0, false,
                WaypointMutationStatus.NOT_FOUND_INDEX_DEGRADED);
        assertCompletion(missing, FarmFeedback.HarvestCompletion.ERROR,
                "waypoint=not_found_index_degraded", "indexing is degraded");
    }

    private static void staleCancelTimeout() {
        HarvestFarmOutcome stale = failure(
                FarmTaskReason.STALE_CENTER, FarmTaskPhase.HARVEST_RESOLVE,
                0, 0, 0, 0, 0, false, null);
        assertCompletion(stale, FarmFeedback.HarvestCompletion.ERROR,
                "phase=harvest_resolve", "waypoint=not_attempted", "stale center");

        HarvestFarmOutcome cancelled = failure(
                FarmTaskReason.CANCELLED_OPERATOR, FarmTaskPhase.HARVEST_PICKUP,
                1, 1, 0, 0, 2, false, null);
        assertCompletion(cancelled, FarmFeedback.HarvestCompletion.ERROR,
                "phase=harvest_pickup", "cancelled operator");

        HarvestFarmOutcome timeout = failure(
                FarmTaskReason.HARVEST_TIMEOUT, FarmTaskPhase.HARVEST_PICKUP,
                1, 1, 0, 0, 3, false, null);
        assertCompletion(timeout, FarmFeedback.HarvestCompletion.ERROR,
                "phase=harvest_pickup", "harvest timeout");
    }

    private static void boundedOpaqueWaypointData() {
        String sentinel = "private-extra-" + "x".repeat(1_000);
        WaypointRecord record = new WaypointRecord();
        record.id = sentinel;
        record.description = sentinel;
        HarvestFarmOutcome outcome = new HarvestFarmOutcome(
                true, true, FarmTaskReason.NONE, FarmTaskPhase.DONE,
                "minecraft:overworld", new BlockPos(Integer.MAX_VALUE, 64, Integer.MIN_VALUE),
                80, 80, 0, 0, 999, true,
                new WaypointMutationResult(WaypointMutationStatus.COMMITTED, record, record));
        String model = FarmFeedback.harvestModel(outcome);
        check(model.length() <= FarmFeedback.MAX_MODEL_LENGTH,
                "harvest model feedback is bounded");
        check(!model.contains("private-extra"),
                "waypoint IDs, descriptions, and extras never enter model feedback");
        check(FarmFeedback.harvestPlayer(outcome) != null,
                "bounded harvest player feedback remains keyed");
    }


    /** M4: the cane site-search reasons reach the player (keyed, with the fix) and the model (bounded). */
    private static void caneSiteReasonFeedback() {
        FarmTaskReason[] reasons = {
                FarmTaskReason.NO_SITE_FREEZE_RISK, FarmTaskReason.NO_SITE_UNSAFE_GROUND,
                FarmTaskReason.NO_SITE_UNSAFE_OBSTRUCTION, FarmTaskReason.NO_SITE_BLOCKED_HEADROOM, FarmTaskReason.NO_SITE_WATER_CONFLICT,
                FarmTaskReason.NO_SITE_PROTECTED, FarmTaskReason.LIGHT_NOT_PLACED};
        String lang = null;
        try (var stream = FarmFeedbackSelfTest.class.getResourceAsStream(
                "/assets/playerengine/lang/en_us.json")) {
            lang = stream == null ? null : new String(stream.readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException unreadable) {
            lang = null;
        }
        check(lang != null, "en_us.json is on the farming self-test classpath");
        for (FarmTaskReason reason : reasons) {
            String key = FarmFeedback.reasonKey(reason);
            check(key.equals("message.playerengine.farming.reason."
                            + reason.name().toLowerCase(java.util.Locale.ROOT)),
                    "cane site reason key follows the reason name");
            check(lang.contains("\"" + key + "\":"),
                    "cane site reason has an en_us entry: " + key);
            String model = FarmFeedback.canePreflightModel(reason);
            check(model.startsWith("sugar cane site selection failed before any farm changes: ")
                            && !model.contains("_") && model.length() <= 400,
                    "cane site reason has short curated model text: " + reason);
            SugarCaneSetupTask.Outcome outcome = new SugarCaneSetupTask.Outcome(
                    true, false, reason, CENTER, net.minecraft.core.Direction.NORTH, 0, -1, -1, null);
            check(FarmFeedback.sugarCaneSetupModel(outcome).contains(FarmFeedback.caneReasonForModel(reason))
                            && FarmFeedback.sugarCaneSetupPlayer(outcome) != null,
                    "setup failure carries the same reason to both audiences: " + reason);
        }
        check(FarmFeedback.canePreflightModel(FarmTaskReason.NO_SITE_FREEZE_RISK).contains("torch")
                        && FarmFeedback.canePreflightModel(FarmTaskReason.NO_SITE_FREEZE_RISK)
                        .contains("warmer place"),
                "cold-site model text names the fix: light the spot or pick a warmer place");
        net.minecraft.network.chat.Component player =
                FarmFeedback.canePreflightPlayer(FarmTaskReason.NO_SITE_FREEZE_RISK);
        check(player.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents translated
                        && translated.getKey().equals(
                                "message.playerengine.farming.setup.cane.preflight_failed")
                        && translated.getArgs().length == 1
                        && translated.getArgs()[0] instanceof net.minecraft.network.chat.Component inner
                        && inner.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents reasonText
                        && reasonText.getKey().equals(
                                "message.playerengine.farming.reason.no_site_freeze_risk"),
                "player text for the cold-site refusal is a translatable key with a keyed reason");
    }

    private static void sugarCaneFeedback() {
        caneSiteReasonFeedback();
        check(FarmFeedback.canePreflightPlayer(FarmTaskReason.NO_SUITABLE_SITE) != null
                        && FarmFeedback.canePreflightModel(FarmTaskReason.NO_SUITABLE_SITE)
                        .contains("before any farm changes"),
                "read-only cane preflight failure reaches player and model");
        SugarCaneSetupTask.Outcome empty = new SugarCaneSetupTask.Outcome(
                true, true, FarmTaskReason.NONE, CENTER, net.minecraft.core.Direction.NORTH,
                0, 0, 18, mutation(WaypointMutationStatus.COMMITTED));
        check(FarmFeedback.sugarCaneSetupPlayer(empty) != null,
                "zero-starter cane setup has keyed player feedback");
        check(FarmFeedback.sugarCaneSetupModel(empty).contains("no unreserved sugar cane"),
                "zero-starter cane setup is truthful to model");
        SugarCaneSetupTask.Outcome partial = new SugarCaneSetupTask.Outcome(
                true, true, FarmTaskReason.NONE, CENTER, net.minecraft.core.Direction.NORTH,
                3, 3, 15, mutation(WaypointMutationStatus.COMMITTED_INDEX_DEGRADED));
        check(FarmFeedback.isIndexDegraded(partial)
                        && FarmFeedback.sugarCaneSetupModel(partial).contains("indexing is degraded"),
                "cane index degradation reaches both audiences");
        SugarCaneSetupTask.Outcome failed = new SugarCaneSetupTask.Outcome(
                true, false, FarmTaskReason.STALE_CENTER, CENTER,
                net.minecraft.core.Direction.NORTH, 0, 2, 16, null);
        check(FarmFeedback.sugarCaneSetupPlayer(failed) != null
                        && FarmFeedback.sugarCaneSetupModel(failed).contains("failed"),
                "partial cane failure reports live counts");
        SugarCaneSetupTask.Outcome failedDegraded = new SugarCaneSetupTask.Outcome(
                true, false, FarmTaskReason.STALE_CENTER, CENTER,
                net.minecraft.core.Direction.NORTH, 0, 2, 16,
                mutation(WaypointMutationStatus.COMMITTED_INDEX_DEGRADED));
        net.minecraft.network.chat.Component player = FarmFeedback.sugarCaneSetupPlayer(failedDegraded);
        check(player.getSiblings().stream().anyMatch(part -> part.getContents()
                        instanceof net.minecraft.network.chat.contents.TranslatableContents translated
                        && translated.getKey().equals(
                                "message.playerengine.farming.setup.cane.index_degraded"))
                        && FarmFeedback.sugarCaneSetupModel(failedDegraded)
                                .contains("indexing is degraded"),
                "failed cane setup with saved JSON reports degraded indexing to both audiences");
        SugarCaneSetupTask.Outcome unknown = new SugarCaneSetupTask.Outcome(
                true, false, FarmTaskReason.STALE_CENTER, CENTER,
                net.minecraft.core.Direction.NORTH, 9, -1, -1,
                mutation(WaypointMutationStatus.COMMITTED_INDEX_DEGRADED));
        check(!unknown.countsAvailable()
                        && FarmFeedback.sugarCaneSetupPlayer(unknown).getContents()
                                instanceof net.minecraft.network.chat.contents.TranslatableContents translated
                        && translated.getKey().equals(
                                "message.playerengine.farming.setup.cane.failed_counts_unavailable")
                        && FarmFeedback.sugarCaneSetupPlayer(unknown).getSiblings().stream()
                                .anyMatch(part -> part.getContents()
                                        instanceof net.minecraft.network.chat.contents.TranslatableContents suffix
                                        && suffix.getKey().equals(
                                                "message.playerengine.farming.setup.cane.index_degraded"))
                        && FarmFeedback.sugarCaneSetupModel(unknown)
                                .contains("current living bases and open slots unavailable; 9 planted")
                        && FarmFeedback.sugarCaneSetupModel(unknown)
                                .contains("indexing is degraded"),
                "unverifiable failed counts stay unknown while confirmed planting and indexing reach both audiences");
    }

    private static HarvestFarmOutcome success(
            int mature,
            int harvested,
            int skipped,
            int denied,
            int pickupLeft,
            boolean overflow,
            WaypointMutationStatus waypointStatus) {
        return new HarvestFarmOutcome(
                true, true, FarmTaskReason.NONE, FarmTaskPhase.DONE,
                "minecraft:overworld", CENTER,
                mature, harvested, skipped, denied, pickupLeft, overflow,
                mutation(waypointStatus));
    }

    private static HarvestFarmOutcome failure(
            FarmTaskReason reason,
            FarmTaskPhase phase,
            int mature,
            int harvested,
            int skipped,
            int denied,
            int pickupLeft,
            boolean overflow,
            WaypointMutationStatus waypointStatus) {
        return new HarvestFarmOutcome(
                true, false, reason, phase,
                "minecraft:overworld", CENTER,
                mature, harvested, skipped, denied, pickupLeft, overflow,
                waypointStatus == null ? null : mutation(waypointStatus));
    }

    private static WaypointMutationResult mutation(WaypointMutationStatus status) {
        return new WaypointMutationResult(status, null, null);
    }

    private static void assertCompletion(
            HarvestFarmOutcome outcome,
            FarmFeedback.HarvestCompletion expected,
            String... fragments) {
        check(FarmFeedback.harvestCompletion(outcome) == expected,
                "direct completion classification for " + outcome.reason());
        String model = FarmFeedback.harvestModel(outcome);
        check(model.length() <= FarmFeedback.MAX_MODEL_LENGTH,
                "model feedback cap for " + outcome.reason());
        for (String fragment : fragments) {
            check(model.contains(fragment),
                    "model feedback includes '" + fragment + "'");
        }
        check(FarmFeedback.harvestPlayer(outcome) != null,
                "player feedback exists for " + outcome.reason());
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("FarmFeedback self-test failed: " + message);
        }
    }
}
