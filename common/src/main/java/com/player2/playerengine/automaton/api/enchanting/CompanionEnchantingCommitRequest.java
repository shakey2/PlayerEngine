package com.player2.playerengine.automaton.api.enchanting;

import com.player2.playerengine.enchanting.EnchantingContextFingerprint;
import com.player2.playerengine.enchanting.EnchantingHiddenDigest;
import com.player2.playerengine.enchanting.EnchantingPreparedResult;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/**
 * Immutable proof/callback payload for one claimed row.  Player2NPC may invoke
 * {@link Preparation#prepare(ItemStack)} exactly once under its server-thread
 * per-key fence.  The callback only prepares a detached count-one result; it
 * cannot mutate the live inventory, XP, seed, or durable files.
 */
public record CompanionEnchantingCommitRequest(
        String canonicalKey,
        UUID transactionId,
        UUID offerGeneration,
        UUID expectedStateGeneration,
        int expectedSeed,
        long advisoryRevision,
        int displayedMinimum,
        int rowCharge,
        int targetSlot,
        ItemStack targetStack,
        ResourceKey<Level> dimension,
        BlockPos tablePosition,
        long reloadGeneration,
        EnchantingContextFingerprint contextFingerprint,
        EnchantingHiddenDigest candidateDigest,
        EnchantingHiddenDigest hiddenDigest,
        Preparation preparation,
        FuelPredicate fuelPredicate
) {
    public CompanionEnchantingCommitRequest {
        canonicalKey = boundedKey(canonicalKey);
        transactionId = Objects.requireNonNull(transactionId, "transactionId");
        offerGeneration = Objects.requireNonNull(offerGeneration, "offerGeneration");
        expectedStateGeneration = Objects.requireNonNull(expectedStateGeneration, "expectedStateGeneration");
        if (advisoryRevision < 0L) {
            throw new IllegalArgumentException("advisoryRevision must be non-negative");
        }
        if (displayedMinimum < 0) {
            throw new IllegalArgumentException("displayedMinimum must be non-negative");
        }
        if (rowCharge < 1 || rowCharge > 3) {
            throw new IllegalArgumentException("rowCharge must be in [1,3]");
        }
        if (targetSlot < 0) {
            throw new IllegalArgumentException("targetSlot must be non-negative");
        }
        targetStack = copyAndBound(targetStack);
        dimension = Objects.requireNonNull(dimension, "dimension");
        tablePosition = Objects.requireNonNull(tablePosition, "tablePosition").immutable();
        if (reloadGeneration <= 0) {
            throw new IllegalArgumentException("reloadGeneration must be positive");
        }
        contextFingerprint = Objects.requireNonNull(contextFingerprint, "contextFingerprint");
        candidateDigest = Objects.requireNonNull(candidateDigest, "candidateDigest");
        hiddenDigest = Objects.requireNonNull(hiddenDigest, "hiddenDigest");
        preparation = Objects.requireNonNull(preparation, "preparation");
        fuelPredicate = Objects.requireNonNull(fuelPredicate, "fuelPredicate");
    }

    @Override
    public ItemStack targetStack() {
        return targetStack.copy();
    }

    /** Shared cross-mod encoding for the stable world/owner/character enchanting authority. */
    public static String formatCanonicalKey(
            String dimensionId, UUID ownerUuid, String characterId) {
        Objects.requireNonNull(dimensionId, "dimensionId");
        Objects.requireNonNull(ownerUuid, "ownerUuid");
        if (characterId == null || characterId.isBlank()) {
            throw new IllegalArgumentException("characterId must not be blank");
        }
        return boundedKey("enchanting:" + dimensionId + ":" + ownerUuid + ":" + characterId);
    }

    @FunctionalInterface
    public interface Preparation {
        PreparationResult prepare(ItemStack detachedOneCount);
    }

    @FunctionalInterface
    public interface FuelPredicate extends Predicate<ItemStack> {
        @Override
        boolean test(ItemStack stack);
    }

    public record PreparationResult(EnchantingPreparedResult prepared, Failure failure) {
        public enum Failure {
            NONE,
            STALE_PROOF,
            INVALID_RESULT,
            INSUFFICIENT_CAPACITY,
            PLATFORM_REJECTED
        }

        public PreparationResult {
            if (failure == null) {
                throw new NullPointerException("failure");
            }
            if (failure == Failure.NONE && prepared == null) {
                throw new IllegalArgumentException("successful preparation requires a result");
            }
            if (failure != Failure.NONE && prepared != null) {
                throw new IllegalArgumentException("failed preparation cannot carry a result");
            }
        }

        public static PreparationResult ready(EnchantingPreparedResult prepared) {
            return new PreparationResult(Objects.requireNonNull(prepared, "prepared"), Failure.NONE);
        }

        public static PreparationResult rejected(Failure failure) {
            if (failure == Failure.NONE) {
                throw new IllegalArgumentException("failure must not be NONE");
            }
            return new PreparationResult(null, failure);
        }
    }

    private static String boundedKey(String value) {
        Objects.requireNonNull(value, "canonicalKey");
        if (value.isEmpty() || value.length() > 256) {
            throw new IllegalArgumentException("canonicalKey length must be 1..256");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                throw new IllegalArgumentException("canonicalKey must be printable ASCII");
            }
        }
        return value;
    }

    private static ItemStack copyAndBound(ItemStack stack) {
        Objects.requireNonNull(stack, "targetStack");
        if (stack.isEmpty() || stack.getCount() <= 0 || stack.getCount() > stack.getMaxStackSize()) {
            throw new IllegalArgumentException("targetStack must be a valid non-empty stack");
        }
        return stack.copy();
    }
}
