package netchat.common;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class NetUtil {
    private NetUtil() {}

    /** Words in an adapter name that point to a virtual adapter (VPN, virtual machine, WSL...), which is tried last. */
    private static final String[] VIRTUAL = {"virtual", "vmware", "vbox", "hyper-v", "vethernet", "wsl", "docker", "vpn", "tap", "tun", "loopback", "bluetooth", "pseudo"};

    private static boolean hasIpv4(NetworkInterface ni) {
        for (InetAddress a : Collections.list(ni.getInetAddresses())) if (a instanceof Inet4Address) return true;
        return false;
    }

    private static boolean looksVirtual(NetworkInterface ni) {
        String name = (ni.getDisplayName() + " " + ni.getName()).toLowerCase(Locale.ROOT);
        for (String word : VIRTUAL) if (name.contains(word)) return true;
        return false;
    }

    /**
     * The network adapters that can carry IPv4 multicast, best first: adapters that are up, support multicast and
     * have an IPv4 address; real ones before virtual ones; loopback only when nothing else is left. (An adapter
     * without IPv4, for example an IPv6-only or VPN adapter, makes joining the group fail with "Network interface not
     * configured for IPv4", so it is never offered.)
     */
    public static List<NetworkInterface> multicastInterfaces() {
        List<NetworkInterface> real = new ArrayList<>();
        List<NetworkInterface> virtual = new ArrayList<>();
        List<NetworkInterface> loopback = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || !ni.supportsMulticast() || !hasIpv4(ni)) continue;
                if (ni.isLoopback()) loopback.add(ni);
                else if (looksVirtual(ni)) virtual.add(ni);
                else real.add(ni);
            }
        } catch (SocketException e) {
            // no adapters could be listed: the lists stay empty
        }
        List<NetworkInterface> all = new ArrayList<>(real);
        all.addAll(virtual);
        if (all.isEmpty()) all.addAll(loopback);
        return all;
    }

    /** The best adapter for multicast, or null when there is none. */
    public static NetworkInterface multicastInterface() {
        List<NetworkInterface> all = multicastInterfaces();
        return all.isEmpty() ? null : all.get(0);
    }

    public static void log(String msg) {
        System.out.println("[" + java.time.LocalTime.now().withNano(0) + "] " + msg);
    }
}