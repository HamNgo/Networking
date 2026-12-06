package netchat.client;

import netchat.common.Protocol;
import netchat.common.TlsSupport;

import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Console chat client. (The graphical client is netchat.client.gui.GuiLauncher; both use {@link ChatConnection}.)
 *
 * Usage: ChatClient [--register] [--cert <file>] <username> [host[:port]]
 * Without --register it logs in to an existing account; with it, it creates the account first.
 * The connection is encrypted with TLS and trusts only the server certificate (default: netchat.cer
 * in the current folder, copied from the server).
 * Without a host the client finds the server with a UDP discovery broadcast.
 *
 * Commands: /w <user> <text> (private message, kept for the user if they are offline), /who [room],
 * /join <room>, /leave, /rooms, /quit. Anything else is a public message to the current room.
 * Files: /send <user> <file>, /accept <id> [relay], /reject <id>, /cancel <id> (see FileTransfers).
 */
public class ChatClient {

    public static void main(String[] args) throws Exception {
        boolean register = false;
        Path certFile = Path.of(TlsSupport.CERT_FILE);
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--register")) {
                register = true;
            } else if (args[i].equals("--cert")) {
                if (i + 1 >= args.length) {
                    System.err.println("! --cert needs a file name, for example: --cert netchat.cer");
                    System.exit(2);
                }
                certFile = Path.of(args[++i]);
            } else if (args[i].startsWith("--")) {
                System.err.println("! Unknown option: " + args[i]);
                System.exit(2);
            } else {
                positional.add(args[i]);
            }
        }
        if (positional.isEmpty()) {
            System.err.println("Usage: ChatClient [--register] [--cert <file>] <username> [host[:port]]");
            System.exit(2);
        }
        String name = positional.get(0);

        // Load the server certificate first, so a missing file is reported before asking for a password.
        SSLSocketFactory tlsFactory;
        try {
            tlsFactory = ChatConnection.loadCertificate(certFile);
        } catch (ChatConnection.ConnectException e) {
            fail(e);
            return;
        }

        BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String password = readPassword(stdin, register ? "Choose a password: " : "Password: ");
        if (password == null || password.isEmpty()) {
            System.err.println("! A password is required");
            System.exit(2);
        }

        String host;
        int port = Protocol.TCP_PORT;
        if (positional.size() >= 2) {
            String target = positional.get(1);
            int colon = target.lastIndexOf(':');
            if (colon > 0) {
                host = target.substring(0, colon);
                port = Integer.parseInt(target.substring(colon + 1));
            } else {
                host = target;
            }
        } else {
            System.out.println("* Looking for a server on the LAN...");
            String[] found = ChatConnection.discover();
            if (found == null) {
                System.err.println("! No server found. Start one, or pass a host: ChatClient <username> <host>");
                System.exit(1);
                return;
            }
            host = found[0];
            port = Integer.parseInt(found[1]);
            System.out.println("* Found server at " + host + ":" + port);
        }

        ChatConnection connection;
        try {
            connection = ChatConnection.connect(tlsFactory, host, port, certFile, new ConsoleEvents());
        } catch (ChatConnection.ConnectException e) {
            fail(e);
            return;
        }
        System.out.println("* Secure connection established (" + connection.protocol() + ")");
        connection.start();
        connection.login(name, password, register);

        String line;
        while ((line = stdin.readLine()) != null) {
            line = line.strip();
            if (line.isEmpty()) continue;
            if (line.equals("/quit")) break;
            if (line.equals("/who")) connection.send("WHO");
            else if (line.startsWith("/who ")) connection.send("WHO " + line.substring(5).strip());
            else if (line.equals("/rooms")) connection.send("ROOMS");
            else if (line.equals("/leave")) connection.send("LEAVE");
            else if (line.startsWith("/join ")) connection.send("JOIN " + line.substring(6).strip());
            else if (line.equals("/join")) System.out.println("! Usage: /join <room>");
            else if (line.startsWith("/private ")) connection.send("PRIVATE " + line.substring(9).strip());
            else if (line.startsWith("/invite ")) connection.send("INVITE " + line.substring(8).strip());
            else if (line.startsWith("/remove ")) connection.send("REMOVE " + line.substring(8).strip());
            else if (line.equals("/delroom") || line.startsWith("/delroom ")) connection.send(("DELROOM " + line.substring(8)).strip());
            else if (line.equals("/leaveroom") || line.startsWith("/leaveroom ")) connection.send(("LEAVEROOM " + line.substring(10)).strip());
            else if (line.equals("/members") || line.startsWith("/members ")) connection.send(("MEMBERS " + line.substring(8)).strip());
            else if (line.equals("/offline")) connection.send("ACCOUNTS");
            else if (line.startsWith("/w ")) connection.send("PM " + line.substring(3).strip());
            else if (line.startsWith("/send ")) connection.files().startSend(line.substring(6).strip());
            else if (line.startsWith("/accept ")) connection.files().accept(line.substring(8).strip());
            else if (line.startsWith("/reject ")) connection.files().reject(line.substring(8).strip());
            else if (line.startsWith("/cancel ")) connection.files().cancel(line.substring(8).strip());
            else if (line.equals("/send")) System.out.println("! Usage: /send <user> <file>");
            else if (line.matches("/(accept|reject|cancel)")) System.out.println("! Usage: " + line + " <id>");
            else if (line.startsWith("/")) System.out.println("! Unknown command. Try /w <user> <text>, /who [room], "
                    + "/join <room>, /leave, /rooms, /private <room>, /invite <user> [room], /remove <user> [room], /leaveroom [room], /delroom [room], /members [room], /offline, /send <user> <file>, /accept <id>, /reject <id>, /cancel <id>, /quit");
            else connection.sendPublic(line);
        }
        connection.quit(); // sends QUIT and lets the server's last lines (BYE) print
        connection.close();
    }

    private static void fail(ChatConnection.ConnectException e) {
        System.err.println("! " + e.getMessage());
        if (e.hint() != null) System.err.println("  " + e.hint());
        System.exit(e.exitCode());
    }

    /** Hidden input in a real terminal; falls back to visible input in an IDE or when input is piped. */
    static String readPassword(BufferedReader stdin, String prompt) throws IOException {
        java.io.Console console = System.console();
        if (console != null) {
            char[] pw = console.readPassword("%s", prompt);
            return pw == null ? null : new String(pw);
        }
        System.out.print(prompt + "(input will be visible) ");
        System.out.flush();
        return stdin.readLine();
    }

    /** Prints everything the server says, one line each. */
    private static final class ConsoleEvents implements ChatEvents {
        private static final DateTimeFormatter TIME_FORMAT =
                DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneId.systemDefault());

        @Override public void loggedIn(String name) {
            System.out.println("* Logged in as " + name);
        }

        @Override public void loginFailed(String reason) {
            System.out.println("! " + reason);
            System.exit(1);
        }

        @Override public void error(String text) {
            System.out.println("! " + text);
        }

        @Override public void message(String from, String text) {
            System.out.println("<" + from + "> " + text);
        }

        @Override public void history(String from, String text) {
            System.out.println("(earlier) <" + from + "> " + text);
        }

        @Override public void privateMessage(String from, String text, long sentAt) {
            String when = sentAt == 0 ? "" : ", " + TIME_FORMAT.format(Instant.ofEpochMilli(sentAt));
            System.out.println("[private from " + from + when + "] " + text);
        }

        @Override public void system(String text) {
            System.out.println("* " + text);
        }

        @Override public void users(List<String> names) {
            System.out.println("* Online: " + String.join(",", names));
        }

        @Override public void room(String name) {
            System.out.println("* You are now in room " + name);
        }

        @Override public void roomList(List<RoomInfo> rooms) {
            List<String> items = new ArrayList<>();
            for (RoomInfo r : rooms) items.add(r.name() + ":" + r.users() + (r.isPrivate() ? (r.owner() ? " (private, yours)" : " (private)") : ""));
            System.out.println("* Rooms (name:users online): " + String.join(", ", items));
        }

        @Override public void accounts(List<Account> offline) {
            List<String> items = new ArrayList<>();
            for (Account a : offline) items.add(a.name() + (a.lastSeen() == 0 ? " (never)" : " (last seen " + new java.util.Date(a.lastSeen()) + ")"));
            System.out.println("* Offline: " + (items.isEmpty() ? "nobody" : String.join(", ", items)));
        }

        @Override public void members(String room, String owner, List<String> names) {
            System.out.println(owner.equals("-") ? "* #" + room + " is a public room" : "* Members of #" + room + " (owner " + owner + "): " + String.join(", ", names));
        }

        @Override public void queued(String user) {
            System.out.println("* " + user + " is offline. Your message is saved and will be delivered when they log in");
        }

        @Override public void announcement(String text) {
            System.out.println("[ANNOUNCEMENT] " + text);
        }

        @Override public void kicked(String reason) {
            System.out.println("* You were removed from the server: " + reason);
            System.exit(0);
        }

        @Override public void bye() {
            System.out.println("* Bye");
        }

        @Override public void closed() {
            System.out.println("* Connection closed by server");
        }

        @Override public void other(String line) {
            System.out.println(line);
        }

        @Override public void notice(String text) {
            System.out.println(text);
        }
    }
}