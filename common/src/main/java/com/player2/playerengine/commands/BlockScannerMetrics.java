package com.player2.playerengine.commands;

/**
 * Bounded scanner counters.  The mutable accumulator is deliberately package-private; callers
 * receive an immutable snapshot so diagnostics cannot expose per-cell state.
 */
public final class BlockScannerMetrics {
    private final int nearCellReads;
    private final int prospectCellReads;
    private final int prospectSectionProbes;
    private final int unavailableChunkAttempts;
    private final int prospectColumnCapRejects;
    private final int stalePublicationRejects;
    private final int advisoryEvictions;
    private final int priorityReads;
    private final int reconciliationReads;
    private final int prospectRequests;

    public BlockScannerMetrics(
            int nearCellReads,
            int prospectCellReads,
            int prospectSectionProbes,
            int unavailableChunkAttempts,
            int prospectColumnCapRejects,
            int stalePublicationRejects,
            int advisoryEvictions,
            int priorityReads,
            int reconciliationReads,
            int prospectRequests) {
        this.nearCellReads = nonNegative(nearCellReads, "nearCellReads");
        this.prospectCellReads = nonNegative(prospectCellReads, "prospectCellReads");
        this.prospectSectionProbes = nonNegative(prospectSectionProbes, "prospectSectionProbes");
        this.unavailableChunkAttempts = nonNegative(unavailableChunkAttempts, "unavailableChunkAttempts");
        this.prospectColumnCapRejects = nonNegative(prospectColumnCapRejects, "prospectColumnCapRejects");
        this.stalePublicationRejects = nonNegative(stalePublicationRejects, "stalePublicationRejects");
        this.advisoryEvictions = nonNegative(advisoryEvictions, "advisoryEvictions");
        this.priorityReads = nonNegative(priorityReads, "priorityReads");
        this.reconciliationReads = nonNegative(reconciliationReads, "reconciliationReads");
        this.prospectRequests = nonNegative(prospectRequests, "prospectRequests");
    }

    public static BlockScannerMetrics zero() {
        return new BlockScannerMetrics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    public int nearCellReads() {
        return this.nearCellReads;
    }

    public int prospectCellReads() {
        return this.prospectCellReads;
    }

    public int prospectSectionProbes() {
        return this.prospectSectionProbes;
    }

    public int unavailableChunkAttempts() {
        return this.unavailableChunkAttempts;
    }

    public int prospectColumnCapRejects() {
        return this.prospectColumnCapRejects;
    }

    public int stalePublicationRejects() {
        return this.stalePublicationRejects;
    }

    public int advisoryEvictions() {
        return this.advisoryEvictions;
    }

    public int priorityReads() {
        return this.priorityReads;
    }

    public int reconciliationReads() {
        return this.reconciliationReads;
    }

    public int prospectRequests() {
        return this.prospectRequests;
    }

    public int totalCellReads() {
        return this.nearCellReads + this.prospectCellReads;
    }

    Mutable mutableCopy() {
        return new Mutable(this);
    }

    private static int nonNegative(int value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " cannot be negative");
        }
        return value;
    }

    @Override
    public String toString() {
        return "BlockScannerMetrics[nearCellReads=" + this.nearCellReads
                + ", prospectCellReads=" + this.prospectCellReads
                + ", prospectSectionProbes=" + this.prospectSectionProbes
                + ", unavailableChunkAttempts=" + this.unavailableChunkAttempts
                + ", prospectColumnCapRejects=" + this.prospectColumnCapRejects
                + ", stalePublicationRejects=" + this.stalePublicationRejects
                + ", advisoryEvictions=" + this.advisoryEvictions
                + ", priorityReads=" + this.priorityReads
                + ", reconciliationReads=" + this.reconciliationReads
                + ", prospectRequests=" + this.prospectRequests + "]";
    }

    static final class Mutable {
        int nearCellReads;
        int prospectCellReads;
        int prospectSectionProbes;
        int unavailableChunkAttempts;
        int prospectColumnCapRejects;
        int stalePublicationRejects;
        int advisoryEvictions;
        int priorityReads;
        int reconciliationReads;
        int prospectRequests;

        Mutable() {
        }

        Mutable(BlockScannerMetrics snapshot) {
            this.nearCellReads = snapshot.nearCellReads;
            this.prospectCellReads = snapshot.prospectCellReads;
            this.prospectSectionProbes = snapshot.prospectSectionProbes;
            this.unavailableChunkAttempts = snapshot.unavailableChunkAttempts;
            this.prospectColumnCapRejects = snapshot.prospectColumnCapRejects;
            this.stalePublicationRejects = snapshot.stalePublicationRejects;
            this.advisoryEvictions = snapshot.advisoryEvictions;
            this.priorityReads = snapshot.priorityReads;
            this.reconciliationReads = snapshot.reconciliationReads;
            this.prospectRequests = snapshot.prospectRequests;
        }

        void clearTick() {
            this.nearCellReads = 0;
            this.prospectCellReads = 0;
            this.prospectSectionProbes = 0;
            this.unavailableChunkAttempts = 0;
            this.prospectColumnCapRejects = 0;
            this.stalePublicationRejects = 0;
            this.advisoryEvictions = 0;
            this.priorityReads = 0;
            this.reconciliationReads = 0;
            this.prospectRequests = 0;
        }

        BlockScannerMetrics snapshot() {
            return new BlockScannerMetrics(
                    this.nearCellReads,
                    this.prospectCellReads,
                    this.prospectSectionProbes,
                    this.unavailableChunkAttempts,
                    this.prospectColumnCapRejects,
                    this.stalePublicationRejects,
                    this.advisoryEvictions,
                    this.priorityReads,
                    this.reconciliationReads,
                    this.prospectRequests);
        }
    }
}
