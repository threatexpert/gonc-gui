package cn.threatexpert.gonc;

import java.util.LinkedHashMap;
import java.util.Map;

final class ReceivedTargetRefresh {
    static final int MAX_ATTEMPTS = 5;
    static final long SETTLE_WINDOW_MS = 15_000L;
    private static final long[] RETRY_DELAYS_MS = {100L, 200L, 400L, 800L};

    private ReceivedTargetRefresh() {
    }

    /**
     * Storage providers can list new files late, so a lookup is worth repeating right
     * after a download ends. At other times a missing file is simply not downloaded.
     */
    static boolean shouldRetry(boolean completionRefresh, long downloadFinishedAtMs, long nowMs) {
        if (completionRefresh) {
            return true;
        }
        long elapsed = nowMs - downloadFinishedAtMs;
        return downloadFinishedAtMs > 0 && elapsed >= 0 && elapsed <= SETTLE_WINDOW_MS;
    }

    interface Lookup<T> {
        Map<String, T> find();
    }

    interface Waiter {
        void pause(long delayMs) throws InterruptedException;
    }

    static <T> Map<String, T> collect(
            int expectedCount, Lookup<T> lookup, Waiter waiter) {
        Map<String, T> collected = new LinkedHashMap<>();
        int targetCount = Math.max(0, expectedCount);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            Map<String, T> found = lookup.find();
            if (found != null) {
                collected.putAll(found);
            }
            if (collected.size() >= targetCount || attempt == MAX_ATTEMPTS - 1) {
                break;
            }
            try {
                waiter.pause(RETRY_DELAYS_MS[attempt]);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return collected;
    }
}
