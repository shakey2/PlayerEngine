package com.player2.playerengine.telemetry;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** JavaExec entry point: real local Worker tests may call back into this exact main runtime classpath. */
public final class TelemetryOfflineSelfTest {
    private TelemetryOfflineSelfTest() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("receiver directory, Java executable, classpath required");
        Path receiver = Path.of(args[0]).toAbsolutePath();
        ProcessBuilder builder = new ProcessBuilder("node.exe", "test/with-check-lock.mjs");
        builder.directory(receiver.toFile());
        builder.environment().put("TEL_GAME_JAVA", args[1]);
        builder.environment().put("TEL_GAME_CLASSPATH", args[2]);
        builder.environment().put("NPM_CONFIG_OFFLINE", "true");
        builder.inheritIO();
        Process child = builder.start();
        try {
            if (!child.waitFor(55, TimeUnit.MINUTES)) throw new AssertionError("Offline proof exceeded 55 minutes");
            if (child.exitValue() != 0) throw new AssertionError("Offline proof failed: " + child.exitValue());
        } finally {
            if (child.isAlive()) {
                child.descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
            }
        }
    }
}
