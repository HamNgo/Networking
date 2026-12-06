package netchat.server;

import netchat.common.NetUtil;
import netchat.common.TlsSupport;

import javax.net.ssl.SSLServerSocket;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A small HTTP/1.1 server written directly on top of sockets (no com.sun.net.httpserver).
 * It parses the request line, headers and body itself. The connection is HTTPS (the same certificate
 * as the chat) and every request needs HTTP Basic authentication: user "admin" and the admin password.
 * It serves:
 *
 *   GET  /              HTML dashboard
 *   GET  /api/users     JSON list of online users
 *   GET  /api/messages  JSON list of recent public messages
 *   GET  /api/stats     JSON server statistics
 *   POST /api/send      body = plain text, posted to the chat as user "web"
 *
 * The REST API for programs, under /api/v1, is a separate thing with per-user tokens: see {@link ApiService}.
 */
public class HttpDashboard implements Runnable {
    private static final int MAX_BODY = 4096;

    private final ChatServer server;
    private final int port;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    public HttpDashboard(ChatServer server, int port) {
        this.server = server;
        this.port = port;
    }

    @Override
    public void run() {
        try (ServerSocket serverSocket = TlsSupport.serverSocketFactory().createServerSocket(port)) {
            ((SSLServerSocket) serverSocket).setEnabledProtocols(TlsSupport.PROTOCOLS);
            NetUtil.log("HTTPS dashboard listening on https://localhost:" + port + "/ (user name: admin)");
            while (true) {
                Socket client = serverSocket.accept();
                pool.execute(() -> handle(client));
            }
        } catch (IOException | GeneralSecurityException e) {
            NetUtil.log("HTTPS dashboard stopped: " + e.getMessage());
        }
    }

