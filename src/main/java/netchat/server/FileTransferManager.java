package netchat.server;

import netchat.common.FileNames;
import netchat.common.NetUtil;
import netchat.common.Protocol;

import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Relays files between two online users over their existing (TLS) chat connections.
 * The server never stores a file: it only checks the rules and forwards each chunk.
 *
 * Life of a transfer (every message is one text line):
 * <pre>
 *   sender    SENDFILE tag user size name   server -> sender    FILE_PENDING tag id user
 *                                           server -> recipient FILE_OFFER id sender size name
 *   recipient FILE_ACCEPT id                server -> sender    FILE_GO id        (or FILE_REJECT: FILE_DENIED id user)
 *   sender    FILE_DATA id base64  (many)   server -> recipient FILE_DATA id base64
 *   sender    FILE_END id sha256            server -> recipient FILE_END id sha256
 *   recipient FILE_DONE id OK|FAILED        server -> sender    FILE_RESULT id user OK|FAILED
 *   anyone    FILE_CANCEL id                server -> the other FILE_CANCELLED id reason
 * </pre>
 * Only the two users in a transfer can act on it. A disconnect, an unanswered offer
 * or a stalled transfer cancels it.
 *
 * Direct mode (peer to peer): when the recipient accepts with {@code FILE_ACCEPT id port key}, it is
 * listening on that port and has made up a random key for this transfer. The server does not
 * start the relay: it introduces the two users and the sender connects to the recipient itself.
 * <pre>
 *   recipient FILE_ACCEPT id port key       server -> sender    FILE_DIRECT id host port key
 *   sender    FILE_VIA id direct|relay      (after trying to connect: "direct" = the file now goes
 *                                            straight to the recipient, "relay" = connection failed,
 *                                            use FILE_DATA through the server as before)
 *   recipient FILE_DONE id OK|FAILED        server -> sender    FILE_RESULT id user OK|FAILED
 * </pre>
 * The host is the address the server sees for the recipient's chat connection, never something the
 * recipient can choose, so a user cannot make the sender connect to a third computer. In direct mode
 * the file bytes never pass through the server.
 */
final class FileTransferManager {
    private enum State { OFFERED, ACTIVE, ENDED }

    private static final long OFFER_TIMEOUT_MS = 60_000;
    private static final long IDLE_TIMEOUT_MS = 60_000;
    private static final long DIRECT_TIMEOUT_MS = 5 * 60_000; // the server sees no data in direct mode, so it waits longer
    private static final int MAX_TRANSFERS_PER_SENDER = 2;
    private static final int MAX_OFFERS_PER_RECIPIENT = 5;
    private static final Pattern TAG = Pattern.compile("[A-Za-z0-9]{1,8}");
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Pattern KEY_HEX = Pattern.compile("[0-9a-f]{64}");

    private static final class Transfer {
        final long id;
        final ClientHandler sender;
        final ClientHandler recipient;
        final String filename;
        final long size;
        final long createdAt = System.currentTimeMillis();
        volatile State state = State.OFFERED;
        volatile long lastActivity = createdAt;
        long received; // only touched by the sender's own thread
        volatile boolean directOffered; // the recipient accepted with a port and a key
        volatile boolean direct;        // the sender confirmed that the file goes straight to the recipient

        Transfer(long id, ClientHandler sender, ClientHandler recipient, String filename, long size) {
            this.id = id;
            this.sender = sender;
            this.recipient = recipient;
            this.filename = filename;
            this.size = size;
        }
    }

    private final ChatServer server;
    private final ConcurrentHashMap<Long, Transfer> transfers = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong(1);
    private final AtomicLong completed = new AtomicLong();

