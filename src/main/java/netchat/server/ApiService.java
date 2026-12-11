package netchat.server;

import netchat.common.Json;
import netchat.common.NetUtil;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The REST API for programs (bots, scripts), under /api/v1. JSON over HTTPS, written by hand like the
 * rest of the HTTP code. The same chat as the TCP protocol, through a different front door.
 *
 * <pre>
 *   POST /api/v1/login                   {"name","password"}  -> {"token", ...}
 *   POST /api/v1/register                {"name","password"}  -> creates the account and logs in
 *   POST /api/v1/logout
 *   GET  /api/v1/me
 *   GET  /api/v1/users[?room=dev]
 *   GET  /api/v1/rooms
 *   GET  /api/v1/rooms/{room}/messages[?limit=50]
 *   POST /api/v1/rooms/{room}/messages   {"text"}              (you must be in that room)
 *   POST /api/v1/rooms/{room}/join
 *   POST /api/v1/users/{name}/messages   {"text"}              (private message)
 *   GET /api/v1/blocks, POST /api/v1/users/{name}/block and /unblock (blocked senders)
 *   GET  /api/v1/events[?after=N&amp;wait=25]                     (new messages, long polling)
 * </pre>
 * Everything except login and register needs the header {@code Authorization: Bearer <token>}.
 * The token is 256 random bits. The server keeps only its SHA-256 hash, in memory, so tokens are gone
 * after a restart, and a token that is not used for 30 minutes (or is older than 12 hours) stops working.
 */
final class ApiService {
    static final String PREFIX = "/api/v1";
    static final int MAX_TEXT = 1000;

    private static final long IDLE_MS = Long.getLong("netchat.api.idleSeconds", 1800) * 1000;
    private static final long MAX_AGE_MS = Long.getLong("netchat.api.maxAgeSeconds", 12 * 3600) * 1000;
    private static final int MAX_SESSIONS = 500;
    private static final int MAX_POLLERS = 200;
    private static final int MAX_POLL_WAIT_SECONDS = 30;
    private static final int MAX_FAILURES = 5;
    private static final long BLOCK_MS = 60_000;
    private static final long FORGET_FAILURES_MS = 10 * 60_000;

    /** Hands the HTTP layer's body to us only when we ask, so nothing is read from an unauthenticated caller. */
    interface Body {
        byte[] read() throws IOException;
    }

    /** A request that ends with an HTTP error. */
    private static final class ApiError extends Exception {
        private static final long serialVersionUID = 1L;
        final int status;
        final String extraHeaders;

        ApiError(int status, String message) {
            this(status, message, "");
        }

        ApiError(int status, String message, String extraHeaders) {
            super(message);
            this.status = status;
            this.extraHeaders = extraHeaders;
        }
    }

    private static final class Failures {
        int count;
        long since;
        long blockedUntil;
    }

    private final ChatServer server;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, ApiSession> sessions = new ConcurrentHashMap<>(); // key: SHA-256 of the token
    private final Map<String, Failures> failures = new HashMap<>();
    private final RateWindow loginAttempts = new RateWindow(30, 60_000);
    private final RateWindow registrations = new RateWindow(10, 10 * 60_000);
    private final Semaphore pollers = new Semaphore(MAX_POLLERS);

    /** The program confirmed events (by asking for the next ones): the stored private messages among them count as read. */
    void privateAcknowledged(String user, List<long[]> events) {
        server.direct().acknowledged(user, events);
    }

