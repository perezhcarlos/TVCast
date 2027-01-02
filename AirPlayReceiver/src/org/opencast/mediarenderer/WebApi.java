package org.opencast.mediarenderer;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;

import org.json.JSONObject;
import org.opencast.media.airplay.R;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;

/** Routes every HTTP request: the portal page, the JSON API, and DLNA. */
final class WebApi implements HttpServer.Handler {
    private static final String TAG = "OpenCast.Web";
    private static final String PLACEHOLDER = "<!doctype html><meta charset=\"utf-8\"><title>OpenCast</title>"
            + "<body style=\"font-family:sans-serif;margin:2em\"><h1>OpenCast</h1>"
            + "<p>The receiver is running. The web portal page is not part of this build yet; "
            + "the API (<code>/api/status</code>, <code>/api/play</code>, <code>/api/upload</code>, "
            + "<code>/api/control</code>) works.</p></body>";

    private final Context context;
    private final Dlna dlna;
    private final Player player = Player.I;

    WebApi(Context context, Dlna dlna) {
        this.context = context.getApplicationContext();
        this.dlna = dlna;
    }

    @Override
    public void handle(HttpServer.Request rq, HttpServer.Response rs) throws Exception {
        String p = rq.path;
        if ("OPTIONS".equals(rq.method)) {       // no CORS grants: the portal is served from here
            rs.headers.put("Allow", "GET, HEAD, POST, OPTIONS");
            rs.send(204, null, null);
            return;
        }
        if (p.equals("/dlna/icon.png") || p.equals("/favicon.ico")) {
            rs.headers.put("Cache-Control", "max-age=86400");
            rs.send(200, "image/png", readAll(context.getResources().openRawResource(R.drawable.icon)));
            return;
        }
        if (p.equals("/share.apk")) {            // the app for Android phones, see phone/
            rs.headers.put("Cache-Control", "no-cache");
            rs.headers.put("Content-Disposition", "attachment; filename=\"OpenCast-Share.apk\"");
            rs.send(200, "application/vnd.android.package-archive", readAll(context.getAssets().open("portal/share.apk")));
            return;
        }
        if (p.equals("/licences.txt")) {
            rs.send(200, "text/plain; charset=utf-8", readAll(context.getAssets().open("portal/licences.txt")));
            return;
        }
        if (dlna.handle(rq, rs)) return;
        boolean get = "GET".equals(rq.method) || "HEAD".equals(rq.method);
        if (p.equals("/") || p.equals("/index.html")) {
            if (!get) throw new HttpServer.HttpError(405, "use GET");
            rs.headers.put("Cache-Control", "no-cache");
            byte[] page;
            try {
                page = readAll(context.getAssets().open("portal/index.html"));
            } catch (IOException missing) {
                page = PLACEHOLDER.getBytes("UTF-8");
            }
            rs.send(200, "text/html; charset=utf-8", page);
        } else if (p.equals("/api/status")) {
            if (!get) throw new HttpServer.HttpError(405, "use GET");
            rs.json(200, status());
        } else if (p.equals("/api/play")) {
            requirePost(rq);
            rs.json(200, play(json(rq)));
        } else if (p.equals("/api/control")) {
            requirePost(rq);
            control(json(rq));
            rs.json(200, Json.ok());
        } else if (p.equals("/api/upload")) {
            requirePost(rq);
            upload(rq);
            rs.json(200, Json.ok());
        }
    }

    private static void requirePost(HttpServer.Request rq) throws HttpServer.HttpError {
        if (!"POST".equals(rq.method)) throw new HttpServer.HttpError(405, "use POST");
    }

    private static final int MAX_JSON_DEPTH = 32;

