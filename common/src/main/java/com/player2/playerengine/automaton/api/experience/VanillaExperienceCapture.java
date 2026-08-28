package com.player2.playerengine.automaton.api.experience;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.phys.Vec3;

/**
 * Lexical, synchronous interception state for native {@link ExperienceOrb} awards.
 *
 * <p>The top frame is deliberately the only frame considered. This prevents an inner operation
 * from accidentally paying an outer operation when their exact level/position bindings overlap.</p>
 */
public final class VanillaExperienceCapture {
    private static final ThreadLocal<Deque<Frame>> FRAMES = ThreadLocal.withInitial(ArrayDeque::new);
    private static final ThreadLocal<Integer> BYPASS_DEPTH = ThreadLocal.withInitial(() -> 0);

    private VanillaExperienceCapture() {
    }

    /** Opens a frame only on the owning server thread; otherwise returns a typed no-op scope. */
    public static Scope open(ServerLevel level, Vec3 position,
                             CompanionExperienceRewardRequest.Source source) {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(source, "source");
        if (level == null || level.getServer() == null || !level.getServer().isSameThread()) {
            return Scope.refused();
        }
        return active(level, position, source, Thread.currentThread());
    }

    /** HEAD hook used by {@code MixinExperienceOrb}. Returning true means vanilla must be cancelled. */
    public static boolean tryCapture(ServerLevel level, Vec3 position, int amount) {
        if (amount <= 0 || BYPASS_DEPTH.get() != 0) {
            return false;
        }
        Deque<Frame> frames = FRAMES.get();
        Frame frame = frames.peekFirst();
        if (frame == null || frame.closed || frame.serverThread != Thread.currentThread()
                || frame.level != level || !frame.position.equals(position) || frame.overflowed) {
            return false;
        }
        try {
            frame.total = Math.addExact(frame.total, amount);
        } catch (ArithmeticException overflow) {
            frame.overflowed = true;
            return false;
        }
        return true;
    }

    /** Opens a bypass that suppresses every active frame on this thread. */
    public static Bypass openBypass() {
        int depth = BYPASS_DEPTH.get();
        BYPASS_DEPTH.set(Math.addExact(depth, 1));
        return new Bypass(Thread.currentThread());
    }

    /** Releases a captured long amount as legal positive int awards outside all capture frames. */
    public static void release(ServerLevel level, Vec3 position, long amount) {
        release(level, position, amount,
                (releaseLevel, releasePosition, chunk) -> ExperienceOrb.award(releaseLevel, releasePosition, chunk));
    }

    static void release(ServerLevel level, Vec3 position, long amount, AwardInvoker invoker) {
        if (amount <= 0) {
            return;
        }
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(invoker, "invoker");
        try (Bypass ignored = openBypass()) {
            long remaining = amount;
            while (remaining > 0) {
                int chunk = (int) Math.min(remaining, Integer.MAX_VALUE);
                invoker.award(level, position, chunk);
                remaining -= chunk;
            }
        }
    }

    private static Scope active(ServerLevel level, Vec3 position,
                                 CompanionExperienceRewardRequest.Source source, Thread thread) {
        return active(level, position, source, thread, null);
    }

    private static Scope active(ServerLevel level, Vec3 position,
                                CompanionExperienceRewardRequest.Source source, Thread thread,
                                AwardInvoker overflowReleaser) {
        Frame frame = new Frame(level, position, source, thread, overflowReleaser);
        FRAMES.get().addFirst(frame);
        return new Scope(frame, true);
    }

    private static void closeFrame(Frame frame) {
        closeFrame(frame, false);
    }

