package org.opencast.mediarenderer;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Small HTTP/1.1 server: one request per connection ("Connection: close"),
 * a thread per client, request bodies exposed as a stream so that uploads
 * never sit in memory.
 */
final class HttpServer {
    private static final String TAG = "OpenCast.Http";
    static final String SERVER_HEADER = "Linux/4.9 UPnP/1.0 OpenCast/" + Config.VERSION;

    interface Handler {
        void handle(Request rq, Response rs) throws Exception;
    }

    /** Thrown by handlers to answer with a plain JSON/text error. */
    static final class HttpError extends Exception {
        final int code;

        HttpError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    static final class Request {
        String method;
        String path;
        String query = "";
        String remoteIp;
        long contentLength = -1;
        final Map<String, String> headers = new HashMap<String, String>();
        private InputStream raw;
        private OutputStream rawOut;
        private InputStream body;

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.US));
        }

        String param(String name) {
            for (String part : query.split("&")) {
                int eq = part.indexOf('=');
                String k = eq < 0 ? part : part.substring(0, eq);
                if (k.equals(name)) {
                    try {
                        return eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), "UTF-8");
                    } catch (Exception e) {
                        return null;
                    }
                }
            }
            return null;
        }

        /** Body stream; sends "100 Continue" first when the client is waiting for it. */
        InputStream body() throws IOException {
            if (body != null) return body;
            String expect = header("expect");
            if (expect != null && expect.toLowerCase(Locale.US).contains("100-continue")) {
                rawOut.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("ISO-8859-1"));
                rawOut.flush();
            }
            String te = header("transfer-encoding");
            if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
                body = new ChunkedIn(raw);
            } else {
                body = new LimitedIn(raw, Math.max(0, contentLength));
            }
            return body;
        }

        /** Reads the whole body into memory; refuses anything above max bytes. */
        byte[] bodyBytes(int max) throws IOException, HttpError {
            if (contentLength > max) throw new HttpError(413, "request body too large");
            InputStream in = body();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > max) throw new HttpError(413, "request body too large");
            }
            return out.toByteArray();
        }
    }

    static final class Response {
        private final OutputStream out;
        private final boolean headOnly;
        boolean sent;
        final Map<String, String> headers = new LinkedHashMap<String, String>();

        Response(OutputStream out, boolean headOnly) {
            this.out = out;
            this.headOnly = headOnly;
        }

        void send(int code, String contentType, byte[] body) throws IOException {
            if (sent) return;
            sent = true;
            StringBuilder sb = new StringBuilder(256);
            sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
            sb.append("Server: ").append(SERVER_HEADER).append("\r\n");
            if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n");
            sb.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            sb.append("Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes("UTF-8"));
            if (body != null && !headOnly) out.write(body);
            out.flush();
        }

        void text(int code, String contentType, String body) throws IOException {
            send(code, contentType, body.getBytes("UTF-8"));
        }

        void json(int code, String json) throws IOException {
            headers.put("Cache-Control", "no-store");
            text(code, "application/json; charset=utf-8", json);
        }
    }

    private final int port;
    private final Handler handler;
    private volatile ServerSocket server;
    private volatile boolean running;
    private final ExecutorService pool = new ThreadPoolExecutor(2, 48, 30, TimeUnit.SECONDS,
            new SynchronousQueue<Runnable>());

    /** Request line plus headers must arrive within this time, however slowly they trickle in. */
    private static final int HEAD_DEADLINE_MS = 10000;
    private static final int MAX_HEAD_BYTES = 32 * 1024;
    private static final int MAX_PER_IP = 8;
    private final ConcurrentHashMap<String, AtomicInteger> perIp = new ConcurrentHashMap<String, AtomicInteger>();

    HttpServer(int port, Handler handler) {
        this.port = port;
        this.handler = handler;
    }

    void start() throws IOException {
        ServerSocket s = new ServerSocket();
        try {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(port), 64);
        } catch (IOException e) {
            s.close();
            throw e;
        }
        server = s;
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "http-accept");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    boolean isRunning() {
        ServerSocket s = server;
        return running && s != null && !s.isClosed();
    }

    private void acceptLoop() {
        while (running) {
            final Socket c;
            try {
                c = server.accept();
            } catch (IOException e) {
                ServerSocket s = server;
                if (!running || s == null || s.isClosed()) break;
                Log.w(TAG, "accept failed: " + e);         // e.g. out of file descriptors: try again
                try {
                    Thread.sleep(500);
                } catch (InterruptedException stop) {
                    break;
                }
                continue;
            }
            final String ip = c.getInetAddress().getHostAddress();
            if (!enter(ip)) {                      // one client may not take all the workers
                closeQuietly(c);
                continue;
            }
            try {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            serve(c);
                        } finally {
                            leave(ip);
                        }
                    }
                });
            } catch (RuntimeException busy) {      // pool exhausted
                leave(ip);
                closeQuietly(c);
            }
        }
    }

    private boolean enter(String ip) {
        AtomicInteger n = perIp.get(ip);
        if (n == null) {
            AtomicInteger fresh = new AtomicInteger();
            n = perIp.putIfAbsent(ip, fresh);
            if (n == null) n = fresh;
        }
        if (n.incrementAndGet() > MAX_PER_IP) {
            n.decrementAndGet();
            return false;
        }
        return true;
    }

    private void leave(String ip) {
        AtomicInteger n = perIp.get(ip);
        if (n != null && n.decrementAndGet() <= 0) perIp.remove(ip, n);
    }

    /** Socket input with an overall deadline, used while the request head is being read. */
    private static final class DeadlineIn extends InputStream {
        private final Socket socket;
        private final InputStream in;
        private long deadline;                     // 0 = none, the plain socket timeout applies
        private long count;

        DeadlineIn(Socket socket, long deadline) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.deadline = deadline;
        }

        void headDone() throws IOException {
            deadline = 0;
            socket.setSoTimeout(30000);
        }

        private void arm() throws IOException {
            if (deadline == 0) return;
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) throw new SocketTimeoutException("request head took too long");
            socket.setSoTimeout((int) left);
        }

        @Override
        public int read() throws IOException {
            arm();
            int b = in.read();
            if (b >= 0) count++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            arm();
            int n = in.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }
    }

    private void serve(Socket c) {
        Response rs = null;
        boolean bodyExpected = false;
        try {
            c.setSoTimeout(HEAD_DEADLINE_MS);
            c.setTcpNoDelay(true);
            DeadlineIn socketIn = new DeadlineIn(c, System.currentTimeMillis() + HEAD_DEADLINE_MS);
            InputStream in = new BufferedInputStream(socketIn, 16384);
            OutputStream out = c.getOutputStream();
            Request rq = new Request();
            rq.raw = in;
            rq.rawOut = out;
            rq.remoteIp = c.getInetAddress().getHostAddress();
            String line = readLine(in);
            if (line == null || line.isEmpty()) return;
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            rq.method = parts[0].toUpperCase(Locale.US);
            String target = parts[1];
            if (target.startsWith("http://")) {            // absolute-form request target
                int slash = target.indexOf('/', 7);
                target = slash < 0 ? "/" : target.substring(slash);
            }
            int q = target.indexOf('?');
            rq.path = q < 0 ? target : target.substring(0, q);
            rq.query = q < 0 ? "" : target.substring(q + 1);
            int headBytes = line.length();
            while (true) {
                String h = readLine(in);
                if (h == null || h.isEmpty()) break;
                headBytes += h.length() + 2;
                if (headBytes > MAX_HEAD_BYTES) throw new IOException("request head too large");
                int colon = h.indexOf(':');
                if (colon > 0) {
                    rq.headers.put(h.substring(0, colon).trim().toLowerCase(Locale.US),
                            h.substring(colon + 1).trim());
                }
            }
            String cl = rq.header("content-length");
            if (cl != null) {
                try {
                    rq.contentLength = Long.parseLong(cl.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            socketIn.headDone();
            rs = new Response(out, "HEAD".equals(rq.method));
            bodyExpected = rq.contentLength > 0 || rq.header("transfer-encoding") != null;
            try {
                // A web page from somewhere else must not drive the projector through the visitor's
                // browser. Browsers name the calling page in Origin; DLNA controllers and command
                // line tools send none. Accepted: the address the client connected to, or the projector's
                // own mDNS name (a ".local" name cannot belong to a site on the internet).
                String origin = rq.header("origin");
                if (origin != null) {
                    String o = origin.trim().toLowerCase(Locale.US);
                    String own = "http://" + c.getLocalAddress().getHostAddress() + ":" + c.getLocalPort();
                    String host = rq.header("host");
                    host = host == null ? "" : host.trim().toLowerCase(Locale.US);
                    boolean mdns = host.endsWith(".local:" + c.getLocalPort()) && o.equals("http://" + host);
                    if (!o.equals(own) && !mdns) {
                        throw new HttpError(403, "requests from other web sites are not accepted");
                    }
                }
                handler.handle(rq, rs);
                if (!rs.sent) rs.json(404, Json.error("not found"));
            } catch (HttpError e) {
                if (!rs.sent) rs.json(e.code, Json.error(e.getMessage()));
            }
        } catch (IOException e) {
            Log.d(TAG, "client error: " + e);
        } catch (Exception e) {
            Log.w(TAG, "handler failed", e);
            try {
                if (rs != null && !rs.sent) rs.json(500, Json.error("internal error"));   // details stay in logcat
            } catch (IOException ignored) {
            }
        } catch (Throwable t) {                    // StackOverflowError and the like: lose the request, not the app
            Log.e(TAG, "request failed badly: " + t);
            try {
                if (rs != null && !rs.sent) rs.json(500, Json.error("internal error"));
            } catch (Throwable ignored) {
            }
        } finally {
            if (bodyExpected) drain(c);
            closeQuietly(c);
        }
    }

    /**
     * Closing a socket that still has unread request data makes the kernel send a reset, and the client
     * then reports a network error instead of our answer (for example "file too big"). So finish our side
     * first and swallow what the client is still sending, for a short while.
     */
    private static void drain(Socket c) {
        try {
            c.shutdownOutput();
            c.setSoTimeout(500);
            InputStream in = c.getInputStream();
            byte[] buf = new byte[32768];
            long until = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < until && in.read(buf) >= 0) {
                // discard
            }
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket c) {
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream sb = new ByteArrayOutputStream(128);
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (sb.size() == 0) return null;
                break;
            }
            if (b == '\n') break;
            if (b != '\r') sb.write(b);
            if (sb.size() > 8192) throw new IOException("header line too long");
        }
        return sb.toString("UTF-8");
    }

    static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 411: return "Length Required";
            case 412: return "Precondition Failed";
            case 413: return "Payload Too Large";
            case 415: return "Unsupported Media Type";
            case 500: return "Internal Server Error";
            case 503: return "Service Unavailable";
            default: return code < 400 ? "OK" : "Error";
        }
    }

    /** Stops at Content-Length so a handler can never read past its own request. */
    private static final class LimitedIn extends InputStream {
        private final InputStream in;
        private long left;

        LimitedIn(InputStream in, long length) {
            this.in = in;
            this.left = length;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b < 0) throw new EOFException("body ended early");
            left--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) throw new EOFException("body ended early");
            left -= n;
            return n;
        }
    }

    private static final class ChunkedIn extends InputStream {
        private final InputStream in;
        private long left;
        private boolean done;

        ChunkedIn(InputStream in) {
            this.in = in;
        }

        private boolean nextChunk() throws IOException {
            if (done) return false;
            String line = readLine(in);
            if (line != null && line.isEmpty()) line = readLine(in);   // CRLF after previous chunk
            if (line == null) throw new EOFException("chunked body ended early");
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi);
            try {
                left = Long.parseLong(line.trim(), 16);
            } catch (NumberFormatException e) {
                throw new IOException("bad chunk size");
            }
            if (left == 0) {
                done = true;
                while (true) {                                          // trailers
                    String t = readLine(in);
                    if (t == null || t.isEmpty()) break;
                }
                return false;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left == 0 && !nextChunk()) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) throw new EOFException("chunked body ended early");
            left -= n;
            return n;
        }
    }
}
