package org.opencast.share;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.Iterator;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * The WebSocket to the screen (wss://host:8443/mirror, see MirrorServer in the receiver). Pictures and
 * sound wait here until the network takes them. When it cannot keep up, waiting pictures are thrown
 * away and the encoder has to start over with a keyframe: what is shown stays close to live.
 */
final class Link {
    interface Listener {
        /** Pictures were dropped: send a keyframe and, when slower, fewer bits. */
        void behind();

        /** Once. why is null when the screen only closed the connection. */
        void ended(String why);
    }

    static final int PORT = 8443;
    private static final int VIDEO = 1, AUDIO = 2, ALIVE = 3;
    private static final long MAX_WAIT_US = 400000;
    /** Sound takes 1.4 Mbit/s: more of it in the queue would leave a slow network no room for pictures. */
    private static final long MAX_SOUND_WAIT_US = 200000;
    private static final long STUCK_US = 10000000, PING_US = 3000000;
    private static final byte[] PING = {(byte) 0x89, (byte) 0x80, 0, 0, 0, 0};

    private static final class Message {
        final int type;
        final long queuedUs;
        final byte[] bytes;

        Message(int type, byte[] bytes) {
            this.type = type;
            this.bytes = bytes;
            queuedUs = nowUs();
        }
    }

    private final Listener listener;
    private final ArrayDeque<Message> queue = new ArrayDeque<Message>();    // guarded by itself
    private boolean wantKey = true;                                         // guarded by queue
    private boolean closed;                                                 // guarded by queue
    private volatile Socket raw;
    private volatile long writingSince;                                     // 0 = not writing
    private SSLSocket socket;

    Link(Listener listener) {
        this.listener = listener;
    }

    static long nowUs() {
        return System.nanoTime() / 1000;
    }

    /** Connects and waits until the screen is ready to show something. */
    void open(Context c, String host) throws Exception {
        connect(c, host);
        raw.setTcpNoDelay(true);
        raw.setSoTimeout(20000);                            // the screen may have to end another session first
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[]{ANY}, new SecureRandom());
        socket = (SSLSocket) tls.getSocketFactory().createSocket(raw, host, PORT, true);
        OutputStream out = socket.getOutputStream();
        byte[] key = new byte[16];
        new SecureRandom().nextBytes(key);
        out.write(("GET /mirror HTTP/1.1\r\nHost: " + host + ":" + PORT + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + Base64.encodeToString(key, Base64.NO_WRAP)
                + "\r\n\r\n").getBytes("UTF-8"));
        out.flush();
        final DataInputStream in = new DataInputStream(socket.getInputStream());
        String first = line(in);
        if (!first.contains(" 101 ")) throw new IOException("this is not an OpenCast screen (" + first + ")");
        while (!line(in).isEmpty()) ;
        socket.setSoTimeout(20000);                         // it answers every ping
        start("link-read", new Runnable() {
            @Override
            public void run() {
                end(read(in));
            }
        });
        start("link-watch", new Runnable() {
            @Override
            public void run() {
                watch();
            }
        });
        start("link-write", new Runnable() {
            @Override
            public void run() {
                try {
                    write();
                } catch (Exception e) {
                    Log.w("OpenCastShare", "sending failed", e);
                    end("The connection to the screen was lost.");
                }
            }
        });
    }

    /** A screen that lost its power does not close the connection: writing just never ends. */
    private void watch() {
        while (true) {
            synchronized (queue) {
                if (closed) return;
            }
            long since = writingSince;
            if (since != 0 && nowUs() - since > STUCK_US) {
                end("The connection to the screen was lost.");
                return;
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void start(String name, Runnable r) {
        new Thread(r, name).start();
    }

    /**
     * The screen makes its own certificate, so there is nothing to compare it with. The
     * encryption keeps others on the network from watching; it does not prove which screen it is.
     */
    private static final X509TrustManager ANY = new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    /** Past a VPN when the phone allows it: the screen is in the home network. */
    private void connect(Context c, String host) throws IOException {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            if (k == null || k.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || !k.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !k.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue;
            try {
                connect(n.getSocketFactory().createSocket(), host);
                return;
            } catch (IOException e) {
                Log.i("OpenCastShare", "not reachable over " + n + ": " + e);
            }
        }
        connect(new Socket(), host);
    }

    private void connect(Socket s, String host) throws IOException {
        raw = s;                                            // close() may come while it connects
        try {
            synchronized (queue) {
                if (closed) throw new IOException("stopped");
            }
            s.setSendBufferSize(128 * 1024);                // what waits there cannot be taken back
            s.connect(new InetSocketAddress(host, PORT), 4000);
        } catch (IOException e) {
            close(s);
            throw e;
        }
    }

    void video(byte[] d, long ptsUs, boolean key) {
        boolean late = false;
        synchronized (queue) {
            if (closed) return;
            if (!key && oldestUs(VIDEO) > MAX_WAIT_US) {
                for (Iterator<Message> i = queue.iterator(); i.hasNext(); ) if (i.next().type == VIDEO) i.remove();
                wantKey = late = true;
            }
            if (key) wantKey = false;
            if (!wantKey) add(VIDEO, d, d.length, ptsUs);
        }
        if (late) listener.behind();
    }

    void audio(byte[] d, int n, long ptsUs) {
        synchronized (queue) {
            if (!closed && oldestUs(AUDIO) < MAX_SOUND_WAIT_US) add(AUDIO, d, n, ptsUs);
        }
    }

    private long oldestUs(int type) {
        for (Message m : queue) if (m.type == type) return nowUs() - m.queuedUs;
        return 0;
    }

    private void add(int type, byte[] d, int n, long ptsUs) {
        queue.add(new Message(type, message(type, d, n, ptsUs)));
        queue.notifyAll();
    }

    /** One binary WebSocket message. The mask is zero: TLS already hides the contents. */
    static byte[] message(int type, byte[] d, int n, long ptsUs) {
        int size = 9 + n;
        ByteBuffer b = ByteBuffer.allocate(size + 14);
        b.put((byte) 0x82);
        if (size < 126) b.put((byte) (128 | size));
        else if (size < 65536) b.put((byte) (128 | 126)).putShort((short) size);
        else b.put((byte) (128 | 127)).putLong(size);
        b.putInt(0);
        b.put((byte) type).putLong(ptsUs);
        if (n > 0) b.put(d, 0, n);
        byte[] out = new byte[b.position()];
        b.flip();
        b.get(out);
        return out;
    }

    private void write() throws IOException, InterruptedException {
        OutputStream out = socket.getOutputStream();
        long pinged = 0;
        while (true) {
            Message m;
            synchronized (queue) {
                if (queue.isEmpty() && !closed) queue.wait(900);
                if (closed) return;
                m = queue.poll();
            }
            writingSince = nowUs();
            out.write(m != null ? m.bytes : message(ALIVE, null, 0, nowUs()));
            if (nowUs() - pinged > PING_US) {
                out.write(PING);
                pinged = nowUs();
            }
            writingSince = 0;
        }
    }

    /** Waits for the end. @return what the screen says about it */
    private static String read(DataInputStream in) {
        try {
            while (true) {
                int op = in.readUnsignedByte() & 15, n = in.readUnsignedByte() & 127;
                if (n > 125) return "The screen sent something unexpected.";
                byte[] d = new byte[n];
                in.readFully(d);
                if (op != 8) continue;
                String why = n > 2 ? new String(d, 2, n - 2, "UTF-8") : "";
                if (why.startsWith("stopped")) return "Sharing ended: someone stopped it on the screen, or another device took over.";
                return why.isEmpty() ? null : "The screen says: " + why + ".";
            }
        } catch (IOException e) {
            return "The connection to the screen was lost.";
        }
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) throw new EOFException("the screen closed the connection");
            if (b.size() > 8192) throw new IOException("line too long");
            if (c != '\r') b.write(c);
        }
        return b.toString("UTF-8");
    }

    private void end(String why) {
        synchronized (queue) {
            if (closed) return;
        }
        close();
        listener.ended(why);
    }

    /** No callback after this. Any thread. */
    void close() {
        synchronized (queue) {
            closed = true;
            queue.clear();
            queue.notifyAll();
        }
        final Socket s = raw;
        if (s != null) start("link-close", new Runnable() {     // closing can touch the network
            @Override
            public void run() {
                close(s);
            }
        });
    }

    private static void close(Socket s) {
        try {
            if (s != null) s.close();
        } catch (IOException ignored) {
        }
    }
}
