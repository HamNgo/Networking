package netchat.server;

import netchat.common.NetUtil;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Private messages between two people. Every message is stored for good (table {@code private_messages}), whether the
 * recipient is online or not, so a conversation can be shown again after a reconnect or a server restart, and every
 * message has an id, so it can be answered, edited and deleted like a room message.
 *
 * Lines the server sends: {@code PM id from to time replyTo text} (to both people; programs that use the REST API do
 * not get an echo of their own message), {@code PMEDITED id text}, {@code PMDELETED id}, {@code PMUNREAD a:2,b:1}
 * (after login) and, for a history request, {@code PMLINE id time from to replyTo edited text} ... {@code PMEND peer more}.
 */
final class DirectMessages {
    static final int PAGE = 50;

    /** One page of a conversation: oldest first, and whether older messages exist. */
    record Page(String peer, List<Database.PrivateMessage> messages, boolean more) {}

    private final ChatServer server;
    private final Database db;

    DirectMessages(ChatServer server, Database db) {
        this.server = server;
        this.db = db;
    }

    static String line(Database.PrivateMessage m) {
        return "PM " + m.id() + " " + m.from() + " " + m.to() + " " + m.time() + " " + m.replyTo() + " " + m.text();
    }

    /** Stores and delivers a message. {@code replyTo} is the id of the message answered (0 = none). */
    ChatServer.PmResult send(ChatUser from, String to, String text, long replyTo) {
        try {
            String account = db.findAccountName(to);
            if (account == null) return ChatServer.PmResult.NO_SUCH_USER;
            if (account.equalsIgnoreCase(from.name())) return ChatServer.PmResult.SELF;
            if (server.isBlocked(account, from.name())) return ChatServer.PmResult.BLOCKED;
            long id = db.storePrivate(from.name(), account, text, replyTo, true);
            if (id < 0) return ChatServer.PmResult.TOO_MANY_UNREAD;
            server.countMessage();
            Database.PrivateMessage m = db.findPrivate(id);
            String line = line(m);
            ChatUser target = server.find(account);
            if (target != null) {
                target.send(line);
            }
            if (!(from instanceof ApiSession)) from.send(line); // the sender's window shows it with its id
            return target != null ? ChatServer.PmResult.DELIVERED : ChatServer.PmResult.QUEUED;
        } catch (SQLException e) {
            NetUtil.log("Database error (private message): " + e.getMessage());
            return ChatServer.PmResult.ERROR;
        }
    }

    /** Answers message {@code id} (which must belong to a conversation of the user), in that conversation. */
    ChatServer.PmResult reply(ChatUser from, long id, String text) {
        try {
            Database.PrivateMessage original = db.findPrivate(id);
            if (original == null) return ChatServer.PmResult.NO_SUCH_MESSAGE;
            String me = from.name();
            String other;
            if (original.from().equalsIgnoreCase(me)) other = original.to();
            else if (original.to().equalsIgnoreCase(me)) other = original.from();
            else return ChatServer.PmResult.NO_SUCH_MESSAGE;
            return send(from, other, text, id);
        } catch (SQLException e) {
            NetUtil.log("Database error (private reply): " + e.getMessage());
            return ChatServer.PmResult.ERROR;
        }
    }

    /** Edit (text given) or delete (text null) one of the user's own private messages. Returns an error text or null. */
    String change(ChatUser user, long id, String text) {
        try {
            Database.PrivateMessage m = db.findPrivate(id);
            if (m == null) return "No such message";
            String me = user.name();
            if (!m.from().equalsIgnoreCase(me)) {
                return m.to().equalsIgnoreCase(me) ? "You can only change your own messages" : "No such message";
            }
            if (text != null && text.equals(m.text())) return null;
            if (text == null) db.deletePrivate(id);
            else db.updatePrivate(id, text);
            String line = text == null ? "PMDELETED " + id : "PMEDITED " + id + " " + text;
            if (!(user instanceof ApiSession)) user.send(line);
            ChatUser other = server.find(m.to());
            if (other != null) other.send(line);
            return null;
        } catch (SQLException e) {
            NetUtil.log("Database error (private message change): " + e.getMessage());
            return "Server error, try again later";
        }
    }

    /**
     * The conversation of {@code me} with {@code peer}: {@code before} 0 gives the newest page. Opening a conversation
     * from the start ({@code before} 0) marks what the other person wrote as read. Returns null when there is no such user.
     */
    Page conversation(String me, String peer, long before) throws SQLException {
        String account = db.findAccountName(peer);
        if (account == null) return null;
        List<Database.PrivateMessage> list = db.privateHistory(me, account, before, PAGE + 1);
        boolean more = list.size() > PAGE;
        if (more) list = list.subList(1, list.size());
        if (before <= 0) db.markRead(me, account);
        return new Page(account, list, more);
    }

    void markRead(String me, String peer) {
        try {
            db.markRead(me, peer);
        } catch (SQLException e) {
            NetUtil.log("Database error (mark read): " + e.getMessage());
        }
    }

    /**
     * A program confirmed events that carried stored private messages ({id of the event, id of the message, 1 if it
     * was waiting at login}): now they are read, and the senders of the waiting ones are told.
     */
    void acknowledged(String user, List<long[]> events) {
        try {
            Map<String, Integer> perSender = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (long[] e : events) {
                db.markReadId(e[1]);
                if (e[2] == 1) {
                    Database.PrivateMessage m = db.findPrivate(e[1]);
                    if (m != null) perSender.merge(m.from(), 1, Integer::sum);
                }
            }
            for (Map.Entry<String, Integer> e : perSender.entrySet()) {
                ChatUser sender = server.find(e.getKey());
                if (sender != null) sender.send("SYS " + user + " has received " + e.getValue() + " stored message(s) from you");
            }
        } catch (SQLException ex) {
            NetUtil.log("Database error (confirming messages): " + ex.getMessage());
        }
    }

    /** Right after login: tell the user what arrived while they were away. */
    void deliverUnread(ChatUser user) {
        try {
            if (user instanceof ApiSession) {
                // a program gets the waiting messages as events; the senders are told, as before
                Map<String, Integer> perSender = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                // They stay unread until the program confirms the events (see acknowledged), so a crash on the way loses nothing.
                for (Database.PrivateMessage m : db.unreadFor(user.name())) {
                    user.send("OFFLINE " + m.id() + " " + m.from() + " " + m.time() + " " + m.replyTo() + " " + m.text());
                }
                return;
            }
            Map<String, Integer> unread = db.unreadCounts(user.name());
            if (unread.isEmpty()) return;
            StringBuilder sb = new StringBuilder("PMUNREAD ");
            boolean first = true;
            for (Map.Entry<String, Integer> e : unread.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(e.getKey()).append(':').append(e.getValue());
            }
            user.send(sb.toString());
        } catch (SQLException e) {
            NetUtil.log("Database error (unread messages): " + e.getMessage());
        }
    }
}