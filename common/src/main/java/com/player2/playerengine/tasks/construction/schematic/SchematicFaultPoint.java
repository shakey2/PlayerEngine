package com.player2.playerengine.tasks.construction.schematic;

import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/**
 * The complete fault boundary for one schematic unit.  Faults are tokens, rather than exception
 * text, so a recovery record can never accidentally persist an unbounded diagnostic.
 */
public enum SchematicFaultPoint {
    BEFORE_USE_ON,
    AFTER_USE_ON,
    BEFORE_BREAK,
    AFTER_BREAK,
    BEFORE_ITEM_DEBIT,
    AFTER_ITEM_DEBIT,
    BEFORE_ITEM_TRANSFER,
    AFTER_ITEM_TRANSFER,
    BEFORE_PAYLOAD_APPLY,
    AFTER_PAYLOAD_APPLY,
    BEFORE_RECEIPT_PERSIST,
    AFTER_RECEIPT_PERSIST,
    BEFORE_CHECKPOINT_PERSIST,
    AFTER_CHECKPOINT_PERSIST,
    BEFORE_COMMIT_MARKER,
    AFTER_COMMIT_MARKER,
    BEFORE_SOFT_COMMIT,
    AFTER_SOFT_COMMIT,
    BEFORE_PROMOTION,
    AFTER_PROMOTION,
    BEFORE_CALLBACK,
    AFTER_CALLBACK;

    public enum Edge {
        BEFORE,
        AFTER
    }

    public Edge edge() {
        return name().startsWith("BEFORE_") ? Edge.BEFORE : Edge.AFTER;
    }

    public String token() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    public static Set<SchematicFaultPoint> all() {
        return EnumSet.allOf(SchematicFaultPoint.class);
    }

    /** A typed one-shot fault used by deterministic self-tests and server-side fault probes. */
    public static final class InjectedFault extends Exception {
        private static final long serialVersionUID = 1L;
        private final SchematicFaultPoint point;
        private final UUID attemptId;

        public InjectedFault(SchematicFaultPoint point, UUID attemptId) {
            super(java.util.Objects.requireNonNull(point, "point").token());
            this.point = point;
            this.attemptId = java.util.Objects.requireNonNull(attemptId, "attemptId");
        }

        public SchematicFaultPoint point() {
            return point;
        }

        public UUID attemptId() {
            return attemptId;
        }
    }

    @FunctionalInterface
    public interface Injector {
        Injector NONE = (point, attemptId) -> {};

        void at(SchematicFaultPoint point, UUID attemptId) throws InjectedFault;
    }
}
