package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Frozen IDs and exact wire plans for the four opt-in runtime recovery pilots. */
public final class RecoveryPilotFixtures {
    private static final String ID_DOMAIN = "playerengine:recovery_pilot_fixture";
    public static final String MINE_STEP_ID = "mine_logs";
    public static final String SMELT_STEP_ID = "smelt_logs";
    public static final String GATHER_STEP_ID = "gather";
    public static final String FARM_STEP_ID = "farm";
    public static final String OAK_LOG_BLOCK_ID = "minecraft:oak_log";
    public static final String OAK_LOG_ITEM_ID = "minecraft:oak_log";
    public static final String CHARCOAL_ITEM_ID = "minecraft:charcoal";
    public static final int MATERIAL_BLOCK_COUNT = 4;
    public static final int MATERIAL_REACHABLE_BLOCKS = 6;
    public static final int MATERIAL_LOSS_COUNT = 2;
    public static final int MATERIAL_RADIUS = 8;
    public static final int MATERIAL_TIMEOUT_SECONDS = 120;
    public static final int GATHER_MAX_ITEMS = 4;
    public static final int GATHER_MAX_STACKS = 4;

    private RecoveryPilotFixtures() {}

    public static PilotFixture require(String token) {
        String normalized = token == null ? "" : token.trim().toLowerCase(Locale.ROOT);
        return Arrays.stream(PilotFixture.values())
                .filter(value -> value.commandToken().equals(normalized))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown recovery pilot fixture"));
    }

    /** The exact producer-to-consumer fixture from the executable pilot contract. */
    public static AgenticPlan materialPlan() {
        return new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "recovery material pilot", List.of(
                new AgenticStepSpec(MINE_STEP_ID, AgenticSchemas.STEP_MINE_BLOCK,
                        Map.of("blockId", OAK_LOG_BLOCK_ID,
                                "maxBlocks", Integer.toString(MATERIAL_BLOCK_COUNT),
                                "radius", Integer.toString(MATERIAL_RADIUS),
                                "timeoutSeconds", Integer.toString(MATERIAL_TIMEOUT_SECONDS)), ""),
                new AgenticStepSpec(SMELT_STEP_ID, AgenticSchemas.STEP_SMELT_ITEMS,
                        Map.of("item", OAK_LOG_ITEM_ID,
                                "count", Integer.toString(MATERIAL_BLOCK_COUNT),
                                "kind", "smelting"), "")), "");
    }

    /** Frozen finite gather fixture; entity/path identity is intentionally absent. */
    public static AgenticPlan gatherPlan() {
        return new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "recovery gather pilot",
                List.of(new AgenticStepSpec(GATHER_STEP_ID, AgenticSchemas.STEP_GATHER_LOOSE_ITEMS,
                        Map.of("maxItems", Integer.toString(GATHER_MAX_ITEMS),
                                "maxStacks", Integer.toString(GATHER_MAX_STACKS),
                                "radius", Integer.toString(MATERIAL_RADIUS),
                                "timeoutSeconds", Integer.toString(MATERIAL_TIMEOUT_SECONDS),
                                "itemFilters", OAK_LOG_ITEM_ID), "")), "");
    }

    /** Frozen-center farm fixture. The caller selects the center once during prepare/confirm. */
    public static AgenticPlan farmPlan(int x, int y, int z) {
        return new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "recovery farm pilot",
                List.of(new AgenticStepSpec(FARM_STEP_ID, AgenticSchemas.STEP_SETUP_FARM,
                        Map.of("x", Integer.toString(x), "y", Integer.toString(y),
                                "z", Integer.toString(z)), "")), "");
    }

    public enum PilotFixture {
        NO_DEFICIT("no-deficit", "playerengine:recovery_test/no_deficit_v1", "no_deficit_v1"),
        MATERIAL_LOSS("material-loss", "playerengine:recovery_test/material_loss_v1", "material_loss_v1"),
        GATHER("gather", "playerengine:recovery_test/gather_v1", "gather_v1"),
        FARM("farm", "playerengine:recovery_test/farm_v1", "farm_v1");

        private final String commandToken;
        private final String fixtureId;
        private final UUID stableFixtureUuid;

        PilotFixture(String commandToken, String fixtureId, String semanticToken) {
            this.commandToken = RecoverySchema.requireToken(commandToken, "pilot command token");
            this.fixtureId = RecoverySchema.requireNamespacedId(fixtureId, "pilot fixture id");
            this.stableFixtureUuid = RecoveryIds.semanticId(ID_DOMAIN, semanticToken);
        }

        public String commandToken() { return commandToken; }
        public String fixtureId() { return fixtureId; }
        public UUID stableFixtureUuid() { return stableFixtureUuid; }
        public int fixtureVersion() { return 1; }
    }
}
