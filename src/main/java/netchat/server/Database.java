package netchat.server;

import netchat.common.NetUtil;

import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * SQLite storage for user accounts and public chat history.
 *
 * One shared connection is used and every access to it is synchronized, which is
 * simple and safe for SQLite. The slow part of logging in, password hashing,
 * runs outside the lock so it never blocks other users.
 */
public class Database implements AutoCloseable {
    private static final byte[] DUMMY_SALT = new byte[16];

    private final Connection conn;

    private record Account(String username, byte[] salt, byte[] hash, int iterations) {}

    public Database(String path) throws SQLException {
        conn = DriverManager.getConnection("jdbc:sqlite:" + path);
        try (Statement st = conn.createStatement()) {
            // COLLATE NOCASE: "Alice" and "alice" are the same account
            st.execute("""
                    CREATE TABLE IF NOT EXISTS users (
                      username   TEXT NOT NULL COLLATE NOCASE PRIMARY KEY,
                      salt       BLOB NOT NULL,
                      hash       BLOB NOT NULL,
                      iterations INTEGER NOT NULL,
                      created_at INTEGER NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS messages (
                      id     INTEGER PRIMARY KEY AUTOINCREMENT,
                      time   INTEGER NOT NULL,
                      sender TEXT NOT NULL,
                      body   TEXT NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS settings (
                      key   TEXT NOT NULL PRIMARY KEY,
                      value TEXT NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS offline_messages (
                      id        INTEGER PRIMARY KEY AUTOINCREMENT,
                      time      INTEGER NOT NULL,
                      sender    TEXT NOT NULL,
                      recipient TEXT NOT NULL COLLATE NOCASE,
                      body      TEXT NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS private_messages (
                      id        INTEGER PRIMARY KEY AUTOINCREMENT,
                      time      INTEGER NOT NULL,
                      sender    TEXT NOT NULL COLLATE NOCASE,
                      recipient TEXT NOT NULL COLLATE NOCASE,
                      body      TEXT NOT NULL,
                      reply_to  INTEGER NOT NULL DEFAULT 0,
                      edited    INTEGER NOT NULL DEFAULT 0,
                      read      INTEGER NOT NULL DEFAULT 0
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_private_pair ON private_messages(sender, recipient, id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_private_unread ON private_messages(recipient, read)");
            // older versions kept private messages only until they were delivered: they become unread messages
            st.execute("INSERT INTO private_messages(time, sender, recipient, body) SELECT time, sender, recipient, body FROM offline_messages ORDER BY id");
            st.execute("DELETE FROM offline_messages");
            addRoomColumnIfMissing(st);
            addColumnIfMissing(st, "messages", "reply_to", "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(st, "messages", "edited", "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(st, "users", "last_seen", "INTEGER NOT NULL DEFAULT 0");
            // Rooms with an owner: private rooms, and public rooms created by a user. Older public rooms exist only as messages.
            // (is_private is added below, because tables from before public rooms had owners lack it)
            st.execute("""
                    CREATE TABLE IF NOT EXISTS rooms (
                      name       TEXT NOT NULL PRIMARY KEY,
                      owner      TEXT NOT NULL COLLATE NOCASE,
                      created_at INTEGER NOT NULL
                    )""");
            addColumnIfMissing(st, "rooms", "is_private", "INTEGER NOT NULL DEFAULT 1");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS room_members (
                      room      TEXT NOT NULL,
                      member    TEXT NOT NULL COLLATE NOCASE,
                      joined_at INTEGER NOT NULL,
                      PRIMARY KEY (room, member)
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS resume_tokens (
                      hash     TEXT PRIMARY KEY,
                      username TEXT NOT NULL COLLATE NOCASE,
                      expires  INTEGER NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS blocks (
                      owner   TEXT NOT NULL COLLATE NOCASE,
                      blocked TEXT NOT NULL COLLATE NOCASE,
                      PRIMARY KEY (owner, blocked)
                    )""");
            st.execute("DELETE FROM resume_tokens WHERE expires < " + System.currentTimeMillis());
            st.execute("CREATE INDEX IF NOT EXISTS idx_messages_room ON messages(room, id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_offline_recipient ON offline_messages(recipient)");
        }
    }

