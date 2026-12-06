package netchat.common;

import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;

public final class NetUtil {
    private NetUtil() {}

    /** Picks a network interface for multicast: a non-loopback one if possible, else loopback, else null. */
    public static NetworkInterface multicastInterface() {
        try {
            NetworkInterface fallback = null;
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || !ni.supportsMulticast()) continue;
                if (!ni.isLoopback()) return ni;
                fallback = ni;
            }
            return fallback;
        } catch (SocketException e) {
            return null;
        }
    }

    public static void log(String msg) {
        System.out.println("[" + java.time.LocalTime.now().withNano(0) + "] " + msg);
    }
}