package com.player2.playerengine.enchanting;

import java.util.ArrayList;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.world.level.block.EnchantingTableBlock;

/**
 * Deterministic common orchestration for vanilla enchanting.  The only
 * loader-side effects are the explicitly isolated cost hook during preview and
 * the detached item-application hook during apply.
 */
public final class EnchantingKernel {
    /** Bounded canonical NBT bytes/structural size for the detached WAL result. */
    public static final int MAX_SERIALIZED_RESULT_BYTES = 8192;
    private EnchantingKernel() {
    }

    /**
     * Compares the frozen offer target with its live stack while ignoring only
     * ordinary durability wear. Durability is not an input to vanilla row
     * generation, but every other item, count, component/tag, and capability
     * remains part of the offer identity.
     */
    public static boolean matchesOfferTarget(ItemStack frozen, ItemStack live) {
        if (frozen == null || live == null || frozen.isEmpty() || live.isEmpty()) {
            return false;
        }
        ItemStack normalizedFrozen = frozen.copy();
        ItemStack normalizedLive = live.copy();
        if (normalizedFrozen.isDamageableItem() && normalizedLive.isDamageableItem()) {
            normalizedFrozen.setDamageValue(0);
            normalizedLive.setDamageValue(0);
        }
        return ItemStack.matches(normalizedFrozen, normalizedLive);
    }

    /**
     * Computes exactly three vanilla rows.  The supplied offer/state UUIDs are
     * opaque bindings and never participate in RNG or hidden-result selection.
     */
    /** Builds a preview whose row selectability includes live level and accepted-fuel sufficiency. */
    public static EnchantingOffer preview(
            EnchantingPlatform platform,
            ServerLevel level,
            BlockPos tablePosition,
            int targetSlot,
            ItemStack targetStack,
            int seed,
            UUID offerGeneration,
            UUID stateGeneration,
            long reloadGeneration,
            int currentLevel,
            List<ItemStack> inventory,
            Predicate<ItemStack> fuelPredicate) {
        Objects.requireNonNull(platform, "platform");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(tablePosition, "tablePosition");
        Objects.requireNonNull(targetStack, "targetStack");
        Objects.requireNonNull(offerGeneration, "offerGeneration");
        Objects.requireNonNull(stateGeneration, "stateGeneration");
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(fuelPredicate, "fuelPredicate");
        if (!platform.isEnchantable(targetStack)) {
            throw new IllegalArgumentException("target stack is not enchantable");
        }
        if (targetSlot < 0 || reloadGeneration <= 0) {
            throw new IllegalArgumentException("invalid offer binding");
        }
        if (currentLevel < 0) {
            throw new IllegalArgumentException("currentLevel must be non-negative");
        }

        List<EnchantingPlatform.ShelfObservation> observations = new ArrayList<>();
        float runningPower = 0.0F;
        for (BlockPos offset : EnchantingTableBlock.BOOKSHELF_OFFSETS) {
            EnchantingPlatform.ShelfObservation observation =
                    platform.observeShelf(level, tablePosition, offset);
            observations.add(observation);
            if (observation.valid()) {
                runningPower += observation.powerContribution();
            }
        }
        EnchantingContextFingerprint fingerprint =
                EnchantingContextFingerprint.capture(observations, runningPower);

        List<EnchantingPlatform.EnchantmentCandidate> candidates =
                List.copyOf(platform.candidates(level, targetStack));
        EnchantingHiddenDigest candidateDigest = EnchantingHiddenDigest.ofCandidates(candidates);
        RandomSource offerRandom = RandomSource.create(seed);
        offerRandom.setSeed(seed);
        int previewFuelUnits = acceptedFuelUnits(inventory, targetSlot, fuelPredicate);
        EnchantingOfferRow[] rows = new EnchantingOfferRow[3];
        for (int row = 0; row < 3; row++) {
            int cost = platform.getEnchantmentCost(offerRandom, row, fingerprint.helperPower(), targetStack);
            if (cost < row + 1) {
                cost = 0;
            }
            // This is deliberately one call per row, including unavailable rows.
            cost = Math.max(0, platform.onEnchantmentLevelSet(
                    level,
                    tablePosition,
                    row,
                    fingerprint.helperPower(),
                    targetStack.copy(),
                    cost));
            if (cost <= 0) {
                rows[row] = EnchantingOfferRow.unavailable(
                        row + 1,
                        0,
                        EnchantingHiddenDigest.ofResults(List.of(), platform));
                continue;
            }

            RowSelection selection = select(
                    platform,
                    targetStack,
                    candidates,
                    seed,
                    row,
                    cost,
                    true);
            if (selection.results().isEmpty()) {
                rows[row] = EnchantingOfferRow.unavailable(
                        row + 1,
                        cost,
                        selection.hiddenDigest());
            } else {
                boolean levelAndFuel = rowSelectable(
                        currentLevel, cost, row + 1, previewFuelUnits);
                rows[row] = new EnchantingOfferRow(
                        row + 1,
                        cost,
                        row + 1,
                        levelAndFuel,
                        selection.clueResourceId(),
                        selection.clueLevel(),
                        selection.hiddenDigest());
            }
        }
        return new EnchantingOffer(
                offerGeneration,
                stateGeneration,
                level.dimension(),
                tablePosition,
                targetSlot,
                targetStack,
                seed,
                reloadGeneration,
                currentLevel,
                previewFuelUnits,
                fingerprint,
                candidateDigest,
                List.of(rows));
    }

