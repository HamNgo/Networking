package netchat.server;

import netchat.common.NetUtil;
import netchat.common.Protocol;

import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.sql.SQLException;

/**
 * One thread per connected client. Line-based text protocol.
 *
 * Client to server: REGISTER name password | LOGIN name password
 *                   | MSG text | REPLY id text | EDIT id text | DELETE id | PM user text | PMREPLY id text | PMEDIT id text | PMDELETE id | PMHIST user [beforeId] | ROOMHIST room [beforeId] | SEARCH token room|@user beforeId text | PMREAD user | WHO [room] | PRESENCE | TYPING | JOIN room | LEAVE | ROOMS | QUIT
 *                   | SENDFILE / FILE_ACCEPT / FILE_REJECT / FILE_VIA / FILE_DATA / FILE_END / FILE_DONE / FILE_CANCEL
 *                     (file transfer, see {@link FileTransferManager})
 * Server to client: OK name | ERR reason | MSG id from replyTo text | EDITED id text | DELETED id | PM id from to time replyTo text | PMEDITED id text | PMDELETED id | PMUNREAD a:2,b:1 | PMLINE ... | PMEND peer more | SYS text
 *                   | HIST id from replyTo edited time text | HISTEND room more | RHLINE id time from replyTo edited text | RHEND room more | SLINE token id time from to replyTo edited text | SEARCHEND token more cursor | USERS a,b,c | PRESENCE alice:lobby:u,robo:lobby:b | TYPING name | ROOM name | ROOMS lobby:2,dev:1
 *                   | QUEUED user | OFFLINE from millis text | KICKED reason | BYE
 *                   | FILE_PENDING / FILE_ERR / FILE_OFFER / FILE_GO / FILE_DIRECT / FILE_DENIED / FILE_DATA
 *                     / FILE_END / FILE_RESULT / FILE_CANCELLED
 */
public class ClientHandler implements Runnable, ChatUser {
    private static final int MAX_FAILED_LOGINS = 5;
    private static final int LOGIN_TIMEOUT_MILLIS = TcpLimits.intProperty("netchat.tcp.loginTimeoutSeconds", 60) * 1000;

    private final ChatServer server;
    private final Socket socket;
    private final BufferedReader in;
    private final PrintWriter out;
    private volatile String name;
    private volatile String room = ChatServer.LOBBY;
    private long lastTyping;
    private int failedLogins;
    private final String host;
    private static final java.util.Set<String> WRITES = java.util.Set.of("MSG", "REPLY", "EDIT", "DELETE", "PM", "PMREPLY", "BLOCK", "UNBLOCK",
            "PMEDIT", "PMDELETE", "PRIVATE", "INVITE", "REMOVE", "DELROOM", "LEAVEROOM", "JOIN", "LEAVE", "SENDFILE");
    // after login: at most this many commands (writes: messages, rooms...) in any 10 seconds, file data excepted
    private final RateWindow commands = new RateWindow(TcpLimits.intProperty("netchat.tcp.commands", 100), 10_000);
    private final RateWindow writes = new RateWindow(TcpLimits.intProperty("netchat.tcp.messages", 40), 10_000);
    private int refused;
    // heartbeat (UDP, see UdpDiscoveryService): the key is sent to this user after login; 0 = no heartbeat received yet
    private volatile String heartbeatKey;
    private volatile long lastHeartbeat;
    private volatile boolean watching; // wants PRESENCE/ROOMS/ACCOUNTS pushed when they change (WATCH on)
    private long lastSlowDown;
    private volatile String resumeToken; // of this session, ended by QUIT

    /**
     * Everything the server sends to this user waits in this queue; a writer thread of its own writes it to the
     * socket. A user who stops reading therefore only fills their own queue and never blocks the threads of the
     * people who write to them. A user whose queue is too full is disconnected.
     */
    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private final AtomicInteger queuedChars = new AtomicInteger();
    private static final String CLOSE = new String("close marker"); // compared by identity
    static final int MAX_QUEUED_CHARS = 2_000_000; // about 2 MB of waiting lines
    private static final long RELAY_WAIT_MILLIS = 15_000;
    private volatile boolean closing;
    private final Thread writer = new Thread(this::writeLoop, "writer");

    public ClientHandler(ChatServer server, Socket socket) throws IOException {
        this.server = server;
        this.socket = socket;
        this.host = socket.getInetAddress().getHostAddress();
        this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        this.out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        writer.setDaemon(true);
        socket.setKeepAlive(true); // a dead connection is noticed by the system after a while
    }