    private void handle(Socket client) {
        try (client) {
            client.setSoTimeout(5000);
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 3) {
                respond(out, 400, "Bad Request", "text/plain", "Bad request");
                return;
            }
            String method = parts[0];
            String target = parts[1];
            String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
            String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";

            int contentLength = 0;
            String authorization = null;
            String header;
            while ((header = readLine(in)) != null && !header.isEmpty()) {
                int colon = header.indexOf(':');
                if (colon <= 0) continue;
                String headerName = header.substring(0, colon).trim();
                if (headerName.equalsIgnoreCase("Content-Length")) {
                    try {
                        contentLength = Integer.parseInt(header.substring(colon + 1).trim());
                    } catch (NumberFormatException e) {
                        respond(out, 400, "Bad Request", "text/plain", "Bad Content-Length");
                        return;
                    }
                } else if (headerName.equalsIgnoreCase("Authorization")) {
                    authorization = header.substring(colon + 1).trim();
                }
            }

            // The REST API for programs has its own login (per-user tokens, see ApiService).
            if (path.equals(ApiService.PREFIX) || path.startsWith(ApiService.PREFIX + "/")) {
                if (contentLength > MAX_BODY || contentLength < 0) {
                    respond(out, 413, "Payload Too Large", "application/json", "{\"error\":\"Body too large\"}");
                    return;
                }
                final int length = contentLength;
                server.api().handle(out, method, path, query, authorization, client.getInetAddress().getHostAddress(),
                        () -> length > 0 ? in.readNBytes(length) : new byte[0]);
                return;
            }

            // Nothing is served, and no body is read, before the admin password has been checked.
            AdminAuth.Result auth = server.adminAuth().checkBasic(authorization, client.getInetAddress().getHostAddress());
            if (auth == AdminAuth.Result.BLOCKED) {
                respond(out, 429, "Too Many Requests", "text/plain",
                        "Too many wrong passwords. Try again in a minute.", "Retry-After: 60\r\n");
                return;
            }
            if (auth != AdminAuth.Result.OK) {
                respond(out, 401, "Unauthorized", "text/plain", "Admin password required",
                        "WWW-Authenticate: Basic realm=\"NetChat admin\", charset=\"UTF-8\"\r\n");
                return;
            }

            if (contentLength > MAX_BODY || contentLength < 0) {
                respond(out, 413, "Payload Too Large", "text/plain", "Body too large");
                return;
            }
            byte[] body = contentLength > 0 ? in.readNBytes(contentLength) : new byte[0];

            NetUtil.log("HTTP " + method + " " + path);
            route(out, method, path, body);
        } catch (IOException e) {
            // client went away or timed out
        }
    }

    private void route(OutputStream out, String method, String path, byte[] body) throws IOException {
        switch (path) {
            case "/" -> {
                if (!requireMethod(out, method, "GET")) return;
                respond(out, 200, "OK", "text/html; charset=utf-8", DASHBOARD_HTML);
            }
            case "/api/users" -> {
                if (!requireMethod(out, method, "GET")) return;
                StringBuilder sb = new StringBuilder("{\"users\":[");
                List<String> users = server.onlineUsers();
                for (int i = 0; i < users.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(quote(users.get(i)));
                }
                respond(out, 200, "OK", "application/json", sb.append("]}").toString());
            }
            case "/api/messages" -> {
                if (!requireMethod(out, method, "GET")) return;
                StringBuilder sb = new StringBuilder("{\"messages\":[");
                List<ChatMessage> msgs = server.recentMessages(50);
                for (int i = 0; i < msgs.size(); i++) {
                    ChatMessage m = msgs.get(i);
                    if (i > 0) sb.append(',');
                    sb.append("{\"time\":").append(m.time())
                            .append(",\"from\":").append(quote(m.from()))
                            .append(",\"text\":").append(quote(m.text())).append('}');
                }
                respond(out, 200, "OK", "application/json", sb.append("]}").toString());
            }
            case "/api/stats" -> {
                if (!requireMethod(out, method, "GET")) return;
                String json = "{\"uptimeSeconds\":" + server.uptimeSeconds()
                        + ",\"onlineUsers\":" + server.onlineUsers().size()
                        + ",\"totalConnections\":" + server.totalConnections()
                        + ",\"totalMessages\":" + server.totalMessages() + "}";
                respond(out, 200, "OK", "application/json", json);
            }
            case "/api/send" -> {
                if (!requireMethod(out, method, "POST")) return;
                String text = new String(body, StandardCharsets.UTF_8).replace('\r', ' ').replace('\n', ' ').strip();
                if (text.isEmpty()) {
                    respond(out, 400, "Bad Request", "application/json", "{\"ok\":false,\"error\":\"empty message\"}");
                } else {
                    server.broadcast("web", text);
                    respond(out, 200, "OK", "application/json", "{\"ok\":true}");
                }
            }
            default -> respond(out, 404, "Not Found", "text/plain", "Not found");
        }
    }

    private boolean requireMethod(OutputStream out, String actual, String expected) throws IOException {
        if (actual.equals(expected)) return true;
        respond(out, 405, "Method Not Allowed", "text/plain", "Use " + expected);
        return false;
    }

    private static void respond(OutputStream out, int status, String reason, String contentType, String body)
            throws IOException {
        respond(out, status, reason, contentType, body, "");
    }

    static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 202 -> "Accepted";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 409 -> "Conflict";
            case 413 -> "Payload Too Large";
            case 429 -> "Too Many Requests";
            case 503 -> "Service Unavailable";
            default -> status >= 500 ? "Server Error" : "Error";
        };
    }

    /** {@code extraHeaders} is zero or more complete header lines, each ending in CRLF. */
    static void respond(OutputStream out, int status, String reason, String contentType, String body,
                        String extraHeaders) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + extraHeaders
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    /** Reads one header line terminated by LF (CR is dropped). Returns null at end of stream. */
    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') sb.append((char) b);
            if (sb.length() > 8192) throw new IOException("header line too long");
        }
        if (b == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }

    // Messages are inserted with textContent, never innerHTML, so chat text cannot inject markup.
    private static final String DASHBOARD_HTML = """
            <!doctype html>
            <html lang="en"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>NetChat Dashboard</title>
            <style>
              body{font-family:system-ui,sans-serif;max-width:760px;margin:2rem auto;padding:0 1rem;color:#222}
              h1{margin-bottom:.2rem} #stats{color:#666;margin-top:0}
              ul{padding-left:1.2rem} li{margin:.2rem 0}
              form{display:flex;gap:.5rem;margin-top:1rem} input{flex:1;padding:.5rem}
              button{padding:.5rem 1rem}
            </style></head><body>
            <h1>NetChat Dashboard</h1>
            <p id="stats">Loading...</p>
            <h2>Online users</h2><ul id="users"></ul>
            <h2>Recent messages</h2><ul id="msgs"></ul>
            <form id="f"><input id="t" placeholder="Send a message as 'web'" autocomplete="off"><button>Send</button></form>
            <script>
            function fill(id, items) {
              const ul = document.getElementById(id);
              ul.replaceChildren(...items.map(t => { const li = document.createElement('li'); li.textContent = t; return li; }));
            }
            async function refresh() {
              try {
                const [u, m, s] = await Promise.all(['/api/users', '/api/messages', '/api/stats'].map(p => fetch(p).then(r => r.json())));
                fill('users', u.users);
                fill('msgs', m.messages.map(x => new Date(x.time).toLocaleTimeString() + '  ' + x.from + ': ' + x.text));
                document.getElementById('stats').textContent =
                  'Uptime ' + s.uptimeSeconds + 's | online ' + s.onlineUsers + ' | connections ' + s.totalConnections + ' | messages ' + s.totalMessages;
              } catch (e) { document.getElementById('stats').textContent = 'Server unreachable'; }
            }
            document.getElementById('f').addEventListener('submit', async e => {
              e.preventDefault();
              const t = document.getElementById('t');
              if (!t.value.trim()) return;
              await fetch('/api/send', { method: 'POST', body: t.value });
              t.value = '';
              refresh();
            });
            refresh(); setInterval(refresh, 2000);
            </script></body></html>
            """;
}