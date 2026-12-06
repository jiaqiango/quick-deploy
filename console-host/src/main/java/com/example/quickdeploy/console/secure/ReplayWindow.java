package com.example.quickdeploy.console.secure;

import java.util.HashMap;
import java.util.Map;

final class ReplayWindow {
    private static final long CLOCK_WINDOW_SECONDS = 120;
    private static final int MAX_REQUESTS = 65_536;
    private final Map<String, Long> accepted = new HashMap<>();
    private long prunedAt = Long.MIN_VALUE;

    synchronized int accept(String id, long timestamp, long now) {
        if (timestamp < now - CLOCK_WINDOW_SECONDS || timestamp > now + CLOCK_WINDOW_SECONDS) return 400;
        if (prunedAt != now) {
            accepted.values().removeIf(expires -> expires < now);
            prunedAt = now;
        }
        if (accepted.containsKey(id)) return 409;
        if (accepted.size() >= MAX_REQUESTS) return 429;
        accepted.put(id, timestamp + CLOCK_WINDOW_SECONDS);
        return 200;
    }
}
