package netchat.client;

import netchat.common.FileNames;
import netchat.common.Protocol;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Client side of file transfer (the server side is FileTransferManager).
 *
 * Sending:   /send <user> <file>   then the other user accepts, and the file is sent.
 * Receiving: /accept <id> or /reject <id>. Accepted files are saved in the "downloads" folder
 *            after the SHA-256 checksum has been verified.
 * Either side can stop with /cancel <id>.
 *
 * Two ways to move the bytes:
 *  - Direct (the default): the recipient listens on a free port and makes up a random key; the
 *    server only passes the port and the key to the sender, who connects straight to the recipient.
 *    The stream is encrypted and authenticated (see {@link DirectChannel}). The server never sees the file.
 *  - Relay: if the direct connection cannot be made (firewall, NAT), or the recipient types
 *    "/accept <id> relay", the file goes through the server as Base64 lines, as before.
 */
final class FileTransfers {
    private static final Path DEFAULT_DOWNLOAD_DIR = Path.of("downloads");
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int DIRECT_WAIT_MS = 30_000;   // how long a recipient waits for the sender to connect
    private static final int FIRST_FRAME_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    private record Pending(Path path, String to, long size, String name) {}

    private record Offer(long id, String from, long size, String name) {}

    private static final class Upload {
        final long id;
        final Path path;
        final String to;
        final long size;
        final String name;
        volatile boolean cancelled;
        volatile String how = "through the server";
        long startedAt;

        Upload(long id, Pending p) {
            this.id = id;
            this.path = p.path();
            this.to = p.to();
            this.size = p.size();
            this.name = p.name();
        }
    }

    private static final class Download {
        final Offer offer;
        final Path target;
        final Path part;
        final OutputStream out;
        final MessageDigest digest;
        long received;
        volatile boolean closed;      // cancelled or finished: stop writing
        volatile ServerSocket listener; // waiting for the sender to connect directly, or null
        String mode;                  // null until data arrives, then "direct" or "relay" (guarded by this)

        Download(Offer offer, Path target, Path part, OutputStream out, MessageDigest digest) {
            this.offer = offer;
            this.target = target;
            this.part = part;
            this.out = out;
            this.digest = digest;
        }
    }

    private final PrintWriter out;
    private final ChatEvents events;
    private final Map<Long, Long> lastProgress = new ConcurrentHashMap<>();
    private final AtomicInteger nextTag = new AtomicInteger(1);
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();   // sent to the server, no id yet
    private final Map<Long, Upload> uploads = new ConcurrentHashMap<>();
    private final Map<Long, Offer> offers = new ConcurrentHashMap<>();        // received, not answered yet
    private final Map<Long, Download> downloads = new ConcurrentHashMap<>();

    private volatile Path downloadDir = DEFAULT_DOWNLOAD_DIR;

    /** Where accepted files are saved (null = the "downloads" folder next to the program). Applies to the next download. */
    void setDownloadDir(Path dir) {
        downloadDir = dir == null ? DEFAULT_DOWNLOAD_DIR : dir;
    }

    FileTransfers(PrintWriter out, ChatEvents events) {
        this.out = out;
        this.events = events;
        // Quitting (or Ctrl+C) in the middle of a download must not leave a half-written file behind.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> downloads.values().forEach(this::discard), "file-cleanup"));
    }

    // ---- events for a user interface ---------------------------------------

    /** Reports progress, at most about ten times a second per transfer. */
    private void progress(long id, boolean sending, String peer, String name, long done, long total) {
        long now = System.nanoTime();
        Long last = lastProgress.get(id);
        if (done > 0 && done < total && last != null && now - last < 80_000_000L) return;
        lastProgress.put(id, now);
        events.fileProgress(id, sending, peer, name, done, total);
    }

    private void ended(long id) {
        lastProgress.remove(id);
        events.transferEnded(id);
    }

    // ---- commands typed by the user --------------------------------------

    void startSend(String args) {
        int sp = args.indexOf(' ');
        if (sp < 0) {
            events.notice("! Usage: /send <user> <file>");
            return;
        }
        startSend(args.substring(0, sp), args.substring(sp + 1).strip());
    }

