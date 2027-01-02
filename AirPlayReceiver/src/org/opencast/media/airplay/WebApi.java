package org.opencast.media.airplay;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

import org.opencast.mediarenderer.CastService;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.Arrays;
import java.util.Locale;

/**
 * Small status and settings page on port 8091, because the TV has no ADB.
 *
 *   GET  /api/status, /api/log
 *   POST /api/set?fps=30        saves a setting and restarts the receiver
 *   POST /api/update            body: a newer APK signed with the same key; the TV asks before installing
 *
 * POST needs the header "X-OpenCast: 1" and an IP address as Host, which keeps web pages
 * that someone has open in a browser from calling it.
 */
final class WebApi {
    private static final int MAX_APK = 64 * 1024 * 1024;
    private final Context context;
    private volatile boolean running;
    private volatile ServerSocket server;
    private long deadline;                          // of the request being served

    WebApi(Context c) {
        context = c;
    }

    void start() {
        running = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    ServerSocket s = null;
                    try {
                        s = new ServerSocket();
                        s.setReuseAddress(true);
                        s.bind(new InetSocketAddress(Settings.HTTP_PORT));
                        server = s;
                        while (running) serve(s.accept());          // one at a time is enough here
                    } catch (IOException e) {
                        if (running) L.w("status page", e);
                    } finally {
                        close(s);
                    }
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "web").start();
    }

    void stop() {
        running = false;
        close(server);
    }

    private static void close(ServerSocket s) {
        try {
            if (s != null) s.close();
        } catch (IOException ignored) {
        }
    }

    private void serve(Socket s) {
        try {
            s.setSoTimeout(5000);
            deadline = System.nanoTime() + 10 * 1000000000L;
            InputStream in = new BufferedInputStream(s.getInputStream());
            String[] first = line(in).split(" ");
            int length = 0;
            boolean header = false, hostOk = false;
            for (int i = 0; i < 60; i++) {
                String h = line(in);
                if (h.isEmpty()) break;
                String l = h.toLowerCase(Locale.US);
                if (l.startsWith("content-length:")) length = Integer.parseInt(l.substring(15).trim());
                if (l.startsWith("x-opencast:")) header = true;
                if (l.startsWith("host:")) hostOk = l.substring(5).trim().matches("[0-9.]+(:[0-9]+)?");
                if (l.startsWith("expect:")) {
                    s.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".getBytes());
                }
            }
            if (first.length < 2) return;
            String path = first[1];
            if (first[0].equals("GET")) {
                if (path.equals("/api/status")) {
                    Receiver r = AirPlayService.receiver();
                    reply(s, 200, r == null ? "{\"problem\":\"" + String.valueOf(AirPlayService.problem()).replace('"', '\'') + "\"}" : r.status());
                } else if (path.equals("/api/log")) {
                    reply(s, 200, L.text());
                } else if (path.equals("/")) {
                    Receiver r = AirPlayService.receiver();
                    reply(s, 200, "OpenCast " + BuildInfo.VERSION + "\n" + CastService.status()[0] + "\n\n"
                            + (r == null ? AirPlayService.problem() : r.status().replace(",\"", "\n\"")) + "\n\n" + L.text());
                } else {
                    reply(s, 404, "not found");
                }
            } else if (first[0].equals("POST")) {
                if (!header || !hostOk) reply(s, 403, "needs the X-OpenCast header and an IP address as host");
                else if (path.startsWith("/api/set?")) set(s, path.substring(9));
                else if (path.equals("/api/update")) update(s, in, length);
                else reply(s, 404, "not found");
            } else {
                reply(s, 405, "GET or POST");
            }
        } catch (Exception e) {
            L.w("request failed", e);
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            if (c != '\r') b.write(c);
            if (System.nanoTime() > deadline) throw new IOException("request took too long");
            if (b.size() > 8192) throw new IOException("line too long");
        }
        return b.toString("UTF-8");
    }

    private static void reply(Socket s, int code, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        String type = body.startsWith("{") ? "application/json" : "text/plain";
        s.getOutputStream().write(("HTTP/1.1 " + code + " x\r\nContent-Type: " + type + "; charset=utf-8\r\n"
                + "X-Content-Type-Options: nosniff\r\nContent-Length: " + b.length
                + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        s.getOutputStream().write(b);
        s.getOutputStream().flush();
    }

    private void set(Socket s, String query) throws IOException {
        SharedPreferences.Editor e = Settings.prefs(context).edit();
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            String why = eq < 1 ? "use name=value" : Settings.set(e, kv.substring(0, eq),
                    URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
            if (why != null) {
                reply(s, 400, why);
                return;
            }
        }
        e.apply();
        L.i("settings changed: " + query);
        AirPlayService.restart();
        reply(s, 200, "ok");
    }

    @SuppressWarnings("deprecation")
    private void update(Socket s, InputStream in, int length) throws Exception {
        if (Build.VERSION.SDK_INT >= 24) {
            reply(s, 400, "only for old TVs; use adb install -r here");
            return;
        }
        if (length <= 0 || length > MAX_APK) {
            reply(s, 400, "bad size");
            return;
        }
        // A new name each time: the installer may still be showing the previous one.
        File[] old = context.getFilesDir().listFiles();
        if (old != null) {
            for (File o : old) {
                if (o.getName().startsWith("update") && System.currentTimeMillis() - o.lastModified() > 600000) o.delete();
            }
        }
        File f = new File(context.getFilesDir(), "update-" + System.nanoTime() + ".apk");
        boolean whole = false;
        deadline = System.nanoTime() + 300 * 1000000000L;
        FileOutputStream out = new FileOutputStream(f);
        try {
            byte[] buf = new byte[65536];
            int left = length;
            while (left > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, left));
                if (n < 0) throw new IOException("upload ended early");
                out.write(buf, 0, n);
                left -= n;
                if (System.nanoTime() > deadline) throw new IOException("upload took too long");
            }
            whole = true;
        } finally {
            out.close();
            if (!whole) f.delete();
        }
        PackageManager pm = context.getPackageManager();
        PackageInfo mine = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNATURES);
        PackageInfo theirs = pm.getPackageArchiveInfo(f.getPath(), PackageManager.GET_SIGNATURES);
        if (theirs == null || !mine.packageName.equals(theirs.packageName) || theirs.signatures == null
                || !Arrays.equals(mine.signatures, theirs.signatures)) {
            f.delete();
            reply(s, 400, "not an update of this app signed with the same key");
            return;
        }
        f.setReadable(true, false);
        context.startActivity(new Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.fromFile(f), "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        L.i("update to " + theirs.versionName + " offered on the screen");
        reply(s, 200, "ok: confirm the update with the remote");
    }
}
