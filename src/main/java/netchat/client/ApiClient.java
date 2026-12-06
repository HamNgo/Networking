package netchat.client;

import netchat.common.Json;
import netchat.common.TlsSupport;

import javax.net.ssl.HttpsURLConnection;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Map;

/**
 * A small client for the server's REST API (HTTPS port 8080, paths under /api/v1), for bots and scripts.
 * It trusts only the server's own certificate (netchat.cer), like the chat clients, and keeps the
 * login token. Every call is one HTTP request; {@link #events} is a long poll that returns as soon
 * as something happens.
 */
public final class ApiClient {

    /** The answer to one request: the HTTP status and the JSON body (an empty map if there was none). */
    public record Response(int status, Map<String, Object> json) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }

        /** The server's explanation when something went wrong. */
        public String error() {
            return json.get("error") instanceof String s ? s : "HTTP " + status;
        }
    }

    private final String base;
    private final javax.net.ssl.SSLSocketFactory tls;
    private volatile String token;
    private volatile String name;

    public ApiClient(String host, int port, Path certFile) throws IOException, GeneralSecurityException {
        this.base = "https://" + host + ":" + port + "/api/v1";
        this.tls = TlsSupport.clientSocketFactory(certFile);
    }

    /** Your account name after a successful login, or null. */
    public String name() {
        return name;
    }

    public boolean loggedIn() {
        return token != null;
    }

    /** Logs in (or creates the account first). On success the token is kept for the next calls. */
    public Response login(String user, String password, boolean register) throws IOException {
        Response r = call("POST", register ? "/register" : "/login", Map.of("name", user, "password", password), 15);
        if (r.ok() && r.json().get("token") instanceof String t) {
            token = t;
            name = String.valueOf(r.json().get("name"));
        }
        return r;
    }

    public Response logout() throws IOException {
        Response r = call("POST", "/logout", Map.of(), 15);
        token = null;
        return r;
    }

    /** Public message to the room you are in. */
    public Response say(String room, String text) throws IOException {
        return call("POST", "/rooms/" + room + "/messages", Map.of("text", text), 15);
    }

    public Response privateMessage(String user, String text) throws IOException {
        return call("POST", "/users/" + user + "/messages", Map.of("text", text), 15);
    }

    public Response join(String room) throws IOException {
        return call("POST", "/rooms/" + room + "/join", Map.of(), 15);
    }

    public Response get(String path) throws IOException {
        return call("GET", path, null, 15);
    }

    /** Waits up to {@code waitSeconds} for events after {@code after}. Pass the "next" of the previous answer. */
    public Response events(long after, int waitSeconds) throws IOException {
        return call("GET", "/events?after=" + after + "&wait=" + waitSeconds, null, waitSeconds + 10);
    }

    /** The events in a poll answer, as a list of JSON objects. */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> eventList(Response r) {
        return r.json().get("events") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }

    private Response call(String method, String path, Map<String, Object> body, int timeoutSeconds) throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) new URL(base + path).openConnection();
        try {
            c.setSSLSocketFactory(tls);
            c.setHostnameVerifier((h, s) -> true); // the pinned certificate is the check, as in the chat client
            c.setRequestMethod(method);
            c.setConnectTimeout(10_000);
            c.setReadTimeout(timeoutSeconds * 1000);
            String t = token;
            if (t != null) c.setRequestProperty("Authorization", "Bearer " + t);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.getOutputStream().write(Json.write(body).getBytes(StandardCharsets.UTF_8));
            }
            int status = c.getResponseCode();
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (status == 401 && token != null) token = null; // expired: the caller has to log in again
            try {
                return new Response(status, text.isBlank() ? Map.of() : Json.parseObject(text));
            } catch (Json.ParseException e) {
                return new Response(status, Map.of("error", "The server sent something that is not JSON: " + text));
            }
        } finally {
            c.disconnect();
        }
    }
}