    /** Databases made before chat rooms existed have no room column: old messages belong to the lobby. */
    private void addRoomColumnIfMissing(Statement st) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(messages)")) {
            while (rs.next()) {
                if (rs.getString("name").equals("room")) return;
            }
        }
        st.execute("ALTER TABLE messages ADD COLUMN room TEXT NOT NULL DEFAULT 'lobby'");
    }

    private static void addColumnIfMissing(Statement st, String table, String column, String definition) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (rs.getString("name").equals(column)) return;
            }
        }
        st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }

    // ---- who exists, and when they were last online -----------------------

    public record AccountInfo(String name, long lastSeen) {}

    /** Remembers that the user was online just now (called when they disconnect). */
    public synchronized void touchLastSeen(String name) {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE users SET last_seen = ? WHERE username = ?")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, name);
            ps.executeUpdate();
        } catch (SQLException e) {
            NetUtil.log("Could not save last seen: " + e.getMessage());
        }
    }

    /** All accounts with the time they were last online (0 = never), sorted by name. */
    public synchronized List<AccountInfo> accounts(int limit) throws SQLException {
        List<AccountInfo> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT username, last_seen FROM users ORDER BY username COLLATE NOCASE LIMIT ?")) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(new AccountInfo(rs.getString(1), rs.getLong(2)));
            }
        }
        return result;
    }

    // ---- private rooms ----------------------------------------------------

    public record StoredRoom(String name, String owner, List<String> members) {}

    public synchronized List<StoredRoom> loadRooms() throws SQLException {
        List<StoredRoom> result = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT name, owner FROM rooms WHERE is_private = 1 ORDER BY created_at")) {
            while (rs.next()) result.add(new StoredRoom(rs.getString(1), rs.getString(2), new ArrayList<>()));
        }
        for (StoredRoom r : result) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT member FROM room_members WHERE room = ? ORDER BY joined_at, rowid")) {
                ps.setString(1, r.name());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) r.members().add(rs.getString(1));
                }
            }
        }
        return result;
    }

    /** Public rooms that have an owner: room name -> owner. */
    public synchronized java.util.Map<String, String> loadPublicRooms() throws SQLException {
        java.util.Map<String, String> result = new java.util.LinkedHashMap<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT name, owner FROM rooms WHERE is_private = 0")) {
            while (rs.next()) result.put(rs.getString(1), rs.getString(2));
        }
        return result;
    }

    public synchronized void createPublicRoom(String room, String owner) {
        try (PreparedStatement ps = conn.prepareStatement("INSERT OR IGNORE INTO rooms(name, owner, created_at, is_private) VALUES (?, ?, ?, 0)")) {
            ps.setString(1, room);
            ps.setString(2, owner);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            NetUtil.log("Could not save room: " + e.getMessage());
        }
    }

    /** A public room keeps existing without an owner (for example when the owner's account is deleted). */
    public synchronized void removePublicOwner(String room) {
        run("DELETE FROM rooms WHERE name = ? AND is_private = 0", room);
    }

    // ---- blocked senders (see Blocks) ----------------------------------------------

    public synchronized List<String[]> loadBlocks() throws SQLException {
        List<String[]> result = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT owner, blocked FROM blocks")) {
            while (rs.next()) result.add(new String[]{rs.getString(1), rs.getString(2)});
        }
        return result;
    }

    public synchronized void addBlock(String owner, String blocked) {
        run("INSERT OR IGNORE INTO blocks(owner, blocked) VALUES (?, ?)", owner, blocked);
    }

    public synchronized void removeBlock(String owner, String blocked) {
        run("DELETE FROM blocks WHERE owner = ? AND blocked = ?", owner, blocked);
    }

    public synchronized void deleteBlocksOf(String account) {
        run("DELETE FROM blocks WHERE owner = ? OR blocked = ?", account, account);
    }

    private void run(String sql, String... args) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            ps.executeUpdate();
        } catch (SQLException e) {
            NetUtil.log("Database error: " + e.getMessage());
        }
    }

    private void exec(String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            ps.executeUpdate();
        }
    }

    public synchronized void createRoom(String room, String owner) {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO rooms(name, owner, created_at) VALUES (?, ?, ?)")) {
            ps.setString(1, room);
            ps.setString(2, owner);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            NetUtil.log("Could not save room: " + e.getMessage());
        }
        addMember(room, owner);
    }

    public synchronized void addMember(String room, String member) {
        try (PreparedStatement ps = conn.prepareStatement("INSERT OR IGNORE INTO room_members(room, member, joined_at) VALUES (?, ?, ?)")) {
            ps.setString(1, room);
            ps.setString(2, member);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            NetUtil.log("Could not save member: " + e.getMessage());
        }
    }

    public synchronized void removeMember(String room, String member) {
        run("DELETE FROM room_members WHERE room = ? AND member = ?", room, member);
    }

    public synchronized void setRoomOwner(String room, String owner) {
        run("UPDATE rooms SET owner = ? WHERE name = ?", owner, room);
    }

    /** Deletes a private room with its members and its messages. */
    public synchronized void deleteRoom(String room) {
        run("DELETE FROM room_members WHERE room = ?", room);
        run("DELETE FROM rooms WHERE name = ?", room);
        run("DELETE FROM messages WHERE room = ?", room);
    }

    // ---- resume tokens: let a client log in again after a lost connection without keeping the password ----------

    /** How long a resume token works (the GUI keeps it in memory only). */
    public static final long RESUME_MILLIS = 24L * 60 * 60 * 1000;
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    private static String hashOf(String token) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Makes a new token for the account. Only its SHA-256 is stored, so the database cannot be used to log in. */
    public synchronized String createResumeToken(String user) throws SQLException {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        exec("DELETE FROM resume_tokens WHERE expires < ?", System.currentTimeMillis());
        exec("INSERT INTO resume_tokens(hash, username, expires) VALUES (?, ?, ?)", hashOf(token), user, System.currentTimeMillis() + RESUME_MILLIS);
        return token;
    }

    /** The account a resume token belongs to, or null when it is unknown or expired. */
    public synchronized String userForResumeToken(String token) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT u.username FROM resume_tokens t JOIN users u ON u.username = t.username WHERE t.hash = ? AND t.expires > ?")) {
            ps.setString(1, hashOf(token));
            ps.setLong(2, System.currentTimeMillis());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public synchronized void deleteResumeToken(String token) throws SQLException {
        exec("DELETE FROM resume_tokens WHERE hash = ?", hashOf(token));
    }

    /** Deletes an account (case-insensitive). Returns false if there was no such account. */
    public synchronized boolean deleteUser(String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM users WHERE username = ?")) {
            ps.setString(1, name);
            boolean existed = ps.executeUpdate() > 0;
            if (existed) {
                exec("DELETE FROM resume_tokens WHERE username = ?", name);
                // Private conversations of a deleted account must not be seen by whoever registers the name next.
                try (PreparedStatement del = conn.prepareStatement("DELETE FROM private_messages WHERE recipient = ? OR sender = ?")) {
                    del.setString(1, name);
                    del.setString(2, name);
                    del.executeUpdate();
                }
            }
            return existed;
        }
    }

    /** The account name as registered (not case-sensitive), or null if there is no such account. */
    public synchronized String findAccountName(String name) throws SQLException {
        Account a = findUser(name);
        return a == null ? null : a.username();
    }

    // ---- private messages (stored for good, like room messages) ----------

    /** How many unread messages one person may have waiting from one other person (stops flooding). */
    public static final int MAX_UNREAD_PER_PAIR = 50;

    public record PrivateMessage(long id, long time, String from, String to, String text, long replyTo, boolean edited) {}

    private static final String PM_COLUMNS = "id, time, sender, recipient, body, reply_to, edited";

    private static PrivateMessage readPrivate(ResultSet rs) throws SQLException {
        return new PrivateMessage(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getLong(6), rs.getInt(7) != 0);
    }

    /**
     * Stores a private message (unread). Returns its id, or -1 when {@code from} already has
     * {@link #MAX_UNREAD_PER_PAIR} unread messages waiting for {@code to}. {@code limited} false skips that check
     * (system notes).
     */
    public synchronized long storePrivate(String from, String to, String text, long replyTo, boolean limited) throws SQLException {
        if (limited) {
            try (PreparedStatement count = conn.prepareStatement(
                    "SELECT COUNT(*) FROM private_messages WHERE sender = ? AND recipient = ? AND read = 0")) {
                count.setString(1, from);
                count.setString(2, to);
                try (ResultSet rs = count.executeQuery()) {
                    if (rs.next() && rs.getInt(1) >= MAX_UNREAD_PER_PAIR) return -1;
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO private_messages(time, sender, recipient, body, reply_to) VALUES (?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, from);
            ps.setString(3, to);
            ps.setString(4, text);
            ps.setLong(5, replyTo);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    public synchronized PrivateMessage findPrivate(long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT " + PM_COLUMNS + " FROM private_messages WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readPrivate(rs) : null;
            }
        }
    }

    public synchronized void updatePrivate(long id, String text) throws SQLException {
        exec("UPDATE private_messages SET body = ?, edited = 1 WHERE id = ?", text, id);
    }

    public synchronized void deletePrivate(long id) throws SQLException {
        exec("DELETE FROM private_messages WHERE id = ?", id);
    }

    /**
     * The conversation between two people: up to {@code limit} messages older than {@code beforeId} (0 = the newest),
     * oldest first.
     */
    public synchronized List<PrivateMessage> privateHistory(String a, String b, long beforeId, int limit) throws SQLException {
        List<PrivateMessage> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + PM_COLUMNS + " FROM (SELECT * FROM private_messages WHERE id < ? AND "
                        + "((sender = ? AND recipient = ?) OR (sender = ? AND recipient = ?)) ORDER BY id DESC LIMIT ?) ORDER BY id ASC")) {
            ps.setLong(1, beforeId <= 0 ? Long.MAX_VALUE : beforeId);
            ps.setString(2, a);
            ps.setString(3, b);
            ps.setString(4, b);
            ps.setString(5, a);
            ps.setInt(6, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(readPrivate(rs));
            }
        }
        return result;
    }

    /** Unread messages per sender, for the unread badges. */
    public synchronized Map<String, Integer> unreadCounts(String recipient) throws SQLException {
        Map<String, Integer> result = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT sender, COUNT(*) FROM private_messages WHERE recipient = ? AND read = 0 GROUP BY sender")) {
            ps.setString(1, recipient);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.put(rs.getString(1), rs.getInt(2));
            }
        }
        return result;
    }

    /** All unread messages for someone, oldest first (used for programs that log in through the REST API). */
    public synchronized List<PrivateMessage> unreadFor(String recipient) throws SQLException {
        List<PrivateMessage> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + PM_COLUMNS + " FROM private_messages WHERE recipient = ? AND read = 0 ORDER BY id")) {
            ps.setString(1, recipient);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(readPrivate(rs));
            }
        }
        return result;
    }

    /** Marks everything {@code sender} wrote to {@code recipient} as read ({@code sender} null: from everybody). */
    public synchronized void markRead(String recipient, String sender) throws SQLException {
        if (sender == null) exec("UPDATE private_messages SET read = 1 WHERE recipient = ? AND read = 0", recipient);
        else exec("UPDATE private_messages SET read = 1 WHERE recipient = ? AND sender = ? AND read = 0", recipient, sender);
    }

    public synchronized void markReadId(long id) throws SQLException {
        exec("UPDATE private_messages SET read = 1 WHERE id = ?", id);
    }

    /** Small key/value store for server settings (for example the admin password hash). */
    public synchronized String getSetting(String key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM settings WHERE key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public synchronized void setSetting(String key, String value) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT OR REPLACE INTO settings(key, value) VALUES (?, ?)")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    /** Creates an account. Returns the stored name, or null if the name is already taken. */
    public String createUser(String name, String password) throws SQLException {
        byte[] salt = PasswordHasher.newSalt();
        int iterations = PasswordHasher.ITERATIONS;
        byte[] hash = PasswordHasher.hash(password, salt, iterations); // slow, outside the lock
        synchronized (this) {
            if (findUser(name) != null) return null;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO users(username, salt, hash, iterations, created_at) VALUES (?, ?, ?, ?, ?)")) {
                ps.setString(1, name);
                ps.setBytes(2, salt);
                ps.setBytes(3, hash);
                ps.setInt(4, iterations);
                ps.setLong(5, System.currentTimeMillis());
                ps.executeUpdate();
            }
            return name;
        }
    }

    /** Checks a password. Returns the account name as registered, or null if the login is wrong. */
    public String authenticate(String name, String password) throws SQLException {
        Account account;
        synchronized (this) {
            account = findUser(name);
        }
        if (account == null) {
            // Do the same amount of work for unknown users, so response time does not reveal who exists.
            PasswordHasher.hash(password, DUMMY_SALT, PasswordHasher.ITERATIONS);
            return null;
        }
        byte[] attempt = PasswordHasher.hash(password, account.salt(), account.iterations());
        return MessageDigest.isEqual(attempt, account.hash()) ? account.username() : null;
    }

    private Account findUser(String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT username, salt, hash, iterations FROM users WHERE username = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Account(rs.getString(1), rs.getBytes(2), rs.getBytes(3), rs.getInt(4));
            }
        }
    }

    /** A stored message together with the room it belongs to. */
    public record Stored(String room, ChatMessage message) {}

    /** Stores a public message of a room and returns its new id, or 0 when it could not be saved (the chat goes on). */
    public synchronized long saveMessage(String room, long time, String from, String text, long replyTo) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO messages(time, sender, body, room, reply_to) VALUES (?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, time);
            ps.setString(2, from);
            ps.setString(3, text);
            ps.setString(4, room);
            ps.setLong(5, replyTo);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        } catch (SQLException e) {
            NetUtil.log("Could not save message: " + e.getMessage());
            return 0;
        }
    }

    /** One message by id, or null. */
    public synchronized Stored findMessage(long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, time, sender, body, reply_to, edited, room FROM messages WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Stored(rs.getString(7), read(rs)) : null;
            }
        }
    }

    public synchronized void updateMessage(long id, String text) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE messages SET body = ?, edited = 1 WHERE id = ?")) {
            ps.setString(1, text);
            ps.setLong(2, id);
            ps.executeUpdate();
        }
    }

    public synchronized void deleteMessage(long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM messages WHERE id = ?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }

    private static ChatMessage read(ResultSet rs) throws SQLException {
        return new ChatMessage(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getInt(6) != 0);
    }

    /** The newest {@code limit} messages of a room, oldest first. */
    public synchronized List<ChatMessage> recentMessages(String room, int limit) throws SQLException {
        return messagesBefore(room, 0, limit);
    }

    /** Up to {@code limit} messages of a room older than message {@code beforeId} (0 = from the newest), oldest first. */
    public synchronized List<ChatMessage> messagesBefore(String room, long beforeId, int limit) throws SQLException {
        List<ChatMessage> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, time, sender, body, reply_to, edited FROM (SELECT * FROM messages WHERE room = ? AND id < ? ORDER BY id DESC LIMIT ?) ORDER BY id ASC")) {
            ps.setString(1, room);
            ps.setLong(2, beforeId <= 0 ? Long.MAX_VALUE : beforeId);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(read(rs));
            }
        }
        return result;
    }

    /** Searches one room (see {@link MessageSearch}): hits older than {@code beforeId} (0 = from the newest). */
    public synchronized MessageSearch.Result searchRoom(String room, String query, long beforeId, int limit) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, time, sender, body, reply_to, edited FROM messages WHERE room = ? AND id < ? ORDER BY id DESC")) {
            ps.setString(1, room);
            ps.setLong(2, beforeId <= 0 ? Long.MAX_VALUE : beforeId);
            return scan(ps, query, limit, "-", 1);
        }
    }

    /** Searches the conversation of two people. */
    public synchronized MessageSearch.Result searchPrivate(String a, String b, String query, long beforeId, int limit) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, time, sender, body, reply_to, edited, recipient FROM private_messages WHERE id < ? AND "
                        + "((sender = ? AND recipient = ?) OR (sender = ? AND recipient = ?)) ORDER BY id DESC")) {
            ps.setLong(1, beforeId <= 0 ? Long.MAX_VALUE : beforeId);
            ps.setString(2, a);
            ps.setString(3, b);
            ps.setString(4, b);
            ps.setString(5, a);
            return scan(ps, query, limit, null, 7);
        }
    }

    /** One message of a room as a search hit (for quotes and "jump to message"), or null. */
    public synchronized MessageSearch.Hit roomHit(String room, long id) throws SQLException {
        Stored s = findMessage(id);
        if (s == null || !s.room().equals(room)) return null;
        ChatMessage m = s.message();
        return new MessageSearch.Hit(m.id(), m.time(), m.from(), "-", m.replyTo(), m.edited(), m.text());
    }

    /** One private message between two people as a hit, or null when it is not part of their conversation. */
    public synchronized MessageSearch.Hit privateHit(String a, String b, long id) throws SQLException {
        PrivateMessage m = findPrivate(id);
        if (m == null) return null;
        boolean ab = m.from().equalsIgnoreCase(a) && m.to().equalsIgnoreCase(b);
        boolean ba = m.from().equalsIgnoreCase(b) && m.to().equalsIgnoreCase(a);
        return ab || ba ? new MessageSearch.Hit(m.id(), m.time(), m.from(), m.to(), m.replyTo(), m.edited(), m.text()) : null;
    }

    /** The messages around message {@code id} of a room: up to {@code span} before it, itself, up to {@code span} after it. */
    public synchronized List<MessageSearch.Hit> roomAround(String room, long id, int span) throws SQLException {
        MessageSearch.Hit target = roomHit(room, id);
        if (target == null) return null;
        List<MessageSearch.Hit> result = new ArrayList<>();
        for (ChatMessage m : messagesBefore(room, id, span)) {
            result.add(new MessageSearch.Hit(m.id(), m.time(), m.from(), "-", m.replyTo(), m.edited(), m.text()));
        }
        result.add(target);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, time, sender, body, reply_to, edited FROM messages WHERE room = ? AND id > ? ORDER BY id ASC LIMIT ?")) {
            ps.setString(1, room);
            ps.setLong(2, id);
            ps.setInt(3, span);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new MessageSearch.Hit(rs.getLong(1), rs.getLong(2), rs.getString(3), "-", rs.getLong(5), rs.getInt(6) != 0, rs.getString(4)));
                }
            }
        }
        return result;
    }

    /** Same for the conversation of two people. */
    public synchronized List<MessageSearch.Hit> privateAround(String a, String b, long id, int span) throws SQLException {
        MessageSearch.Hit target = privateHit(a, b, id);
        if (target == null) return null;
        List<MessageSearch.Hit> result = new ArrayList<>();
        for (PrivateMessage m : privateHistory(a, b, id, span)) {
            result.add(new MessageSearch.Hit(m.id(), m.time(), m.from(), m.to(), m.replyTo(), m.edited(), m.text()));
        }
        result.add(target);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, time, sender, body, reply_to, edited, recipient FROM private_messages WHERE id > ? AND "
                        + "((sender = ? AND recipient = ?) OR (sender = ? AND recipient = ?)) ORDER BY id ASC LIMIT ?")) {
            ps.setLong(1, id);
            ps.setString(2, a);
            ps.setString(3, b);
            ps.setString(4, b);
            ps.setString(5, a);
            ps.setInt(6, span);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new MessageSearch.Hit(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(7), rs.getLong(5), rs.getInt(6) != 0, rs.getString(4)));
                }
            }
        }
        return result;
    }

    /** Reads the rows (newest first) until {@code limit} hits are found or the scan limit is reached. */
    private static MessageSearch.Result scan(PreparedStatement ps, String query, int limit, String fixedTo, int toColumn) throws SQLException {
        String needle = MessageSearch.fold(query.strip());
        List<MessageSearch.Hit> hits = new ArrayList<>();
        long cursor = 0;
        int scanned = 0;
        boolean more = false;
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (hits.size() >= limit || scanned >= MessageSearch.SCAN_LIMIT) {
                    more = true; // the row just read is not looked at: the next page starts below the cursor
                    break;
                }
                scanned++;
                cursor = rs.getLong(1);
                String text = rs.getString(4);
                String sender = rs.getString(3);
                if (MessageSearch.matches(needle, text, sender)) {
                    hits.add(new MessageSearch.Hit(cursor, rs.getLong(2), sender, fixedTo != null ? fixedTo : rs.getString(toColumn),
                            rs.getLong(5), rs.getInt(6) != 0, text));
                }
            }
        }
        java.util.Collections.reverse(hits); // oldest first, like the normal view
        return new MessageSearch.Result(hits, more, cursor);
    }

    /** Is there a message in the room older than message {@code id}? */
    public synchronized boolean hasOlderMessage(String room, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM messages WHERE room = ? AND id < ? LIMIT 1")) {
            ps.setString(1, room);
            ps.setLong(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Names of all rooms that have at least one stored message. */
    public synchronized List<String> roomsWithHistory() throws SQLException {
        List<String> result = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT DISTINCT room FROM messages")) {
            while (rs.next()) result.add(rs.getString(1));
        }
        return result;
    }

    @Override
    public synchronized void close() throws SQLException {
        conn.close();
    }
}