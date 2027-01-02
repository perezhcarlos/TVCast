package org.opencast.media.airplay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Announces the AirPlay services over multicast DNS. Android's own NsdManager cannot
 * publish TXT records before Android 5, and AirPlay senders need them.
 */
final class Mdns {
    private static final int PORT = 5353;
    private static final int A = 1, PTR = 12, TXT = 16, AAAA = 28, SRV = 33, NSEC = 47, ANY = 255;
    private static final int TTL_HOST = 120, TTL_OTHER = 4500;
    private static final long REANNOUNCE_MS = 45000;

    private static final class Service {
        final byte[][] type;        // _airplay._tcp.local
        final byte[][] instance;    // <name>._airplay._tcp.local
        final byte[] txt;
        final int port;

        Service(String type, String name, int port, String[] txt) {
            this.port = port;
            this.type = labels(type + "._tcp.local");
            instance = new byte[this.type.length + 1][];
            instance[0] = utf8(name);
            if (instance[0].length > 63) instance[0] = Arrays.copyOf(instance[0], 63);
            System.arraycopy(this.type, 0, instance, 1, this.type.length);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            for (String t : txt) {
                byte[] v = utf8(t);
                b.write(v.length);
                b.write(v, 0, v.length);
            }
            this.txt = b.toByteArray();
        }
    }

    private static final class Question {
        byte[][] name;
        int type;
        boolean unicast;
    }

    private static final byte[][] ENUM = labels("_services._dns-sd._udp.local");

    private final List<Service> services = new ArrayList<Service>();
    private final byte[][] host;
    private volatile boolean running;
    private volatile boolean listening;
    private volatile MulticastSocket socket;
    private Thread thread;

    Mdns(String hostLabel) {
        host = labels(hostLabel + ".local");
    }

    void add(String type, String name, int port, String[] txt) {
        services.add(new Service(type, name, port, txt));
    }

    boolean isListening() {
        return listening;
    }

