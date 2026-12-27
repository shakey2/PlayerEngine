package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge.InventoryContents;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge.InventoryStack;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge.Payload;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Immutable exact-content contract for a supported inventory-bearing block entity.
 *
 * <p>The plan has no acquisition or debit side effect. It only compares the frozen expected slot
 * list with a bounded live view. A later owner (the schematic task) may use {@link #shoppingList}
 * to acquire deficits, while this plan remains the authority for slot identity.</p>
 */
public final class BlockEntityPayloadContentPlan {
    private static final int MAX_TARGET_UNIT_ID_BYTES = 256;

    /** Frozen target identity; slot and operation ids are deliberately not sufficient identity. */
    public record ContentUnitIdentity(
            String targetUnitId, String payloadSemanticHash, long intentSequence) {
        public ContentUnitIdentity {
            targetUnitId = normalizeTargetUnitId(targetUnitId);
            payloadSemanticHash = normalizeDigest(payloadSemanticHash);
            if (intentSequence <= 0) throw new IllegalArgumentException("intent sequence must be positive");
        }

        public ContentUnitIdentity(String targetUnitId, String payloadSemanticHash) {
            this(targetUnitId, payloadSemanticHash, 1L);
        }
    }

    public enum CostMode {
        PAID,
        FREE_BUILD_AUDIT
    }

    public enum MatchStatus {
        MATCHED,
        DEFICIT,
        CONFLICT
    }

    public record ContentDeficit(
            int slot,
            InventoryStack expected,
            Optional<InventoryStack> live,
            boolean replaceablePrestate) {
        public ContentDeficit(int slot, InventoryStack expected, Optional<InventoryStack> live) {
            this(slot, expected, live, false);
        }

        public ContentDeficit {
            Objects.requireNonNull(expected, "expected");
            live = live == null ? Optional.empty() : live;
            if (slot != expected.slot()) {
                throw new IllegalArgumentException("deficit slot does not match expected");
            }
        }

        /** Number of items still required in this exact target slot. */
        public int missingCount() {
            if (replaceablePrestate) return expected.count();
            if (live.isPresent() && !sameVariant(expected, live.get())) {
                return 0;
            }
            return expected.count() - live.map(InventoryStack::count).orElse(0);
        }

        /** Bounded acquisition identity for the missing quantity, not the final target quantity. */
        public InventoryStack missingStack() {
            int count = missingCount();
            if (count <= 0) throw new IllegalStateException("deficit has no missing quantity");
            return new InventoryStack(
                    expected.slot(), expected.itemId(), count, expected.stackFingerprintSha256(),
                    expected.canonicalItemTag());
        }
    }

    public record Audit(
            MatchStatus status,
            InventoryContents expected,
            InventoryContents live,
            List<ContentDeficit> deficits,
            List<InventoryStack> foreignExtras,
            CostMode costMode,
            boolean acquisitionRequired,
            boolean debitRequired) {
        public Audit {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(expected, "expected");
            Objects.requireNonNull(live, "live");
            deficits = List.copyOf(deficits == null ? List.of() : deficits);
            foreignExtras = List.copyOf(foreignExtras == null ? List.of() : foreignExtras);
            Objects.requireNonNull(costMode, "costMode");
            if (costMode == CostMode.FREE_BUILD_AUDIT && (acquisitionRequired || debitRequired)) {
                throw new IllegalArgumentException("content cost mode drift");
            }
            if (debitRequired && !acquisitionRequired) {
                throw new IllegalArgumentException("debit requires acquisition");
            }
        }

        public boolean complete() {
            return status == MatchStatus.MATCHED;
        }

        /** The same exact list is retained for free-build audits, with no acquisition/debit charge. */
        public List<InventoryStack> shoppingList() {
            if (status == MatchStatus.CONFLICT) return List.of();
            ArrayList<InventoryStack> result = new ArrayList<>(deficits.size());
            for (ContentDeficit deficit : deficits) {
                if (deficit.missingCount() > 0) result.add(deficit.missingStack());
            }
            return List.copyOf(result);
        }
    }

    private final UUID operationId;
    private final ContentUnitIdentity contentUnit;
    private final String blockEntityId;
    private final InventoryContents expected;
    private final CostMode costMode;

    private BlockEntityPayloadContentPlan(
            UUID operationId,
            ContentUnitIdentity contentUnit,
            String blockEntityId,
            InventoryContents expected,
            CostMode costMode) {
        this.operationId = Objects.requireNonNull(operationId, "operationId");
        this.contentUnit = Objects.requireNonNull(contentUnit, "contentUnit");
        this.blockEntityId = Objects.requireNonNull(blockEntityId, "blockEntityId");
        this.expected = Objects.requireNonNull(expected, "expected");
        this.costMode = Objects.requireNonNull(costMode, "costMode");
        if ("minecraft:shulker_box".equals(this.blockEntityId)) {
            for (InventoryStack stack : this.expected.stacks()) {
                if (stack.slot() >= BlockEntityPayloadBridge.SHULKER_SLOT_COUNT) {
                    throw new IllegalArgumentException("shulker slot out of range");
                }
                if (!BlockEntityPayloadBridge.isShulkerContentItem(stack.itemId())) {
                    throw new IllegalArgumentException("item cannot fit inside shulker contents");
                }
            }
        }
        if ("minecraft:decorated_pot".equals(this.blockEntityId)) {
            validateDecoratedPotExpected(this.expected);
        }
    }

    /** Builds a plan with a durable replacement/attempt sequence for idempotence. */
    public static BlockEntityPayloadContentPlan fromPayload(
            UUID operationId,
            String targetUnitId,
            long intentSequence,
            Payload payload,
            boolean freeBuilding) {
        Objects.requireNonNull(payload, "payload");
        boolean inventoryPayload = payload.safetyClass()
                == BlockEntityPayloadBridge.SafetyClass.PAID_INVENTORY_CONTENTS;
        boolean potPayload = "minecraft:decorated_pot".equals(payload.blockEntityId())
                && payload.safetyClass() == BlockEntityPayloadBridge.SafetyClass.SAFE_METADATA;
        if (!inventoryPayload && !potPayload) {
            throw new IllegalArgumentException("payload has no paid inventory contents");
        }
        InventoryContents contents = BlockEntityPayloadBridge.inventoryContents(payload);
        return new BlockEntityPayloadContentPlan(
                operationId,
                new ContentUnitIdentity(
                        targetUnitId,
                        BlockEntityPayloadBridge.semanticPayloadSha256(payload),
                        intentSequence),
                payload.blockEntityId(),
                contents,
                freeBuilding ? CostMode.FREE_BUILD_AUDIT : CostMode.PAID);
    }

    /** Builds a direct exact-content plan with a frozen replacement/attempt sequence. */
    public static BlockEntityPayloadContentPlan of(
            UUID operationId,
            String targetUnitId,
            long intentSequence,
            String blockEntityId,
            InventoryContents expected,
            boolean freeBuilding) {
        BlockEntityPayloadBridge.Adapter adapter = BlockEntityPayloadBridge.adapterFor(blockEntityId)
                .orElseThrow(() -> new IllegalArgumentException("unsupported content adapter"));
        if (!Set.of("exact_slot_contents_v1", "exact_sherd_items_v1")
                .contains(adapter.policy().exactContentCostRule())) {
            throw new IllegalArgumentException("adapter has no exact slot content contract");
        }
        return new BlockEntityPayloadContentPlan(
                operationId,
                new ContentUnitIdentity(
                        targetUnitId,
                        inventorySemanticSha256(adapter.blockEntityId(), expected),
                        intentSequence),
                adapter.blockEntityId(),
                expected,
                freeBuilding ? CostMode.FREE_BUILD_AUDIT : CostMode.PAID);
    }

    public UUID operationId() {
        return operationId;
    }

    public ContentUnitIdentity contentUnit() {
        return contentUnit;
    }

    public String targetUnitId() {
        return contentUnit.targetUnitId();
    }

    public String payloadSemanticHash() {
        return contentUnit.payloadSemanticHash();
    }

    public long intentSequence() {
        return contentUnit.intentSequence();
    }

    public String blockEntityId() {
        return blockEntityId;
    }

    public InventoryContents expected() {
        return expected;
    }

    public CostMode costMode() {
        return costMode;
    }

    public Audit audit(InventoryContents live) {
        Objects.requireNonNull(live, "live");
        if ("minecraft:decorated_pot".equals(blockEntityId)) {
            return auditDecoratedPot(live);
        }
        Map<Integer, InventoryStack> actual = bySlot(live);
        ArrayList<ContentDeficit> deficits = new ArrayList<>();
        ArrayList<InventoryStack> foreign = new ArrayList<>();
        for (InventoryStack wanted : expected.stacks()) {
            InventoryStack observed = actual.remove(wanted.slot());
            if (observed == null) {
                deficits.add(new ContentDeficit(wanted.slot(), wanted, Optional.empty()));
            } else if (sameVariant(wanted, observed) && observed.count() < wanted.count()) {
                deficits.add(new ContentDeficit(
                        wanted.slot(), wanted, Optional.of(observed)));
            } else if (!wanted.equals(observed)) {
                deficits.add(new ContentDeficit(
                        wanted.slot(), wanted, Optional.of(observed)));
                foreign.add(observed);
            }
        }
        foreign.addAll(actual.values());
        MatchStatus status = !foreign.isEmpty() ? MatchStatus.CONFLICT
                : !deficits.isEmpty() ? MatchStatus.DEFICIT : MatchStatus.MATCHED;
        return new Audit(
                status,
                expected,
                live,
                deficits,
                foreign,
                costMode,
                costMode == CostMode.PAID && !deficits.isEmpty(),
                costMode == CostMode.PAID && !deficits.isEmpty());
    }

    /**
     * Decorated pots expose four ordered items through one atomic Decorations record.  Only the
     * pristine four-brick prestate is replaceable; every other drift is a foreign conflict.
     */
    private Audit auditDecoratedPot(InventoryContents live) {
        validateDecoratedPotExpected(expected);
        Map<Integer, InventoryStack> actual = bySlot(live);
        ArrayList<ContentDeficit> deficits = new ArrayList<>();
        ArrayList<InventoryStack> foreign = new ArrayList<>();
        for (InventoryStack wanted : expected.stacks()) {
            InventoryStack observed = actual.remove(wanted.slot());
            if (observed == null) {
                foreign.add(wanted);
            } else if (wanted.equals(observed)) {
                // Exact ordered decoration is already settled.
            } else if (isPristinePotBrick(observed)
                    && !"minecraft:brick".equals(wanted.itemId())) {
                deficits.add(new ContentDeficit(
                        wanted.slot(), wanted, Optional.of(observed), true));
            } else {
                foreign.add(observed);
            }
        }
        foreign.addAll(actual.values());
        MatchStatus status = !foreign.isEmpty() ? MatchStatus.CONFLICT
                : !deficits.isEmpty() ? MatchStatus.DEFICIT : MatchStatus.MATCHED;
        return new Audit(
                status,
                expected,
                live,
                deficits,
                foreign,
                costMode,
                costMode == CostMode.PAID && !deficits.isEmpty(),
                costMode == CostMode.PAID && !deficits.isEmpty());
    }

    private static boolean isPristinePotBrick(InventoryStack stack) {
        return stack.slot() >= 0 && stack.slot() < 4
                && stack.count() == 1
                && "minecraft:brick".equals(stack.itemId())
                && BlockEntityPayloadBridge.decoratedPotSherdFingerprint(stack.itemId())
                        .equals(stack.stackFingerprintSha256());
    }

    private static void validateDecoratedPotExpected(InventoryContents contents) {
        if (contents.stacks().size() != 4) {
            throw new IllegalArgumentException("decorated pot requires four ordered sherds");
        }
        for (int index = 0; index < 4; index++) {
            InventoryStack stack = contents.stacks().get(index);
            if (stack.slot() != index || stack.count() != 1
                    || !BlockEntityPayloadBridge.isDecoratedPotSherd(stack.itemId())
                    || !BlockEntityPayloadBridge.decoratedPotSherdFingerprint(stack.itemId())
                            .equals(stack.stackFingerprintSha256())) {
                throw new IllegalArgumentException("invalid decorated pot sherd identity");
            }
        }
    }

    private static boolean sameVariant(InventoryStack left, InventoryStack right) {
        return left.itemId().equals(right.itemId())
                && left.stackFingerprintSha256().equals(right.stackFingerprintSha256())
                && BlockEntityPayloadBridge.canonicalTagSha256(left.canonicalItemTag())
                        .equals(BlockEntityPayloadBridge.canonicalTagSha256(right.canonicalItemTag()));
    }

    private static Map<Integer, InventoryStack> bySlot(InventoryContents contents) {
        TreeMap<Integer, InventoryStack> values = new TreeMap<>();
        for (InventoryStack stack : contents.stacks()) {
            if (values.put(stack.slot(), stack) != null) {
                throw new IllegalArgumentException("duplicate live inventory slot");
            }
        }
        return values;
    }

    private static String normalizeTargetUnitId(String value) {
        if (value == null) throw new IllegalArgumentException("target unit id is required");
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC).strip();
        if (normalized.isEmpty() || normalized.getBytes(StandardCharsets.UTF_8).length
                > MAX_TARGET_UNIT_ID_BYTES) {
            throw new IllegalArgumentException("target unit id is blank or too large");
        }
        for (int index = 0; index < normalized.length(); index++) {
            if (Character.isISOControl(normalized.charAt(index))) {
                throw new IllegalArgumentException("target unit id contains control data");
            }
        }
        return normalized;
    }

    private static String normalizeDigest(String value) {
        if (value == null || !value.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("invalid content semantic digest");
        }
        return value.toLowerCase(java.util.Locale.ROOT);
    }

    private static String inventorySemanticSha256(String blockEntityId, InventoryContents contents) {
        Objects.requireNonNull(blockEntityId, "blockEntityId");
        Objects.requireNonNull(contents, "contents");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(bytes);
            writeString(output, "inventory-content-v1");
            writeString(output, blockEntityId);
            output.writeInt(contents.stacks().size());
            for (InventoryStack stack : contents.stacks()) {
                output.writeInt(stack.slot());
                writeString(output, stack.itemId());
                output.writeInt(stack.count());
                writeString(output, stack.stackFingerprintSha256());
                writeString(output, BlockEntityPayloadBridge.canonicalTagSha256(
                        stack.canonicalItemTag()));
            }
            output.flush();
            return sha256Hex(bytes.toByteArray());
        } catch (IOException impossible) {
            throw new IllegalStateException("in-memory content identity encoding failed", impossible);
        }
    }

    private static void writeString(DataOutputStream output, String value) throws IOException {
        byte[] bytes = Normalizer.normalize(value, Normalizer.Form.NFC)
                .getBytes(StandardCharsets.UTF_8);
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(value & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
