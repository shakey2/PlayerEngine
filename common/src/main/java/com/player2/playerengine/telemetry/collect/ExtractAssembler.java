package com.player2.playerengine.telemetry.collect;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;

/**
 * Admits lines in priority order within byte and line caps, sorts the admitted lines by sequence and renders them.
 * Priority (plan section 6.2, "At the bundle cap"): markers and repeat lines first, then the head, the lines around
 * each K2 event (latest first), then the newest tail.
 */
final class ExtractAssembler {

    /** What was left out and where. */
    static final class Dropped {
        long lines;
        long bytes;
        long minSeq = Long.MAX_VALUE;
        long maxSeq = Long.MIN_VALUE;

        void note(ExtractLine l) {
            lines++;
            bytes += l.size();
            minSeq = Math.min(minSeq, l.seq);
            maxSeq = Math.max(maxSeq, l.seq);
        }
    }

    /** Admitted lines in sequence order plus what was dropped. */
    static final class Output {
        final List<ExtractLine> admitted;
        final long bytes;
        final Dropped dropped;

        Output(List<ExtractLine> admitted, long bytes, Dropped dropped) {
            this.admitted = admitted;
            this.bytes = bytes;
            this.dropped = dropped;
        }
    }

    private ExtractAssembler() {
    }

    /**
     * @param groups     groups in descending priority; each group is iterated in the order given
     * @param fixedFirst lines admitted before every group (cut markers, repeat summaries)
     * @param maxBytes   expanded byte cap
     * @param maxLines   line cap
     * @param evicted    lines that were evicted while reading (they count as dropped)
     */
    static Output assemble(List<Iterable<ExtractLine>> groups, List<ExtractLine> fixedFirst, long maxBytes,
                           int maxLines, Dropped evicted) {
        long bytes = 0;
        int lines = 0;
        List<ExtractLine> admitted = new ArrayList<>();
        Dropped dropped = new Dropped();
        dropped.lines = evicted.lines;
        dropped.bytes = evicted.bytes;
        dropped.minSeq = evicted.minSeq;
        dropped.maxSeq = evicted.maxSeq;
        for (ExtractLine l : fixedFirst) {
            if (bytes + l.size() <= maxBytes && lines < maxLines) {
                l.included = true;
                admitted.add(l);
                bytes += l.size();
                lines++;
            } else {
                l.droppedCounted = true;
                dropped.note(l);
            }
        }
        for (Iterable<ExtractLine> group : groups) {
            for (ExtractLine l : group) {
                if (l.included) {
                    continue;
                }
                if (bytes + l.size() <= maxBytes && lines < maxLines) {
                    l.included = true;
                    admitted.add(l);
                    bytes += l.size();
                    lines++;
                }
            }
        }
        for (Iterable<ExtractLine> group : groups) {
            for (ExtractLine l : group) {
                if (!l.included && !l.droppedCounted) {
                    l.droppedCounted = true;
                    dropped.note(l);
                }
            }
        }
        admitted.sort(Comparator.<ExtractLine>comparingLong(l -> l.seq).thenComparingInt(l -> l.idx));
        return new Output(admitted, bytes, dropped);
    }

    /** Inserts a line after every admitted line that sorts at or before it (later insertions go last on ties). */
    static void insertSorted(List<ExtractLine> sorted, ExtractLine line) {
        int pos = sorted.size();
        while (pos > 0 && compare(sorted.get(pos - 1), line) > 0) {
            pos--;
        }
        sorted.add(pos, line);
    }

    private static int compare(ExtractLine a, ExtractLine b) {
        int c = Long.compare(a.seq, b.seq);
        return c != 0 ? c : Integer.compare(a.idx, b.idx);
    }

    static byte[] render(List<ExtractLine> sorted, long bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(bytes + 1_024, Integer.MAX_VALUE - 8));
        for (ExtractLine l : sorted) {
            out.write(l.data, 0, l.data.length);
            out.write('\n');
        }
        return out.toByteArray();
    }

    /** Newest-first view of a deque (the last element is the newest). */
    static Iterable<ExtractLine> newestFirst(Deque<ExtractLine> d) {
        return d::descendingIterator;
    }
}
