package netchat.client;

import netchat.common.NetUtil;
import netchat.common.Protocol;
import netchat.common.TlsSupport;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One client connection to the chat server: the TLS socket, the reader thread that turns server
 * lines into {@link ChatEvents} calls, and one method for each thing a user can do.
 * The console client and the JavaFX client are both built on this class.
 */
public final class ChatConnection {

    /** Something went wrong before the connection was usable. The message can be shown to the user as it is. */
    public static final class ConnectException extends Exception {
        private static final long serialVersionUID = 1L;

        private final String hint;
        private final int exitCode;

        ConnectException(String message, String hint, int exitCode) {
            super(message);
            this.hint = hint;
            this.exitCode = exitCode;
        }

        /** A second line saying what to do about it, or null. */
        public String hint() {
            return hint;
        }

        /** 2 for a problem with the certificate file, 1 for a problem reaching the server. */
        public int exitCode() {
            return exitCode;
        }
    }

    private final SSLSocket socket;
    private final BufferedReader in;
    private final PrintWriter out;
    private final ChatEvents events;
    private final FileTransfers files;
    private final String host;
    private final int port;
    private Thread reader;
    private volatile boolean loggedIn;
    private volatile boolean closing;
    private volatile MulticastSocket multicast;

    private ChatConnection(SSLSocket socket, String host, int port, ChatEvents events) throws IOException {
        this.socket = socket;
        this.host = host;
        this.port = port;
        this.events = events;
        this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        this.out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        this.files = new FileTransfers(out, events);
    }

    // ---- setting up ------------------------------------------------------

    /** Loads the server certificate. Done first, so a missing file is reported before asking for a password. */
    public static SSLSocketFactory loadCertificate(Path certFile) throws ConnectException {
        try {
            return TlsSupport.clientSocketFactory(certFile);
        } catch (NoSuchFileException e) {
            throw new ConnectException("Certificate file not found: " + certFile.toAbsolutePath(),
                    "Copy " + TlsSupport.CERT_FILE + " from the server, or pass its location with --cert <file>", 2);
        } catch (GeneralSecurityException | IOException e) {
            throw new ConnectException(certFile + " is not a valid certificate: " + e.getMessage(), null, 2);
        }
    }

    /** Opens the TLS connection and checks the server's certificate. Nothing is sent yet. */
    public static ChatConnection connect(SSLSocketFactory tlsFactory, String host, int port, Path certFile,
                                         ChatEvents events) throws ConnectException {
        try {
            SSLSocket socket = (SSLSocket) tlsFactory.createSocket(host, port);
            try {
                socket.setEnabledProtocols(TlsSupport.PROTOCOLS);
                socket.startHandshake(); // fail now, with a clear message, instead of at the first read
                return new ChatConnection(socket, host, port, events);
            } catch (IOException e) {
                socket.close();
                throw e;
            }
        } catch (SSLException e) {
            throw new ConnectException("Secure connection failed: " + e.getMessage(),
                    "The server's certificate does not match " + certFile
                            + ", or the server is not using TLS. Copy the current " + TlsSupport.CERT_FILE + " from the server.", 1);
        } catch (IOException e) {
            throw new ConnectException("Cannot connect to " + host + ":" + port + " (" + e.getMessage() + ")", null, 1);
        }
    }