    private static void closeFrame(Frame frame, boolean abort) {
        if (frame.closed) {
            return;
        }
        if (frame.serverThread != Thread.currentThread()) {
            throw new IllegalStateException("experience capture closed on the wrong thread");
        }
        frame.closed = true;
        frame.aborted = frame.aborted || abort;
        Deque<Frame> frames = FRAMES.get();
        boolean wasTop = frames.peekFirst() == frame;
        boolean removed = frames.removeFirstOccurrence(frame);
        if (frames.isEmpty()) {
            FRAMES.remove();
        }
        if (!wasTop || !removed) {
            throw new IllegalStateException("experience capture stack order changed");
        }
        if (!frame.aborted && frame.overflowed && frame.total > 0 && frame.level != null) {
            if (frame.overflowReleaser == null) {
                release(frame.level, frame.position, frame.total);
            } else {
                release(frame.level, frame.position, frame.total, frame.overflowReleaser);
            }
        }
    }

    /** One lexical capture frame. */
    public static final class Scope implements AutoCloseable {
        private final Frame frame;
        private final boolean opened;

        private Scope(Frame frame, boolean opened) {
            this.frame = frame;
            this.opened = opened;
        }

        private static Scope refused() {
            return new Scope(null, false);
        }

        public boolean opened() {
            return opened;
        }

        public long capturedAmount() {
            return frame == null ? 0 : frame.total;
        }

        public boolean overflowed() {
            return frame != null && frame.overflowed;
        }

        public boolean closed() {
            return frame == null || frame.closed;
        }

        @Override
        public void close() {
            if (frame == null || frame.closed) {
                return;
            }
            closeFrame(frame);
        }

        /**
         * Closes this frame while discarding any captured amount. This is required when the native
         * helper throws: the helper may have partially populated the capture before the ledger is
         * intentionally left intact, and that partial amount must never be released as fallback XP.
         */
        public void abort() {
            if (frame == null || frame.closed) {
                return;
            }
            closeFrame(frame, true);
        }

        /* Package-private test seam: uses the same frame stack without constructing a live level. */
        static Scope openForTest(ServerLevel level, Vec3 position,
                                 CompanionExperienceRewardRequest.Source source, boolean serverThread) {
            return openForTest(level, position, source, serverThread, null);
        }

        static Scope openForTest(ServerLevel level, Vec3 position,
                                 CompanionExperienceRewardRequest.Source source, boolean serverThread,
                                 AwardInvoker overflowReleaser) {
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(source, "source");
            return serverThread
                    ? active(level, position, source, Thread.currentThread(), overflowReleaser)
                    : refused();
        }

        void seedCapturedAmountForTest(long amount) {
            if (frame == null || amount < 0) {
                throw new IllegalArgumentException("invalid test capture amount");
            }
            frame.total = amount;
        }

        void markOverflowedForTest(long amount) {
            if (frame == null || amount <= 0L) {
                throw new IllegalArgumentException("invalid test overflow amount");
            }
            frame.total = amount;
            frame.overflowed = true;
        }
    }

    /** All-frame bypass scope. */
    public static final class Bypass implements AutoCloseable {
        private final Thread thread;
        private boolean closed;

        private Bypass(Thread thread) {
            this.thread = thread;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            if (thread != Thread.currentThread()) {
                throw new IllegalStateException("experience bypass closed on the wrong thread");
            }
            closed = true;
            int depth = BYPASS_DEPTH.get();
            if (depth <= 1) {
                BYPASS_DEPTH.remove();
            } else {
                BYPASS_DEPTH.set(depth - 1);
            }
        }
    }

    @FunctionalInterface
    interface AwardInvoker {
        void award(ServerLevel level, Vec3 position, int amount);
    }

    private static final class Frame {
        private final ServerLevel level;
        private final Vec3 position;
        @SuppressWarnings("unused")
        private final CompanionExperienceRewardRequest.Source source;
        private final Thread serverThread;
        private final AwardInvoker overflowReleaser;
        private long total;
        private boolean overflowed;
        private boolean aborted;
        private boolean closed;

        private Frame(ServerLevel level, Vec3 position,
                      CompanionExperienceRewardRequest.Source source, Thread serverThread,
                      AwardInvoker overflowReleaser) {
            this.level = level;
            this.position = position;
            this.source = source;
            this.serverThread = serverThread;
            this.overflowReleaser = overflowReleaser;
        }
    }
}
