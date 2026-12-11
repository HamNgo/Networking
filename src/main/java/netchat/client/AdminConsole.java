package netchat.client;

import netchat.common.AdminLogin;
import netchat.common.AdminService;
import netchat.common.AuthException;
import netchat.common.PinnedRmiClientSocketFactory;
import netchat.common.Protocol;
import netchat.common.TlsSupport;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.rmi.NotBoundException;
import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;

/**
 * Remote administration through Java RMI, over TLS, with the admin password.
 *
 * Usage: AdminConsole [--cert <file>] [host]
 * The certificate (default: netchat.cer in the current folder) is the one the server created.
 */
public class AdminConsole {
    public static void main(String[] args) throws Exception {
        Path cert = Path.of(TlsSupport.CERT_FILE);
        String host = "localhost";
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--cert")) {
                if (i + 1 >= args.length) {
                    System.err.println("! --cert needs a file name, for example: --cert netchat.cer");
                    System.exit(2);
                }
                cert = Path.of(args[++i]);
            } else if (args[i].startsWith("--")) {
                System.err.println("! Unknown option: " + args[i]);
                System.exit(2);
            } else {
                host = args[i];
            }
        }
        if (!Files.isReadable(cert)) {
            System.err.println("! Certificate file not found: " + cert.toAbsolutePath());
            System.err.println("  Copy " + TlsSupport.CERT_FILE + " from the server, or pass its location with --cert <file>");
            System.exit(2);
        }
        PinnedRmiClientSocketFactory.useCertificate(cert);

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String password = ChatClient.readPassword(in, "Admin password: ");
        if (password == null || password.isEmpty()) {
            System.err.println("! The admin password is required");
            System.exit(2);
        }

        AdminService admin;
        try {
            Registry registry = LocateRegistry.getRegistry(host, Protocol.RMI_PORT, new PinnedRmiClientSocketFactory());
            AdminLogin login = (AdminLogin) registry.lookup(Protocol.RMI_NAME);
            admin = login.login(password);
        } catch (AuthException e) {
            System.err.println("! " + e.getMessage());
            System.exit(1);
            return;
        } catch (RemoteException | NotBoundException e) {
            System.err.println("! Cannot connect to the admin service on " + host + ": " + rootMessage(e));
            System.err.println("  Is the server running, and is " + cert + " the certificate of that server?");
            System.exit(1);
            return;
        }

        System.out.println("Logged in as admin on " + host);
        System.out.println("Commands: users | kick <user> [reason] | deluser <user> | delroom <room> | say <text> | passwd | stats | quit");
        try {
            String line;
            while ((line = in.readLine()) != null) {
                line = line.strip();
                if (line.isEmpty()) continue;
                String[] p = line.split(" ", 3);
                try {
                    switch (p[0]) {
                        case "users" -> System.out.println("Online: " + admin.listUsers());
                        case "kick" -> {
                            if (p.length < 2) {
                                System.out.println("Usage: kick <user> [reason]");
                            } else {
                                boolean ok = admin.kick(p[1], p.length > 2 ? p[2] : "");
                                System.out.println(ok ? "Kicked " + p[1] : "No such user online: " + p[1]);
                            }
                        }
                        case "deluser" -> {
                            if (p.length < 2) {
                                System.out.println("Usage: deluser <user>");
                            } else {
                                System.out.print("Delete the account '" + p[1] + "'? This cannot be undone. Type y to confirm: ");
                                System.out.flush();
                                String answer = in.readLine();
                                if (answer != null && answer.strip().equalsIgnoreCase("y")) {
                                    System.out.println(admin.deleteUser(p[1]) ? "Deleted " + p[1] : "No such account: " + p[1]);
                                } else {
                                    System.out.println("Cancelled");
                                }
                            }
                        }
                        case "delroom" -> {
                            if (p.length < 2) System.out.println("Usage: delroom <room>");
                            else System.out.println(admin.deleteRoom(p[1].strip()) ? "Room deleted." : "No such room (the lobby cannot be deleted).");
                        }
                        case "say" -> {
                            if (line.length() <= 4) {
                                System.out.println("Usage: say <text>");
                            } else {
                                admin.broadcast(line.substring(4).strip());
                                System.out.println("Announcement sent");
                            }
                        }
                        case "passwd" -> {
                            String oldPassword = ChatClient.readPassword(in, "Current admin password: ");
                            String first = ChatClient.readPassword(in, "New admin password (at least 8 characters): ");
                            String second = ChatClient.readPassword(in, "New admin password again: ");
                            if (oldPassword == null || first == null || second == null) {
                                System.out.println("Cancelled");
                            } else if (!first.equals(second)) {
                                System.out.println("The two new passwords are not the same, nothing changed.");
                            } else {
                                try {
                                    admin.changePassword(oldPassword, first);
                                    System.out.println("Admin password changed. Use the new one from now on (also for the dashboard).");
                                } catch (AuthException e) {
                                    System.out.println("! " + e.getMessage());
                                }
                            }
                        }
                        case "stats" -> System.out.println(admin.stats());
                        case "quit" -> {
                            return;
                        }
                        default -> System.out.println("Unknown command");
                    }
                } catch (RemoteException e) {
                    String why = rootMessage(e);
                    System.out.println("! " + why);
                    if (why.startsWith("Admin session ended")) return;
                }
            }
        } finally {
            try {
                admin.logout();
            } catch (RemoteException ignored) {
                // the session may already be over
            }
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root.getMessage() != null ? root.getMessage() : root.toString();
    }
}