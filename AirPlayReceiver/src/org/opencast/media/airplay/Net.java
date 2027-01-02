package org.opencast.media.airplay;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.util.Collections;
import java.util.Locale;

final class Net {
    private Net() {
    }

    /** The Wi-Fi or Ethernet interface that is up and has an IPv4 address, or null. */
    static NetworkInterface lan() {
        NetworkInterface fallback = null;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ipv4(ni) == null) continue;
                String n = ni.getName().toLowerCase(Locale.US);
                if (n.startsWith("wlan") || n.startsWith("eth")) return ni;
                if (n.startsWith("p2p") || n.startsWith("tun") || n.startsWith("rmnet")) continue;
                if (fallback == null) fallback = ni;
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }

    static Inet4Address ipv4(NetworkInterface ni) {
        if (ni == null) return null;
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
            if (a instanceof Inet4Address && !a.isLoopbackAddress()) return (Inet4Address) a;
        }
        return null;
    }

    static String ip() {
        Inet4Address a = ipv4(lan());
        return a == null ? "" : a.getHostAddress();
    }

    /** True when nothing uses TCP base and base+4 and UDP base+1 to base+3. */
    static boolean portsFree(int base) {
        try {
            for (int p = base; p <= base + 4; p += 4) {
                ServerSocket t = new ServerSocket();
                try {
                    t.setReuseAddress(true);                        // closed sessions do not count
                    t.bind(new InetSocketAddress(p));
                } finally {
                    t.close();
                }
            }
            for (int p = base + 1; p <= base + 3; p++) new DatagramSocket(p).close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
