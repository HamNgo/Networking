package netchat.server;

import netchat.common.NetUtil;
import netchat.common.Protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;

/** Sends one-to-many announcements to every client that joined the multicast group. */
public class MulticastAnnouncer {

    /** Returns true if the datagram was handed to the network stack. */
    public boolean announce(String text) {
        try (MulticastSocket socket = new MulticastSocket()) {
            NetworkInterface ni = NetUtil.multicastInterface();
            if (ni != null) socket.setNetworkInterface(ni);
            socket.setTimeToLive(1); // stay on the local network
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            InetAddress group = InetAddress.getByName(Protocol.MCAST_GROUP);
            socket.send(new DatagramPacket(data, data.length, group, Protocol.MCAST_PORT));
            return true;
        } catch (IOException e) {
            NetUtil.log("Multicast send failed: " + e.getMessage());
            return false;
        }
    }
}