    FileTransferManager(ChatServer server) {
        this.server = server;
        ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "file-cleanup");
            t.setDaemon(true);
            return t;
        });
        cleaner.scheduleWithFixedDelay(this::expireStale, 5, 5, TimeUnit.SECONDS);
    }

    long completedCount() {
        return completed.get();
    }

    // ---- messages from clients ------------------------------------------

    /** SENDFILE tag user size filename */
    void offer(ClientHandler sender, String args) {
        String[] p = args.split(" ", 4);
        if (p.length < 4 || !TAG.matcher(p[0]).matches()) {
            sender.send("ERR Usage: SENDFILE <tag> <user> <size> <filename>");
            return;
        }
        String tag = p[0];
        ChatUser found = server.find(p[1]);
        boolean programUser = found != null && !(found instanceof ClientHandler);
        ClientHandler recipient = found instanceof ClientHandler h ? h : null;
        long size;
        try {
            size = Long.parseLong(p[2]);
        } catch (NumberFormatException e) {
            size = -1;
        }
        String filename = FileNames.sanitize(p[3]);

        String problem = null;
        if (programUser) problem = p[1] + " is a program using the REST API and cannot receive files";
        else if (recipient == null) problem = "No such user: " + p[1];
        else if (recipient == sender) problem = "You cannot send a file to yourself";
        else if (server.isBlocked(recipient.name(), sender.name())) problem = p[1] + " is not accepting files from you";
        else if (size < 1 || size > Protocol.MAX_FILE_SIZE)
            problem = "File size must be between 1 byte and " + (Protocol.MAX_FILE_SIZE / (1024 * 1024)) + " MB";
        else if (filename == null) problem = "Invalid file name";
        else if (count(t -> t.sender == sender) >= MAX_TRANSFERS_PER_SENDER)
            problem = "Too many transfers in progress, wait for one to finish";
        else if (count(t -> t.recipient == recipient && t.state == State.OFFERED) >= MAX_OFFERS_PER_RECIPIENT)
            problem = p[1] + " has too many pending offers";
        if (problem != null) {
            sender.send("FILE_ERR " + tag + " " + problem);
            return;
        }

        Transfer t = new Transfer(nextId.getAndIncrement(), sender, recipient, filename, size);
        transfers.put(t.id, t);
        NetUtil.log("File offer #" + t.id + ": " + sender.name() + " -> " + recipient.name() + " " + filename + " (" + size + " bytes)");
        sender.send("FILE_PENDING " + tag + " " + t.id + " " + recipient.name());
        recipient.send("FILE_OFFER " + t.id + " " + sender.name() + " " + size + " " + filename);
    }

    /** FILE_ACCEPT id [port key] */
    void accept(ClientHandler who, String args) {
        String[] p = args.split(" ");
        Transfer t = transfers.get(parseId(p[0]));
        if (t == null || t.recipient != who) {
            who.send("ERR No such file offer");
            return;
        }
        String directInfo = null;
        if (p.length == 3) {
            int port = parsePort(p[1]);
            if (port < 0 || !KEY_HEX.matcher(p[2]).matches()) {
                who.send("ERR Usage: FILE_ACCEPT <id> [<port> <64 hex digits key>]");
                return;
            }
            directInfo = who.remoteHost() + " " + port + " " + p[2];
        } else if (p.length != 1) {
            who.send("ERR Usage: FILE_ACCEPT <id> [<port> <key>]");
            return;
        }
        synchronized (t) {
            if (t.state != State.OFFERED) {
                who.send("ERR That offer was already answered");
                return;
            }
            t.state = State.ACTIVE;
            t.directOffered = directInfo != null;
            t.lastActivity = System.currentTimeMillis();
        }
        if (directInfo != null) {
            NetUtil.log("File offer #" + t.id + " accepted with a direct connection offer");
            t.sender.send("FILE_DIRECT " + t.id + " " + directInfo);
        } else {
            t.sender.send("FILE_GO " + t.id);
        }
    }

    /** FILE_VIA id direct|relay: the sender says how it will deliver the file. */
    void via(ClientHandler who, String args) {
        String[] p = args.split(" ");
        Transfer t = p.length == 2 ? transfers.get(parseId(p[0])) : null;
        boolean wantsDirect = p.length == 2 && p[1].equals("direct");
        if (t == null || t.sender != who || t.state != State.ACTIVE || !t.directOffered || t.direct
                || !(wantsDirect || p[1].equals("relay"))) {
            who.send("ERR No such transfer");
            return;
        }
        t.direct = wantsDirect;
        t.lastActivity = System.currentTimeMillis();
        NetUtil.log("File transfer #" + t.id + ": " + (wantsDirect
                ? "sent directly, the server does not carry the data"
                : "direct connection failed, using the server as relay"));
    }

    /** FILE_REJECT id */
    void reject(ClientHandler who, String args) {
        Transfer t = transfers.get(parseId(args));
        if (t == null || t.recipient != who) {
            who.send("ERR No such file offer");
            return;
        }
        synchronized (t) {
            if (t.state != State.OFFERED) {
                who.send("ERR That offer was already answered");
                return;
            }
        }
        if (transfers.remove(t.id, t)) {
            NetUtil.log("File offer #" + t.id + " declined by " + who.name());
            t.sender.send("FILE_DENIED " + t.id + " " + who.name());
        }
    }

    /** FILE_DATA id base64. Data that arrives after a cancel is dropped without an answer. */
    void data(ClientHandler who, String args) {
        int sp = args.indexOf(' ');
        if (sp < 0) return;
        Transfer t = transfers.get(parseId(args.substring(0, sp)));
        if (t == null || t.sender != who || t.state != State.ACTIVE || t.direct) return;

        String base64 = args.substring(sp + 1);
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            cancel(t, "corrupt data", null);
            return;
        }
        t.received += bytes.length;
        if (t.received > t.size) {
            cancel(t, "more data than announced", null);
            return;
        }
        t.lastActivity = System.currentTimeMillis();
        t.recipient.sendWaiting("FILE_DATA " + t.id + " " + base64);
    }

    /** FILE_END id sha256 */
    void end(ClientHandler who, String args) {
        String[] p = args.split(" ");
        if (p.length != 2) {
            who.send("ERR Usage: FILE_END <id> <sha256>");
            return;
        }
        Transfer t = transfers.get(parseId(p[0]));
        if (t == null || t.sender != who || t.state != State.ACTIVE || t.direct) {
            who.send("ERR No such active transfer");
            return;
        }
        if (t.received != t.size) {
            cancel(t, "incomplete: received " + t.received + " of " + t.size + " bytes", null);
            return;
        }
        if (!SHA256_HEX.matcher(p[1]).matches()) {
            cancel(t, "invalid checksum", null);
            return;
        }
        t.state = State.ENDED;
        t.lastActivity = System.currentTimeMillis();
        t.recipient.send("FILE_END " + t.id + " " + p[1]);
    }

    /** FILE_DONE id OK|FAILED, sent by the recipient after checking the checksum. */
    void done(ClientHandler who, String args) {
        String[] p = args.split(" ");
        if (p.length != 2 || !(p[1].equals("OK") || p[1].equals("FAILED"))) {
            who.send("ERR Usage: FILE_DONE <id> OK|FAILED");
            return;
        }
        Transfer t = transfers.get(parseId(p[0]));
        // Relay: the sender ended the stream. Direct: the data never reached us, so the recipient alone says when it is over.
        // (directOffered, not direct: the recipient may finish before the server has read the sender's FILE_VIA.)
        if (t == null || t.recipient != who || !(t.state == State.ENDED || (t.directOffered && t.state == State.ACTIVE))) {
            who.send("ERR No such transfer");
            return;
        }
        if (!transfers.remove(t.id, t)) return;
        if (p[1].equals("OK")) completed.incrementAndGet();
        NetUtil.log("File transfer #" + t.id + " finished: " + t.sender.name() + " -> " + who.name() + " " + t.filename + " (" + p[1] + (t.direct ? ", direct" : ", relay") + ")");
        t.sender.send("FILE_RESULT " + t.id + " " + who.name() + " " + p[1]);
    }

    /** FILE_CANCEL id, from either user. */
    void cancelByUser(ClientHandler who, String args) {
        Transfer t = transfers.get(parseId(args));
        if (t == null || (t.sender != who && t.recipient != who)) {
            who.send("ERR No such transfer");
            return;
        }
        cancel(t, "cancelled by " + who.name(), who);
    }

    // ---- housekeeping ----------------------------------------------------

    /** Called when a connection ends: cancels every transfer that user took part in. */
    void cancelAllFor(ClientHandler handler) {
        for (Transfer t : transfers.values()) {
            if (t.sender == handler || t.recipient == handler) {
                cancel(t, handler.name() + " disconnected", handler);
            }
        }
    }

    private void expireStale() {
        try {
            long now = System.currentTimeMillis();
            for (Transfer t : transfers.values()) {
                if (t.state == State.OFFERED) {
                    if (now - t.createdAt > OFFER_TIMEOUT_MS) cancel(t, "offer expired, no answer within 60 seconds", null);
                } else if (now - t.lastActivity > (t.direct ? DIRECT_TIMEOUT_MS : IDLE_TIMEOUT_MS)) {
                    cancel(t, "timed out, no activity for " + (t.direct ? "5 minutes" : "60 seconds"), null);
                }
            }
        } catch (RuntimeException e) {
            NetUtil.log("File cleanup error: " + e); // never let an error stop the cleaner
        }
    }

    /** Removes the transfer and tells everyone involved except the one who started the cancel. */
    private void cancel(Transfer t, String reason, ClientHandler initiator) {
        if (!transfers.remove(t.id, t)) return; // someone else already ended it
        NetUtil.log("File transfer #" + t.id + " cancelled: " + reason);
        String message = "FILE_CANCELLED " + t.id + " " + reason;
        if (t.sender != initiator) t.sender.send(message);
        if (t.recipient != initiator) t.recipient.send(message);
    }

    private long count(Predicate<Transfer> test) {
        return transfers.values().stream().filter(test).count();
    }

    private static int parsePort(String s) {
        try {
            int port = Integer.parseInt(s);
            return port >= 1024 && port <= 65535 ? port : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long parseId(String s) {
        try {
            return Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}