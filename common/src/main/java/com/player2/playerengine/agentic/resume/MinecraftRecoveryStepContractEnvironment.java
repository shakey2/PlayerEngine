package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.tasks.agentic.MineDrops;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccess;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccess.CookKind;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccessImpl;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.block.Block;

/** 1.21.1 Minecraft-backed, read-only compiler environment for the pilot cohort. */
public final class MinecraftRecoveryStepContractEnvironment
        implements RecoveryStepContractEnvironment {

    private static final CookingRecipeAccess COOKING_RECIPES = new CookingRecipeAccessImpl();

    private final PlayerEngineController controller;

    public MinecraftRecoveryStepContractEnvironment(PlayerEngineController controller) {
        this.controller = Objects.requireNonNull(controller, "controller");
    }

    @Override
    public Optional<ResourceSelector> itemSelector(String resourceToken) {
        return resolveItem(resourceToken).map(item -> new ResourceSelector.Exact(itemKey(item)));
    }

    @Override
    public Optional<HarvestContract> harvest(String blockToken, long maximumTargetUnits) {
        ResourceLocation id = parseId(blockToken);
        if (id == null) return Optional.empty();
        Block block = BuiltInRegistries.BLOCK.get(id);
        if (block == null) return Optional.empty();
        return selectorOfIds(MineDrops.of(controller.getWorld(), block).stream()
                .map(item -> itemKey(item).resourceId()).toList()).map(HarvestContract::new);
    }

    @Override
    public Optional<CookingContract> cooking(String inputToken, String requestedKind) {
        Optional<Item> input = resolveItem(inputToken);
        if (input.isEmpty()) return Optional.empty();
        ServerLevel level = controller.getWorld();
        if (level == null) return Optional.empty();
        RecipeManager recipes = level.getRecipeManager();
        RegistryAccess registries = level.registryAccess();
        if (!isSupportedKind(requestedKind)) return Optional.empty();
        CookKind kind = parseKind(requestedKind);
        if (kind == null) {
            for (CookKind candidate : CookKind.values()) {
                if (COOKING_RECIPES.resolve(
                        recipes, input.get(), candidate, registries).isEmpty()) {
                    continue;
                }
                List<RecoveryRecipeEvidence> evidence = COOKING_RECIPES.recoveryEvidenceForInput(
                        recipes, input.get(), candidate, registries,
                        RecoveryRecipeEvidence.RESOURCE_RELOAD_EPOCH_UNAVAILABLE);
                return evidence.size() == 1
                        ? cookingContract(evidence.get(0)) : Optional.empty();
            }
            return Optional.empty();
        }
        List<RecoveryRecipeEvidence> evidence = COOKING_RECIPES.recoveryEvidenceForInput(
                recipes, input.get(), kind, registries,
                RecoveryRecipeEvidence.RESOURCE_RELOAD_EPOCH_UNAVAILABLE);
        return evidence.size() == 1 ? cookingContract(evidence.get(0)) : Optional.empty();
    }

    @Override
    public Optional<ResourceSelector> finiteItems(List<String> resourceTokens) {
        if (resourceTokens == null || resourceTokens.isEmpty()
                || resourceTokens.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            return Optional.empty();
        }
        LinkedHashSet<ResourceKey> unique = new LinkedHashSet<>();
        for (String token : resourceTokens) {
            Optional<Item> item = resolveItem(token);
            if (item.isEmpty()) return Optional.empty();
            unique.add(itemKey(item.get()));
        }
        List<ResourceKey> keys = new ArrayList<>(unique);
        if (keys.isEmpty()) return Optional.empty();
        return keys.size() == 1
                ? Optional.of(new ResourceSelector.Exact(keys.get(0)))
                : Optional.of(new ResourceSelector.Finite(keys));
    }

    @Override
    public Optional<FarmContract> farm(TypedValue.CoordinateValue center) {
        ServerLevel level = controller.getWorld();
        if (center == null || level == null
                || !level.dimension().location().toString().equals(center.dimensionId())) {
            return Optional.empty();
        }
        String coordinate = center.dimensionId() + ":" + center.x() + ":" + center.y() + ":" + center.z();
        return Optional.of(new FarmContract(
                sha256("playerengine:farm_setup:v1:before:" + coordinate),
                sha256("playerengine:farm_setup:v1:complete:" + coordinate)));
    }

    @Override
    public String dimensionId() {
        ServerLevel level = controller.getWorld();
        if (level == null) {
            throw new IllegalStateException("world is unavailable during recovery contract compilation");
        }
        return level.dimension().location().toString();
    }

    private static Optional<CookingContract> cookingContract(RecoveryRecipeEvidence evidence) {
        if (evidence.ingredients().size() != 1 || evidence.outputs().size() != 1) {
            return Optional.empty();
        }
        RecoveryRecipeEvidence.IngredientVector input = evidence.ingredients().get(0);
        RecoveryRecipeEvidence.OutputVector output = evidence.outputs().get(0);
        Optional<ResourceSelector> inputSelector = selectorOfIds(input.acceptedItemIds());
        Optional<ResourceSelector> outputSelector = selectorOfIds(List.of(output.itemId()));
        if (inputSelector.isEmpty() || outputSelector.isEmpty()) return Optional.empty();
        return Optional.of(new CookingContract(
                evidence.recipeId(),
                evidence.recipeTypeId(),
                inputSelector.get(),
                input.units(),
                outputSelector.get(),
                output.units(),
                parsePositiveLong(evidence.semanticParameters().get("cook_ticks"), "cook_ticks"),
                evidence.resourceReloadEpoch(),
                evidence.semanticFingerprint()));
    }

    private static long parsePositiveLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0L || parsed > RecoverySchema.MAX_RESOURCE_UNITS) {
                throw new IllegalArgumentException(field + " out of bounds");
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(field + " is invalid", invalid);
        }
    }

    private static Optional<ResourceSelector> selectorOfIds(List<String> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            return Optional.empty();
        }
        List<ResourceKey> keys = new ArrayList<>(ids.size());
        for (String id : ids) {
            try {
                keys.add(ResourceKey.simple("minecraft:item", id));
            } catch (IllegalArgumentException invalid) {
                return Optional.empty();
            }
        }
        return keys.size() == 1
                ? Optional.of(new ResourceSelector.Exact(keys.get(0)))
                : Optional.of(new ResourceSelector.Finite(keys));
    }

    private static Optional<Item> resolveItem(String token) {
        ResourceLocation id = parseId(token);
        if (id == null) return Optional.empty();
        Item item = BuiltInRegistries.ITEM.get(id);
        return item == null || item == Items.AIR ? Optional.empty() : Optional.of(item);
    }

    private static ResourceKey itemKey(Item item) {
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(item);
        if (id == null) throw new IllegalArgumentException("unregistered item");
        return ResourceKey.simple("minecraft:item", id.toString());
    }

    private static ResourceLocation parseId(String token) {
        if (token == null || token.isBlank() || token.startsWith("#")) return null;
        String normalized = token.trim().toLowerCase(Locale.ROOT);
        return ResourceLocation.tryParse(normalized.contains(":")
                ? normalized : "minecraft:" + normalized);
    }

    private static CookKind parseKind(String raw) {
        if (raw == null || raw.isBlank() || "any".equalsIgnoreCase(raw)) return null;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "smelt", "smelting", "furnace" -> CookKind.SMELTING;
            case "blast", "blasting", "blast_furnace" -> CookKind.BLASTING;
            case "smoke", "smoking", "smoker" -> CookKind.SMOKING;
            default -> null;
        };
    }

    private static boolean isSupportedKind(String raw) {
        if (raw == null || raw.isBlank() || "any".equalsIgnoreCase(raw)) return true;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "smelt", "smelting", "furnace", "blast", "blasting", "blast_furnace",
                    "smoke", "smoking", "smoker" -> true;
            default -> false;
        };
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte part : digest) result.append(String.format(Locale.ROOT, "%02x", part & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