    void start() {
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "mdns");
        thread.start();
    }

    /** Says goodbye and stops. Not on the main thread. */
    void stop() {
        running = false;
        MulticastSocket s = socket;
        if (s != null && listening) {
            Inet4Address ip = Net.ipv4(Net.lan());
            try {
                if (ip != null) for (Service v : services) send(s, announcement(v, ip, true), null);
            } catch (IOException ignored) {
            }
        }
        if (s != null) s.close();
        try {
            if (thread != null) thread.join(2000);
        } catch (InterruptedException ignored) {
        }
    }

    private void loop() {
        while (running) {
            NetworkInterface ni = Net.lan();
            Inet4Address ip = Net.ipv4(ni);
            if (ip != null) {
                try {
                    serve(ni, ip);
                } catch (Exception e) {
                    if (running) L.w("mDNS", e);
                }
                listening = false;
                MulticastSocket s = socket;
                if (s != null) s.close();
            }
            if (!running) return;
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Runs until the address changes or the socket fails. */
    private void serve(NetworkInterface ni, Inet4Address ip) throws IOException {
        MulticastSocket s = new MulticastSocket(null);
        socket = s;
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(PORT));
        s.setNetworkInterface(ni);
        s.setTimeToLive(255);
        s.joinGroup(new InetSocketAddress(group(), PORT), ni);
        s.setSoTimeout(1000);
        listening = true;
        L.i("announcing on " + ni.getName() + " " + ip.getHostAddress());

        int announced = 0;
        long next = System.currentTimeMillis();
        long nextCheck = next + 5000;
        byte[] buf = new byte[9000];
        while (running) {
            long now = System.currentTimeMillis();
            if (now >= next || next - now > REANNOUNCE_MS) {        // the second part: clock was set back
                for (Service v : services) send(s, announcement(v, ip, false), null);
                announced++;
                next = now + (announced < 2 ? 1000 : announced < 3 ? 2000 : REANNOUNCE_MS);
            }
            if (now >= nextCheck || nextCheck - now > 5000) {
                if (!ip.equals(Net.ipv4(Net.lan()))) return;
                nextCheck = now + 5000;
            }
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                s.receive(p);
            } catch (java.net.SocketTimeoutException e) {
                continue;
            }
            try {
                answer(s, p, ip);
            } catch (RuntimeException ignored) {                    // malformed packet
            }
        }
    }

    private static InetAddress group() throws IOException {
        return InetAddress.getByAddress(new byte[]{(byte) 224, 0, 0, (byte) 251});
    }

    private static void send(MulticastSocket s, byte[] d, InetSocketAddress to) throws IOException {
        if (to == null) s.send(new DatagramPacket(d, d.length, group(), PORT));
        else s.send(new DatagramPacket(d, d.length, to.getAddress(), to.getPort()));
    }

    // ------------------------------------------------------------------ answers

    private void answer(MulticastSocket s, DatagramPacket p, Inet4Address ip) throws IOException {
        byte[] d = p.getData();
        int len = p.getLength();
        if (len < 12 || (d[2] & 0x80) != 0) return;                 // not a query
        int count = u16(d, 4);
        int[] pos = {12};
        boolean legacy = p.getPort() != PORT;
        for (int i = 0; i < count && i < 64; i++) {
            Question q = new Question();
            q.name = name(d, len, pos);
            if (pos[0] + 4 > len) return;
            q.type = u16(d, pos[0]);
            q.unicast = (d[pos[0] + 2] & 0x80) != 0;
            pos[0] += 4;
            byte[] r = reply(q, ip, legacy ? u16(d, 0) : 0, legacy);
            if (r == null) continue;
            InetSocketAddress from = new InetSocketAddress(p.getAddress(), p.getPort());
            if (legacy || q.unicast) send(s, r, from);
            if (!legacy) send(s, r, null);
        }
    }

    private byte[] reply(Question q, Inet4Address ip, int id, boolean legacy) {
        Packet r = new Packet(id);
        if (legacy) r.question(q);
        boolean any = q.type == ANY;
        if (same(q.name, ENUM) && (q.type == PTR || any)) {
            for (Service v : services) r.ptr(ENUM, v.type, TTL_OTHER);
        } else if (same(q.name, host)) {
            if (q.type == A || any) r.a(ip, TTL_HOST, legacy);
            else if (q.type == AAAA) r.nsec(legacy);
            else return null;
        } else {
            for (Service v : services) {
                if (same(q.name, v.type) && (q.type == PTR || any)) {
                    r.ptr(v.type, v.instance, TTL_OTHER);
                    r.additional();
                    r.srv(v, TTL_HOST, legacy);
                    r.txt(v, TTL_OTHER, legacy);
                    r.a(ip, TTL_HOST, legacy);
                    r.nsec(legacy);
                } else if (same(q.name, v.instance)) {
                    if (q.type == SRV || any) r.srv(v, TTL_HOST, legacy);
                    if (q.type == TXT || any) r.txt(v, TTL_OTHER, legacy);
                    r.additional();
                    r.a(ip, TTL_HOST, legacy);
                }
            }
        }
        return r.answers == 0 ? null : r.bytes();
    }

    private byte[] announcement(Service v, Inet4Address ip, boolean goodbye) {
        Packet r = new Packet(0);
        r.ptr(v.type, v.instance, goodbye ? 0 : TTL_OTHER);
        r.srv(v, goodbye ? 0 : TTL_HOST, false);
        r.txt(v, goodbye ? 0 : TTL_OTHER, false);
        if (!goodbye) {
            r.a(ip, TTL_HOST, false);
            r.ptr(ENUM, v.type, TTL_OTHER);
        }
        return r.bytes();
    }

    /** Builds a response. Records are written without name compression. */
    private final class Packet {
        private final ByteArrayOutputStream b = new ByteArrayOutputStream();
        private final int id;
        private int questions, more;
        private boolean extra;
        int answers;

        Packet(int id) {
            this.id = id;
        }

        void additional() {
            extra = true;
        }

        void question(Question q) {
            name(q.name);
            u16(q.type);
            u16(1);
            questions++;
        }

        void ptr(byte[][] from, byte[][] to, int ttl) {
            head(from, PTR, false, ttl, size(to));
            name(to);
        }

        void srv(Service v, int ttl, boolean legacy) {
            head(v.instance, SRV, !legacy, ttl, 6 + size(host));
            u16(0);
            u16(0);
            u16(v.port);
            name(host);
        }

        void txt(Service v, int ttl, boolean legacy) {
            head(v.instance, TXT, !legacy, ttl, v.txt.length);
            b.write(v.txt, 0, v.txt.length);
        }

        void a(Inet4Address ip, int ttl, boolean legacy) {
            head(host, A, !legacy, ttl, 4);
            b.write(ip.getAddress(), 0, 4);
        }

        /** "This host has an A record and nothing else": saves senders waiting for IPv6. */
        void nsec(boolean legacy) {
            head(host, NSEC, !legacy, TTL_HOST, size(host) + 3);
            name(host);
            b.write(0);
            b.write(1);
            b.write(0x40);
        }

        private void head(byte[][] n, int type, boolean flush, int ttl, int len) {
            if (extra) more++;
            else answers++;
            name(n);
            u16(type);
            u16(flush ? 0x8001 : 1);
            u16(ttl >>> 16);
            u16(ttl);
            u16(len);
        }

        private void name(byte[][] n) {
            for (byte[] l : n) {
                b.write(l.length);
                b.write(l, 0, l.length);
            }
            b.write(0);
        }

        private void u16(int v) {
            b.write(v >>> 8);
            b.write(v);
        }

        byte[] bytes() {
            byte[] body = b.toByteArray();
            byte[] out = new byte[12 + body.length];
            int[] h = {id, 0x8400, questions, answers, 0, more};
            for (int i = 0; i < 6; i++) {
                out[2 * i] = (byte) (h[i] >>> 8);
                out[2 * i + 1] = (byte) h[i];
            }
            System.arraycopy(body, 0, out, 12, body.length);
            return out;
        }
    }

    // -------------------------------------------------------------------- names

    private static byte[] utf8(String s) {
        try {
            return s.getBytes("UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    private static byte[][] labels(String dotted) {
        String[] p = dotted.split("\\.");
        byte[][] r = new byte[p.length][];
        for (int i = 0; i < p.length; i++) r[i] = utf8(p[i]);
        return r;
    }

    private static int size(byte[][] n) {
        int s = 1;
        for (byte[] l : n) s += 1 + l.length;
        return s;
    }

    private static boolean same(byte[][] a, byte[][] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (a[i].length != b[i].length) return false;
            for (int k = 0; k < a[i].length; k++) {
                int x = a[i][k], y = b[i][k];
                if (x >= 'A' && x <= 'Z') x += 32;
                if (y >= 'A' && y <= 'Z') y += 32;
                if (x != y) return false;
            }
        }
        return true;
    }

    private static int u16(byte[] d, int i) {
        return (d[i] & 0xff) << 8 | d[i + 1] & 0xff;
    }

    /** Reads a possibly compressed name; pos moves past it. */
    private static byte[][] name(byte[] d, int len, int[] pos) {
        List<byte[]> out = new ArrayList<byte[]>();
        int p = pos[0];
        boolean jumped = false;
        for (int hops = 0; hops < 64; hops++) {
            if (p >= len) throw new IllegalArgumentException();
            int n = d[p] & 0xff;
            if (n == 0) {
                if (!jumped) pos[0] = p + 1;
                return out.toArray(new byte[out.size()][]);
            }
            if ((n & 0xc0) == 0xc0) {
                if (p + 1 >= len) throw new IllegalArgumentException();
                if (!jumped) pos[0] = p + 2;
                jumped = true;
                p = u16(d, p) & 0x3fff;
                continue;
            }
            if (p + 1 + n > len) throw new IllegalArgumentException();
            out.add(Arrays.copyOfRange(d, p + 1, p + 1 + n));
            p += 1 + n;
        }
        throw new IllegalArgumentException();
    }

    static String hostLabel(byte[] mac) {
        StringBuilder b = new StringBuilder("opencast-");
        for (byte x : mac) b.append(String.format(Locale.US, "%02x", x));
        return b.toString();
    }
}