    public String name() {
        return name;
    }

    /** The address this user connected from, as the server sees it (used to introduce peers for direct file transfer). */
    @Override
    public String remoteHost() {
        return socket.getInetAddress().getHostAddress();
    }

    /** The room the user is in (lower case). */
    public String room() {
        return room;
    }

    @Override
    public void setRoom(String room) {
        this.room = room;
    }

    /** Thread-safe and never blocks: the line is queued; a user who is too far behind is disconnected. */
    public void send(String line) {
        if (closing) return;
        int size = line.length() + 1;
        if (queuedChars.get() + size > MAX_QUEUED_CHARS) {
            dropSlowClient();
            return;
        }
        queuedChars.addAndGet(size);
        queue.add(line);
    }

    /**
     * For a stream of data that someone else produces (file relay): waits for room in the queue instead of
     * disconnecting at once, so a fast sender slows down to the speed of the receiver. A receiver that does not
     * move at all for a while is disconnected.
     */
    void sendWaiting(String line) {
        long deadline = System.currentTimeMillis() + RELAY_WAIT_MILLIS;
        while (!closing && queuedChars.get() > MAX_QUEUED_CHARS / 2 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        send(line);
    }

    boolean watching() {
        return watching;
    }

    /** A heartbeat with this key arrived. False when the key is wrong. */
    boolean heartbeat(String key) {
        String expected = heartbeatKey;
        if (expected == null || !java.security.MessageDigest.isEqual(
                expected.getBytes(java.nio.charset.StandardCharsets.UTF_8), key.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            return false;
        }
        lastHeartbeat = System.currentTimeMillis();
        return true;
    }

    /** True when heartbeats came before but nothing for {@code timeout} milliseconds. */
    boolean heartbeatExpired(long now, long timeout) {
        long last = lastHeartbeat;
        return last > 0 && now - last > timeout && !closing;
    }

    /** No heartbeat for too long: the connection is dead even though TCP has not noticed yet. */
    void connectionLost() {
        if (closing) return;
        NetUtil.log("No heartbeat from " + name + ", connection considered dead, disconnecting");
        drop();
    }

    private void dropSlowClient() {
        if (closing) return;
        NetUtil.log("Too slow to keep up, disconnecting " + (name != null ? name : socket.getRemoteSocketAddress()));
        drop();
    }

    private void drop() {
        if (closing) return;
        closing = true;
        queue.clear();
        // Closing a TLS socket whose send buffer is full can block (it wants to send close_notify), and this method
        // runs on the thread of whoever wrote to the slow user, so it is done on a thread of its own, as an abortive
        // close (RST). The user is taken off the list at once.
        if (name != null) server.unregister(name, this);
        Thread t = new Thread(() -> {
            try {
                socket.setSoLinger(true, 0);
            } catch (IOException ignored) {
            }
            close();
        }, "drop-slow");
        t.setDaemon(true);
        t.start();
    }

    /** Writes the queued lines to the socket (own thread). */
    private void writeLoop() {
        try {
            while (true) {
                String line = queue.take();
                if (line == CLOSE) {
                    out.flush(); // what was written last still has to leave
                    break;
                }
                out.print(line + "\n");
                queuedChars.addAndGet(-(line.length() + 1));
                if (queue.isEmpty() && (out.checkError() || flushFailed())) break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closing = true;
        close();
    }

    private boolean flushFailed() {
        out.flush();
        return out.checkError();
    }

    @Override
    public void kick(String reason) {
        send("KICKED " + reason);
        finishLater();
    }

    /** Sends what is still queued, then closes; the socket is closed anyway after a few seconds. */
    private void finishLater() {
        queue.add(CLOSE);
        Thread t = new Thread(() -> {
            try {
                writer.join(3000);
            } catch (InterruptedException ignored) {
            }
            close();
        }, "closer");
        t.setDaemon(true);
        t.start();
    }

    private void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void run() {
        String remote = String.valueOf(socket.getRemoteSocketAddress());
        NetUtil.log("Connection from " + remote);
        writer.start();
        if (socket instanceof SSLSocket tls) {
            // Do the TLS handshake here (not in accept) so a slow or non-TLS client cannot block the server.
            try {
                tls.setSoTimeout(10_000);
                tls.startHandshake();
            } catch (IOException e) {
                NetUtil.log("TLS handshake failed from " + remote + ": " + e.getMessage());
                close();
                return;
            }
        }
        try {
            // somebody who connects and never logs in may not keep a thread for ever
            socket.setSoTimeout(LOGIN_TIMEOUT_MILLIS);
            String line;
            while ((line = in.readLine()) != null) {
                if (line.length() > Protocol.MAX_LINE) line = line.substring(0, Protocol.MAX_LINE);
                if (!handle(line)) break;
            }
        } catch (java.net.SocketTimeoutException e) {
            if (name == null) send("ERR Login timeout");
        } catch (IOException e) {
            // connection dropped or closed by kick
        } finally {
            server.limits().connectionClosed(host);
            server.files().cancelAllFor(this); // by connection, so a quick re-login is never affected
            if (name != null) server.unregister(name, this);
            queue.add(CLOSE); // let the writer finish what is queued (for example BYE), but not for long
            try {
                writer.join(2000);
            } catch (InterruptedException ignored) {
            }
            close();
            NetUtil.log("Disconnected " + remote + (name != null ? " (" + name + ")" : ""));
        }
    }

    /** Returns false when the connection should be closed. */
    private boolean handle(String line) {
        line = line.strip();
        if (line.isEmpty()) return true;
        int sp = line.indexOf(' ');
        String cmd = (sp < 0 ? line : line.substring(0, sp)).toUpperCase();
        String rest = sp < 0 ? "" : line.substring(sp + 1).strip();

        if (name == null) {
            switch (cmd) {
                case "QUIT" -> {
                    send("BYE");
                    return false;
                }
                case "LOGIN", "REGISTER", "RESUME" -> {
                    return authenticate(cmd, rest);
                }
                default -> {
                    send("ERR Log in first: LOGIN <name> <password> (or REGISTER <name> <password>)");
                    return true;
                }
            }
        }

        if (!cmd.startsWith("FILE_") && !cmd.equals("QUIT") && !withinLimits(cmd)) return refused < MAX_REFUSED;

        switch (cmd) {
            case "MSG" -> {
                if (rest.isEmpty()) send("ERR Empty message");
                else server.broadcast(room, name, rest);
            }
            case "REPLY", "EDIT" -> {
                int i = rest.indexOf(' ');
                long id = i < 0 ? 0 : parseId(rest.substring(0, i));
                String text = i < 0 ? "" : rest.substring(i + 1).strip();
                if (id <= 0 || text.isEmpty()) reply("Usage: " + cmd + " <message id> <text>");
                else reply(cmd.equals("REPLY") ? server.reply(this, id, text) : server.editMessage(this, id, text));
            }
            case "DELETE" -> {
                long id = parseId(rest);
                if (id <= 0) reply("Usage: DELETE <message id>");
                else reply(server.deleteMessage(this, id));
            }
            case "PM" -> {
                int i = rest.indexOf(' ');
                String to = i < 0 ? "" : rest.substring(0, i);
                String text = i < 0 ? "" : rest.substring(i + 1).strip();
                if (i < 0) send("ERR Usage: PM <user> <text>");
                else if (text.isEmpty()) send("ERR Empty message");
                else pmResult(server.privateMessage(this, to, text), to);
            }
            case "PMREPLY" -> {
                int i = rest.indexOf(' ');
                long id = i < 0 ? 0 : parseId(rest.substring(0, i));
                String text = i < 0 ? "" : rest.substring(i + 1).strip();
                if (id <= 0 || text.isEmpty()) send("ERR Usage: PMREPLY <message id> <text>");
                else pmResult(server.direct().reply(this, id, text), null);
            }
            case "PMEDIT" -> {
                int i = rest.indexOf(' ');
                long id = i < 0 ? 0 : parseId(rest.substring(0, i));
                String text = i < 0 ? "" : rest.substring(i + 1).strip();
                if (id <= 0 || text.isEmpty()) send("ERR Usage: PMEDIT <message id> <text>");
                else reply(server.direct().change(this, id, text));
            }
            case "PMDELETE" -> {
                long id = parseId(rest);
                if (id <= 0) send("ERR Usage: PMDELETE <message id>");
                else reply(server.direct().change(this, id, null));
            }
            case "PMHIST" -> { // PMHIST <user> [beforeId]
                String[] a = rest.split("\\s+");
                if (rest.isEmpty() || a.length > 2) {
                    send("ERR Usage: PMHIST <user> [before message id]");
                } else {
                    try {
                        DirectMessages.Page page = server.direct().conversation(name, a[0], a.length > 1 ? parseId(a[1]) : 0);
                        if (page == null) {
                            send("ERR No such user: " + a[0]);
                        } else {
                            for (Database.PrivateMessage m : page.messages()) {
                                send("PMLINE " + m.id() + " " + m.time() + " " + m.from() + " " + m.to() + " " + m.replyTo()
                                        + " " + (m.edited() ? 1 : 0) + " " + m.text());
                            }
                            send("PMEND " + page.peer() + " " + (page.more() ? 1 : 0));
                        }
                    } catch (SQLException e) {
                        NetUtil.log("Database error: " + e.getMessage());
                        send("ERR Server error, try again later");
                    }
                }
            }
            case "ROOMHIST" -> { // ROOMHIST <room> [beforeId]
                String[] a = rest.split("\\s+");
                if (rest.isEmpty() || a.length > 2) {
                    send("ERR Usage: ROOMHIST <room> [before message id]");
                } else {
                    try {
                        ChatServer.RoomPage page = server.roomHistory(name, a[0], a.length > 1 ? parseId(a[1]) : 0, ChatServer.HISTORY_PAGE);
                        if (page == null) {
                            send("ERR No such room: " + a[0]);
                        } else {
                            for (ChatMessage m : page.messages()) {
                                send("RHLINE " + m.id() + " " + m.time() + " " + m.from() + " " + m.replyTo() + " " + (m.edited() ? 1 : 0) + " " + m.text());
                            }
                            send("RHEND " + page.room() + " " + (page.more() ? 1 : 0));
                        }
                    } catch (SQLException e) {
                        NetUtil.log("Database error: " + e.getMessage());
                        send("ERR Server error, try again later");
                    }
                }
            }
            case "SEARCH" -> { // SEARCH <token> <room | @user> <beforeId> <text>
                String[] a = rest.split("\\s+", 4);
                long token = a.length < 4 ? 0 : parseId(a[0]);
                if (a.length < 4 || token <= 0 || a[3].isBlank()) {
                    send("ERR Usage: SEARCH <token> <room or @user> <before id, 0 = newest> <text>");
                } else {
                    try {
                        MessageSearch.Result r = server.search(name, a[1], a[3], parseId(a[2]));
                        if (r == null) {
                            send("ERR No such room or user: " + a[1]);
                        } else {
                            for (MessageSearch.Hit h : r.hits()) {
                                send("SLINE " + token + " " + h.id() + " " + h.time() + " " + h.from() + " " + h.to() + " " + h.replyTo()
                                        + " " + (h.edited() ? 1 : 0) + " " + h.text());
                            }
                            send("SEARCHEND " + token + " " + (r.more() ? 1 : 0) + " " + r.cursor());
                        }
                    } catch (SQLException e) {
                        NetUtil.log("Database error: " + e.getMessage());
                        send("ERR Server error, try again later");
                    }
                }
            }
            case "QUOTE" -> { // QUOTE <room | @user> <id>  ->  QUOTED id time from text  |  NOQUOTE id
                String[] a = rest.split("\\s+");
                long id = a.length == 2 ? parseId(a[1]) : 0;
                if (id <= 0) {
                    send("ERR Usage: QUOTE <room or @user> <message id>");
                } else {
                    try {
                        MessageSearch.Hit h = server.quote(name, a[0], id);
                        send(h == null ? "NOQUOTE " + id : "QUOTED " + id + " " + h.time() + " " + h.from() + " " + h.text());
                    } catch (SQLException e) {
                        NetUtil.log("Database error: " + e.getMessage());
                        send("ERR Server error, try again later");
                    }
                }
            }
            case "AROUND" -> { // AROUND <token> <room | @user> <id>  ->  SLINE ... SEARCHEND token 0 0   |  NOQUOTE id
                String[] a = rest.split("\\s+");
                long token = a.length == 3 ? parseId(a[0]) : 0;
                long id = a.length == 3 ? parseId(a[2]) : 0;
                if (token <= 0 || id <= 0) {
                    send("ERR Usage: AROUND <token> <room or @user> <message id>");
                } else {
                    try {
                        List<MessageSearch.Hit> hits = server.around(name, a[1], id);
                        if (hits == null) {
                            send("NOQUOTE " + id);
                        } else {
                            for (MessageSearch.Hit h : hits) {
                                send("SLINE " + token + " " + h.id() + " " + h.time() + " " + h.from() + " " + h.to() + " " + h.replyTo()
                                        + " " + (h.edited() ? 1 : 0) + " " + h.text());
                            }
                            send("SEARCHEND " + token + " 0 0");
                        }
                    } catch (SQLException e) {
                        NetUtil.log("Database error: " + e.getMessage());
                        send("ERR Server error, try again later");
                    }
                }
            }
            case "PMREAD" -> {
                if (rest.isEmpty()) send("ERR Usage: PMREAD <user>");
                else server.direct().markRead(name, rest);
            }
            case "WHO" -> {
                if (rest.isEmpty()) {
                    send("USERS " + String.join(",", server.onlineUsers()));
                } else {
                    send("USERS " + String.join(",", server.onlineUsers(rest.toLowerCase(), name)));
                }
            }
            case "PRESENCE" -> send("PRESENCE " + server.presenceLine(name));
            case "BLOCK" -> reply(rest.isEmpty() ? "Usage: BLOCK <user>" : server.block(this, rest));
            case "UNBLOCK" -> reply(rest.isEmpty() ? "Usage: UNBLOCK <user>" : server.unblock(this, rest));
            case "BLOCKS" -> send(server.blocksLine(name));
            case "WATCH" -> { // WATCH on | off: the server pushes PRESENCE, ROOMS and ACCOUNTS when they change
                watching = !rest.equalsIgnoreCase("off");
                if (watching) server.presenceChanged();
            }
            case "ACCOUNTS" -> send("ACCOUNTS " + server.accountsLine());
            case "PRIVATE" -> reply(rest.isEmpty() ? "Usage: PRIVATE <room>" : server.createPrivateRoom(this, rest));
            case "INVITE", "REMOVE" -> {
                String[] a = rest.split("\\s+");
                if (rest.isEmpty() || a.length > 2) {
                    send("ERR Usage: " + cmd + " <user> [room]");
                } else {
                    String room = a.length > 1 ? a[1] : null;
                    reply(cmd.equals("INVITE") ? server.invite(this, a[0], room) : server.removeFromRoom(this, a[0], room));
                }
            }
            case "DELROOM" -> reply(server.deleteRoom(this, rest));
            case "LEAVEROOM" -> reply(server.leavePrivateRoom(this, rest));
            case "MEMBERS" -> {
                String[] error = {null};
                String reply = server.membersLine(this, rest, error);
                if (error[0] != null) send("ERR " + error[0]);
                else send(reply);
            }
            case "TYPING" -> {
                long now = System.currentTimeMillis();
                if (now - lastTyping >= 2000) { // at most one every 2 seconds, so it cannot be used to flood a room
                    lastTyping = now;
                    server.typing(this);
                }
            }
            case "JOIN" -> {
                if (rest.isEmpty()) {
                    send("ERR Usage: JOIN <room>");
                } else {
                    String error = server.moveToRoom(this, rest);
                    if (error != null) send("ERR " + error);
                }
            }
            case "LEAVE" -> {
                String error = server.moveToRoom(this, ChatServer.LOBBY);
                if (error != null) send("ERR You are in the " + ChatServer.LOBBY + " already");
            }
            case "ROOMS" -> send("ROOMS " + server.roomsLine(name));
            case "SENDFILE" -> server.files().offer(this, rest);
            case "FILE_ACCEPT" -> server.files().accept(this, rest);
            case "FILE_REJECT" -> server.files().reject(this, rest);
            case "FILE_VIA" -> server.files().via(this, rest);
            case "FILE_DATA" -> server.files().data(this, rest);
            case "FILE_END" -> server.files().end(this, rest);
            case "FILE_DONE" -> server.files().done(this, rest);
            case "FILE_CANCEL" -> server.files().cancelByUser(this, rest);
            case "QUIT" -> {
                endSessionToken();
                send("BYE");
                return false;
            }
            case "LOGIN", "REGISTER", "RESUME" -> send("ERR Already logged in");
            default -> send("ERR Unknown command: " + cmd);
        }
        return true;
    }

    private void endSessionToken() {
        String token = resumeToken;
        if (token == null) return;
        resumeToken = null;
        try {
            server.endSession(token);
        } catch (SQLException e) {
            NetUtil.log("Database error: " + e.getMessage());
        }
    }

    private static long parseId(String s) {
        try {
            return Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Turns the result of sending a private message into an error line where needed. */
    private void pmResult(ChatServer.PmResult result, String to) {
        switch (result) {
            case DELIVERED -> { }
            case QUEUED -> { if (to != null) send("QUEUED " + to); }
            case NO_SUCH_USER -> send("ERR No such user" + (to == null ? "" : ": " + to));
            case NO_SUCH_MESSAGE -> send("ERR No such message");
            case SELF -> send("ERR You cannot send a private message to yourself");
            case TOO_MANY_UNREAD -> send("ERR " + (to == null ? "That person" : to) + " has " + Database.MAX_UNREAD_PER_PAIR
                    + " unread messages from you already. Wait until they have read them");
            case BLOCKED -> send("ERR " + (to == null ? "That person" : to) + " is not accepting messages from you");
            case ERROR -> send("ERR Server error, try again later");
        }
    }

    private static final int MAX_REFUSED = 300;

    /** False when the user sends too much (flooding). One error line per second; somebody who keeps going is disconnected. */
    private boolean withinLimits(String cmd) {
        boolean ok = commands.tryAcquire("c") && (!WRITES.contains(cmd) || writes.tryAcquire("w"));
        if (ok) {
            refused = 0;
            return true;
        }
        long now = System.currentTimeMillis();
        if (++refused >= MAX_REFUSED) {
            NetUtil.log("Flooding from " + name + " (" + host + "), disconnected");
            send("ERR You are sending far too much. Disconnected");
            return false;
        }
        if (now - lastSlowDown >= 1000) {
            lastSlowDown = now;
            send("ERR Slow down: too many commands in a short time");
        }
        return false;
    }

    /** Sends an error line when a command failed (error is not null). */
    private void reply(String error) {
        if (error != null) send("ERR " + error);
    }

    /** Handles LOGIN and REGISTER. Returns false when the connection should be closed. */
    private boolean authenticate(String cmd, String rest) {
        int i = rest.indexOf(' ');
        if (i < 0) {
            send("ERR Usage: " + cmd + " <name> <" + (cmd.equals("RESUME") ? "token" : "password") + ">");
            return true;
        }
        String user = rest.substring(0, i);
        String password = rest.substring(i + 1);

        long blocked = server.limits().blockedSeconds(host);
        if (blocked > 0) {
            send("ERR Too many wrong passwords from your address. Try again in " + blocked + " seconds");
            return false;
        }
        if (!server.limits().attemptAllowed(host, cmd.equals("REGISTER"))) {
            send("ERR Too many sign-in attempts from your address. Wait a little and try again");
            return false;
        }

        try {
            String account;
            if (cmd.equals("REGISTER")) {
                String problem = ChatServer.registrationProblem(user, password);
                if (problem != null) {
                    send("ERR " + problem);
                    return true;
                }
                account = server.createAccount(user, password);
                if (account == null) {
                    send("ERR Name already registered");
                    return true;
                }
                NetUtil.log("New account: " + account);
            } else if (cmd.equals("RESUME")) {
                account = server.resume(user, password.strip());
                if (account == null) {
                    server.limits().recordFailure(host);
                    if (++failedLogins >= MAX_FAILED_LOGINS) {
                        send("ERR Too many failed attempts");
                        return false;
                    }
                    send("ERR Your session has expired. Please sign in again");
                    return true;
                }
                resumeToken = password.strip();
            } else {
                account = server.authenticate(user, password);
                if (account == null) {
                    server.limits().recordFailure(host);
                    if (++failedLogins >= MAX_FAILED_LOGINS) {
                        send("ERR Too many failed attempts");
                        return false;
                    }
                    send("ERR Invalid username or password");
                    return true;
                }
            }

            if (!server.register(account, this)) {
                send("ERR That account is already logged in");
                return true;
            }
            name = account;
            try {
                socket.setSoTimeout(0);
            } catch (java.net.SocketException ignored) {
            }
            send("OK " + name);
            if (resumeToken == null) resumeToken = server.issueResumeToken(account);
            send("TOKEN " + resumeToken); // the client keeps it in memory to log in again after a lost connection
            byte[] keyBytes = new byte[16];
            new java.security.SecureRandom().nextBytes(keyBytes);
            heartbeatKey = java.util.HexFormat.of().formatHex(keyBytes);
            send("HEARTBEAT " + heartbeatKey); // the client now sends UDP heartbeats with this key
            send(server.blocksLine(name));
            server.sendHistory(this, room);
            server.deliverOffline(this); // private messages that arrived while the user was away
            server.systemToRoom(room, name + " joined the chat", this);
        } catch (SQLException e) {
            NetUtil.log("Database error: " + e.getMessage());
            send("ERR Server error, try again later");
        }
        return true;
    }
}