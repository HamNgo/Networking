package netchat.common;

/** Ports, addresses and handshake strings shared by the server and the clients. */
public final class Protocol {
    private Protocol() {}

    public static final int TCP_PORT = 5000;          // chat connections (Bài 4)
    public static final int DISCOVERY_PORT = 5001;    // UDP server discovery (Bài 5)
    public static final String MCAST_GROUP = "230.0.0.1"; // announcements (Bài 6)
    public static final int MCAST_PORT = 5002;
    public static final int HTTP_PORT = 8080;         // web dashboard / REST API (Bài 7)
    public static final int RMI_PORT = 1099;          // admin console (Bài 8)
    public static final String RMI_NAME = "NetChatAdmin";

    public static final String DISCOVER_REQUEST = "NETCHAT_DISCOVER";
    public static final String DISCOVER_REPLY = "NETCHAT_SERVER"; // followed by: <tcpPort> <httpPort>

    // UDP heartbeat (sent to DISCOVERY_PORT): "NETCHAT_HB <name> <key>", answered with "NETCHAT_HBACK". The key comes
    // from the server after login ("HEARTBEAT key"). Each side drops the connection after HEARTBEAT_TIMEOUT of silence.
    public static final String HB_REQUEST = "NETCHAT_HB";
    public static final String HB_REPLY = "NETCHAT_HBACK";

    /** How often a client sends a heartbeat (milliseconds). The property exists for tests. */
    public static long heartbeatIntervalMillis() {
        return Long.getLong("netchat.hb.intervalMs", 5_000L);
    }

    /** How long either side waits without hearing from the other before it treats the connection as dead. */
    public static long heartbeatTimeoutMillis() {
        return Long.getLong("netchat.hb.timeoutMs", 20_000L);
    }

    public static final int MAX_LINE = 2000;

    // File transfer: data travels as Base64 text lines. 1024 bytes become 1368 characters, which must
    // stay below MAX_LINE (a longer line would be cut off by the server).
    public static final int FILE_CHUNK_BYTES = 1024;
    public static final long MAX_FILE_SIZE = 10L * 1024 * 1024; // 10 MB
}