package org.opencast.mediarenderer;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Locale;

final class Net {
    private Net() {
    }

    /** True for links to this device itself (loopback) or to link-local addresses: never real media. */
    static boolean isLocalOnly(String url) {
        String host;
        try {
            host = new java.net.URI(url.trim()).getHost();
        } catch (Exception e) {
            host = null;
        }
        if (host == null) {                       // odd URLs that URI refuses: look at the raw authority
            String rest = url.replaceFirst("(?i)^https?://", "");
            int end = rest.length();
            for (char stop : new char[]{'/', '?', '#'}) {
                int i = rest.indexOf(stop);
                if (i >= 0 && i < end) end = i;
            }
            host = rest.substring(0, end);
            int at = host.lastIndexOf('@');
            if (at >= 0) host = host.substring(at + 1);
            if (!host.startsWith("[")) {
                int colon = host.lastIndexOf(':');
                if (colon >= 0) host = host.substring(0, colon);
            }
        }
        host = host.toLowerCase(Locale.US).replace("[", "").replace("]", "");
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        return host.isEmpty() || host.equals("localhost") || host.endsWith(".localhost")
                || host.startsWith("127.") || host.equals("0.0.0.0") || host.equals("0")
                || host.startsWith("169.254.")
                || host.equals("::1") || host.equals("::") || host.startsWith("fe80:")
                || host.startsWith("::ffff:127.") || host.startsWith("::ffff:169.254.");
    }

    /** The LAN interface (Wi-Fi or Ethernet) that is up and has an IPv4 address, or null. */
    static NetworkInterface lanInterface() {
        NetworkInterface fallback = null;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ipv4Of(ni) == null) continue;
                String name = ni.getName().toLowerCase(Locale.US);
                if (name.startsWith("wlan") || name.startsWith("eth")) return ni;
                if (name.startsWith("p2p") || name.startsWith("tun") || name.startsWith("rmnet")) continue;
                if (fallback == null) fallback = ni;
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }

    static Inet4Address ipv4Of(NetworkInterface ni) {
        if (ni == null) return null;
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
            if (a instanceof Inet4Address && !a.isLoopbackAddress()) return (Inet4Address) a;
        }
        return null;
    }

    /** Current LAN IPv4 address as text, or "" when offline. */
    static String ip() {
        Inet4Address a = ipv4Of(lanInterface());
        return a == null ? "" : a.getHostAddress();
    }

    static String xml(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                case '\'': sb.append("&apos;"); break;
                default:
                    if (c >= 0x20 || c == '\n' || c == '\r' || c == '\t') sb.append(c);
            }
        }
        return sb.toString();
    }
}