    private static JSONObject json(HttpServer.Request rq) throws Exception {
        String type = rq.header("content-type");
        type = type == null ? "" : type.split(";")[0].trim().toLowerCase(Locale.US);
        if (!type.equals("application/json")) {
            throw new HttpServer.HttpError(415, "send the request as Content-Type: application/json");
        }
        String text = new String(rq.bodyBytes(64 * 1024), "UTF-8");
        if (tooDeep(text)) throw new HttpServer.HttpError(400, "the request body is nested too deeply");
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            throw new HttpServer.HttpError(400, "the request body must be a JSON object");
        }
    }

    /** org.json parses recursively, so very deep nesting would overflow the stack. */
    static boolean tooDeep(String json) {
        int depth = 0;
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char ch = json.charAt(i);
            if (inString) {
                if (ch == '\\') i++;
                else if (ch == '"') inString = false;
            } else if (ch == '"') {
                inString = true;
            } else if (ch == '[' || ch == '{') {
                if (++depth > MAX_JSON_DEPTH) return true;
            } else if (ch == ']' || ch == '}') {
                depth--;
            }
        }
        return false;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    // ----------------------------------------------------------------- status

    private String status() throws Exception {
        Player.Snapshot s = player.snapshot();
        boolean has = s.media != null && !Player.NO_MEDIA.equals(s.state);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("state", Player.apiState(s.state));
        o.put("kind", has ? s.kind : "none");
        o.put("title", has ? (s.media.title.isEmpty() ? Media.nameOf(s.media.uri) : s.media.title) : "");
        // Uploads live in private storage: show the file name, not where it is kept.
        o.put("uri", !has ? "" : s.media.uri.startsWith("/") ? Media.nameOf(s.media.uri) : s.media.uri);
        o.put("positionMs", s.positionMs);
        o.put("durationMs", s.durationMs);
        o.put("volume", player.volume());
        o.put("muted", player.muted());
        o.put("source", has ? s.media.source : "none");
        o.put("device", Config.FRIENDLY_NAME);
        o.put("ip", Net.ip());
        o.put("version", Config.VERSION);
        o.put("live", s.live);
        o.put("delayMs", s.live ? LiveTsPlayer.lastDelayMs : 0);
        o.put("error", s.error);
        return o.toString();
    }

    // ------------------------------------------------------------------- play

    private String play(JSONObject o) throws Exception {
        String url = o.optString("url", "").trim();
        String title = o.optString("title", "").trim();
        if (url.isEmpty()) throw new HttpServer.HttpError(400, "missing \"url\"");
        String lower = url.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            throw new HttpServer.HttpError(400, "only http:// and https:// links can be played");
        }
        if (Net.isLocalOnly(url)) {
            throw new HttpServer.HttpError(400, "this link points at the " + Config.DEVICE + " itself and cannot be played");
        }
        if (Media.isYouTube(url)) {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(Media.youTubeForSmartTube(url)));
            i.setPackage(Config.SMARTTUBE_PACKAGE);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (i.resolveActivity(context.getPackageManager()) == null) {
                throw new HttpServer.HttpError(503, "SmartTube is not installed on the " + Config.DEVICE);
            }
            player.stop();
            context.startActivity(i);
            Log.i(TAG, "YouTube link handed to SmartTube: " + url);
            return "{\"ok\":true,\"handledBy\":\"smarttube\"}";
        }
        Player.Media m = new Player.Media();
        m.uri = url;
        m.title = title;
        m.kind = Media.kindFor("", url);
        m.source = "web";
        player.open(m);
        return "{\"ok\":true,\"handledBy\":\"player\"}";
    }

    // ---------------------------------------------------------------- control

    private void control(JSONObject o) throws Exception {
        String action = o.optString("action", "");
        double value = o.optDouble("value", Double.NaN);
        boolean needsValue = action.equals("seek") || action.equals("seekBy") || action.equals("volume")
                || action.equals("volumeBy") || action.equals("mute");
        if (needsValue && Double.isNaN(value)) {
            Object raw = o.opt("value");
            if (raw instanceof Boolean) value = ((Boolean) raw) ? 1 : 0;
            else throw new HttpServer.HttpError(400, "\"" + action + "\" needs a numeric \"value\"");
        }
        boolean ok = true;
        if (action.equals("pause")) ok = player.pause();
        else if (action.equals("resume")) ok = player.play();
        else if (action.equals("toggle")) player.toggle();
        else if (action.equals("stop")) player.stop();
        else if (action.equals("seek")) ok = player.seekTo((long) value);
        else if (action.equals("seekBy")) ok = player.seekBy((long) value);
        else if (action.equals("volume")) player.setVolume((int) Math.round(value));
        else if (action.equals("volumeBy")) player.setVolume(player.volume() + (int) Math.round(value));
        else if (action.equals("mute")) player.setMuted(value != 0);
        else throw new HttpServer.HttpError(400, "unknown action \"" + action + "\"");
        if (!ok) throw new HttpServer.HttpError(409, "\"" + action + "\" is not possible right now");
    }

    // ----------------------------------------------------------------- upload

    private File uploadDir() {
        File dir = new File(context.getFilesDir(), "uploads");
        if (!dir.isDirectory() && !dir.mkdirs()) Log.w(TAG, "cannot create " + dir);
        return dir;
    }

    /** Deletes all but the newest `keep` uploads (and any abandoned partial files). */
    private void prune(File dir, int keep) {
        File[] files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        int kept = 0;
        long now = System.currentTimeMillis();
        for (File f : files) {
            if (f.getName().endsWith(".part")) {
                if (now - f.lastModified() > 60000) f.delete();   // not being written any more
            } else if (++kept > keep) {
                f.delete();
            }
        }
    }

    /** Bytes promised to uploads that are still arriving, so that two of them cannot share the same free space. */
    private long reservedBytes;

    private synchronized void reserve(File dir, long bytes) throws HttpServer.HttpError {
        long free = dir.getUsableSpace() - Config.UPLOAD_RESERVE_BYTES - reservedBytes;
        if (bytes > free) {
            throw new HttpServer.HttpError(413, "the file is too big: " + (bytes >> 20)
                    + " MB, but only " + Math.max(0, free >> 20) + " MB are free on the " + Config.DEVICE);
        }
        reservedBytes += bytes;
    }

    private synchronized void release(long bytes) {
        reservedBytes -= bytes;
    }

    private void upload(HttpServer.Request rq) throws Exception {
        if (rq.header("transfer-encoding") != null) {
            throw new HttpServer.HttpError(411, "chunked uploads are not accepted; send Content-Length");
        }
        if (rq.contentLength < 0) throw new HttpServer.HttpError(411, "Content-Length is required");
        if (rq.contentLength == 0) throw new HttpServer.HttpError(400, "the file is empty");
        String name = rq.param("name");
        name = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (name.isEmpty() || name.startsWith(".")) name = "upload" + name;
        if (name.length() > 80) name = name.substring(name.length() - 80);
        String mime = rq.header("content-type");
        mime = mime == null ? "" : mime.split(";")[0].trim().toLowerCase(Locale.US);
        String kind = Media.kindFor(mime, name);

        File dir = uploadDir();
        prune(dir, Config.KEEP_UPLOADS - 1);
        final long size = rq.contentLength;
        reserve(dir, size);
        File part = null;
        File done = new File(dir, System.currentTimeMillis() + "-" + name);
        boolean complete = false;
        try {
            part = File.createTempFile("upload-", ".part", dir);     // unique even for simultaneous uploads
            InputStream in = rq.body();
            OutputStream out = new FileOutputStream(part);
            try {
                byte[] buf = new byte[64 * 1024];
                long total = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > size) throw new IOException("more data than announced");
                    out.write(buf, 0, n);
                }
                if (total != size) throw new IOException("upload interrupted");
            } finally {
                out.close();
            }
            for (int i = 1; done.exists(); i++) done = new File(dir, System.currentTimeMillis() + "-" + i + "-" + name);
            if (!part.renameTo(done)) throw new IOException("cannot store the file");
            complete = true;
        } finally {
            if (!complete && part != null) part.delete();
            release(size);
        }
        Log.i(TAG, "upload " + name + " (" + rq.contentLength + " bytes, " + mime + ") -> " + kind);
        Player.Media m = new Player.Media();
        m.uri = done.getAbsolutePath();
        m.title = name;
        m.kind = kind;
        m.mime = mime;
        m.source = "web";
        player.open(m);
    }
}
