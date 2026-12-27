package com.player2.playerengine.telemetry.collect;

/**
 * Receives the lines the selector decided to keep. The kind is one character: {@code 1} to {@code 4} for the plan's
 * kept-line kinds K1 to K4 (K3 is cross-mod context), {@code M} for a cut marker. {@code seq} orders lines
 * chronologically (context lines carry the sequence of the event they came from); {@code sourcePos} is the offset of
 * the line in the text it was read from, or -1 for events that came from the appender.
 */
public interface LineSink {
    void write(char kind, long seq, String text, long sourcePos);
}