    ApiService(ChatServer server) {
        this.server = server;
        ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "api-session-cleanup");
            t.setDaemon(true);
            return t;
        });
        cleaner.scheduleWithFixedDelay(this::expireSessions, 5, 5, TimeUnit.SECONDS);
    }

    int sessionCount() {
        return sessions.size();
    }

    // ---- entry point -----------------------------------------------------

    /** Undoes percent-encoding in a path segment ("+" stays a plus: it is a valid room name character). */
    private static String decodeSegment(String segment) {
        try {
            return java.net.URLDecoder.decode(segment.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return segment;
        }
    }

    /** Handles one request whose path starts with /api/v1. Always writes exactly one response. */
    void handle(OutputStream out, String method, String path, String query, String authorization,
                String host, Body body) throws IOException {
        try {
            String[] seg = path.length() > PREFIX.length() ? path.substring(PREFIX.length() + 1).split("/", -1) : new String[0];
            route(out, method, seg, parseQuery(query), authorization, host, body);
        } catch (ApiError e) {
            error(out, e);
        } catch (Json.ParseException e) {
            error(out, new ApiError(400, e.getMessage()));
        } catch (SQLException e) {
            NetUtil.log("Database error (API): " + e.getMessage());
            error(out, new ApiError(500, "Server error, try again later"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            NetUtil.log("API error: " + e);
            error(out, new ApiError(500, "Server error"));
        }
    }

    private void route(OutputStream out, String method, String[] seg, Map<String, String> query, String authorization,
                       String host, Body body) throws IOException, ApiError, Json.ParseException, SQLException, InterruptedException {
        // ---- no token needed ----
        if (seg.length == 1 && (seg[0].equals("login") || seg[0].equals("register"))) {
            requireMethod(method, "POST");
            Map<String, Object> json = Json.parseObject(new String(body.read(), StandardCharsets.UTF_8));
            String name = Json.string(json, "name");
            String password = Json.string(json, "password");
            if (name == null || password == null) throw new ApiError(400, "Send {\"name\":\"...\",\"password\":\"...\"}");
            if (seg[0].equals("login")) login(out, name, password, host);
            else register(out, name, password, host);
            return;
        }

        // ---- everything else needs a valid token, checked before any body is read ----
        ApiSession me = sessionFor(authorization);
        me.lastSeen = System.currentTimeMillis();
        boolean isEvents = seg.length == 1 && seg[0].equals("events");
        if (me.isClosed() && !isEvents) { // removed by an admin; only the events call may still collect the reason
            forget(me);
            throw new ApiError(401, "This session was ended by the server. Log in again.", "WWW-Authenticate: Bearer\r\n");
        }

        if (seg.length == 1) {
            switch (seg[0]) {
                case "logout" -> {
                    requireMethod(method, "POST");
                    end(me);
                    respond(out, 200, Map.of("ok", true));
                    return;
                }
                case "blocks" -> { // GET /blocks: the people you blocked
                    requireMethod(method, "GET");
                    respond(out, 200, Map.of("blocked", new ArrayList<Object>(server.blockedBy(me.name()))));
                    return;
                }
                case "me" -> {
                    requireMethod(method, "GET");
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("name", me.name());
                    r.put("room", me.room());
                    r.put("expiresInSeconds", Math.max(0, (IDLE_MS - (System.currentTimeMillis() - me.lastSeen)) / 1000));
                    respond(out, 200, r);
                    return;
                }
                case "users" -> {
                    requireMethod(method, "GET");
                    String room = query.get("room");
                    List<String> names = room == null ? server.onlineUsers() : server.onlineUsers(room.toLowerCase(), me.name());
                    List<Object> details = new ArrayList<>();
                    for (String item : server.presenceLine(me.name()).split(",")) {
                        String[] f = item.split(":");
                        if (f.length != 3 || !names.contains(f[0])) continue;
                        Map<String, Object> d = new LinkedHashMap<>();
                        d.put("name", f[0]);
                        d.put("room", f[1]);
                        d.put("bot", f[2].equals("b"));
                        details.add(d);
                    }
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("users", names);
                    r.put("details", details); // the same people with their room, and whether they are a program
                    respond(out, 200, r);
                    return;
                }
                case "rooms" -> {
                    requireMethod(method, "GET");
                    List<Object> rooms = new ArrayList<>();
                    for (String item : server.roomsLine(me.name()).split(",")) {
                        String[] f = item.split(":");
                        if (f.length < 2) continue;
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("name", f[0]);
                        r.put("users", Long.parseLong(f[1]));
                        r.put("private", f.length > 2 && f[2].contains("p")); // only the private rooms you are a member of are listed
                        rooms.add(r);
                    }
                    respond(out, 200, Map.of("rooms", rooms));
                    return;
                }
                case "events" -> {
                    requireMethod(method, "GET");
                    events(out, me, query);
                    return;
                }
                default -> { }
            }
        } else if (seg.length == 3 && seg[0].equals("rooms")) {
            String room = decodeSegment(seg[1]).toLowerCase(java.util.Locale.ROOT); // room names may contain letters of any language: percent-encoded in the path
            if (!ChatServer.validRoom(room)) throw new ApiError(400, "Invalid room name (2-16 letters, digits or underscore)");
            switch (seg[2]) {
                case "messages" -> {
                    if (method.equals("GET")) {
                        roomMessages(out, me, room, query);
                    } else {
                        requireMethod(method, "POST");
                        Map<String, Object> json = Json.parseObject(new String(body.read(), StandardCharsets.UTF_8));
                        Object reply = json.get("replyTo");
                        postToRoom(out, me, room, text(json), reply instanceof Long l ? l : 0);
                    }
                    return;
                }
                case "join" -> {
                    requireMethod(method, "POST");
                    limitWrites(me);
                    String problem = server.moveToRoom(me, room);
                    if (problem != null) throw new ApiError(problem.startsWith("You are already") ? 409 : 400, problem);
                    respond(out, 200, Map.of("room", room));
                    return;
                }
                default -> { }
            }
        } else if (seg.length == 5 && seg[0].equals("rooms") && seg[2].equals("messages")
                && (seg[4].equals("edit") || seg[4].equals("delete"))) {
            // POST /rooms/{room}/messages/{id}/edit  {"text":"..."}   and   POST /rooms/{room}/messages/{id}/delete
            requireMethod(method, "POST");
            long id = number(seg[3], 0, 0, Long.MAX_VALUE);
            if (id <= 0) throw new ApiError(400, "Invalid message id");
            limitWrites(me);
            String problem = seg[4].equals("edit") ? server.editMessage(me, id, text(body)) : server.deleteMessage(me, id);
            if (problem != null) throw new ApiError(problem.startsWith("You can only") ? 403 : problem.startsWith("Server") ? 500 : 404, problem);
            respond(out, 200, Map.of("ok", true));
            return;
        } else if (seg.length == 3 && seg[0].equals("users") && (seg[2].equals("block") || seg[2].equals("unblock"))) {
            // POST /users/{name}/block and .../unblock
            requireMethod(method, "POST");
            limitWrites(me);
            String problem = seg[2].equals("block") ? server.block(me, seg[1]) : server.unblock(me, seg[1]);
            if (problem != null) throw new ApiError(problem.startsWith("Server") ? 500 : problem.startsWith("No such") || problem.contains("not on your") ? 404 : 400, problem);
            respond(out, 200, Map.of("ok", true));
            return;
        } else if (seg.length == 3 && seg[0].equals("users") && seg[2].equals("messages")) {
            if (method.equals("GET")) {
                privateHistory(out, me, seg[1], query);
            } else {
                requireMethod(method, "POST");
                Map<String, Object> json = Json.parseObject(new String(body.read(), StandardCharsets.UTF_8));
                Object reply = json.get("replyTo");
                privateMessage(out, me, seg[1], text(json), reply instanceof Long l ? l : 0);
            }
            return;
        } else if (seg.length == 5 && seg[0].equals("users") && seg[2].equals("messages")
                && (seg[4].equals("edit") || seg[4].equals("delete"))) {
            // POST /users/{name}/messages/{id}/edit {"text"} and .../delete: your own private messages
            requireMethod(method, "POST");
            long id = number(seg[3], 0, 0, Long.MAX_VALUE);
            if (id <= 0) throw new ApiError(400, "Invalid message id");
            limitWrites(me);
            String problem = server.direct().change(me, id, seg[4].equals("edit") ? text(body) : null);
            if (problem != null) throw new ApiError(problem.startsWith("You can only") ? 403 : problem.startsWith("Server") ? 500 : 404, problem);
            respond(out, 200, Map.of("ok", true));
            return;
        }
        throw new ApiError(404, "No such endpoint");
    }

    // ---- login and logout --------------------------------------------------

    private void login(OutputStream out, String name, String password, String host) throws IOException, ApiError, SQLException {
        if (!loginAttempts.tryAcquire(host)) throw new ApiError(429, "Too many login attempts. Wait a minute.", "Retry-After: 60\r\n");
        long wait = blockedFor(host);
        if (wait > 0) {
            throw new ApiError(429, "Too many wrong passwords. Try again in " + (wait / 1000 + 1) + " seconds.",
                    "Retry-After: " + (wait / 1000 + 1) + "\r\n");
        }
        String account = server.authenticate(name, password); // about 0.3 s of PBKDF2, only after the checks above
        if (account == null) {
            recordFailure(host);
            throw new ApiError(401, "Invalid username or password");
        }
        start(out, account, host, 200);
    }

    private void register(OutputStream out, String name, String password, String host) throws IOException, ApiError, SQLException {
        if (!registrations.tryAcquire(host)) throw new ApiError(429, "Too many new accounts from this address. Try again later.", "Retry-After: 600\r\n");
        String problem = ChatServer.registrationProblem(name, password);
        if (problem != null) throw new ApiError(400, problem);
        String account = server.createAccount(name, password);
        if (account == null) throw new ApiError(409, "Name already registered");
        NetUtil.log("New account (API): " + account);
        start(out, account, host, 201);
    }

    /** Creates the session and answers with its token. */
    private void start(OutputStream out, String account, String host, int status) throws IOException, ApiError {
        if (sessions.size() >= MAX_SESSIONS) throw new ApiError(503, "Too many API sessions");
        ApiSession session = new ApiSession(account, host, this);
        if (!server.register(account, session)) throw new ApiError(409, "That account is already logged in");
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        sessions.put(hash(token), session);
        NetUtil.log("API login: " + account + " from " + host);
        server.deliverOffline(session); // private messages that arrived while the user was away become events
        server.systemToRoom(session.room(), account + " joined the chat", session);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("token", token);
        r.put("name", account);
        r.put("room", session.room());
        r.put("expiresInSeconds", IDLE_MS / 1000);
        respond(out, status, r);
    }

    private void end(ApiSession session) {
        forget(session);
        session.close();
        server.unregister(session.name(), session);
        NetUtil.log("API logout: " + session.name());
    }

    /** Called by the session when it is kicked: the token stops working. */
    void forget(ApiSession session) {
        sessions.values().removeIf(s -> s == session);
    }

    private void expireSessions() {
        try {
            long now = System.currentTimeMillis();
            for (ApiSession s : new ArrayList<>(sessions.values())) {
                if (s.activePolls.get() == 0 && now - s.lastSeen > IDLE_MS || now - s.createdAt > MAX_AGE_MS) {
                    NetUtil.log("API session expired: " + s.name());
                    end(s);
                }
            }
        } catch (RuntimeException e) {
            NetUtil.log("API cleanup error: " + e);
        }
    }

    private ApiSession sessionFor(String authorization) throws ApiError {
        String token = null;
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) token = authorization.substring(7).trim();
        ApiSession s = token == null || token.isEmpty() ? null : sessions.get(hash(token));
        if (s == null) {
            throw new ApiError(401, "Missing, wrong or expired token. Log in with POST " + PREFIX + "/login",
                    "WWW-Authenticate: Bearer\r\n");
        }
        long now = System.currentTimeMillis();
        if (s.activePolls.get() == 0 && now - s.lastSeen > IDLE_MS || now - s.createdAt > MAX_AGE_MS) {
            end(s);
            throw new ApiError(401, "The token has expired. Log in again.", "WWW-Authenticate: Bearer\r\n");
        }
        return s;
    }

    // ---- reading ---------------------------------------------------------

    private void roomMessages(OutputStream out, ApiSession me, String room, Map<String, String> query) throws IOException, ApiError {
        if (!server.canSee(me.name(), room)) throw new ApiError(404, "No such room: " + room);
        String q = query.get("q");
        if (q != null && !q.isBlank()) { // search instead of listing
            searchAnswer(out, me, room, q, query);
            return;
        }
        int limit = (int) number(query.get("limit"), 50, 1, 100);
        ChatServer.RoomPage page;
        try {
            page = server.roomHistory(me.name(), room, number(query.get("before"), 0, 0, Long.MAX_VALUE), limit);
        } catch (java.sql.SQLException e) {
            throw new ApiError(500, "Server error, try again later");
        }
        if (page == null) throw new ApiError(404, "No such room: " + room);
        List<Object> list = new ArrayList<>();
        for (ChatMessage m : page.messages()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", m.id());
            r.put("time", m.time());
            r.put("from", m.from());
            r.put("text", m.text());
            r.put("replyTo", m.replyTo());
            r.put("edited", m.edited());
            list.add(r);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("room", room);
        r.put("messages", list);
        r.put("more", page.more());
        respond(out, 200, r);
    }

    private void events(OutputStream out, ApiSession me, Map<String, String> query) throws IOException, ApiError, InterruptedException {
        long after = number(query.get("after"), 0, 0, Long.MAX_VALUE);
        long waitSeconds = number(query.get("wait"), 0, 0, MAX_POLL_WAIT_SECONDS);
        if (!pollers.tryAcquire()) throw new ApiError(503, "Too many waiting requests", "Retry-After: 5\r\n");
        ApiSession.Poll poll;
        me.activePolls.incrementAndGet(); // a session that is waiting for events is not idle
        try {
            poll = me.poll(after, waitSeconds * 1000);
        } finally {
            me.activePolls.decrementAndGet();
            pollers.release();
            me.lastSeen = System.currentTimeMillis();
        }
        if (poll.closed()) forget(me); // the "kicked" event is in this answer; the token ends with it
        StringBuilder sb = new StringBuilder("{\"events\":[");
        for (int i = 0; i < poll.events().size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(poll.events().get(i));
        }
        sb.append("],\"next\":").append(poll.next()).append(",\"missed\":").append(poll.missed()).append('}');
        respondRaw(out, 200, sb.toString());
    }

    // ---- writing ---------------------------------------------------------

    private void postToRoom(OutputStream out, ApiSession me, String room, String text, long replyTo) throws IOException, ApiError {
        if (!me.room().equals(room)) {
            throw new ApiError(409, "You are in room " + me.room() + ". Join " + room + " first: POST " + PREFIX + "/rooms/" + room + "/join");
        }
        limitWrites(me);
        if (replyTo > 0) {
            String problem = server.reply(me, replyTo, text);
            if (problem != null) throw new ApiError(problem.startsWith("Server") ? 500 : 404, problem);
        } else {
            server.broadcast(room, me.name(), text);
        }
        respond(out, 200, Map.of("ok", true));
    }

    private void privateMessage(OutputStream out, ApiSession me, String to, String text, long replyTo) throws IOException, ApiError {
        if (!ChatServer.validName(to)) throw new ApiError(400, "Invalid user name");
        limitWrites(me);
        ChatServer.PmResult result = replyTo > 0
                ? server.direct().send(me, to, text, replyTo) : server.privateMessage(me, to, text);
        switch (result) {
            case DELIVERED -> respond(out, 200, Map.of("status", "delivered"));
            case QUEUED -> respond(out, 202, Map.of("status", "queued")); // saved, they read it at their next login
            case NO_SUCH_USER -> throw new ApiError(404, "No such user: " + to);
            case NO_SUCH_MESSAGE -> throw new ApiError(404, "No such message");
            case SELF -> throw new ApiError(400, "You cannot send a private message to yourself");
            case TOO_MANY_UNREAD -> throw new ApiError(409, to + " has " + Database.MAX_UNREAD_PER_PAIR + " unread messages from you already");
            case BLOCKED -> throw new ApiError(403, to + " is not accepting messages from you");
            case ERROR -> throw new ApiError(500, "Server error, try again later");
        }
    }

    /** GET .../messages?q=text[&before=cursor]: one page (50) of hits, oldest first; {@code more} and {@code next} for the next page. */
    private void searchAnswer(OutputStream out, ApiSession me, String scope, String q, Map<String, String> query) throws IOException, ApiError {
        MessageSearch.Result found;
        try {
            found = server.search(me.name(), scope, q, number(query.get("before"), 0, 0, Long.MAX_VALUE));
        } catch (java.sql.SQLException e) {
            throw new ApiError(500, "Server error, try again later");
        }
        if (found == null) throw new ApiError(404, "No such room or user: " + scope);
        List<Object> list = new ArrayList<>();
        for (MessageSearch.Hit h : found.hits()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", h.id());
            r.put("time", h.time());
            r.put("from", h.from());
            if (!h.to().equals("-")) r.put("to", h.to());
            r.put("text", h.text());
            r.put("replyTo", h.replyTo());
            r.put("edited", h.edited());
            list.add(r);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("query", q);
        r.put("messages", list);
        r.put("more", found.more());
        r.put("next", found.cursor()); // pass as before= to continue the search
        respond(out, 200, r);
    }

    /** GET /users/{name}/messages[?before=ID]: a page of the conversation with that user (newest first page: no before). */
    private void privateHistory(OutputStream out, ApiSession me, String peer, Map<String, String> query) throws IOException, ApiError {
        if (!ChatServer.validName(peer)) throw new ApiError(400, "Invalid user name");
        String q = query.get("q");
        if (q != null && !q.isBlank()) {
            searchAnswer(out, me, "@" + peer, q, query);
            return;
        }
        DirectMessages.Page page;
        try {
            page = server.direct().conversation(me.name(), peer, number(query.get("before"), 0, 0, Long.MAX_VALUE));
        } catch (java.sql.SQLException e) {
            throw new ApiError(500, "Server error, try again later");
        }
        if (page == null) throw new ApiError(404, "No such user: " + peer);
        List<Object> list = new ArrayList<>();
        for (Database.PrivateMessage m : page.messages()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", m.id());
            r.put("time", m.time());
            r.put("from", m.from());
            r.put("to", m.to());
            r.put("text", m.text());
            r.put("replyTo", m.replyTo());
            r.put("edited", m.edited());
            list.add(r);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("user", page.peer());
        r.put("messages", list);
        r.put("more", page.more());
        respond(out, 200, r);
    }

    private void limitWrites(ApiSession me) throws ApiError {
        if (!me.writes.tryAcquire("")) throw new ApiError(429, "Slow down: at most 20 messages per 10 seconds", "Retry-After: 5\r\n");
    }

    /** The "text" of the request body: control characters (a line break would split a TCP protocol line) become spaces. */
    private String text(Body body) throws IOException, ApiError, Json.ParseException {
        return text(Json.parseObject(new String(body.read(), StandardCharsets.UTF_8)));
    }

    private String text(Map<String, Object> json) throws ApiError {
        String text = Json.string(json, "text");
        if (text == null) throw new ApiError(400, "Send {\"text\":\"...\"}");
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? ' ' : c);
        }
        String clean = sb.toString().strip();
        if (clean.isEmpty()) throw new ApiError(400, "Empty message");
        if (clean.length() > MAX_TEXT) throw new ApiError(400, "Message too long (at most " + MAX_TEXT + " characters)");
        return clean;
    }

    // ---- failed logins -----------------------------------------------------

    private synchronized long blockedFor(String host) {
        Failures f = failures.get(host);
        return f == null ? 0 : Math.max(0, f.blockedUntil - System.currentTimeMillis());
    }

    private synchronized void recordFailure(String host) {
        long now = System.currentTimeMillis();
        if (failures.size() > 1000) failures.values().removeIf(f -> now > f.blockedUntil && now - f.since > FORGET_FAILURES_MS);
        Failures f = failures.computeIfAbsent(host, h -> new Failures());
        if (now - f.since > FORGET_FAILURES_MS && now > f.blockedUntil) f.count = 0;
        if (f.count == 0) f.since = now;
        if (++f.count >= MAX_FAILURES) {
            f.count = 0;
            f.blockedUntil = now + BLOCK_MS;
            NetUtil.log("API login: too many wrong passwords from " + host + ", blocked for " + (BLOCK_MS / 1000) + " s");
        }
    }

    // ---- helpers -----------------------------------------------------------

    private static void requireMethod(String actual, String expected) throws ApiError {
        if (!actual.equals(expected)) throw new ApiError(405, "Use " + expected, "Allow: " + expected + "\r\n");
    }

    private static long number(String text, long fallback, long min, long max) {
        if (text == null) return fallback;
        try {
            return Math.max(min, Math.min(max, Long.parseLong(text)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) return map;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    map.put(pair.substring(0, eq), java.net.URLDecoder.decode(pair.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8));
                } catch (IllegalArgumentException e) {
                    map.put(pair.substring(0, eq), pair.substring(eq + 1));
                }
            }
        }
        return map;
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void respond(OutputStream out, int status, Object json) throws IOException {
        respondRaw(out, status, Json.write(json));
    }

    private static void respondRaw(OutputStream out, int status, String json) throws IOException {
        HttpDashboard.respond(out, status, HttpDashboard.reason(status), "application/json", json, "");
    }

    private static void error(OutputStream out, ApiError e) throws IOException {
        HttpDashboard.respond(out, e.status, HttpDashboard.reason(e.status), "application/json",
                Json.write(Map.of("error", e.getMessage())), e.extraHeaders);
    }
}