    /** UDP broadcast (plus loopback, for same-machine testing). Returns {host, tcpPort} or null. */
    public static String[] discover() {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(2000);
            byte[] req = Protocol.DISCOVER_REQUEST.getBytes(StandardCharsets.UTF_8);
            for (String target : new String[]{"255.255.255.255", "127.0.0.1"}) {
                try {
                    socket.send(new DatagramPacket(req, req.length, InetAddress.getByName(target), Protocol.DISCOVERY_PORT));
                } catch (IOException ignored) {
                    // e.g. no broadcast route; the other target may still work
                }
            }
            byte[] buf = new byte[256];
            DatagramPacket reply = new DatagramPacket(buf, buf.length);
            socket.receive(reply);
            String[] parts = new String(reply.getData(), 0, reply.getLength(), StandardCharsets.UTF_8).strip().split(" ");
            if (parts.length >= 2 && parts[0].equals(Protocol.DISCOVER_REPLY)) {
                return new String[]{reply.getAddress().getHostAddress(), parts[1]};
            }
        } catch (IOException e) {
            // timeout or network error
        }
        return null;
    }

    /** Starts the threads that listen to the server and to multicast announcements. */
    public void start() {
        startMulticastListener();
        reader = new Thread(this::readFromServer, "server-reader");
        reader.setDaemon(true);
        reader.start();
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    /** "TLSv1.3" or similar. */
    public String protocol() {
        return socket.getSession().getProtocol();
    }

    // ---- what the user can do --------------------------------------------

    public void login(String name, String password, boolean register) {
        send((register ? "REGISTER " : "LOGIN ") + name + " " + password);
    }

    public void sendPublic(String text) {
        send("MSG " + text);
    }

    public void sendPrivate(String user, String text) {
        send("PM " + user + " " + text);
    }

    /** Asks for the list of online users (of one room, or of all rooms when {@code room} is null). Answer: users(). */
    public void who(String room) {
        send(room == null ? "WHO" : "WHO " + room);
    }

    /** Asks who is online, with rooms and kinds. Answer: presence(). */
    public void presence() {
        send("PRESENCE");
    }

    /** Tells the room that you are typing (send at most every few seconds while the user types). */
    public void typing() {
        send("TYPING");
    }

    /** Chooses the folder for received files (null = the "downloads" folder next to the program). */
    public void setDownloadFolder(java.nio.file.Path folder) {
        files.setDownloadDir(folder);
    }

    /** Asks for the accounts that are offline, with their last seen time. Answer: accounts(). */
    public void accounts() {
        send("ACCOUNTS");
    }

    /** Creates a private room (invite-only) and moves you into it. */
    public void createPrivateRoom(String room) {
        send("PRIVATE " + room);
    }

    /** Owner only: adds a person (online or offline) to a private room; room null = the room you are in. */
    public void invite(String user, String room) {
        send("INVITE " + user + (room == null ? "" : " " + room));
    }

    /** Owner only: removes a member from a private room; room null = the room you are in. */
    public void removeMember(String user, String room) {
        send("REMOVE " + user + (room == null ? "" : " " + room));
    }

    /** Owner only: deletes a room (public or private) with its messages (room null = the room you are in). */
    public void deleteRoom(String room) {
        send(room == null ? "DELROOM" : "DELROOM " + room);
    }

    /** Leaves a private room for good (room null = the room you are in). */
    public void leaveRoom(String room) {
        send(room == null ? "LEAVEROOM" : "LEAVEROOM " + room);
    }

    /** Asks for the members of a room (null = the room you are in). Answer: members(). */
    public void members(String room) {
        send(room == null ? "MEMBERS" : "MEMBERS " + room);
    }

    /** Asks for the list of rooms. Answer: rooms(). */
    public void rooms() {
        send("ROOMS");
    }

    public void join(String room) {
        send("JOIN " + room);
    }

    public void leave() {
        send("LEAVE");
    }

    public void sendFile(String user, Path file) {
        files.startSend(user, file.toString());
    }

    public void acceptFile(long id, boolean throughServer) {
        files.accept(id + (throughServer ? " relay" : ""));
    }

    public void rejectFile(long id) {
        files.reject(String.valueOf(id));
    }

    /** Cancels a transfer or withdraws an offer. */
    public void cancelTransfer(long id) {
        files.cancel(String.valueOf(id));
    }

    /** Sends QUIT and waits a moment for the server's goodbye. */
    public void quit() {
        send("QUIT");
        try {
            if (reader != null) reader.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Closes the connection. */
    public void close() {
        closing = true;
        MulticastSocket m = multicast;
        if (m != null) m.close(); // wakes up the announcement listener
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    // ---- lines in and out ------------------------------------------------

    FileTransfers files() {
        return files;
    }

    /** Sends one line. */
    public void send(String line) {
        send(out, line);
    }

    /** Several threads write to the server (typing, file sending), so lines are written one at a time. */
    static void send(PrintWriter out, String line) {
        synchronized (out) {
            out.print(line + "\n");
            out.flush();
        }
    }

    private void readFromServer() {
        try {
            String line;
            while ((line = in.readLine()) != null) {
                String[] p = split2(line);
                switch (p[0]) {
                    case "OK" -> {
                        loggedIn = true;
                        events.loggedIn(p[1]);
                    }
                    case "ERR" -> {
                        if (loggedIn) {
                            events.error(p[1]);
                        } else {
                            events.loginFailed(p[1]);
                        }
                    }
                    case "MSG" -> {
                        String[] m = split2(p[1]);
                        events.message(m[0], m[1]);
                    }
                    case "HIST" -> {
                        String[] m = split2(p[1]);
                        events.history(m[0], m[1]);
                    }
                    case "PM" -> {
                        String[] m = split2(p[1]);
                        events.privateMessage(m[0], m[1], 0);
                    }
                    case "OFFLINE" -> { // from, time in milliseconds, text
                        String[] m = split2(p[1]);
                        String[] t = split2(m[1]);
                        events.privateMessage(m[0], t[1], parseLong(t[0]));
                    }
                    case "QUEUED" -> events.queued(p[1]);
                    case "ROOM" -> events.room(p[1]);
                    case "TYPING" -> events.typing(p[1]);
                    case "PRESENCE" -> events.presence(parsePresence(p[1]));
                    case "ROOMS" -> {
                        List<ChatEvents.RoomInfo> list = parseRoomList(p[1]);
                        Map<String, Integer> counts = new LinkedHashMap<>();
                        for (ChatEvents.RoomInfo r : list) counts.put(r.name(), r.users());
                        events.rooms(counts);
                        events.roomList(list);
                    }
                    case "ACCOUNTS" -> events.accounts(parseAccounts(p[1]));
                    case "ACTIVITY" -> {
                        String[] a = p[1].split(" ");
                        events.activity(a[0], a.length > 1 && a[1].equals("m"));
                    }
                    case "MEMBERS" -> {
                        String[] m = p[1].split(" ", 3);
                        events.members(m[0], m.length > 1 ? m[1] : "-",
                                m.length > 2 && !m[2].isBlank() ? Arrays.asList(m[2].strip().split(",")) : List.of());
                    }
                    case "SYS" -> events.system(p[1]);
                    case "USERS" -> events.users(p[1].isEmpty() ? List.of() : Arrays.asList(p[1].split(",")));
                    case "KICKED" -> events.kicked(p[1]);
                    case "BYE" -> {
                        events.bye();
                        return;
                    }
                    default -> {
                        if (!files.onServerLine(p[0], p[1])) events.other(line);
                    }
                }
            }
            if (!closing) events.closed();
        } catch (IOException e) {
            if (!closing) events.closed();
        }
    }

    private static List<ChatEvents.RoomInfo> parseRoomList(String text) {
        List<ChatEvents.RoomInfo> rooms = new java.util.ArrayList<>();
        for (String item : text.split(",")) {
            String[] f = item.split(":");
            if (f.length < 2) continue;
            try {
                String flags = f.length > 2 ? f[2] : "";
                rooms.add(new ChatEvents.RoomInfo(f[0], Integer.parseInt(f[1]), flags.contains("p"), flags.contains("o")));
            } catch (NumberFormatException ignored) {
                // skip a damaged item
            }
        }
        return rooms;
    }

    private static List<ChatEvents.Account> parseAccounts(String text) {
        List<ChatEvents.Account> list = new java.util.ArrayList<>();
        for (String item : text.split(",")) {
            String[] f = item.split(":");
            if (f.length == 2) list.add(new ChatEvents.Account(f[0], parseLong(f[1])));
        }
        return list;
    }

    private static List<ChatEvents.Presence> parsePresence(String text) {
        List<ChatEvents.Presence> people = new java.util.ArrayList<>();
        for (String item : text.split(",")) {
            String[] f = item.split(":");
            if (f.length == 3) people.add(new ChatEvents.Presence(f[0], f[1], f[2].equals("b")));
        }
        return people;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String[] split2(String s) {
        int i = s.indexOf(' ');
        return i < 0 ? new String[]{s, ""} : new String[]{s.substring(0, i), s.substring(i + 1)};
    }

    /** Receives server announcements sent to the multicast group. */
    private void startMulticastListener() {
        Thread t = new Thread(() -> {
            try (MulticastSocket socket = new MulticastSocket(null)) {
                multicast = socket;
                socket.setReuseAddress(true); // several clients may run on one machine
                socket.bind(new InetSocketAddress(Protocol.MCAST_PORT));
                socket.joinGroup(new InetSocketAddress(InetAddress.getByName(Protocol.MCAST_GROUP), Protocol.MCAST_PORT),
                        NetUtil.multicastInterface());
                byte[] buf = new byte[1024];
                while (!closing) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    socket.receive(p);
                    events.announcement(new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                if (!closing) events.notice("* Multicast announcements unavailable: " + e.getMessage());
            }
        }, "multicast-listener");
        t.setDaemon(true);
        t.start();
    }
}