    static boolean rowSelectable(int currentLevel, int displayedCost, int rowCharge, int fuelUnits) {
        return displayedCost > 0 && rowCharge >= 1 && rowCharge <= 3
                && currentLevel >= displayedCost && currentLevel >= rowCharge
                && fuelUnits >= rowCharge;
    }

    private static int acceptedFuelUnits(List<ItemStack> inventory, int targetSlot,
                                         Predicate<ItemStack> fuelPredicate) {
        long total = 0L;
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.get(slot);
            if (stack != null && !stack.isEmpty() && fuelPredicate.test(stack)) {
                // The target unit is reserved before fuel is debited.  A stack
                // that is also accepted fuel may therefore contribute only its
                // remaining count, never the unit selected for enchanting.
                int available = slot == targetSlot ? stack.getCount() - 1 : stack.getCount();
                if (available <= 0) continue;
                total += available;
                if (total >= 3L) return 3;
            }
        }
        return (int) Math.min(3L, total);
    }

    /**
     * Recomputes one row from the frozen proof and prepares only a detached
     * count-one result. Inventory planning remains behind the Player2NPC fence;
     * no live inventory is read or mutated on this neutral path.
     */
    public static EnchantingPreparedResult recomputeForApply(
            EnchantingPlatform platform,
            ServerLevel level,
            EnchantingOffer offer,
            int oneBasedRow,
            ItemStack detachedOneCount) {
        Objects.requireNonNull(platform, "platform");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(offer, "offer");
        Objects.requireNonNull(detachedOneCount, "detachedOneCount");
        if (detachedOneCount.isEmpty() || detachedOneCount.getCount() != 1) {
            throw new IllegalArgumentException("preparation requires a detached one-count stack");
        }
        EnchantingOfferRow row = offer.row(oneBasedRow);
        if (!row.generated()) {
            throw new IllegalStateException("selected row is unavailable");
        }
        if (!offer.dimension().equals(level.dimension())) {
            throw new IllegalStateException("dimension proof is stale");
        }
        if (!matchesOfferTarget(offer.targetStack().copyWithCount(1), detachedOneCount)) {
            throw new IllegalStateException("target stack proof is stale");
        }
        ItemStack current = detachedOneCount;

        EnchantingContextFingerprint currentFingerprint = captureFingerprint(platform, level, offer.tablePosition());
        if (!currentFingerprint.sameDigest(offer.contextFingerprint())) {
            throw new IllegalStateException("power fingerprint is stale");
        }
        List<EnchantingPlatform.EnchantmentCandidate> candidates =
                List.copyOf(platform.candidates(level, current));
        if (!EnchantingHiddenDigest.ofCandidates(candidates).equals(offer.candidateDigest())) {
            throw new IllegalStateException("candidate proof is stale");
        }

        RowSelection selection = select(
                platform,
                current,
                candidates,
                offer.seed(),
                oneBasedRow - 1,
                row.displayedMinimum(),
                false);
        if (!selection.hiddenDigest().equals(row.hiddenDigest())) {
            throw new IllegalStateException("hidden result proof is stale");
        }
        if (selection.results().isEmpty()) {
            throw new IllegalStateException("hidden result is empty");
        }

        ItemStack detached = current.copyWithCount(1);
        ItemStack unchanged = detached.copy();
        ItemStack result = platform.applyEnchantments(detached, selection.results());
        if (result == null || result.isEmpty() || result.getCount() != 1
                || result.getCount() > result.getMaxStackSize()) {
            throw new IllegalStateException("platform returned an invalid result");
        }
        if (ItemStack.matches(result, unchanged)) {
            throw new IllegalStateException("platform returned the unchanged detached target");
        }
        final Tag serialized;
        try {
            // ItemStack.save uses the live registry-aware CODEC, so modded item and
            // component values are measured in the same canonical form used by WAL.
            serialized = result.save(level.registryAccess());
        } catch (RuntimeException encodingFailure) {
            throw new IllegalStateException("platform returned an unencodable result", encodingFailure);
        }
        if (!serializedResultWithinBound(serialized)) {
            throw new IllegalStateException("platform returned an oversized serialized result");
        }
        return new EnchantingPreparedResult(oneBasedRow, result, selection.hiddenDigest());
    }

    static boolean serializedResultWithinBound(Tag serialized) {
        if (serialized == null) return false;
        // Reject obviously oversized trees before DataOutputStream's UTF
        // encoder allocates a byte array, then enforce the actual canonical
        // NBT byte count (including multibyte strings) with a bounded sink.
        if (serialized.sizeInBytes() > MAX_SERIALIZED_RESULT_BYTES) return false;
        try (BoundedByteArrayOutputStream bytes =
                     new BoundedByteArrayOutputStream(MAX_SERIALIZED_RESULT_BYTES);
             DataOutputStream output = new DataOutputStream(bytes)) {
            NbtIo.writeAnyTag(serialized, output);
            output.flush();
            return bytes.size() <= MAX_SERIALIZED_RESULT_BYTES;
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private static final class BoundedByteArrayOutputStream extends ByteArrayOutputStream {
        private final int limit;

        private BoundedByteArrayOutputStream(int limit) {
            this.limit = limit;
        }

        @Override
        public synchronized void write(int value) {
            if (count >= limit) throw new IllegalStateException("serialized result exceeds byte bound");
            super.write(value);
        }

        @Override
        public synchronized void write(byte[] value, int offset, int length) {
            if (length < 0 || count > limit - length) {
                throw new IllegalStateException("serialized result exceeds byte bound");
            }
            super.write(value, offset, length);
        }
    }

    /** Compatibility adapter for existing source-only self-tests; production callers pass a detached stack. */
    @Deprecated
    public static EnchantingPreparedResult recomputeForApply(
            EnchantingPlatform platform,
            ServerLevel level,
            EnchantingOffer offer,
            int oneBasedRow,
            List<ItemStack> inventory) {
        Objects.requireNonNull(inventory, "inventory");
        ItemStack detached = offer.targetSlot() < inventory.size()
                ? inventory.get(offer.targetSlot()).copyWithCount(1)
                : ItemStack.EMPTY;
        return recomputeForApply(platform, level, offer, oneBasedRow, detached);
    }

    /** Re-captures the ordered shelf fingerprint without invoking any hook. */
    public static EnchantingContextFingerprint captureFingerprint(
            EnchantingPlatform platform,
            ServerLevel level,
            BlockPos tablePosition) {
        List<EnchantingPlatform.ShelfObservation> observations = new ArrayList<>();
        float runningPower = 0.0F;
        for (BlockPos offset : EnchantingTableBlock.BOOKSHELF_OFFSETS) {
            EnchantingPlatform.ShelfObservation observation =
                    platform.observeShelf(level, tablePosition, offset);
            observations.add(observation);
            if (observation.valid()) {
                runningPower += observation.powerContribution();
            }
        }
        return EnchantingContextFingerprint.capture(observations, runningPower);
    }

    private static RowSelection select(
            EnchantingPlatform platform,
            ItemStack stack,
            List<EnchantingPlatform.EnchantmentCandidate> candidates,
            int seed,
            int row,
            int cost,
            boolean drawClue) {
        // The int addition is intentional: Java two's-complement overflow is
        // part of the vanilla menu's row RNG contract (decompiled-sources/1.21.1/net/minecraft/world/inventory/EnchantmentMenu.java:193-204).
        int rowSeed = seed + row;
        RandomSource rowRandom = RandomSource.create(rowSeed);
        rowRandom.setSeed(rowSeed);
        List<EnchantingPlatform.EnchantmentCandidate> candidateCopy = List.copyOf(candidates);
        List<EnchantmentInstance> results = new ArrayList<>(EnchantmentHelper.selectEnchantment(
                rowRandom,
                stack,
                cost,
                candidateCopy.stream().map(EnchantingPlatform.EnchantmentCandidate::holder)));
        if (stack.is(Items.BOOK) && results.size() > 1) {
            // Vanilla removes one candidate from a plain book before the clue draw.
            results.remove(rowRandom.nextInt(results.size()));
        }
        EnchantingHiddenDigest hiddenDigest = EnchantingHiddenDigest.ofResults(results, platform);
        String clueId = "unavailable";
        int clueLevel = -1;
        if (drawClue && !results.isEmpty()) {
            EnchantmentInstance clue = results.get(rowRandom.nextInt(results.size()));
            clueId = platform.idOf(clue.enchantment)
                    .map(Object::toString)
                    .orElse("unavailable");
            if (clueId.length() > 128 || !isAscii(clueId)) {
                clueId = "unavailable";
                clueLevel = -1;
            } else {
                clueLevel = clue.level;
            }
        }
        return new RowSelection(results, hiddenDigest, clueId, clueLevel);
    }

    private static boolean isAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    private record RowSelection(
            List<EnchantmentInstance> results,
            EnchantingHiddenDigest hiddenDigest,
            String clueResourceId,
            int clueLevel) {
        private RowSelection {
            results = List.copyOf(results);
        }
    }
}
