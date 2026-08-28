package com.player2.playerengine.automaton.api.experience;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;

/** Pure checks for capture matching, stack discipline, overflow, bypass, and chunked release. */
public final class VanillaExperienceCaptureSelfTest {
    private static final Vec3 POS = new Vec3(2.5, 3.5, 4.5);
    private static final CompanionExperienceRewardRequest.Source SOURCE =
            CompanionExperienceRewardRequest.Source.MINING;

    private VanillaExperienceCaptureSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        refusedScopeIsTypedAndQuiet();
        matchingFrameCancelsAndAccumulates();
        mismatchedTopDoesNotFallThrough();
        nestedMatchingAwardBelongsToInnerFrame();
        bypassSkipsEveryFrame();
        checkedOverflowFailsOpen();
        abortDiscardsOverflowWithoutRelease();
        releaseUsesExactPositiveIntChunks();
        exceptionStillClosesFrame();
        offThreadAwardDoesNotLeak();
    }

    private static void refusedScopeIsTypedAndQuiet() {
        VanillaExperienceCapture.Scope scope = VanillaExperienceCapture.Scope.openForTest(null, POS, SOURCE, false);
        assert !scope.opened();
        assert scope.closed();
        assert !VanillaExperienceCapture.tryCapture(null, POS, 3);
    }

    private static void matchingFrameCancelsAndAccumulates() throws Exception {
        ServerLevel level = fakeLevel();
        VanillaExperienceCapture.Scope scope = VanillaExperienceCapture.Scope.openForTest(level, POS, SOURCE, true);
        assert VanillaExperienceCapture.tryCapture(level, POS, 7);
        assert VanillaExperienceCapture.tryCapture(level, POS, 5);
        assert scope.capturedAmount() == 12;
        scope.close();
        assert !VanillaExperienceCapture.tryCapture(level, POS, 1);
    }

    private static void mismatchedTopDoesNotFallThrough() throws Exception {
        ServerLevel outerLevel = fakeLevel();
        ServerLevel innerLevel = fakeLevel();
        VanillaExperienceCapture.Scope outer = VanillaExperienceCapture.Scope.openForTest(outerLevel, POS, SOURCE, true);
        VanillaExperienceCapture.Scope inner = VanillaExperienceCapture.Scope.openForTest(innerLevel, POS, SOURCE, true);
        assert !VanillaExperienceCapture.tryCapture(outerLevel, POS, 4);
        assert outer.capturedAmount() == 0;
        inner.close();
        outer.close();
    }

    private static void nestedMatchingAwardBelongsToInnerFrame() throws Exception {
        ServerLevel level = fakeLevel();
        VanillaExperienceCapture.Scope outer = VanillaExperienceCapture.Scope.openForTest(level, POS, SOURCE, true);
        VanillaExperienceCapture.Scope inner = VanillaExperienceCapture.Scope.openForTest(level, POS, SOURCE, true);
        assert VanillaExperienceCapture.tryCapture(level, POS, 9);
        assert inner.capturedAmount() == 9;
        assert outer.capturedAmount() == 0;
        inner.close();
        assert VanillaExperienceCapture.tryCapture(level, POS, 2);
        assert outer.capturedAmount() == 2;
        outer.close();
    }

    private static void bypassSkipsEveryFrame() throws Exception {
        ServerLevel level = fakeLevel();
        VanillaExperienceCapture.Scope scope = VanillaExperienceCapture.Scope.openForTest(level, POS, SOURCE, true);
        try (VanillaExperienceCapture.Bypass ignored = VanillaExperienceCapture.openBypass()) {
            assert !VanillaExperienceCapture.tryCapture(level, POS, 3);
            try (VanillaExperienceCapture.Bypass nested = VanillaExperienceCapture.openBypass()) {
                assert !VanillaExperienceCapture.tryCapture(level, POS, 3);
            }
            assert !VanillaExperienceCapture.tryCapture(level, POS, 3);
        }
        assert VanillaExperienceCapture.tryCapture(level, POS, 3);
        scope.close();
    }

    private static void checkedOverflowFailsOpen() {
        VanillaExperienceCapture.Scope scope = VanillaExperienceCapture.Scope.openForTest(null, POS, SOURCE, true);
        scope.seedCapturedAmountForTest(Long.MAX_VALUE);
        assert !VanillaExperienceCapture.tryCapture(null, POS, 1);
        assert scope.overflowed();
        scope.close();
    }

    private static void abortDiscardsOverflowWithoutRelease() {
        try {
            ServerLevel level = fakeLevel();
            List<Integer> normalRelease = new ArrayList<>();
            VanillaExperienceCapture.Scope normal = VanillaExperienceCapture.Scope.openForTest(
                    level, POS, SOURCE, true,
                    (ignoredLevel, ignoredPosition, amount) -> normalRelease.add(amount));
            normal.markOverflowedForTest(9L);
            normal.close();
            assert normalRelease.equals(List.of(9));

            List<Integer> abortedRelease = new ArrayList<>();
            VanillaExperienceCapture.Scope aborted = VanillaExperienceCapture.Scope.openForTest(
                    level, POS, SOURCE, true,
                    (ignoredLevel, ignoredPosition, amount) -> abortedRelease.add(amount));
            aborted.markOverflowedForTest(9L);
            aborted.abort();
            aborted.close();
            assert abortedRelease.isEmpty();
            assert !VanillaExperienceCapture.tryCapture(level, POS, 1);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static void releaseUsesExactPositiveIntChunks() throws Exception {
        ServerLevel level = fakeLevel();
        VanillaExperienceCapture.Scope outer = VanillaExperienceCapture.Scope.openForTest(level, POS, SOURCE, true);
        List<Integer> chunks = new ArrayList<>();
        VanillaExperienceCapture.release(level, POS, (long) Integer.MAX_VALUE + 9,
                (ignoredLevel, ignoredPosition, amount) -> {
                    chunks.add(amount);
                    assert !VanillaExperienceCapture.tryCapture(level, POS, amount);
                });
        assert chunks.equals(List.of(Integer.MAX_VALUE, 9)) : chunks;
        assert VanillaExperienceCapture.tryCapture(level, POS, 1);
        outer.close();
    }

    private static void exceptionStillClosesFrame() throws Exception {
        ServerLevel level = fakeLevel();
        VanillaExperienceCapture.Scope scope = VanillaExperienceCapture.Scope.openForTest(level, POS, SOURCE, true);
        try {
            throw new IllegalStateException("fixture");
        } catch (IllegalStateException expected) {
            // The finally below is the production try/finally boundary.
        } finally {
            scope.close();
        }
        assert !VanillaExperienceCapture.tryCapture(level, POS, 1);
    }

    private static void offThreadAwardDoesNotLeak() throws Exception {
        ServerLevel level = fakeLevel();
        VanillaExperienceCapture.Scope scope = VanillaExperienceCapture.Scope.openForTest(level, POS, SOURCE, true);
        AtomicBoolean captured = new AtomicBoolean(true);
        Thread thread = new Thread(() -> captured.set(VanillaExperienceCapture.tryCapture(level, POS, 1)));
        thread.start();
        thread.join();
        assert !captured.get();
        scope.close();
    }

    private static ServerLevel fakeLevel() throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (ServerLevel) ((Unsafe) field.get(null)).allocateInstance(ServerLevel.class);
    }
}
