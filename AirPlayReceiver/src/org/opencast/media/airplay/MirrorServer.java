package org.opencast.media.airplay;

import android.content.Context;
import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Screen mirroring for everything that is not made by Apple, on https port 8443: a page that
 * shares a computer's screen from the browser, and the WebSocket (/mirror) that takes its
 * picture and sound. They go the same way as AirPlay's, through Receiver.
 *
 * A message is one type byte, the sender's time stamp (8 bytes, microseconds, big-endian) and data:
 * 1 = H.264 with start codes, a keyframe first; 2 = sound, 16-bit little-endian stereo at 44100 Hz;
 * 3 = nothing changed, still here.
 */
final class MirrorServer {
    static final int PORT = 8443;
    private static final int MAX_MESSAGE = 4 * 1024 * 1024;
    /** The page sends 4 KB of sound at a time; hundreds of these may wait to be played. */
    private static final int MAX_SOUND = 16 * 1024;
    private static final int MAX_CLIENTS = 16;

    private final Context context;
    private final AtomicInteger clients = new AtomicInteger();
    private volatile boolean running;
    private volatile ServerSocket server;
    volatile String problem = "starting";

    MirrorServer(Context c) {
        context = c;
    }

    void start() {
        running = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                serve();
            }
        }, "mirror-server").start();
    }

    void stop() {
        running = false;
        close(server);
    }

    private static void close(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }

    private static void close(Socket c) {                           // not Closeable on Android 4.4
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }

    private void serve() {
        while (running) {
            ServerSocket s = null;
            try {
                final SSLContext tls = SelfSigned.context(new File(context.getFilesDir(), "mirror.cert"));
                s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(PORT));
                server = s;
                problem = null;
                while (running) {
                    final Socket c = s.accept();
                    if (clients.incrementAndGet() > MAX_CLIENTS) {
                        clients.decrementAndGet();
                        close(c);
                        continue;
                    }
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                client(tls, c);
                            } catch (OutOfMemoryError e) {
                                L.w("no memory for this sender", e);
                            } catch (Exception e) {
                                // browsers drop connections freely; a session reports its own end
                            } finally {
                                close(c);
                                clients.decrementAndGet();
                            }
                        }
                    }, "mirror-client").start();
                }
            } catch (Exception e) {
                if (!running) break;
                problem = String.valueOf(e.getMessage());
                L.w("the page for computers cannot start; trying again", e);
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ignored) {
                }
            } finally {
                if (s != null) {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private void client(SSLContext tls, Socket raw) throws Exception {
        raw.setSoTimeout(10000);
        raw.setTcpNoDelay(true);
        SSLSocket s = (SSLSocket) tls.getSocketFactory()
                .createSocket(raw, raw.getInetAddress().getHostAddress(), raw.getPort(), true);
        s.setUseClientMode(false);
        List<String> protocols = new ArrayList<String>();
        for (String p : s.getSupportedProtocols()) {
            if (p.equals("TLSv1.2") || p.equals("TLSv1.3")) protocols.add(p);
        }
        s.setEnabledProtocols(protocols.toArray(new String[0]));
        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
        OutputStream out = s.getOutputStream();

        String[] first = line(in).split(" ");
        String host = "", origin = "", key = null;
        for (int i = 0; i < 100; i++) {
            String l = line(in);
            if (l.isEmpty()) break;
            int colon = l.indexOf(':');
            if (colon < 0) continue;
            String k = l.substring(0, colon).trim().toLowerCase(Locale.US), v = l.substring(colon + 1).trim();
            if (k.equals("host")) host = v;
            else if (k.equals("origin")) origin = v;
            else if (k.equals("sec-websocket-key")) key = v;
        }
        if (first.length < 2 || !first[0].equals("GET")) {
            reply(out, "405 Method Not Allowed", "text/plain", "GET only".getBytes("UTF-8"));
        } else if (first[1].equals("/")) {
            reply(out, "200 OK", "text/html; charset=utf-8", page());
        } else if (!first[1].equals("/mirror") || key == null) {
            reply(out, "404 Not Found", "text/plain", "not found".getBytes("UTF-8"));
        } else if (!origin.isEmpty() && !origin.equals("https://" + host)) {
            reply(out, "403 Forbidden", "text/plain", "another site".getBytes("UTF-8"));
        } else {
            byte[] accept = MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes("UTF-8"));
            raw.setSoTimeout(15000);                                // the page sends something every second
            mirror(in, out, raw, ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + Base64.encodeToString(accept, Base64.NO_WRAP) + "\r\n\r\n").getBytes("UTF-8"));
        }
    }

    private byte[] page() throws IOException {
        InputStream in = context.getAssets().open("mirror/index.html");
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            return b.toString("UTF-8").replace("{{NAME}}", html(Settings.load(context).name)).getBytes("UTF-8");
        } finally {
            in.close();
        }
    }

    private static String html(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static void reply(OutputStream out, String status, String type, byte[] body) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nX-Frame-Options: DENY\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) throw new EOFException();
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("line too long");
        }
        return b.toString("UTF-8");
    }

    // ----------------------------------------------------------------- session

    private void mirror(DataInputStream in, OutputStream out, Socket raw, byte[] welcome) throws IOException {
        Object me = new Object();
        Receiver r = AirPlayService.receiverFor(me);
        String why = "the screen is busy, try again";
        try {
            out.write(welcome);                                     // not sooner: what it sends meanwhile piles up
            out.flush();
            if (r == null) return;
            L.i("a browser mirrors its screen");
            why = "stopped on the screen";
            long base = Long.MAX_VALUE;                             // our clock minus the sender's, at best
            while (true) {
                byte[] m = message(in, out, r, me);
                if (!r.isGuest(me)) return;                         // another sender, a cast or the remote
                if (m == null) {
                    why = null;
                    return;
                }
                if (m.length < 9) continue;
                long now = System.nanoTime() / 1000, ts = 0;
                for (int i = 1; i < 9; i++) ts = ts << 8 | m[i] & 0xff;
                // the quickest message so far tells the clocks' distance; 1 us per message follows a drift
                base = Math.min(now - ts, base == Long.MAX_VALUE ? base : base + 1);
                long ptsNs = (ts + base) * 1000;
                if (m[0] == 1) {
                    byte[] d = nalUnits(m, 9);
                    if (d != null) r.guestVideo(me, d, ptsNs);
                } else if (m[0] == 2) {
                    int n = (m.length - 9) / 4 * 4;
                    if (n > MAX_SOUND) throw new IOException("too much sound in one message");
                    if (n > 0) r.guestAudio(me, Arrays.copyOfRange(m, 9, 9 + n), ptsNs);
                } else {
                    r.guestAlive(me);
                }
            }
        } catch (IOException e) {
            L.i("the browser's connection ended: " + e);
            why = null;
        } finally {
            if (r != null) r.endGuest(me);
            if (why != null) {
                try {
                    raw.setSoTimeout(1000);
                    byte[] t = why.getBytes("UTF-8");
                    byte[] p = new byte[t.length + 2];
                    p[0] = (byte) (4000 >> 8);
                    p[1] = (byte) 4000;
                    System.arraycopy(t, 0, p, 2, t.length);
                    frame(out, 8, p);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** The next whole binary message, or null when the other side closes or lost the screen. Answers pings. */
    private static byte[] message(DataInputStream in, OutputStream out, Receiver r, Object me) throws IOException {
        byte[] all = null;
        while (r.isGuest(me)) {
            int a = in.readUnsignedByte(), b = in.readUnsignedByte(), op = a & 15;
            long n = b & 127;
            if (n == 126) n = in.readUnsignedShort();
            else if (n == 127) n = in.readLong();
            if ((b & 128) == 0) throw new IOException("unmasked frame");
            if (n < 0 || n + (all == null ? 0 : all.length) > MAX_MESSAGE) throw new IOException("message too large");
            int mask = Integer.reverseBytes(in.readInt());
            byte[] d = new byte[(int) n];
            in.readFully(d);
            Native.unmask(d, mask);
            if (op == 8) return null;
            if (op == 9) frame(out, 10, d);
            if (op > 2) continue;
            if (all == null) {
                all = d;
            } else {
                int at = all.length;
                all = Arrays.copyOf(all, at + d.length);
                System.arraycopy(d, 0, all, at, d.length);
            }
            if ((a & 128) != 0) return all;
        }
        return null;
    }

    private static void frame(OutputStream out, int op, byte[] d) throws IOException {
        if (d.length > 125) return;                                 // only control frames are sent
        byte[] f = new byte[d.length + 2];
        f[0] = (byte) (0x80 | op);
        f[1] = (byte) d.length;
        System.arraycopy(d, 0, f, 2, d.length);
        out.write(f);
        out.flush();
    }

    /**
     * Encoders differ: some use short start codes or put delimiters in front. VideoOut wants
     * 00 00 00 01 everywhere and the parameter sets first. Null when nothing is left.
     */
    static byte[] nalUnits(byte[] m, int from) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(m.length + 16);
        for (int at = Native.startCode(m, from); at < m.length; ) {
            int start = at + 3, end = at = Native.startCode(m, start);
            while (end > start && m[end - 1] == 0) end--;           // zeros before a start code
            int type = end > start ? m[start] & 31 : 0;
            if (type == 1 || type == 5 || type == 7 || type == 8) {
                b.write(0);
                b.write(0);
                b.write(0);
                b.write(1);
                b.write(m, start, end - start);
            }
        }
        return b.size() == 0 ? null : b.toByteArray();
    }
}
