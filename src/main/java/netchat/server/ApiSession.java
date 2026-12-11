package netchat.server;

import netchat.common.Json;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A program that logged in through the REST API. It is online like any other user: it is in a room,
 * it can be found by name and it receives messages. Since it has no socket, the protocol lines the
 * server sends to it ("MSG alice hello") are turned into events and kept until the program asks for
 * them with GET /api/v1/events.
 */
final class ApiSession implements ChatUser {
    private static final int MAX_EVENTS = 500;
    static final int MAX_BATCH = 100;

    /** What one call of {@link #poll} found. {@code events} are already JSON text. */
    record Poll(List<String> events, long next, long missed, boolean closed) {}

    private final String name;
    private final String remoteHost;
    private final ApiService owner;
    final long createdAt = System.currentTimeMillis();
    final RateWindow writes = new RateWindow(20, 10_000); // messages, private messages and room changes
    volatile long lastSeen = createdAt;
    final java.util.concurrent.atomic.AtomicInteger activePolls = new java.util.concurrent.atomic.AtomicInteger();
    private volatile String room = ChatServer.LOBBY;

    private final Object lock = new Object();
    private final ArrayDeque<long[]> ids = new ArrayDeque<>();      // parallel to texts: {id}
    private final ArrayDeque<String> texts = new ArrayDeque<>();    // the events as JSON
    private long nextId = 1;
    private long missed;          // events thrown away because nobody collected them
    private boolean closed;
    private long pollGeneration;  // a newer poll makes an older one return at once

    ApiSession(String name, String remoteHost, ApiService owner) {
        this.name = name;
        this.remoteHost = remoteHost;
        this.owner = owner;
    }

    @Override public String name() { return name; }

    @Override public String room() { return room; }

    @Override public void setRoom(String room) { this.room = room; }

    @Override public String remoteHost() { return remoteHost; }

    /** Turns a protocol line into an event. Lines that mean nothing to an API client are dropped. */
    @Override
    public void send(String line) {
        int sp = line.indexOf(' ');
        String cmd = sp < 0 ? line : line.substring(0, sp);
        String rest = sp < 0 ? "" : line.substring(sp + 1);
        Map<String, Object> e = new LinkedHashMap<>();
        switch (cmd) {
            case "MSG" -> { // id from replyTo text
                String[] m = split2(rest);
                String[] f = split2(m[1]);
                String[] r = split2(f[1]);
                e.put("type", "message");
                e.put("room", room);
                e.put("messageId", parseLong(m[0]));
                e.put("from", f[0]);
                e.put("replyTo", parseLong(r[0]));
                e.put("text", r[1]);
            }
            case "EDITED" -> {
                String[] m = split2(rest);
                e.put("type", "edited");
                e.put("room", room);
                e.put("messageId", parseLong(m[0]));
                e.put("text", m[1]);
            }
            case "DELETED" -> {
                e.put("type", "deleted");
                e.put("room", room);
                e.put("messageId", parseLong(rest));
            }
            case "PM" -> { // id from to time replyTo text
                String[] m = split2(rest);
                String[] f = split2(m[1]);
                String[] t = split2(f[1]);
                String[] r = split2(t[1]);
                String[] x = split2(r[1]);
                e.put("type", "private");
                e.put("messageId", parseLong(m[0]));
                e.put("from", f[0]);
                e.put("to", t[0]);
                e.put("text", x[1]);
                e.put("replyTo", parseLong(x[0]));
                e.put("offline", false);
                e.put("sentAt", parseLong(r[0]));
            }
            case "OFFLINE" -> { // id from time replyTo text: stored while the program was away
                String[] m = split2(rest);
                String[] f = split2(m[1]);
                String[] t = split2(f[1]);
                String[] r = split2(t[1]);
                e.put("type", "private");
                e.put("messageId", parseLong(m[0]));
                e.put("from", f[0]);
                e.put("to", name);
                e.put("text", r[1]);
                e.put("replyTo", parseLong(r[0]));
                e.put("offline", true);
                e.put("sentAt", parseLong(t[0]));
            }
            case "PMEDITED" -> {
                String[] m = split2(rest);
                e.put("type", "private_edited");
                e.put("messageId", parseLong(m[0]));
                e.put("text", m[1]);
            }
            case "PMDELETED" -> {
                e.put("type", "private_deleted");
                e.put("messageId", parseLong(rest));
            }
            case "SYS" -> {
                e.put("type", "system");
                e.put("text", rest);
            }
            case "ROOM" -> {
                e.put("type", "room");
                e.put("room", rest);
            }
            default -> {
                return; // HIST (the history is available with GET), and lines only TCP clients need
            }
        }
        e.put("time", System.currentTimeMillis());
        add(e);
    }

    @Override
    public void kick(String reason) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("type", "kicked");
        e.put("text", reason);
        e.put("time", System.currentTimeMillis());
        add(e);
        close(); // the token still works for one more events call, so the program can read why it was removed
    }

    boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    /** Ends the session: a waiting poll returns and no more events are stored. */
    void close() {
        synchronized (lock) {
            closed = true;
            lock.notifyAll();
        }
    }

    private void add(Map<String, Object> e) {
        synchronized (lock) {
            if (closed && !"kicked".equals(e.get("type"))) return;
            long id = nextId++;
            e.put("id", id);
            if (texts.size() >= MAX_EVENTS) {
                texts.removeFirst();
                ids.removeFirst();
                missed++;
            }
            boolean stored = "private".equals(e.get("type")) && e.get("messageId") instanceof Long;
            ids.addLast(new long[]{id, stored ? (Long) e.get("messageId") : 0, Boolean.TRUE.equals(e.get("offline")) ? 1 : 0});
            texts.addLast(Json.write(e));
            lock.notifyAll();
        }
    }

    /**
     * Events with an id above {@code after}, waiting up to {@code waitMs} when there are none yet.
     * Events up to {@code after} are forgotten: asking again with the same number gives the same
     * events again, so a lost answer loses nothing.
     */
    Poll poll(long after, long waitMs) throws InterruptedException {
        List<long[]> acknowledged = new ArrayList<>(); // stored private messages the program has now confirmed
        Poll result = pollLocked(after, waitMs, acknowledged);
        if (!acknowledged.isEmpty()) owner.privateAcknowledged(name, acknowledged);
        return result;
    }

    private Poll pollLocked(long after, long waitMs, List<long[]> acknowledged) throws InterruptedException {
        synchronized (lock) {
            long generation = ++pollGeneration;
            lock.notifyAll(); // an older poll of this session returns now
            while (!ids.isEmpty() && ids.peekFirst()[0] <= after) {
                long[] gone = ids.removeFirst();
                if (gone[1] > 0) acknowledged.add(gone);
                texts.removeFirst();
            }
            long deadline = System.currentTimeMillis() + waitMs;
            while (texts.isEmpty() && !closed && generation == pollGeneration) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                lock.wait(left);
            }
            List<String> out = new ArrayList<>();
            long next = after;
            int i = 0;
            for (String t : texts) {
                if (i++ >= MAX_BATCH) break;
                out.add(t);
            }
            i = 0;
            for (long[] id : ids) {
                if (i++ >= MAX_BATCH) break;
                next = id[0];
            }
            long lost = missed;
            missed = 0;
            return new Poll(out, next, lost, closed);
        }
    }

    private static String[] split2(String s) {
        int i = s.indexOf(' ');
        return i < 0 ? new String[]{s, ""} : new String[]{s.substring(0, i), s.substring(i + 1)};
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}