    /** Offers a file to a user. {@code rawPath} may be wrapped in quotes ("Copy as path" in Windows adds them). */
    void startSend(String to, String rawPath) {
        if (rawPath.length() >= 2 && rawPath.startsWith("\"") && rawPath.endsWith("\"")) {
            rawPath = rawPath.substring(1, rawPath.length() - 1); // "Copy as path" in Windows adds quotes
        }
        Path path;
        try {
            path = Path.of(rawPath);
        } catch (InvalidPathException e) {
            events.notice("! Invalid file path");
            return;
        }
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            events.notice("! Cannot read file: " + path);
            return;
        }
        long size;
        try {
            size = Files.size(path);
        } catch (IOException e) {
            events.notice("! Cannot read file: " + e.getMessage());
            return;
        }
        if (size == 0) {
            events.notice("! The file is empty");
            return;
        }
        if (size > Protocol.MAX_FILE_SIZE) {
            events.notice("! File too large (" + size + " bytes). The limit is "
                    + Protocol.MAX_FILE_SIZE + " bytes (" + human(Protocol.MAX_FILE_SIZE) + ")");
            return;
        }
        Path fileName = path.getFileName();
        String name = fileName == null ? null : FileNames.sanitize(fileName.toString());
        if (name == null) {
            events.notice("! Cannot send a file with that name");
            return;
        }
        String tag = String.valueOf(nextTag.getAndIncrement());
        pending.put(tag, new Pending(path, to, size, name));
        ChatConnection.send(out, "SENDFILE " + tag + " " + to + " " + size + " " + name);
    }

    void accept(String arg) {
        String[] p = arg.strip().split("\\s+");
        boolean relayOnly = p.length == 2 && p[1].equalsIgnoreCase("relay");
        if (p.length > 2 || (p.length == 2 && !relayOnly)) {
            events.notice("! Usage: /accept <id> [relay]");
            return;
        }
        long id = parseId(p[0]);
        Offer offer = offers.remove(id);
        if (offer == null) {
            events.notice("! No pending offer #" + p[0]);
            return;
        }
        try {
            Files.createDirectories(downloadDir);
            Download d = openDownload(offer);
            downloads.put(id, d);
            String message = "FILE_ACCEPT " + id;
            if (!relayOnly) message += listenForSender(d);
            ChatConnection.send(out, message);
            events.notice("* Receiving \"" + offer.name() + "\" from " + offer.from() + "...");
            progress(id, false, offer.from(), offer.name(), 0, offer.size());
        } catch (IOException | NoSuchAlgorithmException e) {
            events.notice("! Cannot save the file: " + e.getMessage());
            ChatConnection.send(out, "FILE_REJECT " + id);
        }
    }

    void reject(String arg) {
        long id = parseId(arg);
        if (offers.remove(id) == null) {
            events.notice("! No pending offer #" + arg);
            return;
        }
        ChatConnection.send(out, "FILE_REJECT " + id);
        events.notice("* Declined offer #" + id);
        ended(id);
    }

    void cancel(String arg) {
        long id = parseId(arg);
        boolean known = false;
        Upload u = uploads.remove(id);
        if (u != null) {
            u.cancelled = true;
            known = true;
        }
        Download d = downloads.remove(id);
        if (d != null) {
            discard(d);
            known = true;
        }
        if (offers.remove(id) != null) known = true;
        if (!known) {
            events.notice("! No transfer #" + arg);
            return;
        }
        ChatConnection.send(out, "FILE_CANCEL " + id);
        events.notice("* Cancelled transfer #" + id);
        ended(id);
    }

    // ---- lines from the server -------------------------------------------

    /** Handles the file-transfer messages. Returns false if the line is not one of them. */
    boolean onServerLine(String cmd, String rest) {
        try {
            switch (cmd) {
                case "FILE_PENDING" -> onPending(rest);
                case "FILE_ERR" -> {
                    String[] p = rest.split(" ", 2);
                    pending.remove(p[0]);
                    events.notice("! Could not send file: " + (p.length > 1 ? p[1] : "refused"));
                }
                case "FILE_GO" -> onGo(rest);
                case "FILE_DIRECT" -> onDirect(rest);
                case "FILE_DENIED" -> {
                    String[] p = rest.split(" ", 2);
                    Upload u = uploads.remove(parseId(p[0]));
                    events.notice("* " + (p.length > 1 ? p[1] : "The recipient") + " declined"
                            + (u != null ? " \"" + u.name + "\"" : " your file"));
                    ended(parseId(p[0]));
                }
                case "FILE_OFFER" -> onOffer(rest);
                case "FILE_DATA" -> onData(rest);
                case "FILE_END" -> onEnd(rest);
                case "FILE_RESULT" -> onResult(rest);
                case "FILE_CANCELLED" -> onCancelled(rest);
                default -> {
                    return false;
                }
            }
        } catch (RuntimeException e) {
            events.notice("! Malformed file-transfer message from the server: " + cmd);
        }
        return true;
    }

    private void onPending(String rest) {
        String[] p = rest.split(" ", 3); // tag id user
        Pending pd = pending.remove(p[0]);
        if (pd == null) return;
        long id = Long.parseLong(p[1]);
        uploads.put(id, new Upload(id, pd));
        events.notice("* Offered \"" + pd.name() + "\" (" + human(pd.size()) + ") to " + pd.to()
                + " as #" + id + ". Waiting for them to accept (/cancel " + id + " to withdraw).");
        events.outgoingOffer(id, pd.to(), pd.name(), pd.size());
    }

    private void onGo(String rest) {
        Upload u = uploads.get(parseId(rest));
        if (u == null) return; // cancelled in the meantime
        u.startedAt = System.nanoTime();
        events.notice("* " + u.to + " accepted \"" + u.name + "\", sending through the server...");
        progress(u.id, true, u.to, u.name, 0, u.size);
        Thread t = new Thread(() -> stream(u), "file-sender-" + u.id);
        t.setDaemon(true);
        t.start();
    }

    private void onOffer(String rest) {
        String[] p = rest.split(" ", 4); // id from size name
        long id = Long.parseLong(p[0]);
        long size = Long.parseLong(p[2]);
        String name = FileNames.sanitize(p[3]);
        if (name == null || size < 1 || size > Protocol.MAX_FILE_SIZE) {
            ChatConnection.send(out, "FILE_REJECT " + id); // never trust the server blindly
            return;
        }
        offers.put(id, new Offer(id, p[1], size, name));
        events.notice("* " + p[1] + " wants to send you \"" + name + "\" (" + human(size) + "). "
                + "Type /accept " + id + " or /reject " + id);
        events.fileOffer(id, p[1], name, size);
    }

    private void onData(String rest) {
        int sp = rest.indexOf(' ');
        Download d = downloads.get(parseId(rest.substring(0, sp)));
        if (d == null) return; // cancelled in the meantime
        synchronized (d) {
            if ("direct".equals(d.mode)) return; // the file is arriving on the direct connection, ignore the relay
            d.mode = "relay";
        }
        closeQuietly(d.listener); // the sender chose the relay, nobody needs to connect any more
        byte[] bytes = Base64.getDecoder().decode(rest.substring(sp + 1));
        d.received += bytes.length;
        if (d.received > d.offer.size()) {
            abort(d, "more data arrived than announced");
            return;
        }
        try {
            d.out.write(bytes);
        } catch (IOException e) {
            abort(d, "cannot write the file: " + e.getMessage());
            return;
        }
        d.digest.update(bytes);
        progress(d.offer.id(), false, d.offer.from(), d.offer.name(), d.received, d.offer.size());
    }

    private void onEnd(String rest) {
        String[] p = rest.split(" ", 2); // id sha256
        Download d = downloads.get(parseId(p[0]));
        if (d == null) return;
        synchronized (d) {
            if ("direct".equals(d.mode)) return; // not meant for a direct download
        }
        finish(d, p.length > 1 ? p[1].strip() : "", false);
    }

    /** Checks the file against the sender's checksum and saves it. Used by both the relay and the direct path. */
    private void finish(Download d, String expectedSha256, boolean direct) {
        long id = d.offer.id();
        if (downloads.remove(id) == null) return; // cancelled in the meantime
        d.closed = true;
        closeQuietly(d.listener);

        boolean ok;
        String problem = null;
        try {
            d.out.close();
            String actual = HexFormat.of().formatHex(d.digest.digest());
            ok = d.received == d.offer.size() && actual.equalsIgnoreCase(expectedSha256);
            if (!ok) problem = "the checksum does not match, so the file was damaged or incomplete";
            if (ok) {
                try {
                    Files.move(d.part, d.target);
                } catch (IOException e) {
                    ok = false;
                    problem = "cannot save it as " + d.target + " (" + e.getMessage() + ")";
                }
            }
        } catch (IOException e) {
            ok = false;
            problem = e.getMessage();
        }

        if (ok) {
            events.fileReceived(d.offer.from(), d.offer.name(), d.received, d.target.toAbsolutePath());
            events.notice("* Received \"" + d.offer.name() + "\" from " + d.offer.from() + " ("
                    + human(d.received) + (direct ? ", direct connection" : "") + "), checksum verified. Saved as " + d.target);
        } else {
            deleteQuietly(d.part);
            events.notice("! \"" + d.offer.name() + "\" from " + d.offer.from() + " was discarded: " + problem);
        }
        ChatConnection.send(out, "FILE_DONE " + id + " " + (ok ? "OK" : "FAILED"));
        ended(id);
    }

    private void onResult(String rest) {
        String[] p = rest.split(" ", 3); // id recipient OK|FAILED
        Upload u = uploads.remove(parseId(p[0]));
        if (u == null) return;
        if (p[2].equals("OK")) {
            double seconds = (System.nanoTime() - u.startedAt) / 1e9;
            events.notice("* " + p[1] + " received \"" + u.name + "\" (" + human(u.size)
                    + ", sent " + u.how + ", checksum verified, " + String.format(Locale.ROOT, "%.1f", seconds) + " s)");
        } else {
            events.notice("! " + p[1] + " could not accept \"" + u.name + "\": the file arrived damaged or could not be saved");
        }
        ended(u.id);
    }

    private void onCancelled(String rest) {
        String[] p = rest.split(" ", 2);
        long id = parseId(p[0]);
        String reason = p.length > 1 ? p[1] : "cancelled";
        boolean known = false;
        Upload u = uploads.remove(id);
        if (u != null) {
            u.cancelled = true;
            known = true;
        }
        Download d = downloads.remove(id);
        if (d != null) {
            discard(d);
            known = true;
        }
        if (offers.remove(id) != null) known = true;
        if (known) events.notice("* Transfer #" + id + " cancelled: " + reason);
        ended(id);
    }

    // ---- direct connection: recipient side --------------------------------

    /**
     * Starts listening for the sender and returns " port key" to add to FILE_ACCEPT, or "" if listening
     * is not possible (then the transfer simply uses the relay).
     */
    private String listenForSender(Download d) {
        try {
            ServerSocket ss = new ServerSocket(0); // any free port, all network interfaces
            byte[] key = DirectChannel.newKey();
            String advertise = " " + ss.getLocalPort() + " " + DirectChannel.keyToHex(key);
            if (Boolean.getBoolean("netchat.direct.unreachable")) {
                ss.close(); // test switch: pretend a firewall blocks the port, to try the relay fallback
                return advertise;
            }
            d.listener = ss;
            Thread t = new Thread(() -> acceptSender(d, ss, key), "file-direct-listener-" + d.offer.id());
            t.setDaemon(true);
            t.start();
            return advertise;
        } catch (IOException e) {
            return "";
        }
    }

    /** Waits (a limited time) for the sender, checks that it knows the key, then receives the file. */
    private void acceptSender(Download d, ServerSocket ss, byte[] key) {
        long deadline = System.currentTimeMillis() + DIRECT_WAIT_MS;
        try {
            ss.setSoTimeout(1000);
            while (!d.closed && System.currentTimeMillis() < deadline) {
                Socket s;
                try {
                    s = ss.accept();
                } catch (SocketTimeoutException e) {
                    continue;
                }
                try (s) {
                    s.setSoTimeout(FIRST_FRAME_TIMEOUT_MS);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 64 * 1024));
                    DirectChannel channel = new DirectChannel(key, d.offer.id());
                    if (!channel.readHello(in)) continue; // a stranger, or a wrong key: ignore it and keep waiting
                    synchronized (d) {
                        if (d.mode != null) return; // the relay has already started
                        d.mode = "direct";
                    }
                    s.setSoTimeout(READ_TIMEOUT_MS);
                    receiveDirect(d, channel, in);
                    return;
                } catch (IOException ignored) {
                    // this connection failed before it was accepted, wait for the next one
                }
            }
        } catch (IOException e) {
            // the listener was closed (cancel or finish)
        } finally {
            closeQuietly(ss);
        }
    }

    private void receiveDirect(Download d, DirectChannel channel, DataInputStream in) {
        try {
            DirectChannel.Result r = channel.readBody(in, d.out, d.digest, d.offer.size(), () -> d.closed,
                    done -> progress(d.offer.id(), false, d.offer.from(), d.offer.name(), done, d.offer.size()));
            d.received = r.received();
            finish(d, r.sha256(), true);
        } catch (IOException e) {
            if (!d.closed && downloads.get(d.offer.id()) == d) {
                String why = e instanceof java.io.EOFException ? "the connection closed before the file was complete"
                        : e instanceof SocketTimeoutException ? "the sender stopped sending"
                        : String.valueOf(e.getMessage());
                abort(d, "the direct connection failed: " + why);
            }
        }
    }

    // ---- direct connection: sender side -----------------------------------

    /** FILE_DIRECT id host port key: the recipient is listening, try to connect to it. */
    private void onDirect(String rest) {
        String[] p = rest.split(" ", 4);
        Upload u = uploads.get(parseId(p[0]));
        if (u == null) return; // cancelled in the meantime
        u.startedAt = System.nanoTime();
        progress(u.id, true, u.to, u.name, 0, u.size);
        Thread t = new Thread(() -> sendDirect(u, p), "file-sender-" + u.id);
        t.setDaemon(true);
        t.start();
    }

    private void sendDirect(Upload u, String[] p) { // p = id host port key
        events.notice("* " + u.to + " accepted \"" + u.name + "\", connecting directly...");
        Socket socket = new Socket();
        byte[] key;
        try {
            key = DirectChannel.keyFromHex(p[3]);
            socket.connect(new InetSocketAddress(p[1], Integer.parseInt(p[2])), CONNECT_TIMEOUT_MS);
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            events.notice("* No direct connection to " + u.to + " (" + e.getMessage() + "), sending through the server instead");
            ChatConnection.send(out, "FILE_VIA " + u.id + " relay");
            stream(u);
            return;
        }
        ChatConnection.send(out, "FILE_VIA " + u.id + " direct");
        u.how = "directly";
        events.notice("* Direct connection to " + u.to + " established, sending (encrypted)...");
        try (socket) {
            new DirectChannel(key, u.id).sendFile(new BufferedOutputStream(socket.getOutputStream(), 64 * 1024),
                    u.path, u.size, () -> u.cancelled, done -> progress(u.id, true, u.to, u.name, done, u.size));
        } catch (IOException e) {
            if (uploads.remove(u.id) != null) {
                ChatConnection.send(out, "FILE_CANCEL " + u.id);
                events.notice("! Sending \"" + u.name + "\" failed: " + e.getMessage());
                ended(u.id);
            }
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }

    // ---- sending the data (relay) ------------------------------------------

    /** Runs in its own thread, so chat keeps working while the file is sent. */
    private void stream(Upload u) {
        try (InputStream in = Files.newInputStream(u.path)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[Protocol.FILE_CHUNK_BYTES];
            long sent = 0;
            int n;
            while (!u.cancelled && (n = in.readNBytes(buffer, 0, buffer.length)) > 0) {
                digest.update(buffer, 0, n);
                ChatConnection.send(out, "FILE_DATA " + u.id + " " + Base64.getEncoder().encodeToString(Arrays.copyOf(buffer, n)));
                sent += n;
                progress(u.id, true, u.to, u.name, sent, u.size);
                if (sent > u.size) break; // the file grew while we were reading it
            }
            if (u.cancelled) return;
            if (sent != u.size) throw new IOException("the file changed while it was being sent");
            ChatConnection.send(out, "FILE_END " + u.id + " " + HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | NoSuchAlgorithmException e) {
            if (uploads.remove(u.id) != null) {
                ChatConnection.send(out, "FILE_CANCEL " + u.id);
                events.notice("! Sending \"" + u.name + "\" failed: " + e.getMessage());
                ended(u.id);
            }
        }
    }

    // ---- helpers ---------------------------------------------------------

    /** Picks a free name in the downloads folder ("a.txt", then "a (1).txt", ...) and creates "<name>.part". */
    private Download openDownload(Offer offer) throws IOException, NoSuchAlgorithmException {
        String name = offer.name();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int n = 0; n < 1000; n++) {
            String candidate = n == 0 ? name : stem + " (" + n + ")" + ext;
            Path target = downloadDir.resolve(candidate);
            Path part = downloadDir.resolve(candidate + ".part");
            if (Files.exists(target)) continue;
            try {
                OutputStream os = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                return new Download(offer, target, part, os, MessageDigest.getInstance("SHA-256"));
            } catch (FileAlreadyExistsException e) {
                // another download uses this name, try the next number
            }
        }
        throw new IOException("too many files with the same name in " + downloadDir);
    }

    /** Stops a download because of a problem on our side and tells the sender. */
    private void abort(Download d, String why) {
        downloads.remove(d.offer.id());
        discard(d);
        ChatConnection.send(out, "FILE_CANCEL " + d.offer.id());
        events.notice("! Transfer #" + d.offer.id() + " stopped: " + why);
        ended(d.offer.id());
    }

    private void discard(Download d) {
        d.closed = true;
        closeQuietly(d.listener);
        try {
            d.out.close();
        } catch (IOException ignored) {
        }
        deleteQuietly(d.part);
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
    }

    private static long parseId(String s) {
        try {
            return Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}