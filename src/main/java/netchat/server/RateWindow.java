package netchat.server;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/** "At most N events per key in any window of W milliseconds", for example 20 messages per 10 seconds per user. */
final class RateWindow {
    private final int max;
    private final long windowMs;
    private final Map<String, ArrayDeque<Long>> events = new HashMap<>();

    RateWindow(int max, long windowMs) {
        this.max = max;
        this.windowMs = windowMs;
    }

    /** Counts one event for {@code key}. Returns false (and counts nothing) when the key is over its limit. */
    synchronized boolean tryAcquire(String key) {
        long now = System.currentTimeMillis();
        if (events.size() > 1000) events.values().removeIf(q -> q.isEmpty() || now - q.peekLast() > windowMs);
        ArrayDeque<Long> q = events.computeIfAbsent(key, k -> new ArrayDeque<>());
        while (!q.isEmpty() && now - q.peekFirst() > windowMs) q.removeFirst();
        if (q.size() >= max) return false;
        q.addLast(now);
        return true;
    }
}