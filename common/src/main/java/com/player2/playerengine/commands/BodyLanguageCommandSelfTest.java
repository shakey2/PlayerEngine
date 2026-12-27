package com.player2.playerengine.commands;

/** Pure admission checks; the runtime chain self-test owns the actual-HERO tick matrix. */
public final class BodyLanguageCommandSelfTest {
    private BodyLanguageCommandSelfTest() {
    }

    public static void runAll() {
        require(BodyLanguageCommand.admissionFor(true)
                        == BodyLanguageCommand.GestureAdmission.SKIP_ACTUAL_HERO,
                "animation must be skipped only when the runtime reports actual HERO control");
        require(BodyLanguageCommand.admissionFor(false)
                        == BodyLanguageCommand.GestureAdmission.ADMIT,
                "desired HERO, preemption, suspension, and non-HERO winners must all admit gestures");
        require(BodyLanguageCommand.UNKNOWN_GESTURE_MODEL_ERROR.length() <= 96
                        && !BodyLanguageCommand.UNKNOWN_GESTURE_MODEL_ERROR.contains("Exception")
                        && !BodyLanguageCommand.UNKNOWN_GESTURE_MODEL_ERROR.contains(".log"),
                "unknown-gesture model feedback must be a fixed bounded template");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
