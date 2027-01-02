package org.opencast.mediarenderer;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.AudioManager;
import android.media.ExifInterface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.opencast.media.airplay.AirPlayService;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Full-screen player. Three engines: LiveTsPlayer for live MPEG-TS (mirroring),
 * the framework MediaPlayer for files and ordinary streams, and an ImageView.
 * A background probe looks at the URL first to decide which one applies.
 */
public final class PlayerActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "OpenCast.PlayerUi";
    private static final int SEEK_STEP_MS = 10000;

    private final Handler ui = new Handler();
    private FrameLayout root;
    private SurfaceView surfaceView;
    private ImageView imageView;
    private LinearLayout audioPanel;
    private TextView audioTitle;
    private TextView audioTime;
    private LinearLayout loadingPanel;
    private TextView loadingText;
    private TextView osd;
    private TextView message;

    private static volatile Thread releasing;
    private boolean surfaceReady;
    private Runnable whenSurfaceReady;
    private int loaded = -1;
    private Player.Media media;
    private MediaPlayer mp;
    private boolean mpPrepared;
    private LiveTsPlayer live;
    private Bitmap bitmap;
    private long durationMs;
    private int videoW, videoH;
    private boolean finishing;
    /** Connection of a live stream that is still waiting for the Surface. */
    private HttpURLConnection pendingLive;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        buildUi();
        Player.I.init(this);
        Player.I.attach(this);
        loadCurrent();
        closeIfNothingToShow();
    }

    /** A Stop that arrived while this screen was still opening would otherwise leave it black. */
    private void closeIfNothingToShow() {
        String state = Player.I.snapshot().state;
        boolean wanted = Player.TRANSITIONING.equals(state) || Player.PLAYING.equals(state)
                || Player.PAUSED.equals(state);
        if (!wanted && !finishing) finishPlayback();
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        loadCurrent();
        closeIfNothingToShow();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Not visible any more (HOME, another app on top): playing on would be invisible.
        if (!finishing) {
            finishing = true;
            releaseEngines();
            Player.I.detach(this, loaded);
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        releaseEngines();
        Player.I.detach(this, loaded);
        ui.removeCallbacksAndMessages(null);
    }

    // ---------------------------------------------------------------------- UI

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView text(float sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        imageView = new ImageView(this);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        imageView.setBackgroundColor(Color.BLACK);
        imageView.setVisibility(View.GONE);
        root.addView(imageView, new FrameLayout.LayoutParams(-1, -1));

        audioPanel = new LinearLayout(this);
        audioPanel.setOrientation(LinearLayout.VERTICAL);
        audioPanel.setGravity(Gravity.CENTER);
        audioPanel.setBackgroundColor(0xff0b1f3a);
        TextView note = text(96, 0xff7fd4ea);
        note.setText("\u266b");
        note.setGravity(Gravity.CENTER);
        audioPanel.addView(note);
        audioTitle = text(30, Color.WHITE);
        audioTitle.setGravity(Gravity.CENTER);
        audioTitle.setPadding(dp(60), dp(16), dp(60), dp(8));
        audioPanel.addView(audioTitle);
        audioTime = text(22, 0xffb8c7d9);
        audioTime.setGravity(Gravity.CENTER);
        audioPanel.addView(audioTime);
        audioPanel.setVisibility(View.GONE);
        root.addView(audioPanel, new FrameLayout.LayoutParams(-1, -1));

        loadingPanel = new LinearLayout(this);
        loadingPanel.setOrientation(LinearLayout.VERTICAL);
        loadingPanel.setGravity(Gravity.CENTER);
        loadingPanel.addView(new ProgressBar(this));
        loadingText = text(20, 0xffd0d8e0);
        loadingText.setGravity(Gravity.CENTER);
        loadingText.setPadding(dp(60), dp(16), dp(60), 0);
        loadingPanel.addView(loadingText);
        loadingPanel.setVisibility(View.GONE);
        root.addView(loadingPanel, new FrameLayout.LayoutParams(-1, -1));

        message = text(24, Color.WHITE);
        message.setGravity(Gravity.CENTER);
        message.setPadding(dp(80), 0, dp(80), 0);
        message.setVisibility(View.GONE);
        root.addView(message, new FrameLayout.LayoutParams(-1, -1));

        osd = text(22, Color.WHITE);
        osd.setBackgroundColor(0xb0000000);
        osd.setPadding(dp(20), dp(10), dp(20), dp(10));
        osd.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        lp.setMargins(dp(32), 0, 0, dp(32));
        root.addView(osd, lp);

        setContentView(root);
    }

    private void showOnly(View v) {
        imageView.setVisibility(v == imageView ? View.VISIBLE : View.GONE);
        audioPanel.setVisibility(v == audioPanel ? View.VISIBLE : View.GONE);
        loadingPanel.setVisibility(v == loadingPanel ? View.VISIBLE : View.GONE);
        message.setVisibility(v == message ? View.VISIBLE : View.GONE);
    }

    private final Runnable hideOsd = new Runnable() {
        @Override
        public void run() {
            osd.setVisibility(View.GONE);
        }
    };

    private void showOsd(String text, boolean sticky) {
        osd.setText(text);
        osd.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideOsd);
        if (!sticky) ui.postDelayed(hideOsd, 2500);
    }

    static String clock(long ms) {
        long s = Math.max(0, ms) / 1000;
        if (s >= 3600) return String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private String timeLine(long pos) {
        return durationMs > 0 ? clock(pos) + " / " + clock(durationMs) : clock(pos);
    }

    private void fitVideo() {
        if (videoW <= 0 || videoH <= 0) return;
        int rw = root.getWidth(), rh = root.getHeight();
        if (rw <= 0 || rh <= 0) {
            rw = getResources().getDisplayMetrics().widthPixels;
            rh = getResources().getDisplayMetrics().heightPixels;
        }
        int w = rw, h = Math.round(rw * (float) videoH / videoW);
        if (h > rh) {
            h = rh;
            w = Math.round(rh * (float) videoW / videoH);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (lp.width != w || lp.height != h) {
            lp.width = w;
            lp.height = h;
            lp.gravity = Gravity.CENTER;
            surfaceView.setLayoutParams(lp);
        }
    }

    // ----------------------------------------------------------------- surface

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        Runnable r = whenSurfaceReady;
        whenSurfaceReady = null;
        if (r != null) r.run();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        if (live != null || mp != null) releaseEngines();
    }

    private void withSurface(Runnable r) {
        if (surfaceReady) r.run();
        else whenSurfaceReady = r;
    }

    // ----------------------------------------------------- commands from Player

    /** Loads whatever Player currently wants (no-op when it is already loaded). */
    void loadCurrent() {
        final Player.Snapshot s = Player.I.snapshot();
        if (s.media == null || s.session == loaded || !Player.TRANSITIONING.equals(s.state)) return;
        releaseEngines();
        loaded = s.session;
        media = s.media;
        durationMs = 0;
        osd.setVisibility(View.GONE);
        loadingText.setText(media.title.isEmpty() ? "Loading\u2026" : media.title);
        showOnly(loadingPanel);
        final int session = s.session;
        final Player.Media m = media;
        new Thread(new Runnable() {
            @Override
            public void run() {
                probe(session, m);
            }
        }, "probe").start();
    }

    void pausePlayback() {
        if (live != null) live.setPaused(true);
        if (mp != null && mpPrepared) {
            try {
                mp.pause();
            } catch (IllegalStateException ignored) {
            }
        }
        showOsd("\u23f8  " + timeLine(Player.I.snapshot().positionMs), true);
    }

    void resumePlayback() {
        if (live != null) live.setPaused(false);
        if (mp != null && mpPrepared) {
            try {
                mp.start();
            } catch (IllegalStateException ignored) {
            }
        }
        showOsd("\u25b6  " + timeLine(Player.I.snapshot().positionMs), false);
    }

    void seekPlayback(long ms) {
        if (mp != null && mpPrepared) {
            try {
                mp.seekTo((int) ms);
            } catch (IllegalStateException ignored) {
            }
            showOsd(timeLine(ms), Player.PAUSED.equals(Player.I.snapshot().state));
        }
    }

    void finishPlayback() {
        finishing = true;
        releaseEngines();
        Player.I.detach(this, loaded);
        finish();
    }

    private boolean current(int session) {
        return session == loaded && !finishing && !isFinishing();
    }

    /** Waits until the last MediaPlayer is gone. */
    static void waitUntilReleased(long ms) {
        Thread t = releasing;
        if (t == null) return;
        try {
            t.join(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private void releaseEngines() {
        whenSurfaceReady = null;
        HttpURLConnection waiting = pendingLive;
        pendingLive = null;
        if (waiting != null) drop(waiting);
        ui.removeCallbacks(ticker);
        if (live != null) {
            LiveTsPlayer l = live;
            live = null;
            l.release();
        }
        if (mp != null) {
            final MediaPlayer m = mp;
            mp = null;
            mpPrepared = false;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        m.setDisplay(null);
                    } catch (RuntimeException ignored) {
                    }
                    try {
                        m.reset();
                    } catch (RuntimeException ignored) {
                    }
                    m.release();
                }
            }, "release");
            releasing = t;
            t.start();
            // Usually done at once. A player that waits for the network can take half a minute
            // (seen on Android 5.1); the screen must not hang that long.
            waitUntilReleased(500);
        }
        if (bitmap != null) {
            imageView.setImageDrawable(null);
            bitmap.recycle();
            bitmap = null;
        }
    }

    private void failed(final int session, final String why) {
        if (!current(session)) return;
        releaseEngines();
        Player.I.fail(session, why);
        message.setText("Cannot play this\n\n" + why);
        showOnly(message);
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (current(session)) finishPlayback();
            }
        }, 4000);
    }

    // ------------------------------------------------------------------- probe

    private static boolean isTsMime(String mime) {
        return mime.equals("video/mpeg") || mime.equals("video/mp2t") || mime.equals("video/vnd.dlna.mpeg-tts")
                || mime.equals("video/mp2p") || mime.equals("application/octet-stream") || mime.isEmpty();
    }

    private static HttpURLConnection open(String uri) throws java.io.IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(uri).openConnection();
        c.setConnectTimeout(8000);
        // Also applies to the live stream later on: a sender may go quiet for a while.
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "OpenCast/" + Config.VERSION + " (DLNA MediaRenderer)");
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Icy-MetaData", "0");
        c.setRequestProperty("Accept-Encoding", "identity");
        c.setRequestProperty("transferMode.dlna.org", "Streaming");
        return c;
    }

    /**
     * Android 4.4 reads a response body to its end on disconnect(), so probing a big
     * file with GET would download it. Asks with HEAD first: returns the kind when this
     * is a plain file for MediaPlayer, or null when a GET is needed to decide.
     */
    private static String fixedLengthKind(String uri, String hint) {
        HttpURLConnection c = null;
        try {
            c = open(uri);
            c.setReadTimeout(5000);
            c.setRequestMethod("HEAD");
            if (c.getResponseCode() != 200) return null;
            String length = c.getHeaderField("Content-Length");
            if (length == null || Long.parseLong(length.trim()) <= 0) return null;
            String type = c.getContentType();
            type = type == null ? "" : type.trim().toLowerCase(Locale.US);
            if (type.startsWith("image/")) return null;
            return type.startsWith("audio/") ? "audio" : hint;
        } catch (Exception e) {
            Log.d(TAG, "HEAD probe failed: " + e);
            return null;
        } finally {
            if (c != null) drop(c);
        }
    }

    /** disconnect() that is safe on the UI thread: on Android 4.4 it can read from the network. */
    private static void drop(final HttpURLConnection c) {
        if (Build.VERSION.SDK_INT >= 21) {
            c.disconnect();
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    c.disconnect();
                } catch (RuntimeException e) {
                    Log.d(TAG, "disconnect: " + e);
                }
            }
        }, "disconnect").start();
    }

    /** Runs off the UI thread: decides the engine, prepares what it needs, then hands over. */
    private void probe(final int session, final Player.Media m) {
        HttpURLConnection opened = null;
        try {
            AirPlayService.waitUntilReleased(5000);          // devices may have a single video decoder
            waitUntilReleased(5000);
            final String uri = m.uri;
            if (!uri.startsWith("http://") && !uri.startsWith("https://")) {
                String kind = m.kind.isEmpty() ? Media.kindFor(m.mime, uri) : m.kind;
                if ("image".equals(kind)) {
                    String path = uri.startsWith("file://") ? Uri.parse(uri).getPath() : uri;
                    showImage(session, decode(new File(path)));
                } else {
                    startMediaPlayerOnUi(session, m, kind);
                }
                return;
            }
            String hint = m.kind.isEmpty() ? Media.kindFor(m.mime, uri) : m.kind;
            String ext = Media.extension(uri);
            boolean plainFile = !hint.isEmpty() && !"image".equals(hint) && !isTsMime(m.mime)
                    || ext.equals("mp4") || ext.equals("mkv") || ext.equals("m3u8") || ext.equals("mp3")
                    || ext.equals("m4a") || ext.equals("webm") || ext.equals("mov") || ext.equals("flac");
            if (plainFile && !"image".equals(hint)) {
                startMediaPlayerOnUi(session, m, hint);
                return;
            }
            if (Build.VERSION.SDK_INT < 21 && !"image".equals(hint)) {
                String fileKind = fixedLengthKind(uri, hint);
                if (fileKind != null) {
                    startMediaPlayerOnUi(session, m, fileKind);
                    return;
                }
            }
            final HttpURLConnection c = open(uri);
            opened = c;
            int code = c.getResponseCode();
            if (code >= 400) {
                drop(c);
                throw new java.io.IOException("the sender answered HTTP " + code);
            }
            String type = c.getContentType();
            type = type == null ? "" : type.split(";")[0].trim().toLowerCase(Locale.US);
            long length = -1;
            try {
                String cl = c.getHeaderField("Content-Length");
                if (cl != null) length = Long.parseLong(cl.trim());
            } catch (NumberFormatException ignored) {
            }
            String kind = "image".equals(hint) || type.startsWith("image/") ? "image"
                    : type.startsWith("audio/") ? "audio" : hint;
            final BufferedInputStream in = new BufferedInputStream(c.getInputStream(), 64 * 1024);
            if ("image".equals(kind)) {
                File f = new File(getCacheDir(), "cast-image-" + session);
                try {
                    copy(in, f, 64L * 1024 * 1024);
                    showImage(session, decode(f));
                } finally {
                    drop(c);
                    f.delete();
                }
                return;
            }
            boolean ts = false;
            if (length < 0 && isTsMime(type) && !"audio".equals(kind)) {
                in.mark(TS_SNIFF);
                byte[] head = new byte[TS_SNIFF];
                int n = 0;
                while (n < head.length) {
                    int r = in.read(head, n, head.length - n);
                    if (r < 0) break;
                    n += r;
                }
                in.reset();
                ts = looksLikeTs(head, n);
            }
            if (!ts) {
                drop(c);
                startMediaPlayerOnUi(session, m, kind);
                return;
            }
            Log.i(TAG, "live MPEG-TS stream (" + type + "): using the low-latency player");
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (!current(session)) {
                        drop(c);
                        return;
                    }
                    pendingLive = c;
                    withSurface(new Runnable() {
                        @Override
                        public void run() {
                            pendingLive = null;
                            startLive(session, m, in, c);
                        }
                    });
                }
            });
        } catch (final Exception e) {
            Log.w(TAG, "probe failed", e);
            if (opened != null) drop(opened);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    failed(session, e.getMessage() == null ? e.toString() : e.getMessage());
                }
            });
        }
    }

    private static final int TS_SNIFF = 188 * 8;

    private static boolean looksLikeTs(byte[] b, int n) {
        for (int start = 0; start < 188 && start + 188 * 4 < n; start++) {
            if (b[start] == 0x47 && b[start + 188] == 0x47 && b[start + 376] == 0x47 && b[start + 564] == 0x47) {
                return true;
            }
        }
        return false;
    }

    private static void copy(InputStream in, File to, long max) throws java.io.IOException {
        OutputStream out = new FileOutputStream(to);
        try {
            byte[] buf = new byte[32768];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > max) throw new java.io.IOException("image is too large");
                out.write(buf, 0, n);
            }
        } finally {
            out.close();
        }
    }

    // ------------------------------------------------------------------ images

    private Bitmap decode(File f) throws java.io.IOException {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth <= 0 || o.outHeight <= 0) throw new java.io.IOException("not a picture this device can show");
        int sample = 1;
        while (o.outWidth / sample > 2600 || o.outHeight / sample > 2600) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeFile(f.getPath(), o);
        if (b == null) throw new java.io.IOException("not a picture this device can show");
        int rotate = 0;
        try {
            int orientation = new ExifInterface(f.getPath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
            if (orientation == ExifInterface.ORIENTATION_ROTATE_90) rotate = 90;
            else if (orientation == ExifInterface.ORIENTATION_ROTATE_180) rotate = 180;
            else if (orientation == ExifInterface.ORIENTATION_ROTATE_270) rotate = 270;
        } catch (Exception ignored) {
        }
        if (rotate != 0) {
            Matrix mx = new Matrix();
            mx.postRotate(rotate);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), mx, true);
            if (r != b) b.recycle();
            b = r;
        }
        return b;
    }

    private void showImage(final int session, final Bitmap b) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!current(session)) {
                    b.recycle();
                    return;
                }
                bitmap = b;
                imageView.setImageBitmap(b);
                showOnly(imageView);
                Player.I.started(session, "image", 0, false);
            }
        });
    }

    // ---------------------------------------------------------------- live TS

    private void startLive(final int session, final Player.Media m, InputStream in, final HttpURLConnection c) {
        if (!current(session)) {
            drop(c);
            return;
        }
        final Runnable close = new Runnable() {
            @Override
            public void run() {
                drop(c);
            }
        };
        live = new LiveTsPlayer(in, close, surfaceView.getHolder().getSurface(), new LiveTsPlayer.Listener() {
            @Override
            public void onLiveVideoSize(final int w, final int h) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!current(session)) return;
                        videoW = w;
                        videoH = h;
                        fitVideo();
                    }
                });
            }

            @Override
            public void onLiveStarted() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!current(session)) return;
                        showOnly(null);
                        Player.I.started(session, "video", 0, true);
                    }
                });
            }

            @Override
            public void onLiveEnded(final String error, final boolean hadPicture) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!current(session)) return;
                        if (error != null && !hadPicture) {
                            failed(session, error);
                        } else {
                            Player.I.ended(session);
                            finishPlayback();
                        }
                    }
                });
            }
        });
        live.start();
    }

    // ------------------------------------------------------------ MediaPlayer

    private void startMediaPlayerOnUi(final int session, final Player.Media m, final String kind) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!current(session)) return;
                if ("audio".equals(kind)) startMediaPlayer(session, m, kind);
                else withSurface(new Runnable() {
                    @Override
                    public void run() {
                        startMediaPlayer(session, m, kind);
                    }
                });
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void startMediaPlayer(final int session, final Player.Media m, final String kindHint) {
        if (!current(session)) return;
        try {
            final MediaPlayer p = new MediaPlayer();
            mp = p;
            mpPrepared = false;
            p.setAudioStreamType(AudioManager.STREAM_MUSIC);
            if (m.uri.startsWith("http://") || m.uri.startsWith("https://") || m.uri.startsWith("content://")) {
                p.setDataSource(this, Uri.parse(m.uri));
            } else {
                p.setDataSource(m.uri.startsWith("file://") ? Uri.parse(m.uri).getPath() : m.uri);
            }
            final boolean hasDisplay = surfaceReady && !"audio".equals(kindHint);
            if (hasDisplay) p.setDisplay(surfaceView.getHolder());
            p.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                @Override
                public void onVideoSizeChanged(MediaPlayer x, int w, int h) {
                    if (mp != p || w <= 0 || h <= 0) return;
                    videoW = w;
                    videoH = h;
                    fitVideo();
                    if (mpPrepared && hasDisplay && audioPanel.getVisibility() == View.VISIBLE) {
                        showOnly(null);
                        Player.I.isVideo(session);
                    }
                }
            });
            p.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer x) {
                    if (mp != p || !current(session)) return;
                    mpPrepared = true;
                    int d = p.getDuration();
                    durationMs = d > 0 ? d : 0;
                    boolean video = p.getVideoWidth() > 0 || hasVideoTrack(p);
                    if ("audio".equals(kindHint)) video = false;
                    if (video) {
                        if (p.getVideoWidth() > 0) {
                            videoW = p.getVideoWidth();
                            videoH = p.getVideoHeight();
                            fitVideo();
                        }
                        showOnly(null);
                    } else {
                        audioTitle.setText(m.title.isEmpty() ? Media.nameOf(m.uri) : m.title);
                        audioTime.setText(timeLine(0));
                        showOnly(audioPanel);
                    }
                    p.start();
                    Player.I.started(session, video ? "video" : "audio", durationMs, durationMs <= 0);
                    ui.removeCallbacks(ticker);
                    ui.postDelayed(ticker, 500);
                }
            });
            p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer x) {
                    if (mp != p || !current(session)) return;
                    Player.I.ended(session);
                    finishPlayback();
                }
            });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer x, int what, int extra) {
                    if (mp != p) return true;
                    failed(session, "the player reported error " + what + " / " + extra
                            + " (unsupported format or unreachable address)");
                    return true;
                }
            });
            p.setOnInfoListener(new MediaPlayer.OnInfoListener() {
                @Override
                public boolean onInfo(MediaPlayer x, int what, int extra) {
                    if (mp != p || !mpPrepared) return false;
                    if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                        showOsd("Buffering\u2026", true);
                    } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                        ui.post(hideOsd);
                    }
                    return false;
                }
            });
            p.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "MediaPlayer setup failed", e);
            failed(session, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static boolean hasVideoTrack(MediaPlayer p) {
        try {
            for (MediaPlayer.TrackInfo t : p.getTrackInfo()) {
                if (t.getTrackType() == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO) return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    /** Reports the real position twice a second while MediaPlayer is active. */
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (mp == null || !mpPrepared) return;
            try {
                long pos = mp.getCurrentPosition();
                Player.I.position(loaded, pos, durationMs);
                if (audioPanel.getVisibility() == View.VISIBLE) audioTime.setText(timeLine(pos));
            } catch (IllegalStateException ignored) {
            }
            ui.postDelayed(this, 500);
        }
    };

    // -------------------------------------------------------------------- keys

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (event.getRepeatCount() == 0) Player.I.toggle();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                Player.I.play();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                Player.I.pause();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (!Player.I.seekBy(-SEEK_STEP_MS)) showOsd("Cannot seek in this", false);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (!Player.I.seekBy(SEEK_STEP_MS)) showOsd("Cannot seek in this", false);
                return true;
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                Player.I.stop();
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }
}
