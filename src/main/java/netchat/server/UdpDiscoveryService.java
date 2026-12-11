package netchat.server;

import netchat.common.NetUtil;
import netchat.common.Protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;

/**
 * Answers UDP discovery requests so clients can find the server on the LAN
 * without knowing its IP address, and the heartbeats of logged-in clients (same port).
 */
public class UdpDiscoveryService implements Runnable {
    private final ChatServer server;
    private final int tcpPort;
    private final int httpPort;

    public UdpDiscoveryService(ChatServer server, int tcpPort, int httpPort) {
        this.server = server;
        this.tcpPort = tcpPort;
        this.httpPort = httpPort;
    }

    @Override
    public void run() {
        try (DatagramSocket socket = new DatagramSocket(Protocol.DISCOVERY_PORT)) {
            NetUtil.log("UDP discovery listening on port " + Protocol.DISCOVERY_PORT);
            byte[] buf = new byte[256];
            while (true) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                String msg = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8).strip();
                if (msg.equals(Protocol.DISCOVER_REQUEST)) {
                    byte[] reply = (Protocol.DISCOVER_REPLY + " " + tcpPort + " " + httpPort)
                            .getBytes(StandardCharsets.UTF_8);
                    socket.send(new DatagramPacket(reply, reply.length, packet.getSocketAddress()));
                } else if (msg.startsWith(Protocol.HB_REQUEST + " ")) {
                    // heartbeat of a logged-in client: "NETCHAT_HB <name> <key>"
                    String[] p = msg.split(" ");
                    if (p.length == 3 && server.heartbeat(p[1], p[2])) {
                        byte[] ack = Protocol.HB_REPLY.getBytes(StandardCharsets.UTF_8);
                        socket.send(new DatagramPacket(ack, ack.length, packet.getSocketAddress()));
                    }
                }
            }
        } catch (IOException e) {
            NetUtil.log("UDP discovery stopped: " + e.getMessage());
        }
    }
}