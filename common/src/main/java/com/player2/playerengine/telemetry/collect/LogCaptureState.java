package com.player2.playerengine.telemetry.collect;

/** How the log of a session is captured (plan section 6.2): the Log4j appender, the fallback tail reader, or not at all. */
public enum LogCaptureState {
    APPENDER, TAIL_READER, UNAVAILABLE
}
