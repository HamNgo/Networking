package netchat.client;

import netchat.common.Protocol;
import netchat.common.TlsSupport;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An example chat bot. It logs in through the REST API like any user (it appears in the user list),
 * waits for events with long polling, and answers commands that start with "!", in the room where
 * they were written or, for a private message, privately.
 *
 * Usage: Bot [--register] [--cert <file>] <botname> [host[:port]]
 * The password comes from the environment variable NETCHAT_BOT_PASSWORD, or is asked for.
 *
 * Commands: !help, !roll [NdM] (for example !roll 2d6), !time, !echo text, !remind seconds text.
 */
public class Bot {
    private static final int MAX_REMINDERS = 20;
    private static final long MAX_REMINDER_SECONDS = 3600;
    private static final Pattern DICE = Pattern.compile("(\\d{1,2})d(\\d{1,4})");

    private final ApiClient api;
    private final String botName;
    private final String password;
    private final SecureRandom random = new SecureRandom();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "reminders");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger pendingReminders = new AtomicInteger();
    private boolean register;

    Bot(ApiClient api, String botName, String password, boolean register) {
        this.api = api;
        this.botName = botName;
        this.password = password;
        this.register = register;
    }

    public static void main(String[] args) throws Exception {
        boolean register = false;
        Path certFile = Path.of(TlsSupport.CERT_FILE);
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--register")) register = true;
            else if (args[i].equals("--cert") && i + 1 < args.length) certFile = Path.of(args[++i]);
            else if (args[i].startsWith("--")) usage();
            else positional.add(args[i]);
        }
        if (positional.isEmpty()) usage();

        String host = "localhost";
        int port = Protocol.HTTP_PORT;
        if (positional.size() >= 2) {
            String target = positional.get(1);
            int colon = target.lastIndexOf(':');
            host = colon > 0 ? target.substring(0, colon) : target;
            if (colon > 0) port = Integer.parseInt(target.substring(colon + 1));
        }
        String password = System.getenv("NETCHAT_BOT_PASSWORD");
        if (password == null || password.isEmpty()) {
            password = ChatClient.readPassword(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                    "Bot password: ");
        }
        if (password == null || password.isEmpty()) {
            System.err.println("! A password is required");
            System.exit(2);
        }

        ApiClient api;
        try {
            api = new ApiClient(host, port, certFile);
        } catch (IOException e) {
            System.err.println("! Cannot read the certificate " + certFile + ": " + e.getMessage()
                    + "\n  Copy " + TlsSupport.CERT_FILE + " from the server, or pass --cert <file>");
            System.exit(2);
            return;
        }
        new Bot(api, positional.get(0), password, register).run();
    }

    private static void usage() {
        System.err.println("Usage: Bot [--register] [--cert <file>] <botname> [host[:port]]");
        System.exit(2);
    }

    /** Log in, then handle events forever. If the connection breaks or the token expires, log in again. */
    void run() throws InterruptedException {
        long after = 0;
        while (true) {
            try {
                if (!api.loggedIn()) {
                    ApiClient.Response r = api.login(botName, password, register);
                    if (!r.ok()) {
                        System.out.println("! Login failed: " + r.error());
                        if (r.status() == 401 || r.status() == 400) System.exit(1);
                        Thread.sleep(5000); // for example "already logged in" or "too many attempts": wait and retry
                        continue;
                    }
                    register = false;
                    after = 0;
                    System.out.println("* Logged in as " + api.name() + ". Commands start with '!'");
                }
                ApiClient.Response r = api.events(after, 25);
                if (!r.ok()) {
                    if (r.status() != 401) System.out.println("! " + r.error());
                    Thread.sleep(r.status() == 401 ? 0 : 3000);
                    continue;
                }
                for (Map<String, Object> event : ApiClient.eventList(r)) handle(event);
                if (r.json().get("next") instanceof Long next) after = next;
                if (ApiClient.eventList(r).stream().anyMatch(e -> "kicked".equals(e.get("type")))) {
                    System.out.println("* Removed from the server by an admin");
                    return;
                }
            } catch (IOException e) {
                System.out.println("! Connection problem: " + e.getMessage() + " (trying again in 3 s)");
                Thread.sleep(3000);
            }
        }
    }

    private void handle(Map<String, Object> event) throws IOException {
        String type = String.valueOf(event.get("type"));
        String from = String.valueOf(event.get("from"));
        String text = String.valueOf(event.get("text")).strip();
        if (from.equalsIgnoreCase(api.name())) return; // our own messages come back as events too
        if (type.equals("message") && text.startsWith("!")) {
            reply(false, String.valueOf(event.get("room")), from, answer(from, text));
        } else if (type.equals("private")) {
            reply(true, null, from, text.startsWith("!") ? answer(from, text) : "Hi! Try !help");
        }
    }

    private void reply(boolean privately, String room, String to, String text) throws IOException {
        if (text == null) return;
        ApiClient.Response r = privately ? api.privateMessage(to, text) : api.say(room, text);
        if (r.status() == 429) { // we are too fast for the server's limit; this answer is dropped
            System.out.println("! Slowing down: " + r.error());
            sleep(5000);
        } else if (!r.ok()) {
            System.out.println("! Could not answer: " + r.error());
        }
    }

    /** The bot's answer to one command, or null for none. */
    String answer(String from, String text) {
        String[] p = text.split("\\s+", 3);
        switch (p[0].toLowerCase()) {
            case "!help":
                return "Commands: !roll [NdM], !time, !echo <text>, !remind <seconds> <text>";
            case "!time":
                return ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEE d MMM yyyy HH:mm:ss z"));
            case "!echo":
                return p.length < 2 ? "Usage: !echo <text>" : text.substring(text.indexOf(' ') + 1).strip();
            case "!roll":
                return roll(p.length > 1 ? p[1] : "1d6", from);
            case "!remind":
                return remind(from, p);
            default:
                return null; // not for us
        }
    }

    private String roll(String spec, String from) {
        Matcher m = DICE.matcher(spec.toLowerCase());
        if (!m.matches()) return "Usage: !roll [NdM], for example !roll 2d6";
        int count = Integer.parseInt(m.group(1));
        int sides = Integer.parseInt(m.group(2));
        if (count < 1 || count > 20 || sides < 2) return "Roll 1-20 dice with at least 2 sides";
        StringBuilder sb = new StringBuilder(from + " rolled " + count + "d" + sides + ": ");
        int total = 0;
        for (int i = 0; i < count; i++) {
            int v = 1 + random.nextInt(sides);
            total += v;
            sb.append(i > 0 ? " + " : "").append(v);
        }
        return count == 1 ? sb.toString() : sb + " = " + total;
    }

    private String remind(String from, String[] p) {
        if (p.length < 3) return "Usage: !remind <seconds> <text>";
        long seconds;
        try {
            seconds = Long.parseLong(p[1]);
        } catch (NumberFormatException e) {
            return "Usage: !remind <seconds> <text>";
        }
        if (seconds < 1 || seconds > MAX_REMINDER_SECONDS) return "Seconds must be between 1 and " + MAX_REMINDER_SECONDS;
        if (pendingReminders.incrementAndGet() > MAX_REMINDERS) {
            pendingReminders.decrementAndGet();
            return "Too many reminders waiting, try again later";
        }
        String text = p[2];
        timer.schedule(() -> {
            try {
                api.privateMessage(from, "Reminder: " + text);
            } catch (IOException e) {
                System.out.println("! Could not send a reminder to " + from + ": " + e.getMessage());
            } finally {
                pendingReminders.decrementAndGet();
            }
        }, seconds, TimeUnit.SECONDS);
        return "OK " + from + ", I will remind you privately in " + seconds + " s";
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}