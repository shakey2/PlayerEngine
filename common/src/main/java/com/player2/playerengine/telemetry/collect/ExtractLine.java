package com.player2.playerengine.telemetry.collect;

import java.nio.charset.StandardCharsets;

/** One kept line held while an extract is assembled (UTF-8 bytes, no line break). */
final class ExtractLine {
    final long seq;
    final int idx;
    final char kind;
    final byte[] data;
    /** How many holding containers still reference the line while reading. */
    int refs;
    boolean included;
    boolean droppedCounted;

    ExtractLine(long seq, int idx, char kind, String text) {
        this.seq = seq;
        this.idx = idx;
        this.kind = kind;
        this.data = text.getBytes(StandardCharsets.UTF_8);
    }

    /** Size in the extract including the line break. */
    int size() {
        return data.length + 1;
    }
}
