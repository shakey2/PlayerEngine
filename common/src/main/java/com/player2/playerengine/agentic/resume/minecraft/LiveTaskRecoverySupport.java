package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.ResourceEffect;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

final class LiveTaskRecoverySupport {
    static final CustodyContract OWNER_INVENTORY_PRESENCE = new CustodyContract(
            InventoryCustodyRecoveryProtocol.ID,
            CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.PRESENCE,
            true);

    private LiveTaskRecoverySupport() {}

    static String validateCapture(
            String kind, LiveTaskRecoveryBridge.CaptureRequest request) {
        StepRecoveryContract contract = request.contract();
        RecoveryCheckpoint current = request.current();
        if (!kind.equals(contract.kind())) return "bridge_contract_kind_mismatch";
        if (!contract.stepId().equals(current.activeStepId())) return "bridge_step_id_mismatch";
        if (contract.order() != current.cursor()) return "bridge_step_order_mismatch";
        if (!contract.checkpointCodecId().equals(current.checkpointCodecId())) {
            return "bridge_checkpoint_codec_mismatch";
        }
        return null;
    }

    static String validateReconstruction(
            String kind, AgenticStepSpec frozenStep, StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint) {
        if (!kind.equals(frozenStep.kind()) || !kind.equals(contract.kind())) {
            return "bridge_frozen_kind_mismatch";
        }
        if (!contract.stepId().equals(frozenStep.id())
                || !contract.stepId().equals(checkpoint.activeStepId())) {
            return "bridge_frozen_step_mismatch";
        }
        if (contract.order() != checkpoint.cursor()) return "bridge_frozen_order_mismatch";
        if (!contract.checkpointCodecId().equals(checkpoint.checkpointCodecId())) {
            return "bridge_checkpoint_codec_mismatch";
        }
        return null;
    }

    static RecoveryCheckpoint checkpoint(
            LiveTaskRecoveryBridge.CaptureRequest request,
            RecoveryCheckpoint.Phase phase,
            Map<String, TypedValue> state,
            List<ResourceReceipt> receipts) {
        List<ResourceReceipt> merged = new ArrayList<>(request.current().settledReceipts());
        merged.addAll(receipts);
        return new RecoveryCheckpoint(
                request.current().checkpointId(),
                request.current().cursor(),
                request.current().activeStepId(),
                phase,
                request.current().attemptId(),
                request.hardDeadlineEpochMs(),
                request.remainingActiveTickBudget(),
                request.current().checkpointCodecId(),
                request.current().checkpointCodecVersion(),
                state,
                merged);
    }

    static Optional<ResourceEffect> uniqueOutput(
            StepRecoveryContract contract, ResourceKey key) {
        ResourceEffect match = null;
        for (ResourceEffect output : contract.outputs()) {
            if (!output.selector().accepts(key)) continue;
            if (match != null) return Optional.empty();
            match = output;
        }
        return Optional.ofNullable(match);
    }

    static ResourceReceipt inventoryCredit(
            LiveTaskRecoveryBridge.CaptureRequest request,
            ResourceEffect output,
            ResourceKey key,
            long units,
            long sequence,
            String receiptToken) {
        return new ResourceReceipt(
                RecoveryIds.semanticId(
                        "playerengine:live_task_receipt",
                        request.operationId().toString(),
                        request.executionId().toString(),
                        request.contract().stepId(),
                        receiptToken),
                request.current().attemptId(),
                request.contract().stepId(),
                sequence,
                new ResourceReceipt.ResourceDelta(
                        output.effectId(), key, units,
                        ResourceReceipt.DeltaKind.CREDIT,
                        OWNER_INVENTORY_PRESENCE));
    }

    static String digest(String domain, String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            put(digest, domain);
            for (String value : values) put(digest, value);
            byte[] bytes = digest.digest();
            StringBuilder result = new StringBuilder(64);
            for (byte value : bytes) {
                result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    static Map<String, String> normalizedArgs(AgenticStepSpec step) {
        Map<String, String> normalized = new LinkedHashMap<>();
        Map<String, String> args = step.args() == null ? Map.of() : step.args();
        for (Map.Entry<String, String> entry : args.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            normalized.put(entry.getKey().toLowerCase(Locale.ROOT).replace("_", ""),
                    entry.getValue());
        }
        return Map.copyOf(normalized);
    }

    static long count(Map<String, TypedValue> state, String key) {
        TypedValue value = state.get(key);
        if (!(value instanceof TypedValue.CountValue count)) {
            throw new IllegalArgumentException("missing checkpoint count: " + key);
        }
        return count.value();
    }

    static boolean bool(Map<String, TypedValue> state, String key) {
        TypedValue value = state.get(key);
        if (!(value instanceof TypedValue.BooleanValue bool)) {
            throw new IllegalArgumentException("missing checkpoint boolean: " + key);
        }
        return bool.value();
    }

    static String token(Map<String, TypedValue> state, String key) {
        TypedValue value = state.get(key);
        if (!(value instanceof TypedValue.TokenValue token)) {
            throw new IllegalArgumentException("missing checkpoint token: " + key);
        }
        return token.value();
    }

    static String digestValue(Map<String, TypedValue> state, String key) {
        TypedValue value = state.get(key);
        if (!(value instanceof TypedValue.DigestValue digest)) {
            throw new IllegalArgumentException("missing checkpoint digest: " + key);
        }
        return digest.digest();
    }

    static TypedValue.CoordinateValue coordinate(Map<String, TypedValue> state, String key) {
        TypedValue value = state.get(key);
        if (!(value instanceof TypedValue.CoordinateValue coordinate)) {
            throw new IllegalArgumentException("missing checkpoint coordinate: " + key);
        }
        return coordinate;
    }

    private static void put(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }
}
