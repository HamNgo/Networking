package netchat.server;

import netchat.common.NetUtil;

import java.util.HashMap;
import java.util.Map;

/**
 * Limits per client address for the TCP chat (the REST API has its own, see ApiService):
 * open connections, login attempts, registrations and wrong passwords. The 5-wrong-passwords limit of one
 * connection (ClientHandler) stops guessing on that connection; this class stops a program that simply connects
 * again and again from the same address.
 *
 * All numbers can be changed with system properties (tests use this): netchat.tcp.connections,
 * netchat.tcp.logins (per minute), netchat.tcp.registrations (per 10 minutes), netchat.tcp.failures,
 * netchat.tcp.blockSeconds.
 */
final class TcpLimits {
    static int intProperty(String name, int fallback) {
        try {
            return Integer.parseInt(System.getProperty(name, String.valueOf(fallback)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static final long FORGET_MS = 10 * 60_000;

    private final int maxConnections = intProperty("netchat.tcp.connections", 60);
    private final int maxFailures = intProperty("netchat.tcp.failures", 15);
    private final long blockMs = intProperty("netchat.tcp.blockSeconds", 120) * 1000L;
    private final RateWindow logins = new RateWindow(intProperty("netchat.tcp.logins", 120), 60_000);
    private final RateWindow registrations = new RateWindow(intProperty("netchat.tcp.registrations", 100), 10 * 60_000);

    private static final class Failures {
        int count;
        long since;
        long blockedUntil;
    }

    private final Map<String, Integer> open = new HashMap<>();
    private final Map<String, Failures> failures = new HashMap<>();

    /** A new connection from this address; false when the address already has too many open. */
    synchronized boolean connectionOpened(String host) {
        int n = open.getOrDefault(host, 0);
        if (n >= maxConnections) return false;
        open.put(host, n + 1);
        return true;
    }

    synchronized void connectionClosed(String host) {
        open.computeIfPresent(host, (h, n) -> n <= 1 ? null : n - 1);
    }

    /** Seconds this address is still blocked after too many wrong passwords (0 = not blocked). */
    synchronized long blockedSeconds(String host) {
        Failures f = failures.get(host);
        if (f == null) return 0;
        long left = f.blockedUntil - System.currentTimeMillis();
        return left <= 0 ? 0 : (left + 999) / 1000;
    }

    /** Counts a login, resume or registration attempt; false when this address does it too often. */
    boolean attemptAllowed(String host, boolean registration) {
        return logins.tryAcquire(host) && (!registration || registrations.tryAcquire(host));
    }

    synchronized void recordFailure(String host) {
        long now = System.currentTimeMillis();
        if (failures.size() > 1000) failures.values().removeIf(f -> now > f.blockedUntil && now - f.since > FORGET_MS);
        Failures f = failures.computeIfAbsent(host, h -> new Failures());
        if (now - f.since > FORGET_MS && now > f.blockedUntil) f.count = 0;
        if (f.count == 0) f.since = now;
        if (++f.count >= maxFailures) {
            f.count = 0;
            f.blockedUntil = now + blockMs;
            NetUtil.log("Too many wrong passwords from " + host + ", blocked for " + (blockMs / 1000) + " s");
        }
    }
}