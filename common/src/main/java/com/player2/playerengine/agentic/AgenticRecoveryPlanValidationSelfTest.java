package com.player2.playerengine.agentic;

import com.player2.playerengine.PlayerEngineSettings;
import java.util.List;
import java.util.Map;

/** Deterministic validation checks for stable recovery identities and material-chain admission. */
public final class AgenticRecoveryPlanValidationSelfTest {

    private AgenticRecoveryPlanValidationSelfTest() {}

    public static void runAll() {
        AgenticStepSpec mine = step("mine_logs", AgenticSchemas.STEP_MINE_BLOCK);
        AgenticStepSpec smelt = new AgenticStepSpec(
                "smelt_logs",
                AgenticSchemas.STEP_SMELT_ITEMS,
                Map.of("item", "minecraft:oak_log", "count", "4", "kind", "smelting"),
                null);
        require(AgenticPlanValidator.validateSequence(List.of(mine, smelt)) == null,
                "mine-to-smelt pilot sequence rejected");
        require(AgenticPlanValidator.validateSequence(List.of(mine, mine, smelt)) == null,
                "repeated material step kinds rejected despite distinct durable IDs");

        AgenticPlan mining = new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "mine", List.of(mine), null);
        AgenticPlan smelting = new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "mine and smelt", List.of(mine, smelt), null);
        require(AgenticPlanExecutor.canBeSaved(mining) && !AgenticPlanExecutor.canBeSaved(smelting),
                "a plan with a smelting step must run unsaved until its end can be recorded");

        PlayerEngineSettings settings = new PlayerEngineSettings();
        automaticSourceConsumerBoundary(settings);
        AgenticPlan duplicate = new AgenticPlan(
                AgenticSchemas.PLAN_SCHEMA_VERSION,
                "duplicate identity",
                List.of(mine, new AgenticStepSpec(
                        "mine_logs", AgenticSchemas.STEP_SMELT_ITEMS,
                        Map.of("item", "minecraft:oak_log"), null)),
                null);
        AgenticPlanValidationResult duplicateResult = AgenticPlanValidator.validate(duplicate, settings);
        require(!duplicateResult.valid()
                        && duplicateResult.errors().stream().anyMatch(
                                error -> error.equals("duplicate_step_id:mine_logs")),
                "duplicate stable step ID admitted");

        String longest = "a".repeat(64);
        AgenticPlanValidationResult longestResult = AgenticPlanValidator.validate(
                new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "long identity",
                        List.of(step(longest, AgenticSchemas.STEP_MINE_BLOCK)), null), settings);
        require(longestResult.valid(), "64-character durable step ID rejected");
        AgenticPlanValidationResult tooLong = AgenticPlanValidator.validate(
                new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "long identity",
                        List.of(step(longest + "b", AgenticSchemas.STEP_MINE_BLOCK)), null), settings);
        require(!tooLong.valid(), "65-character durable step ID admitted");
    }

    private static void automaticSourceConsumerBoundary(PlayerEngineSettings settings) {
        AgenticPlan bricks = new AgenticPlan(
                AgenticSchemas.PLAN_SCHEMA_VERSION,
                "obtain bricks",
                List.of(new AgenticStepSpec(
                        "mine_bricks",
                        AgenticSchemas.STEP_MINE_BLOCK,
                        Map.of("blockId", "minecraft:bricks"),
                        null)),
                null);
        AgenticPlanValidationResult bricksResult = AgenticPlanValidator.validate(bricks, settings);
        require(bricksResult.valid(),
                "standalone mine_block minecraft:bricks plan must remain valid");

        AgenticPlan chest = new AgenticPlan(
                AgenticSchemas.PLAN_SCHEMA_VERSION,
                "obtain chest",
                List.of(new AgenticStepSpec(
                        "mine_chest",
                        AgenticSchemas.STEP_MINE_BLOCK,
                        Map.of("blockId", "minecraft:chest"),
                        null)),
                null);
        AgenticPlanValidationResult chestResult = AgenticPlanValidator.validate(chest, settings);
        require(!chestResult.valid()
                        && chestResult.errors().stream()
                                .anyMatch(error -> error.equals("protected_mining_source:chest")),
                "standalone mine_block minecraft:chest plan must retain the chest protection error");
    }

    private static AgenticStepSpec step(String id, String kind) {
        return new AgenticStepSpec(id, kind,
                kind.equals(AgenticSchemas.STEP_MINE_BLOCK)
                        ? Map.of("blockId", "minecraft:oak_log") : Map.of(),
                null);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
