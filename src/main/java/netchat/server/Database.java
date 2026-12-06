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
            addRoomColumnIfMissing(st);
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

    private void run(String sql, String... args) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            ps.executeUpdate();
        } catch (SQLException e) {
            NetUtil.log("Database error: " + e.getMessage());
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

    /** Deletes an account (case-insensitive). Returns false if there was no such account. */
    public synchronized boolean deleteUser(String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM users WHERE username = ?")) {
            ps.setString(1, name);
            boolean existed = ps.executeUpdate() > 0;
            if (existed) {
                // Messages waiting for a deleted account must not be handed to whoever registers the name next.
                try (PreparedStatement del = conn.prepareStatement("DELETE FROM offline_messages WHERE recipient = ?")) {
                    del.setString(1, name);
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

    // ---- private messages for users who are offline ----------------------

    public static final int MAX_OFFLINE_PER_USER = 50;

    public record OfflineMessage(long time, String sender, String body) {}

    /** Stores a private message. Returns false when the recipient's mailbox is full. */
    public synchronized boolean storeOffline(String sender, String recipient, String body) throws SQLException {
        try (PreparedStatement count = conn.prepareStatement("SELECT COUNT(*) FROM offline_messages WHERE recipient = ?")) {
            count.setString(1, recipient);
            try (ResultSet rs = count.executeQuery()) {
                if (rs.next() && rs.getInt(1) >= MAX_OFFLINE_PER_USER) return false;
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO offline_messages(time, sender, recipient, body) VALUES (?, ?, ?, ?)")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, sender);
            ps.setString(3, recipient);
            ps.setString(4, body);
            ps.executeUpdate();
        }
        return true;
    }

    /**
     * Returns the stored messages of a user, oldest first, and removes them in the same step,
     * so two threads can never deliver the same message twice.
     */
    public synchronized List<OfflineMessage> takeOffline(String recipient) throws SQLException {
        List<OfflineMessage> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT time, sender, body FROM offline_messages WHERE recipient = ? ORDER BY id")) {
            ps.setString(1, recipient);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(new OfflineMessage(rs.getLong(1), rs.getString(2), rs.getString(3)));
            }
        }
        if (!result.isEmpty()) {
            try (PreparedStatement del = conn.prepareStatement("DELETE FROM offline_messages WHERE recipient = ?")) {
                del.setString(1, recipient);
                del.executeUpdate();
            }
        }
        return result;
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

    /** Stores a public message of a room. A failure is logged, but never stops the chat. */
    public synchronized void saveMessage(String room, ChatMessage m) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO messages(time, sender, body, room) VALUES (?, ?, ?, ?)")) {
            ps.setLong(1, m.time());
            ps.setString(2, m.from());
            ps.setString(3, m.text());
            ps.setString(4, room);
            ps.executeUpdate();
        } catch (SQLException e) {
            NetUtil.log("Could not save message: " + e.getMessage());
        }
    }

    /** The newest {@code limit} messages of a room, oldest first. */
    public synchronized List<ChatMessage> recentMessages(String room, int limit) throws SQLException {
        List<ChatMessage> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT time, sender, body FROM (SELECT * FROM messages WHERE room = ? ORDER BY id DESC LIMIT ?) ORDER BY id ASC")) {
            ps.setString(1, room);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(new ChatMessage(rs.getLong(1), rs.getString(2), rs.getString(3)));
            }
        }
        return result;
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