package netchat.server;

import netchat.common.NetUtil;
import netchat.common.Protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Sends one-to-many announcements to every client that joined the multicast group. */
public class MulticastAnnouncer {

    /**
     * Sends the announcement out of every usable network adapter (the clients may be reachable through any of them).
     * Returns true if at least one adapter handed the datagram to the network stack.
     */
    public boolean announce(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        List<NetworkInterface> adapters = NetUtil.multicastInterfaces();
        if (adapters.isEmpty()) adapters = java.util.Collections.singletonList(null); // let the system choose
        boolean sent = false;
        for (NetworkInterface ni : adapters) {
            try (MulticastSocket socket = new MulticastSocket()) {
                if (ni != null) socket.setNetworkInterface(ni);
                socket.setTimeToLive(1); // stay on the local network
                InetAddress group = InetAddress.getByName(Protocol.MCAST_GROUP);
                socket.send(new DatagramPacket(data, data.length, group, Protocol.MCAST_PORT));
                sent = true;
            } catch (IOException e) {
                NetUtil.log("Multicast send failed on " + (ni == null ? "default adapter" : ni.getDisplayName()) + ": " + e.getMessage());
            }
        }
        return sent;
    }
}