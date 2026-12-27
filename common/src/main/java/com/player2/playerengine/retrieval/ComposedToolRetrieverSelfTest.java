package com.player2.playerengine.retrieval;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Environment-free regression for the optional learned-lane failure boundary. */
public final class ComposedToolRetrieverSelfTest {
    private ComposedToolRetrieverSelfTest() {}

    public static void runAll() {
        AtomicInteger calls = new AtomicInteger();
        List<String> failed = ComposedToolRetriever.optionalLearnedRanks(() -> {
            calls.incrementAndGet();
            throw new IllegalStateException("synthetic learned-index fault");
        });
        if (!failed.isEmpty() || calls.get() != 1) {
            throw new AssertionError("learned-index fault did not drop only the optional lane");
        }
        if (!ComposedToolRetriever.optionalLearnedRanks(() -> List.of("get")).equals(List.of("get"))) {
            throw new AssertionError("healthy learned ranks were not preserved");
        }
    }
}
