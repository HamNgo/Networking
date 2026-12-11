package netchat.server;

import netchat.common.NetUtil;
import netchat.common.PinnedRmiClientSocketFactory;
import netchat.common.Protocol;
import netchat.common.TlsSupport;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import java.io.File;
import java.io.IOException;
import java.net.Socket;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.RMIClientSocketFactory;
import java.rmi.server.RMIServerSocketFactory;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Entry point of the server. Owns the shared state (online users, history)
 * and starts every network service:
 * TCP chat, UDP discovery, multicast announcer, HTTP dashboard and RMI admin.
 * Accounts and chat history are stored in SQLite (see {@link Database}).
 */
public class ChatServer {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{2,16}");
    /** Room names: letters (any language), digits and . _ - + ! ~ ( ), 2-24 characters, starting with a letter or digit. No spaces, commas or colons: the protocol uses them. */
    private static final Pattern ROOM = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}._\\-+!~()]{1,23}");
    static final String ROOM_RULE = "Invalid room name (2-24 characters: letters, digits and . _ - + ! ~ ( ), starting with a letter or digit)";
    private static final Set<String> RESERVED = Set.of("web", "admin", "server", "system", "root");
    private static final int HISTORY_LIMIT = 100;
    private static final int HISTORY_ON_JOIN = 10;
    private static final int MAX_ROOMS = 100;

    /** The room every user starts in. */
    public static final String LOBBY = "lobby";

    /** What happened to a private message. */
    public enum PmResult { DELIVERED, QUEUED, NO_SUCH_USER, NO_SUCH_MESSAGE, TOO_MANY_UNREAD, SELF, BLOCKED, ERROR }

    private final ConcurrentHashMap<String, ChatUser> users = new ConcurrentHashMap<>();
    private final Map<String, Deque<ChatMessage>> histories = new HashMap<>(); // per room, guarded by itself
    private final Set<String> knownRooms = ConcurrentHashMap.newKeySet(); // public rooms
    private final PrivateRooms privateRooms;
    private final Blocks blocks;
    private final Map<String, String> publicOwners = new ConcurrentHashMap<>(); // public room -> creator (older rooms have none)
    private final AtomicLong totalConnections = new AtomicLong();
    private final AtomicLong totalMessages = new AtomicLong();
    private final long startedAt = System.currentTimeMillis();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final TcpLimits limits = new TcpLimits();
    private final java.util.concurrent.ScheduledExecutorService scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "server-timer");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.atomic.AtomicBoolean pushPending = new java.util.concurrent.atomic.AtomicBoolean();

    TcpLimits limits() {
        return limits;
    }
    private final MulticastAnnouncer announcer = new MulticastAnnouncer();
    private final int tcpPort;
    private final Database db;
    private final DirectMessages direct;
    private final AdminAuth adminAuth;
    private final FileTransferManager files = new FileTransferManager(this);
    private final ApiService api = new ApiService(this);
    private Registry rmiRegistry; // keep a reference so the registry is not garbage collected

    public ChatServer(int tcpPort, Database db, boolean resetAdminPassword) throws SQLException {
        this.tcpPort = tcpPort;
        this.db = db;
        this.direct = new DirectMessages(this, db);
        this.adminAuth = new AdminAuth(db, resetAdminPassword);
        this.privateRooms = new PrivateRooms(db);
        this.blocks = new Blocks(db);
        knownRooms.add(LOBBY);
        for (String r : db.roomsWithHistory()) { // rooms and their history survive a restart
            if (!privateRooms.exists(r)) knownRooms.add(r);
        }
        publicOwners.putAll(db.loadPublicRooms());
        knownRooms.addAll(publicOwners.keySet()); // also rooms that have an owner but no message yet
        long timeout = Protocol.heartbeatTimeoutMillis();
        long sweep = Math.max(500, Math.min(5_000, timeout / 4));
        scheduler.scheduleWithFixedDelay(this::dropSilentClients, sweep, sweep, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    // ---- heartbeat and presence push ---------------------------------------------

    /** A UDP heartbeat arrived (see UdpDiscoveryService). True when name and key belong to a connected user. */
    boolean heartbeat(String name, String key) {
        return users.get(name) instanceof ClientHandler h && h.heartbeat(key);
    }

    /** Disconnects users who sent heartbeats before but have been silent for too long (dead Wi-Fi, frozen computer). */
    private void dropSilentClients() {
        try {
            long now = System.currentTimeMillis();
            long timeout = Protocol.heartbeatTimeoutMillis();
            for (ChatUser u : new ArrayList<>(users.values())) {
                if (u instanceof ClientHandler h && h.heartbeatExpired(now, timeout)) h.connectionLost();
            }
        } catch (RuntimeException e) {
            NetUtil.log("Heartbeat check failed: " + e);
        }
    }

    /**
     * Who is online, in which room, or the room list changed: tells every client that asked for it (WATCH) in a
     * moment (changes that come together are sent as one update).
     */
    void presenceChanged() {
        if (pushPending.compareAndSet(false, true)) {
            scheduler.schedule(this::pushLists, 300, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private void pushLists() {
        pushPending.set(false);
        try {
            String accounts = null;
            for (ChatUser u : new ArrayList<>(users.values())) {
                if (u instanceof ClientHandler h && h.watching()) {
                    if (accounts == null) accounts = accountsLine();
                    h.send("PRESENCE " + presenceLine(h.name()));
                    h.send("ROOMS " + roomsLine(h.name()));
                    h.send("ACCOUNTS " + accounts);
                }
            }
        } catch (RuntimeException e) {
            NetUtil.log("Presence update failed: " + e);
        }
    }

    ApiService api() {
        return api;
    }

    AdminAuth adminAuth() {
        return adminAuth;
    }

    public static boolean validName(String name) {
        return NAME.matcher(name).matches();
    }

    public static boolean validRoom(String name) {
        return ROOM.matcher(name).matches();
    }

    /** Names that only the server itself may use (for example the "web" sender of the HTTP API). */
    public static boolean isReserved(String name) {
        return RESERVED.contains(name.toLowerCase(java.util.Locale.ROOT));
    }

    // ---- accounts --------------------------------------------------------

    public static final int MIN_PASSWORD = 6;
    public static final int MAX_PASSWORD = 64;

    /** Why this name and password cannot be used for a new account, or null if they are fine. */
    static String registrationProblem(String name, String password) {
        if (!validName(name)) return "Invalid name (2-16 letters, digits or underscore)";
        if (isReserved(name)) return "That name is reserved";
        if (password.length() < MIN_PASSWORD || password.length() > MAX_PASSWORD)
            return "Password must be " + MIN_PASSWORD + "-" + MAX_PASSWORD + " characters";
        return null;
    }

    String createAccount(String name, String password) throws SQLException {
        return db.createUser(name, password);
    }

    String authenticate(String name, String password) throws SQLException {
        return db.authenticate(name, password);
    }

    /** A token with which this account can log in again without the password (after a lost connection). */
    String issueResumeToken(String account) throws SQLException {
        return db.createResumeToken(account);
    }

    /** The account a resume token belongs to (it must be the claimed name), or null. */
    String resume(String name, String token) throws SQLException {
        String account = db.userForResumeToken(token);
        return account != null && account.equalsIgnoreCase(name) ? account : null;
    }

    void endSession(String token) throws SQLException {
        db.deleteResumeToken(token);
    }

    // ---- shared state ----------------------------------------------------

    FileTransferManager files() {
        return files;
    }

    /** The connection of an online user, or null. Not case-sensitive, like the accounts themselves. */
    ChatUser find(String name) {
        ChatUser exact = users.get(name);
        if (exact != null) return exact;
        for (ChatUser h : users.values()) {
            if (name.equalsIgnoreCase(h.name())) return h;
        }
        return null;
    }

    boolean register(String name, ChatUser handler) {
        boolean ok = users.putIfAbsent(name, handler) == null;
        if (ok) presenceChanged();
        return ok;
    }

    void unregister(String name, ChatUser handler) {
        if (users.remove(name, handler)) {
            db.touchLastSeen(name);
            systemToRoom(handler.room(), name + " left the chat", null);
            presenceChanged();
        }
    }

    private static boolean mentions(String text, String name) {
        int at = text.indexOf('@');
        if (at < 0) return false;
        return java.util.regex.Pattern.compile("(?i)(^|\\W)@" + java.util.regex.Pattern.quote(name) + "(\\W|$)").matcher(text).find();
    }

    /** A message in the lobby (used by the web API). */
    public void broadcast(String from, String text) {
        broadcast(LOBBY, from, text);
    }

    /** A public message, seen only by the users who are in that room. It is saved in the room's history. */
    public void broadcast(String room, String from, String text) {
        broadcast(room, from, text, 0);
    }

    /** Like {@link #broadcast(String, String, String)}; {@code replyTo} is the id of the message answered (0 = none). */
    public void broadcast(String room, String from, String text, long replyTo) {
        totalMessages.incrementAndGet();
        long time = System.currentTimeMillis();
        ChatMessage msg;
        synchronized (histories) {
            Deque<ChatMessage> history = historyOf(room); // loads the saved history first, so the new message is not counted twice
            long id = db.saveMessage(room, time, from, text, replyTo);
            msg = new ChatMessage(id, time, from, text, replyTo, false);
            history.addLast(msg);
            while (history.size() > HISTORY_LIMIT) history.removeFirst();
        }
        String line = "MSG " + msg.id() + " " + from + " " + replyTo + " " + text;
        boolean isPrivate = privateRooms.exists(room);
        for (ChatUser h : users.values()) {
            if (blocks.isBlocked(h.name(), from)) continue; // that person blocked the sender
            if (h.room().equals(room)) h.send(line);
            else if (!isPrivate || privateRooms.isMember(room, h.name())) {
                // for the unread badge and the sound; " m" = this message mentions the user (@name)
                h.send("ACTIVITY " + room + (mentions(text, h.name()) ? " m" : ""));
            }
        }
    }

    /** Answers a message of the room the user is in. Returns an error text, or null when it was sent. */
    public String reply(ChatUser user, long replyTo, String text) {
        try {
            Database.Stored target = db.findMessage(replyTo);
            if (target == null || !target.room().equals(user.room())) return "That message is not in this room (any more)";
        } catch (SQLException e) {
            NetUtil.log("Database error: " + e.getMessage());
            return "Server error, try again later";
        }
        broadcast(user.room(), user.name(), text, replyTo);
        return null;
    }

    /** Changes the text of the user's own message. Returns an error text, or null on success. */
    public String editMessage(ChatUser user, long id, String text) {
        return changeMessage(user, id, text);
    }

    /** Removes the user's own message. Returns an error text, or null on success. */
    public String deleteMessage(ChatUser user, long id) {
        return changeMessage(user, id, null);
    }

    /** Edit (text given) or delete (text null) a message; only its author may do that. */
    private String changeMessage(ChatUser user, long id, String text) {
        String room;
        synchronized (histories) {
            try {
                Database.Stored stored = db.findMessage(id);
                if (stored == null) return "No such message";
                if (!stored.message().from().equals(user.name())) return "You can only change your own messages";
                room = stored.room();
                if (!canSee(user.name(), room)) return "No such message";
                if (text == null) {
                    db.deleteMessage(id);
                } else {
                    if (text.equals(stored.message().text())) return null; // nothing changed
                    db.updateMessage(id, text);
                }
            } catch (SQLException e) {
                NetUtil.log("Database error: " + e.getMessage());
                return "Server error, try again later";
            }
            Deque<ChatMessage> history = histories.get(room);
            if (history != null) {
                if (text == null) {
                    history.removeIf(m -> m.id() == id);
                } else {
                    ArrayDeque<ChatMessage> copy = new ArrayDeque<>();
                    for (ChatMessage m : history) copy.addLast(m.id() == id ? m.withText(text) : m);
                    history.clear();
                    history.addAll(copy);
                }
            }
        }
        String line = text == null ? "DELETED " + id : "EDITED " + id + " " + text;
        for (ChatUser h : users.values()) {
            if (h.room().equals(room)) h.send(line);
        }
        return null;
    }

    /** Must be called while holding the lock on {@code histories}. Loads a room's history on first use. */
    private Deque<ChatMessage> historyOf(String room) {
        Deque<ChatMessage> history = histories.get(room);
        if (history == null) {
            history = new ArrayDeque<>();
            try {
                history.addAll(db.recentMessages(room, HISTORY_LIMIT));
            } catch (SQLException e) {
                NetUtil.log("Could not load history of room " + room + ": " + e.getMessage());
            }
            histories.put(room, history);
        }
        return history;
    }

    /** The private messages of this server. */
    public DirectMessages direct() {
        return direct;
    }

    public PmResult privateMessage(ChatUser from, String to, String text) {
        return direct.send(from, to, text, 0);
    }

    // ---- blocking ------------------------------------------------------------------

    boolean isBlocked(String owner, String who) {
        return blocks.isBlocked(owner, who);
    }

    /** {@code BLOCKS a,b,c}: the people this user has blocked. */
    String blocksLine(String user) {
        return "BLOCKS " + String.join(",", blocks.list(user));
    }

    /** Blocks an account. Returns an error text, or null on success. */
    String block(ChatUser user, String who) {
        String account;
        try {
            account = db.findAccountName(who);
        } catch (SQLException e) {
            NetUtil.log("Database error (block): " + e.getMessage());
            return "Server error, try again later";
        }
        if (account == null) return "No such user: " + who;
        String problem = blocks.add(user.name(), account);
        if (problem != null) return problem;
        direct.markRead(user.name(), account); // their stored private messages no longer count as unread
        user.send(blocksLine(user.name()));
        user.send("SYS You blocked " + account + ". Use /unblock " + account + " to undo it");
        return null;
    }

    /** Removes a block. Returns an error text, or null on success. */
    String unblock(ChatUser user, String who) {
        String name = blocks.remove(user.name(), who);
        if (name == null) return who + " is not on your block list";
        user.send(blocksLine(user.name()));
        user.send("SYS You unblocked " + name);
        return null;
    }

    List<String> blockedBy(String user) {
        return blocks.list(user);
    }

    void countMessage() {
        totalMessages.incrementAndGet();
    }

    /** Tells a user who just logged in about the private messages that arrived while they were away. */
    void deliverOffline(ChatUser user) {
        direct.deliverUnread(user);
    }

    public void system(String text) {
        for (ChatUser h : users.values()) h.send("SYS " + text);
    }

    /** A system line for the users in one room, except {@code skip} (may be null). */
    void systemToRoom(String room, String text, ChatUser skip) {
        for (ChatUser h : users.values()) {
            if (h != skip && h.room().equals(room)) h.send("SYS " + text);
        }
    }

    // ---- rooms -----------------------------------------------------------

    /** Moves a user to a room (created when first used). Returns an error text, or null on success. */
    String moveToRoom(ChatUser user, String requested) {
        String room = requested.toLowerCase(java.util.Locale.ROOT);
        if (!validRoom(room)) return ROOM_RULE;
        String old = user.room();
        if (old.equals(room)) return "You are already in " + room;
        if (privateRooms.exists(room)) {
            if (!privateRooms.isMember(room, user.name())) return "That room is private. Ask its owner to invite you.";
        } else {
            if (!knownRooms.contains(room) && knownRooms.size() + privateRooms.count() >= MAX_ROOMS) return "Too many rooms (limit " + MAX_ROOMS + ")";
            if (knownRooms.add(room)) { // a new room: whoever opens it owns it and can delete it later
                publicOwners.put(room, user.name());
                db.createPublicRoom(room, user.name());
            }
        }
        systemToRoom(old, user.name() + " left the room", user);
        user.setRoom(room);
        user.send("ROOM " + room);
        sendHistory(user, room);
        systemToRoom(room, user.name() + " joined the room", user);
        presenceChanged();
        return null;
    }

    void sendHistory(ChatUser user, String room) {
        List<ChatMessage> recent = recentMessages(room, HISTORY_ON_JOIN);
        for (ChatMessage m : recent) {
            user.send("HIST " + m.id() + " " + m.from() + " " + m.replyTo() + " " + (m.edited() ? 1 : 0) + " " + m.time() + " " + m.text());
        }
        boolean more = false;
        try {
            more = !recent.isEmpty() && db.hasOlderMessage(room, recent.get(0).id());
        } catch (SQLException e) {
            NetUtil.log("Database error: " + e.getMessage());
        }
        user.send("HISTEND " + room + " " + (more ? 1 : 0));
    }

    /**
     * Searches the stored messages of {@code scope}: a room name, or {@code @user} for the private conversation of
     * {@code user} with that person. Returns null when there is no such room or person, or the user cannot see it.
     */
    public MessageSearch.Result search(String user, String scope, String query, long beforeId) throws SQLException {
        if (query == null || query.strip().isEmpty()) return new MessageSearch.Result(List.of(), false, 0);
        if (query.length() > MessageSearch.MAX_QUERY) query = query.substring(0, MessageSearch.MAX_QUERY);
        if (scope.startsWith("@")) {
            String peer = db.findAccountName(scope.substring(1));
            return peer == null ? null : db.searchPrivate(user, peer, query, beforeId, MessageSearch.PAGE);
        }
        String room = scope.toLowerCase(Locale.ROOT);
        return canSee(user, room) ? db.searchRoom(room, query, beforeId, MessageSearch.PAGE) : null;
    }

    /** One message of a room ("room") or of the conversation with "@user", for quotes. Null: not found or not allowed. */
    public MessageSearch.Hit quote(String user, String scope, long id) throws SQLException {
        if (scope.startsWith("@")) {
            String peer = db.findAccountName(scope.substring(1));
            return peer == null ? null : db.privateHit(user, peer, id);
        }
        String room = scope.toLowerCase(Locale.ROOT);
        return canSee(user, room) ? db.roomHit(room, id) : null;
    }

    /** The messages around one message (25 before, itself, 25 after), oldest first. Null: not found or not allowed. */
    public List<MessageSearch.Hit> around(String user, String scope, long id) throws SQLException {
        if (scope.startsWith("@")) {
            String peer = db.findAccountName(scope.substring(1));
            return peer == null ? null : db.privateAround(user, peer, id, AROUND_SPAN);
        }
        String room = scope.toLowerCase(Locale.ROOT);
        return canSee(user, room) ? db.roomAround(room, id, AROUND_SPAN) : null;
    }

    public static final int AROUND_SPAN = 25;

    /** One page of a room's stored history: oldest first, {@code more} = older messages exist. */
    public record RoomPage(String room, List<ChatMessage> messages, boolean more) {}

    public static final int HISTORY_PAGE = 50;

    /**
     * Up to {@code limit} messages of a room older than {@code beforeId} (0 = the newest), read from the database, so
     * the whole history can be reached. Returns null when the user cannot see the room.
     */
    public RoomPage roomHistory(String user, String room, long beforeId, int limit) throws SQLException {
        room = room.toLowerCase(Locale.ROOT);
        if (!canSee(user, room)) return null;
        List<ChatMessage> list = db.messagesBefore(room, beforeId, limit + 1);
        boolean more = list.size() > limit;
        if (more) list = list.subList(1, list.size());
        return new RoomPage(room, list, more);
    }

    /** Can this user see the room (and read its messages)? Public rooms: everybody. Private rooms: members. */
    public boolean canSee(String user, String room) {
        if (privateRooms.exists(room)) return privateRooms.isMember(room, user);
        return knownRooms.contains(room);
    }

    /** Every public room with the number of users in it, for example {@code lobby:2,dev:0}. */
    public String roomsLine() {
        return roomsLine(null);
    }

    /**
     * The rooms one user can see, as {@code name:users} items; a private room has a third part: {@code p}
     * (private) and {@code o} when this user owns it, for example {@code lobby:2,dev:0,secret:1:po}.
     * With {@code viewer} null only the public rooms are listed.
     */
    public String roomsLine(String viewer) {
        Map<String, Integer> counts = new TreeMap<>();
        for (String r : knownRooms) counts.put(r, 0);
        List<String> mine = viewer == null ? List.of() : privateRooms.roomsOf(viewer);
        for (String r : mine) counts.put(r, 0);
        for (ChatUser h : users.values()) {
            if (counts.containsKey(h.room())) counts.merge(h.room(), 1, Integer::sum);
        }
        StringBuilder sb = new StringBuilder();
        counts.forEach((r, n) -> {
            if (sb.length() > 0) sb.append(',');
            sb.append(r).append(':').append(n);
            if (mine.contains(r)) sb.append(privateRooms.isOwner(r, viewer) ? ":po" : ":p");
            else if (viewer != null && viewer.equalsIgnoreCase(publicOwners.get(r))) sb.append(":o");
        });
        return sb.toString();
    }

    // ---- private rooms ---------------------------------------------------

    /** Creates a private room owned by the user and moves them into it. Returns an error text, or null. */
    String createPrivateRoom(ChatUser user, String requested) {
        String room = requested.toLowerCase(java.util.Locale.ROOT);
        if (!validRoom(room)) return ROOM_RULE;
        if (knownRooms.contains(room) || privateRooms.exists(room)) return "A room with that name already exists";
        if (knownRooms.size() + privateRooms.count() >= MAX_ROOMS) return "Too many rooms (limit " + MAX_ROOMS + ")";
        privateRooms.create(room, user.name());
        user.send("SYS Private room #" + room + " created. Invite people with /invite <name>");
        return moveToRoom(user, room);
    }

    /** The room an owner-only command is about: the one named, or the user's current room. Returns an error text through {@code error[0]}. */
    private String ownedRoom(ChatUser user, String roomArg, String[] error) {
        String room = roomArg == null || roomArg.isBlank() ? user.room() : roomArg.toLowerCase(java.util.Locale.ROOT);
        if (!privateRooms.exists(room)) {
            error[0] = "#" + room + " is not a private room";
        } else if (!privateRooms.isOwner(room, user.name())) {
            error[0] = "Only the owner of #" + room + " can do that (it is " + privateRooms.owner(room) + ")";
        }
        return room;
    }

    /** The owner adds somebody (online or not) to a private room. Returns an error text, or null. */
    String invite(ChatUser by, String user, String roomArg) {
        String[] error = {null};
        String room = ownedRoom(by, roomArg, error);
        if (error[0] != null) return error[0];
        String account;
        try {
            account = db.findAccountName(user);
        } catch (SQLException e) {
            NetUtil.log("Database error (invite): " + e.getMessage());
            return "Server error, try again later";
        }
        if (account == null) return "No such user: " + user;
        String problem = privateRooms.add(room, account);
        if (problem != null) return problem;
        systemToRoom(room, account + " was added to the room by " + by.name(), null);
        presenceChanged();
        String hint = by.name() + " added you to the private room #" + room + ". Join it with /join " + room;
        ChatUser target = find(account);
        if (target != null) {
            target.send("SYS " + hint);
        } else {
            try {
                db.storePrivate(by.name(), account, hint, 0, false); // an unread private message from the owner, seen at their next login
            } catch (SQLException e) {
                NetUtil.log("Database error (invite note): " + e.getMessage());
            }
        }
        return null;
    }

    /** The owner removes a member. Returns an error text, or null. */
    String removeFromRoom(ChatUser by, String user, String roomArg) {
        String[] error = {null};
        String room = ownedRoom(by, roomArg, error);
        if (error[0] != null) return error[0];
        String member = privateRooms.memberName(room, user);
        if (member == null) return user + " is not a member of #" + room;
        if (member.equalsIgnoreCase(by.name())) return "You own this room. Use /leaveroom to leave it";
        privateRooms.leave(room, member);
        ChatUser target = find(member);
        if (target != null) {
            if (target.room().equals(room)) moveToRoom(target, LOBBY);
            target.send("SYS " + by.name() + " removed you from the private room #" + room);
        }
        systemToRoom(room, member + " was removed from the room", null);
        presenceChanged();
        return null;
    }

    /** The user leaves a private room for good. Returns an error text, or null. */
    String leavePrivateRoom(ChatUser user, String roomArg) {
        String room = roomArg == null || roomArg.isBlank() ? user.room() : roomArg.toLowerCase(java.util.Locale.ROOT);
        if (!privateRooms.exists(room)) return "#" + room + " is not a private room (use /leave to go back to the lobby)";
        if (!privateRooms.isMember(room, user.name())) return "You are not a member of #" + room;
        if (user.room().equals(room)) moveToRoom(user, LOBBY);
        afterLeaving(room, user.name(), privateRooms.leave(room, user.name()), "left the room for good");
        user.send("SYS You left the private room #" + room);
        return null;
    }

    private void afterLeaving(String room, String name, PrivateRooms.Left result, String what) {
        presenceChanged();
        if (result.roomDeleted()) {
            synchronized (histories) {
                histories.remove(room);
            }
            return;
        }
        systemToRoom(room, name + " " + what, null);
        if (result.newOwner() != null) systemToRoom(room, result.newOwner() + " is now the owner of the room", null);
    }

    /** The members of a room as {@code MEMBERS room owner a,b,c} (a public room has no owner: "-"). Returns an error text through the array. */
    String membersLine(ChatUser user, String roomArg, String[] error) {
        String room = roomArg == null || roomArg.isBlank() ? user.room() : roomArg.toLowerCase(java.util.Locale.ROOT);
        if (!privateRooms.exists(room)) return "MEMBERS " + room + " - ";
        if (!privateRooms.isMember(room, user.name())) {
            error[0] = "You are not a member of #" + room;
            return null;
        }
        return "MEMBERS " + room + " " + privateRooms.owner(room) + " " + String.join(",", privateRooms.members(room));
    }

    /** The owner deletes a room (public or private) with all its messages; people in it go to the lobby. Returns an error text, or null. */
    String deleteRoom(ChatUser by, String roomArg) {
        String room = roomArg == null || roomArg.isBlank() ? by.room() : roomArg.toLowerCase(java.util.Locale.ROOT);
        if (room.equals(LOBBY)) return "The lobby cannot be deleted";
        boolean isPrivate = privateRooms.exists(room);
        if (!isPrivate && !knownRooms.contains(room)) return "No such room: " + room;
        String owner = isPrivate ? privateRooms.owner(room) : publicOwners.get(room);
        if (owner == null) return "#" + room + " has no owner. Only an admin can delete it (admin console: delroom " + room + ")";
        if (!owner.equalsIgnoreCase(by.name())) return "Only the owner of #" + room + " can delete it (it is " + owner + ")";
        removeRoom(room, by.name());
        return null;
    }

    /** Admin: deletes any room except the lobby. Returns false if there is no such room. */
    public boolean deleteRoomAsAdmin(String roomName) {
        String room = roomName.toLowerCase(java.util.Locale.ROOT);
        if (room.equals(LOBBY) || !(privateRooms.exists(room) || knownRooms.contains(room))) return false;
        removeRoom(room, "an admin");
        return true;
    }

    private void removeRoom(String room, String by) {
        List<String> memberNames = privateRooms.delete(room); // empty for a public room
        knownRooms.remove(room);
        if (publicOwners.remove(room) != null) db.removePublicOwner(room);
        db.deleteRoom(room); // also its messages
        synchronized (histories) {
            histories.remove(room);
        }
        for (ChatUser u : new ArrayList<>(users.values())) {
            boolean inside = u.room().equals(room);
            if (inside) moveToRoom(u, LOBBY);
            if (inside || memberNames.stream().anyMatch(m -> m.equalsIgnoreCase(u.name()))) {
                u.send("SYS #" + room + " was deleted by " + by);
            }
        }
        NetUtil.log("Room deleted: " + room + " by " + by);
        presenceChanged();
    }

    /** Accounts that are not online, with the time they were last online: {@code name:millis,...} (0 = never). */
    String accountsLine() {
        StringBuilder sb = new StringBuilder();
        try {
            for (Database.AccountInfo a : db.accounts(500)) {
                if (find(a.name()) != null) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(a.name()).append(':').append(a.lastSeen());
            }
        } catch (SQLException e) {
            NetUtil.log("Database error (accounts): " + e.getMessage());
        }
        return sb.toString();
    }

    /** Server-wide announcement: UDP multicast first, TCP fallback if multicast is unavailable. */
    public void announce(String text) {
        NetUtil.log("Announcement: " + text);
        if (!announcer.announce(text)) system("[announcement] " + text);
    }

    public boolean kick(String user, String reason) {
        ChatUser h = find(user);
        if (h == null || !users.remove(h.name(), h)) return false; // removed immediately, so listings are consistent
        NetUtil.log("Kicking " + h.name() + ": " + reason);
        db.touchLastSeen(h.name());
        presenceChanged();
        h.kick(reason);
        system(h.name() + " was removed by an admin: " + reason);
        return true;
    }

    /** Deletes the account and disconnects the user if online. Returns false if there was no such account. */
    public boolean deleteUser(String name) throws SQLException {
        boolean existed = db.deleteUser(name);
        if (existed) {
            NetUtil.log("Account deleted: " + name);
            for (Map.Entry<String, String> e : new ArrayList<>(publicOwners.entrySet())) {
                if (e.getValue().equalsIgnoreCase(name) && publicOwners.remove(e.getKey(), e.getValue())) db.removePublicOwner(e.getKey());
            }
            for (String room : privateRooms.roomsOf(name)) {
                afterLeaving(room, name, privateRooms.leave(room, name), "was removed (account deleted)");
            }
            blocks.forget(name);
            kick(name, "your account was deleted by an admin");
            presenceChanged();
        }
        return existed;
    }

    public List<String> onlineUsers() {
        List<String> names = new ArrayList<>(users.keySet());
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    /**
     * Everybody online with their room and kind, as {@code name:room:kind} items (kind u = person at a chat
     * client, b = program using the REST API), for example {@code alice:lobby:u,robo:lobby:b}.
     */
    String presenceLine(String viewer) {
        List<ChatUser> all = new ArrayList<>(users.values());
        all.sort((a, b) -> String.CASE_INSENSITIVE_ORDER.compare(a.name(), b.name()));
        StringBuilder sb = new StringBuilder();
        for (ChatUser u : all) {
            if (sb.length() > 0) sb.append(',');
            // somebody in a private room you are not in is shown with "-" (a real room name can never be "-")
            boolean hidden = privateRooms.exists(u.room()) && !privateRooms.isMember(u.room(), viewer);
            sb.append(u.name()).append(':').append(hidden ? "-" : u.room()).append(':').append(u instanceof ApiSession ? 'b' : 'u');
        }
        return sb.toString();
    }

    /** Tells the others in the room that {@code from} is typing. Nothing is stored. */
    void typing(ChatUser from) {
        for (ChatUser h : users.values()) {
            if (h != from && h.room().equals(from.room()) && !blocks.isBlocked(h.name(), from.name())) h.send("TYPING " + from.name());
        }
    }

    /** Online users of one room. */
    public List<String> onlineUsers(String room, String viewer) {
        if (privateRooms.exists(room) && !privateRooms.isMember(room, viewer)) return List.of();
        List<String> names = new ArrayList<>();
        for (ChatUser h : users.values()) {
            if (h.room().equals(room)) names.add(h.name());
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    /** The newest messages of the lobby (used by the web API). */
    public List<ChatMessage> recentMessages(int limit) {
        return recentMessages(LOBBY, limit);
    }

    public List<ChatMessage> recentMessages(String room, int limit) {
        synchronized (histories) {
            List<ChatMessage> all = new ArrayList<>(historyOf(room));
            return all.subList(Math.max(0, all.size() - limit), all.size());
        }
    }

    public long uptimeSeconds() {
        return (System.currentTimeMillis() - startedAt) / 1000;
    }

    public long totalConnections() {
        return totalConnections.get();
    }

    public long totalMessages() {
        return totalMessages.get();
    }

    public String stats() {
        return "uptime=" + uptimeSeconds() + "s online=" + users.size()
                + " connections=" + totalConnections() + " messages=" + totalMessages()
                + " files=" + files.completedCount()
                + " rooms=" + (roomsLine().split(",").length + privateRooms.count());
    }

    // ---- startup ---------------------------------------------------------

    private void startDaemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    public void start() throws Exception {
        startDaemon(new UdpDiscoveryService(this, tcpPort, Protocol.HTTP_PORT), "udp-discovery");
        startDaemon(new HttpDashboard(this, Protocol.HTTP_PORT), "http-dashboard");

        try {
            // The registry and all admin objects share port 1099, over TLS, and need the admin password.
            RMIClientSocketFactory csf = new PinnedRmiClientSocketFactory();
            RMIServerSocketFactory ssf = new TlsRmiServerSocketFactory();
            rmiRegistry = LocateRegistry.createRegistry(Protocol.RMI_PORT, csf, ssf);
            rmiRegistry.rebind(Protocol.RMI_NAME, new AdminLoginImpl(this, adminAuth, csf, ssf));
            NetUtil.log("RMI admin service (TLS, password required) bound on port " + Protocol.RMI_PORT);
        } catch (Exception e) {
            NetUtil.log("RMI admin service not started: " + e.getMessage());
        }

        SSLServerSocketFactory tlsFactory = TlsSupport.serverSocketFactory();
        try (SSLServerSocket serverSocket = (SSLServerSocket) tlsFactory.createServerSocket(tcpPort)) {
            serverSocket.setEnabledProtocols(TlsSupport.PROTOCOLS);
            NetUtil.log("TCP chat (TLS) listening on port " + tcpPort);
            NetUtil.log("Clients need this certificate: " + TlsSupport.certificatePath());
            while (true) {
                Socket socket = serverSocket.accept();
                totalConnections.incrementAndGet();
                String host = socket.getInetAddress().getHostAddress();
                if (!limits.connectionOpened(host)) { // one address may not use up all the threads
                    NetUtil.log("Too many connections from " + host + ", refused");
                    socket.close();
                    continue;
                }
                try {
                    pool.execute(new ClientHandler(this, socket));
                } catch (IOException e) {
                    limits.connectionClosed(host);
                    socket.close();
                }
            }
        }
    }

    /** Usage: ChatServer [--reset-admin-password] [tcpPort] [databaseFile] */
    public static void main(String[] args) throws Exception {
        boolean reset = false;
        List<String> positional = new ArrayList<>();
        for (String a : args) {
            if (a.equals("--reset-admin-password")) reset = true;
            else positional.add(a);
        }
        int port = positional.size() > 0 ? Integer.parseInt(positional.get(0)) : Protocol.TCP_PORT;
        String dbPath = positional.size() > 1 ? positional.get(1) : "netchat.db";
        Database db = new Database(dbPath);
        NetUtil.log("Database: " + new File(dbPath).getAbsolutePath());
        ChatServer server;
        try {
            server = new ChatServer(port, db, reset);
        } catch (IllegalArgumentException e) {
            System.err.println("! " + e.getMessage()); // for example a too short NETCHAT_ADMIN_PASSWORD
            System.exit(2);
            return;
        }
        // Ctrl+C or a normal stop: tell everybody on the network by multicast (clients then know why the connection ends)
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (!server.announcer.announce("The server is shutting down now. Clients will reconnect when it is back.")) {
                NetUtil.log("Shutdown announcement could not be sent (no multicast)");
            }
        }, "shutdown-announcement"));
        server.start();
    }
}