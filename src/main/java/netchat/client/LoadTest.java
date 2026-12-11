package netchat.client;

import netchat.common.AdminLogin;
import netchat.common.AdminService;
import netchat.common.PinnedRmiClientSocketFactory;
import netchat.common.Protocol;
import netchat.common.TlsSupport;

import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Load test: N bots log in over TCP (like normal chat clients), meet in ONE PRIVATE ROOM that the first bot
 * creates, and send messages there for a while. Nothing is ever written to the lobby or any other room, and
 * nobody else sees the room (private rooms are only visible to their members).
 *
 * It measures the round trip of every message (send until the sender's own copy comes back from the server),
 * how many of the expected deliveries arrived, and whether the server dropped any bot.
 *
 * Afterwards the room is deleted (with all its messages). The bot accounts stay in the database unless you give
 * the admin password in the environment variable NETCHAT_ADMIN_PASSWORD: then they are deleted through the
 * admin (RMI) service too. Otherwise their names are printed and written to loadtest-accounts.txt, and can be
 * removed with "deluser" in the admin console.
 *
 * Usage: LoadTest [--bots N] [--rate R] [--seconds S] [--size CHARS] [--cert file] [--yes] [host[:port]]
 *   --bots N     number of bots, 2 to 40 (default 10)
 *   --rate R     messages per second per bot, 1 to 2 (default 2)
 *   --seconds S  how long they send, 5 to 120 (default 20)
 *   --size C     characters of text per message, 30 to 200 (default 60)
 *   --yes        start at once (otherwise there is a 5 second countdown in which Ctrl+C cancels)
 * Hard limit: bots x rate x seconds may not exceed 20000 messages.
 */
public final class LoadTest {
    static final int MAX_BOTS = 40;
    static final int MAX_RATE = 2; // the server accepts 40 writing commands per 10 seconds per user (4 per second)
    static final int MAX_SECONDS = 120;
    static final int MAX_TEXT = 200;
    static final int MAX_TOTAL = 20_000;

    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    /** Set first thing in the cleanup: from then on no bot sends anything, so nothing can end up in the lobby. */
    private static volatile boolean stopping;
    private static volatile ScheduledExecutorService sender;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** One simulated user. */
    private static final class Bot implements ChatEvents {
        final int index;
        final String name;
        final String password;
        final String room;
        ChatConnection conn;
        volatile boolean loggedIn;
        volatile boolean inRoom;
        volatile boolean dropped;
        volatile String problem;
        final AtomicLong received = new AtomicLong();
        final AtomicLong sent = new AtomicLong();
        final AtomicLong slowed = new AtomicLong(); // "Slow down" answers of the server
        final List<Double> roundTrips = Collections.synchronizedList(new ArrayList<>());

        Bot(int index, String name, String password, String room) {
            this.index = index;
            this.name = name;
            this.password = password;
            this.room = room;
        }

        @Override public void loggedIn(String n) { loggedIn = true; }

        @Override public void loginFailed(String reason) { problem = "login refused: " + reason; }

        @Override public void error(String text) {
            if (text.startsWith("Slow down")) slowed.incrementAndGet();
            else if (problem == null) problem = text;
        }

        @Override public void room(String r) { inRoom = r.equalsIgnoreCase(room); }

        @Override public void kicked(String reason) { dropped = true; problem = "kicked: " + reason; }

        @Override public void closed() { dropped = true; }

        @Override
        public void message(long id, String from, long replyTo, String text) {
            if (!text.startsWith("lt ")) return;
            received.incrementAndGet();
            if (from.equalsIgnoreCase(name)) {
                String[] p = text.split(" ", 4); // lt <bot> <seq> <nanoTime> padding
                try {
                    long t0 = Long.parseLong(p[3].split(" ")[0]);
                    roundTrips.add((System.nanoTime() - t0) / 1_000_000.0);
                } catch (RuntimeException ignored) {
                    // not one of ours
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        int bots = 10, rate = 2, seconds = 20, size = 60;
        boolean yes = false;
        Path certFile = Path.of(TlsSupport.CERT_FILE);
        String target = null;
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--bots" -> bots = Integer.parseInt(args[++i]);
                    case "--rate" -> rate = Integer.parseInt(args[++i]);
                    case "--seconds" -> seconds = Integer.parseInt(args[++i]);
                    case "--size" -> size = Integer.parseInt(args[++i]);
                    case "--cert" -> certFile = Path.of(args[++i]);
                    case "--yes" -> yes = true;
                    default -> target = args[i];
                }
            }
        } catch (RuntimeException e) {
            usage("Cannot read the options: " + e);
            return;
        }
        if (bots < 2 || bots > MAX_BOTS) { usage("--bots must be between 2 and " + MAX_BOTS); return; }
        if (rate < 1 || rate > MAX_RATE) { usage("--rate must be between 1 and " + MAX_RATE); return; }
        if (seconds < 5 || seconds > MAX_SECONDS) { usage("--seconds must be between 5 and " + MAX_SECONDS); return; }
        if (size < 30 || size > MAX_TEXT) { usage("--size must be between 30 and " + MAX_TEXT); return; }
        long planned = (long) bots * rate * seconds;
        if (planned > MAX_TOTAL) {
            usage("bots x rate x seconds = " + planned + " messages; the limit is " + MAX_TOTAL);
            return;
        }
        String host = "localhost";
        int port = Protocol.TCP_PORT;
        if (target != null) {
            int colon = target.lastIndexOf(':');
            if (colon > 0) {
                host = target.substring(0, colon);
                port = Integer.parseInt(target.substring(colon + 1));
            } else {
                host = target;
            }
        }
        SSLSocketFactory tls;
        try {
            tls = ChatConnection.loadCertificate(certFile);
        } catch (ChatConnection.ConnectException e) {
            System.err.println("! " + e.getMessage());
            if (e.hint() != null) System.err.println("  " + e.hint());
            System.exit(2);
            return;
        }

        String tag = randomText(4);
        String room = "lt-" + tag;
        System.out.println("Load test against " + host + ":" + port);
        System.out.println("  " + bots + " bots (lt" + tag + "_1 ...), " + rate + " msg/s each, " + seconds + " s, " + size
                + " characters: " + planned + " messages sent, about " + planned * bots + " deliveries");
        System.out.println("  Everything happens in the private room \"" + room + "\"; it is deleted afterwards. The lobby is not used.");
        if (!yes) {
            System.out.print("  Starting in 5 seconds (Ctrl+C cancels)");
            for (int i = 0; i < 5; i++) {
                Thread.sleep(1000);
                System.out.print(".");
            }
            System.out.println();
        }

        List<Bot> list = new ArrayList<>();
        List<String> accounts = new ArrayList<>();
        AtomicBoolean cleaned = new AtomicBoolean();
        final Path cert = certFile;
        final String server = host;
        Thread cleanup = new Thread(() -> cleanUp(list, room, accounts, cleaned, cert, server), "cleanup");
        Runtime.getRuntime().addShutdownHook(cleanup); // also on Ctrl+C
        try {
            run(list, accounts, tls, server, port, cert, room, tag, bots, rate, seconds, size);
        } catch (Exception e) {
            System.err.println("! " + e.getMessage());
        } finally {
            cleanUp(list, room, accounts, cleaned, cert, server);
        }
    }

    private static void run(List<Bot> list, List<String> accounts, SSLSocketFactory tls, String host, int port, Path certFile,
                            String room, String tag, int bots, int rate, int seconds, int size) throws Exception {
        // 1. every bot registers and logs in
        for (int i = 1; i <= bots; i++) {
            Bot b = new Bot(i, "lt" + tag + "_" + i, randomText(14), room);
            b.conn = ChatConnection.connect(tls, host, port, certFile, b);
            b.conn.start();
            list.add(b);
            accounts.add(b.name);
            b.conn.login(b.name, b.password, true);
            if (!waitFor(() -> b.loggedIn || b.problem != null, 10_000) || !b.loggedIn) {
                throw new IOException("bot " + b.name + " could not log in: " + b.problem);
            }
        }
        System.out.println("* " + bots + " bots logged in");

        // 2. the first bot creates the private room and invites the others, who join
        Bot owner = list.get(0);
        owner.conn.createPrivateRoom(room);
        if (!waitFor(() -> owner.inRoom || owner.problem != null && !owner.problem.isEmpty() && owner.dropped, 10_000) || !owner.inRoom) {
            throw new IOException("the private room could not be created: " + owner.problem);
        }
        for (Bot b : list.subList(1, list.size())) {
            owner.conn.invite(b.name, null); // the server accepts 40 writing commands per 10 s from one user
            Thread.sleep(400);
            b.conn.join(room);
            if (!waitFor(() -> b.inRoom, 10_000)) throw new IOException(b.name + " could not join the room: " + b.problem);
        }
        System.out.println("* all bots are in the private room " + room);

        // 3. they send
        long perBotMessages = (long) rate * seconds;
        long periodMicros = 1_000_000L / rate;
        String padding = "x".repeat(Math.max(0, size - 30));
        ScheduledExecutorService pool = Executors.newScheduledThreadPool(Math.min(bots, 8));
        sender = pool;
        long start = System.nanoTime();
        for (Bot b : list) {
            long offset = periodMicros * (b.index - 1) / bots; // spread, so they do not all fire at the same moment
            pool.scheduleAtFixedRate(() -> {
                if (stopping || !b.inRoom || b.dropped || b.sent.get() >= perBotMessages) return;
                long seq = b.sent.incrementAndGet();
                b.conn.sendPublic("lt " + b.index + " " + seq + " " + System.nanoTime() + " " + padding);
            }, offset, periodMicros, TimeUnit.MICROSECONDS);
        }
        System.out.println("* sending for " + seconds + " seconds ...");
        long end = start + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < end) {
            Thread.sleep(2000);
            long s = totalSent(list), r = totalReceived(list);
            System.out.printf(Locale.ROOT, "  %3d s  sent %d, received %d, dropped bots %d%n",
                    (System.nanoTime() - start) / 1_000_000_000L, s, r, droppedBots(list));
        }
        pool.shutdown();
        pool.awaitTermination(5, TimeUnit.SECONDS);
        long sentTotal = totalSent(list);
        long live = list.stream().filter(b -> !b.dropped).count();
        long expected = sentTotal * live; // every sent message should reach every bot that is still connected
        // wait until the deliveries stop coming (at most 20 s)
        long last = -1;
        for (int i = 0; i < 40; i++) {
            long r = totalReceived(list);
            if (r >= expected || (r == last && i > 4)) break;
            last = r;
            Thread.sleep(500);
        }
        double elapsed = (System.nanoTime() - start) / 1e9;
        report(list, sentTotal, elapsed, seconds, live);
    }

    private static void report(List<Bot> list, long sentTotal, double elapsed, int seconds, long live) {
        long received = totalReceived(list);
        long expected = sentTotal * live;
        List<Double> all = new ArrayList<>();
        for (Bot b : list) {
            synchronized (b.roundTrips) {
                all.addAll(b.roundTrips);
            }
        }
        Collections.sort(all);
        System.out.println();
        System.out.println("=== Result ===");
        System.out.printf(Locale.ROOT, "Messages sent:        %d (%.0f per second)%n", sentTotal, sentTotal / (double) seconds);
        System.out.printf(Locale.ROOT, "Deliveries expected:  %d (every message to the %d bots still connected)%n", expected, live);
        System.out.printf(Locale.ROOT, "Deliveries received:  %d (%.2f%%), about %.0f per second%n", received,
                expected == 0 ? 0 : 100.0 * received / expected, received / elapsed);
        if (!all.isEmpty()) {
            System.out.printf(Locale.ROOT, "Round trip (send -> own copy back): average %.1f ms, median %.1f ms, 95%% %.1f ms, slowest %.1f ms%n",
                    all.stream().mapToDouble(Double::doubleValue).average().orElse(0), all.get(all.size() / 2),
                    all.get(Math.min(all.size() - 1, (int) (all.size() * 0.95))), all.get(all.size() - 1));
        }
        long slowed = 0;
        for (Bot b : list) slowed += b.slowed.get();
        if (slowed > 0) System.out.println("Messages the server refused with \"Slow down\" (rate limit): " + slowed + " (some bots send too fast)");
        long dropped = droppedBots(list);
        System.out.println("Bots disconnected by the server: " + dropped);
        for (Bot b : list) if (b.dropped) System.out.println("  " + b.name + (b.problem != null ? " (" + b.problem + ")" : ""));
    }

    /** Leaves and deletes the room, ends the connections, deletes the accounts when the admin password is known. Once. */
    private static void cleanUp(List<Bot> list, String room, List<String> accounts, AtomicBoolean cleaned, Path certFile, String host) {
        if (!cleaned.compareAndSet(false, true)) return;
        System.out.println();
        stopping = true; // before anybody leaves the room (a bot outside the room would be in the lobby)
        ScheduledExecutorService pool = sender;
        if (pool != null) {
            pool.shutdownNow();
            try {
                pool.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        System.out.println("* cleaning up ...");
        try {
            if (!list.isEmpty()) {
                for (Bot b : list.subList(1, list.size())) {
                    if (b.conn != null && !b.dropped) b.conn.leaveRoom(room);
                }
                Thread.sleep(500);
                Bot owner = list.get(0);
                if (owner.conn != null && !owner.dropped) owner.conn.deleteRoom(room); // the owner is the last member: room and messages go
                Thread.sleep(800);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (Bot b : list) if (b.conn != null) b.conn.close();
        System.out.println("* room " + room + " deleted, connections closed");
        if (accounts.isEmpty()) return;
        String adminPassword = System.getenv("NETCHAT_ADMIN_PASSWORD");
        if (adminPassword != null && !adminPassword.isEmpty()) {
            try {
                PinnedRmiClientSocketFactory.useCertificate(certFile);
                Registry registry = LocateRegistry.getRegistry(host, Protocol.RMI_PORT, new PinnedRmiClientSocketFactory());
                AdminService admin = ((AdminLogin) registry.lookup(Protocol.RMI_NAME)).login(adminPassword);
                int removed = 0;
                for (String a : accounts) if (admin.deleteUser(a)) removed++;
                admin.logout();
                System.out.println("* " + removed + " of " + accounts.size() + " bot accounts deleted through the admin service");
                return;
            } catch (Exception e) {
                System.err.println("! could not delete the accounts through the admin service: " + e.getMessage());
            }
        }
        try {
            Files.write(Path.of("loadtest-accounts.txt"), (String.join("\n", accounts) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // printing them is enough
        }
        System.out.println("* the " + accounts.size() + " bot accounts (" + accounts.get(0) + " ...) are still in the database. Remove them with");
        System.out.println("  the admin console: deluser <name> for each name in loadtest-accounts.txt,");
        System.out.println("  or run this tool again with the environment variable NETCHAT_ADMIN_PASSWORD set.");
    }

    private static long totalSent(List<Bot> list) {
        long n = 0;
        for (Bot b : list) n += b.sent.get();
        return n;
    }

    private static long totalReceived(List<Bot> list) {
        long n = 0;
        for (Bot b : list) n += b.received.get();
        return n;
    }

    private static long droppedBots(List<Bot> list) {
        long n = 0;
        for (Bot b : list) if (b.dropped) n++;
        return n;
    }

    private interface Condition {
        boolean met();
    }

    private static boolean waitFor(Condition c, long millis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (c.met()) return true;
            Thread.sleep(20);
        }
        return c.met();
    }

    private static String randomText(int length) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        return sb.toString();
    }

    private static void usage(String problem) {
        System.err.println("! " + problem);
        System.err.println("Usage: LoadTest [--bots N] [--rate R] [--seconds S] [--size CHARS] [--cert file] [--yes] [host[:port]]");
        System.err.println("  bots 2-" + MAX_BOTS + " (default 10), rate 1-" + MAX_RATE + " per bot per second (default 2),");
        System.err.println("  seconds 5-" + MAX_SECONDS + " (default 20), size 30-" + MAX_TEXT + " (default 60), at most " + MAX_TOTAL + " messages in total");
        System.exit(2);
    }
}