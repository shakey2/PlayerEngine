package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Bounded persisted plan/receipts for one crash-reconcilable custody transfer. */
public record CustodyTransferJournal(
        Protocol protocol,
        Phase phase,
        UUID sourceReceiptId,
        UUID destinationReceiptId,
        ResourceKey resource,
        long units,
        String payloadCodecId,
        String payloadBase64,
        String payloadSha256,
        long preSourceResourceUnits,
        long preDestinationResourceUnits,
        List<SlotPlan> sourceSlots,
        List<SlotPlan> destinationSlots,
        int sourceProgressSlots,
        int destinationEscrowSlots,
        int destinationProgressSlots,
        int destinationInstalledSlots,
        FurnaceOutputLock furnaceOutputLock
) {
    public static final int MAX_TRANSFER_SLOTS = 64;
    public static final int MAX_PAYLOAD_BASE64_CHARS = 16_384;

    public CustodyTransferJournal {
        Objects.requireNonNull(protocol, "protocol");
        Objects.requireNonNull(phase, "phase");
        sourceSlots = normalizedSlots(sourceSlots, "sourceSlots");
        destinationSlots = normalizedSlots(destinationSlots, "destinationSlots");
        Objects.requireNonNull(furnaceOutputLock, "furnaceOutputLock");
        if (protocol == Protocol.NONE) {
            if (phase != Phase.NONE || sourceReceiptId != null || destinationReceiptId != null
                    || resource != null || units != 0L || !Objects.requireNonNull(payloadCodecId).isEmpty()
                    || !Objects.requireNonNull(payloadBase64).isEmpty()
                    || !Objects.requireNonNull(payloadSha256).isEmpty()
                    || preSourceResourceUnits != 0L || preDestinationResourceUnits != 0L
                    || !sourceSlots.isEmpty() || !destinationSlots.isEmpty()
                    || sourceProgressSlots != 0 || destinationEscrowSlots != 0
                    || destinationProgressSlots != 0 || destinationInstalledSlots != 0
                    || furnaceOutputLock.active()) {
                throw new IllegalArgumentException("empty transfer journal contains transfer state");
            }
        } else {
            if (phase == Phase.NONE) throw new IllegalArgumentException("transfer protocol requires a phase");
            sourceReceiptId = RecoveryIds.require(sourceReceiptId, "source transfer receipt id");
            destinationReceiptId = RecoveryIds.require(destinationReceiptId, "destination transfer receipt id");
            Objects.requireNonNull(resource, "transfer resource");
            RecoverySchema.requireUnits(units, "transfer units");
            if (units == 0L) throw new IllegalArgumentException("transfer units must be positive");
            payloadCodecId = RecoverySchema.requireToken(payloadCodecId, "transfer payload codec id");
            payloadBase64 = RecoverySchema.requireAscii(
                    payloadBase64, 1, MAX_PAYLOAD_BASE64_CHARS, "transfer payload");
            payloadSha256 = RecoverySchema.requireSha256(payloadSha256, "transfer payload digest");
            RecoverySchema.requireUnits(preSourceResourceUnits, "pre-transfer source units");
            RecoverySchema.requireUnits(preDestinationResourceUnits, "pre-transfer destination units");
            if (preSourceResourceUnits < units || sourceSlots.isEmpty() || destinationSlots.isEmpty()) {
                throw new IllegalArgumentException("transfer plan lacks exact bounded source/destination capacity");
            }
            long sourcePlanned = checkedSlotTotal(sourceSlots, "source transfer units");
            long destinationPlanned = checkedSlotTotal(destinationSlots, "destination transfer units");
            if (sourcePlanned != units || destinationPlanned != units) {
                throw new IllegalArgumentException("transfer slot plan does not conserve payload units");
            }
            for (SlotPlan source : sourceSlots) {
                if (source.transferUnits() > source.beforeUnits()) {
                    throw new IllegalArgumentException("source slot transfer exceeds pre-transfer units");
                }
            }
            if (sourceReceiptId.equals(destinationReceiptId)) {
                throw new IllegalArgumentException("source and destination receipts must be distinct");
            }
            if (sourceProgressSlots < 0 || sourceProgressSlots > sourceSlots.size()
                    || destinationEscrowSlots < 0
                    || destinationEscrowSlots > destinationSlots.size()
                    || destinationProgressSlots < 0
                    || destinationProgressSlots > destinationSlots.size()
                    || destinationInstalledSlots < 0
                    || destinationInstalledSlots > destinationSlots.size()
                    || destinationInstalledSlots > destinationProgressSlots) {
                throw new IllegalArgumentException("transfer slot progress out of bounds");
            }
            switch (phase) {
                case PLANNED -> {
                    if (destinationEscrowSlots != 0 || destinationProgressSlots != 0
                            || destinationInstalledSlots != 0) {
                        throw new IllegalArgumentException(
                                "destination progress cannot precede the source receipt");
                    }
                }
                case SOURCE_REMOVED -> {
                    if (sourceProgressSlots != sourceSlots.size()) {
                        throw new IllegalArgumentException(
                                "source receipt requires every source slot acknowledgement");
                    }
                    if (destinationProgressSlots != 0 || destinationInstalledSlots != 0) {
                        throw new IllegalArgumentException(
                                "destination installation cannot precede durable escrow");
                    }
                }
                case DESTINATION_COMMITTED -> {
                    if (sourceProgressSlots != sourceSlots.size()
                            || destinationEscrowSlots != destinationSlots.size()) {
                        throw new IllegalArgumentException(
                                "destination receipt requires every escrow acknowledgement");
                    }
                }
                case NONE -> throw new IllegalArgumentException("transfer protocol requires a phase");
            }
            if (furnaceOutputLock.active()) {
                if (furnaceOutputLock.state() == FurnaceOutputLock.State.PLANNED
                        && (phase != Phase.PLANNED || sourceProgressSlots != 0)) {
                    throw new IllegalArgumentException(
                            "source progress cannot precede the durable furnace output lock");
                }
                if ((furnaceOutputLock.state() == FurnaceOutputLock.State.RELEASE_AUTHORIZED
                        || furnaceOutputLock.state() == FurnaceOutputLock.State.RELEASED)
                        && (phase != Phase.DESTINATION_COMMITTED
                        || destinationInstalledSlots != destinationSlots.size())) {
                    throw new IllegalArgumentException(
                            "furnace output release requires every installed-slot receipt");
                }
            }
        }
    }

    /** Compatibility constructor for callers that create a fresh PLANNED journal. */
    public CustodyTransferJournal(
            Protocol protocol,
            Phase phase,
            UUID sourceReceiptId,
            UUID destinationReceiptId,
            ResourceKey resource,
            long units,
            String payloadCodecId,
            String payloadBase64,
            String payloadSha256,
            long preSourceResourceUnits,
            long preDestinationResourceUnits,
            List<SlotPlan> sourceSlots,
            List<SlotPlan> destinationSlots
    ) {
        this(protocol, phase, sourceReceiptId, destinationReceiptId, resource, units,
                payloadCodecId, payloadBase64, payloadSha256, preSourceResourceUnits,
                preDestinationResourceUnits, sourceSlots, destinationSlots,
                phase == Phase.PLANNED ? 0 : sourceSlots.size(),
                phase == Phase.DESTINATION_COMMITTED ? destinationSlots.size() : 0,
                phase == Phase.DESTINATION_COMMITTED ? destinationSlots.size() : 0,
                phase == Phase.DESTINATION_COMMITTED ? destinationSlots.size() : 0,
                FurnaceOutputLock.none());
    }

    public static CustodyTransferJournal none() {
        return new CustodyTransferJournal(Protocol.NONE, Phase.NONE, null, null, null, 0L,
                "", "", "", 0L, 0L, List.of(), List.of(), 0, 0, 0, 0,
                FurnaceOutputLock.none());
    }

    public CustodyTransferJournal advance(Phase next) {
        Objects.requireNonNull(next, "next");
        if (protocol == Protocol.NONE || next.ordinal() != phase.ordinal() + 1) {
            throw new IllegalStateException("custody transfer phase must advance exactly once");
        }
        if (phase == Phase.PLANNED && sourceProgressSlots != sourceSlots.size()) {
            throw new IllegalStateException("source phase cannot advance before every slot receipt");
        }
        if (phase == Phase.SOURCE_REMOVED
                && destinationEscrowSlots != destinationSlots.size()) {
            throw new IllegalStateException(
                    "destination phase cannot advance before every escrow receipt");
        }
        return new CustodyTransferJournal(protocol, next, sourceReceiptId, destinationReceiptId,
                resource, units, payloadCodecId, payloadBase64, payloadSha256,
                preSourceResourceUnits, preDestinationResourceUnits, sourceSlots, destinationSlots,
                sourceProgressSlots, destinationEscrowSlots, destinationProgressSlots,
                destinationInstalledSlots, furnaceOutputLock);
    }

    public CustodyTransferJournal acknowledgeNextSourceSlot() {
        if (phase != Phase.PLANNED || sourceProgressSlots >= sourceSlots.size()) {
            throw new IllegalStateException("no source slot is awaiting acknowledgement");
        }
        if (furnaceOutputLock.active()
                && furnaceOutputLock.state() == FurnaceOutputLock.State.PLANNED) {
            throw new IllegalStateException(
                    "source mutation cannot precede the durable furnace output lock");
        }
        return new CustodyTransferJournal(protocol, phase, sourceReceiptId, destinationReceiptId,
                resource, units, payloadCodecId, payloadBase64, payloadSha256,
                preSourceResourceUnits, preDestinationResourceUnits, sourceSlots, destinationSlots,
                sourceProgressSlots + 1, destinationEscrowSlots, destinationProgressSlots,
                destinationInstalledSlots, furnaceOutputLock);
    }

    public CustodyTransferJournal acknowledgeNextDestinationEscrow() {
        if (phase != Phase.SOURCE_REMOVED
                || destinationEscrowSlots >= destinationSlots.size()) {
            throw new IllegalStateException("no destination escrow is awaiting acknowledgement");
        }
        return new CustodyTransferJournal(protocol, phase, sourceReceiptId, destinationReceiptId,
                resource, units, payloadCodecId, payloadBase64, payloadSha256,
                preSourceResourceUnits, preDestinationResourceUnits, sourceSlots, destinationSlots,
                sourceProgressSlots, destinationEscrowSlots + 1, destinationProgressSlots,
                destinationInstalledSlots, furnaceOutputLock);
    }

    /** Durably authorizes replacement of the next owned sentinel with its exact real stack. */
    public CustodyTransferJournal authorizeNextDestinationInstall() {
        if (phase != Phase.DESTINATION_COMMITTED
                || destinationProgressSlots >= destinationSlots.size()
                || destinationInstalledSlots != destinationProgressSlots) {
            throw new IllegalStateException("no destination installation is awaiting authorization");
        }
        return new CustodyTransferJournal(protocol, phase, sourceReceiptId, destinationReceiptId,
                resource, units, payloadCodecId, payloadBase64, payloadSha256,
                preSourceResourceUnits, preDestinationResourceUnits, sourceSlots, destinationSlots,
                sourceProgressSlots, destinationEscrowSlots, destinationProgressSlots + 1,
                destinationInstalledSlots, furnaceOutputLock);
    }

    /** Durably acknowledges one exact real-stack installation after its authorization CAS. */
    public CustodyTransferJournal acknowledgeNextDestinationInstall() {
        if (phase != Phase.DESTINATION_COMMITTED
                || destinationInstalledSlots >= destinationProgressSlots) {
            throw new IllegalStateException("no destination installation is awaiting acknowledgement");
        }
        return new CustodyTransferJournal(protocol, phase, sourceReceiptId, destinationReceiptId,
                resource, units, payloadCodecId, payloadBase64, payloadSha256,
                preSourceResourceUnits, preDestinationResourceUnits, sourceSlots, destinationSlots,
                sourceProgressSlots, destinationEscrowSlots, destinationProgressSlots,
                destinationInstalledSlots + 1, furnaceOutputLock);
    }

    /** Acknowledges the full-capacity output sentinel before any owner source is removed. */
    public CustodyTransferJournal acknowledgeFurnaceOutputLock() {
        if (!furnaceOutputLock.active()
                || furnaceOutputLock.state() != FurnaceOutputLock.State.PLANNED
                || phase != Phase.PLANNED || sourceProgressSlots != 0) {
            throw new IllegalStateException("furnace output lock is not awaiting acknowledgement");
        }
        return withFurnaceOutputLock(furnaceOutputLock.withState(FurnaceOutputLock.State.HELD));
    }

    /** Write-ahead authorization persisted only after APPLIED and claim evidence are durable. */
    public CustodyTransferJournal authorizeFurnaceOutputRelease() {
        if (!cleanupPending() || furnaceOutputLock.state() != FurnaceOutputLock.State.HELD) {
            throw new IllegalStateException("furnace output lock is not awaiting release authorization");
        }
        return withFurnaceOutputLock(
                furnaceOutputLock.withState(FurnaceOutputLock.State.RELEASE_AUTHORIZED));
    }

    /** Acknowledges exact output restoration (or post-authorization furnace progress). */
    public CustodyTransferJournal acknowledgeFurnaceOutputReleased() {
        if (!furnaceOutputLock.active()
                || furnaceOutputLock.state() != FurnaceOutputLock.State.RELEASE_AUTHORIZED) {
            throw new IllegalStateException("furnace output release is not awaiting acknowledgement");
        }
        return withFurnaceOutputLock(furnaceOutputLock.withState(FurnaceOutputLock.State.RELEASED));
    }

    private CustodyTransferJournal withFurnaceOutputLock(FurnaceOutputLock next) {
        return new CustodyTransferJournal(protocol, phase, sourceReceiptId, destinationReceiptId,
                resource, units, payloadCodecId, payloadBase64, payloadSha256,
                preSourceResourceUnits, preDestinationResourceUnits, sourceSlots, destinationSlots,
                sourceProgressSlots, destinationEscrowSlots, destinationProgressSlots,
                destinationInstalledSlots, next);
    }

    /** True only for one CAS-sized metadata transition over the same immutable transfer plan. */
    public boolean isSingleDurableSuccessorOf(CustodyTransferJournal previous) {
        Objects.requireNonNull(previous, "previous");
        if (previous.protocol == Protocol.NONE || protocol != previous.protocol
                || !sourceReceiptId.equals(previous.sourceReceiptId)
                || !destinationReceiptId.equals(previous.destinationReceiptId)
                || !resource.equals(previous.resource) || units != previous.units
                || !payloadCodecId.equals(previous.payloadCodecId)
                || !payloadBase64.equals(previous.payloadBase64)
                || !payloadSha256.equals(previous.payloadSha256)
                || preSourceResourceUnits != previous.preSourceResourceUnits
                || preDestinationResourceUnits != previous.preDestinationResourceUnits
                || !sourceSlots.equals(previous.sourceSlots)
                || !destinationSlots.equals(previous.destinationSlots)
                || !furnaceOutputLock.samePlanAs(previous.furnaceOutputLock)) {
            return false;
        }
        if (phase == previous.phase) {
            return phase == Phase.PLANNED
                    && sourceProgressSlots == previous.sourceProgressSlots + 1
                    && destinationEscrowSlots == previous.destinationEscrowSlots
                    && destinationProgressSlots == previous.destinationProgressSlots
                    && destinationInstalledSlots == previous.destinationInstalledSlots
                    && furnaceOutputLock.state() == previous.furnaceOutputLock.state()
                    || phase == Phase.SOURCE_REMOVED
                    && sourceProgressSlots == previous.sourceProgressSlots
                    && destinationEscrowSlots == previous.destinationEscrowSlots + 1
                    && destinationProgressSlots == previous.destinationProgressSlots
                    && destinationInstalledSlots == previous.destinationInstalledSlots
                    && furnaceOutputLock.state() == previous.furnaceOutputLock.state()
                    || phase == Phase.DESTINATION_COMMITTED
                    && sourceProgressSlots == previous.sourceProgressSlots
                    && destinationEscrowSlots == previous.destinationEscrowSlots
                    && destinationProgressSlots == previous.destinationProgressSlots + 1
                    && destinationInstalledSlots == previous.destinationInstalledSlots
                    && furnaceOutputLock.state() == previous.furnaceOutputLock.state()
                    || phase == Phase.DESTINATION_COMMITTED
                    && sourceProgressSlots == previous.sourceProgressSlots
                    && destinationEscrowSlots == previous.destinationEscrowSlots
                    && destinationProgressSlots == previous.destinationProgressSlots
                    && destinationInstalledSlots == previous.destinationInstalledSlots + 1
                    && furnaceOutputLock.state() == previous.furnaceOutputLock.state()
                    || sourceProgressSlots == previous.sourceProgressSlots
                    && destinationEscrowSlots == previous.destinationEscrowSlots
                    && destinationProgressSlots == previous.destinationProgressSlots
                    && destinationInstalledSlots == previous.destinationInstalledSlots
                    && furnaceOutputLock.state().ordinal()
                    == previous.furnaceOutputLock.state().ordinal() + 1;
        }
        return phase.ordinal() == previous.phase.ordinal() + 1
                && sourceProgressSlots == previous.sourceProgressSlots
                && destinationEscrowSlots == previous.destinationEscrowSlots
                && destinationProgressSlots == previous.destinationProgressSlots
                && destinationInstalledSlots == previous.destinationInstalledSlots
                && furnaceOutputLock.state() == previous.furnaceOutputLock.state();
    }

    public boolean complete() {
        return protocol == Protocol.NONE || phase == Phase.DESTINATION_COMMITTED
                && destinationInstalledSlots == destinationSlots.size()
                && (!furnaceOutputLock.active()
                || furnaceOutputLock.state() != FurnaceOutputLock.State.PLANNED);
    }

    public boolean cleanupPending() {
        return complete() && furnaceOutputLock.active()
                && furnaceOutputLock.state() != FurnaceOutputLock.State.RELEASED;
    }

    public enum Protocol { NONE, OWNER_TO_CONTAINER, CONTAINER_TO_OWNER }

    public enum Phase { NONE, PLANNED, SOURCE_REMOVED, DESTINATION_COMMITTED }

    public record SlotPlan(
            int slot,
            ResourceKey resource,
            long beforeUnits,
            long transferUnits,
            String componentSha256
    ) {
        public SlotPlan {
            if (slot < 0 || slot >= 256) throw new IllegalArgumentException("transfer slot out of bounds");
            Objects.requireNonNull(resource, "slot resource");
            RecoverySchema.requireUnits(beforeUnits, "slot pre-transfer units");
            RecoverySchema.requireUnits(transferUnits, "slot transfer units");
            if (transferUnits == 0L) {
                throw new IllegalArgumentException("slot transfer must be positive");
            }
            componentSha256 = RecoverySchema.requireSha256(componentSha256, "slot component digest");
        }
    }

    /** Exact full-output-slot lock plan; empty payload fields represent an empty output stack. */
    public record FurnaceOutputLock(
            UUID receiptId,
            State state,
            String expectedOutputPayloadBase64,
            String expectedOutputPayloadSha256,
            String restoreOutputPayloadBase64,
            String restoreOutputPayloadSha256
    ) {
        public FurnaceOutputLock {
            Objects.requireNonNull(state, "furnace output lock state");
            expectedOutputPayloadBase64 = Objects.requireNonNull(
                    expectedOutputPayloadBase64, "expected output payload");
            expectedOutputPayloadSha256 = Objects.requireNonNull(
                    expectedOutputPayloadSha256, "expected output payload digest");
            restoreOutputPayloadBase64 = Objects.requireNonNull(
                    restoreOutputPayloadBase64, "restore output payload");
            restoreOutputPayloadSha256 = Objects.requireNonNull(
                    restoreOutputPayloadSha256, "restore output payload digest");
            if (state == State.NONE) {
                if (receiptId != null || !expectedOutputPayloadBase64.isEmpty()
                        || !expectedOutputPayloadSha256.isEmpty()
                        || !restoreOutputPayloadBase64.isEmpty()
                        || !restoreOutputPayloadSha256.isEmpty()) {
                    throw new IllegalArgumentException("empty furnace output lock contains state");
                }
            } else {
                receiptId = RecoveryIds.require(receiptId, "furnace output lock receipt id");
                requirePayloadPair(expectedOutputPayloadBase64, expectedOutputPayloadSha256,
                        "expected furnace output");
                requirePayloadPair(restoreOutputPayloadBase64, restoreOutputPayloadSha256,
                        "restored furnace output");
            }
        }

        public static FurnaceOutputLock none() {
            return new FurnaceOutputLock(null, State.NONE, "", "", "", "");
        }

        public static FurnaceOutputLock planned(
                UUID receiptId,
                String expectedBase64,
                String expectedSha256,
                String restoreBase64,
                String restoreSha256
        ) {
            return new FurnaceOutputLock(receiptId, State.PLANNED,
                    expectedBase64, expectedSha256, restoreBase64, restoreSha256);
        }

        public boolean active() {
            return state != State.NONE;
        }

        public boolean expectedOutputEmpty() {
            return expectedOutputPayloadBase64.isEmpty();
        }

        public boolean restoreOutputEmpty() {
            return restoreOutputPayloadBase64.isEmpty();
        }

        private FurnaceOutputLock withState(State next) {
            if (!active() || next.ordinal() != state.ordinal() + 1) {
                throw new IllegalStateException("furnace output lock state must advance exactly once");
            }
            return new FurnaceOutputLock(receiptId, next,
                    expectedOutputPayloadBase64, expectedOutputPayloadSha256,
                    restoreOutputPayloadBase64, restoreOutputPayloadSha256);
        }

        private boolean samePlanAs(FurnaceOutputLock previous) {
            return Objects.equals(receiptId, previous.receiptId)
                    && expectedOutputPayloadBase64.equals(previous.expectedOutputPayloadBase64)
                    && expectedOutputPayloadSha256.equals(previous.expectedOutputPayloadSha256)
                    && restoreOutputPayloadBase64.equals(previous.restoreOutputPayloadBase64)
                    && restoreOutputPayloadSha256.equals(previous.restoreOutputPayloadSha256);
        }

        private static void requirePayloadPair(String base64, String sha256, String field) {
            if (base64.isEmpty() != sha256.isEmpty()) {
                throw new IllegalArgumentException(field + " payload/digest mismatch");
            }
            if (!base64.isEmpty()) {
                RecoverySchema.requireAscii(base64, 1, MAX_PAYLOAD_BASE64_CHARS, field + " payload");
                RecoverySchema.requireSha256(sha256, field + " payload digest");
            }
        }

        public enum State { NONE, PLANNED, HELD, RELEASE_AUTHORIZED, RELEASED }
    }

    private static List<SlotPlan> normalizedSlots(List<SlotPlan> values, String field) {
        Objects.requireNonNull(values, field);
        if (values.size() > MAX_TRANSFER_SLOTS) {
            throw new IllegalArgumentException(field + " exceeds transfer slot bound");
        }
        ArrayList<SlotPlan> sorted = new ArrayList<>(values);
        sorted.forEach(value -> Objects.requireNonNull(value, field + " entry"));
        sorted.sort(Comparator.comparingInt(SlotPlan::slot));
        HashSet<Integer> seen = new HashSet<>();
        for (SlotPlan value : sorted) {
            if (!seen.add(value.slot())) throw new IllegalArgumentException("duplicate transfer slot");
        }
        return List.copyOf(sorted);
    }

    private static long checkedSlotTotal(List<SlotPlan> slots, String field) {
        long total = 0L;
        for (SlotPlan slot : slots) {
            total = RecoverySchema.checkedAdd(total, slot.transferUnits(), field);
        }
        return total;
    }
}
