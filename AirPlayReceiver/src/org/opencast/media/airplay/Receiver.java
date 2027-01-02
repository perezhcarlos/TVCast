package org.opencast.media.airplay;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import org.opencast.mediarenderer.Player;

import java.io.File;

/**
 * One AirPlay server and its session. Library callbacks come in on the library's
 * threads; server start and stop happen on a worker thread of the service.
 */
final class Receiver implements Native.Callbacks, VideoOut.Listener {
    /** The screen, when the player is open. */
    interface Screen {
        void pictureSize(int w, int h);

        void picture();

        void close(String why);
    }

    private static final long SURFACE_WAIT_MS = 8000;
    private static final long SILENT_SENDER_MS = 20000;

    private static final Object LOCK = new Object();
    // guarded by LOCK: shared with PlayerActivity
    private static Surface surface;
    private static Screen screen;
    private static int lastW = 16, lastH = 9;
    /** The receiver whose session may have a video decoder open. */
    private static volatile Receiver decoderUser;

    private final Context context;
    private final Runnable restart;
    private final Handler main = new Handler(Looper.getMainLooper());
    final Settings settings;
    private long handle;
    private int port;
    private Mdns mdns;

    private final AudioOut audio;
    private volatile VideoOut video;
    private volatile boolean mirroring, closing;
    private volatile long lastSignMs;
    private volatile int badVideo;
    volatile int sessions;
    private boolean warnedNoSurface;
    /** Held while a session starts or ends; taken before Player.HANDOVER. */
    private final Object turn = new Object();
    /** The sender on MirrorServer that has the screen, or null. */
    private volatile Object guest;
    /** What the AirPlay sender wants, kept for after the guest. */
    private volatile float airplayDb;
    private volatile boolean resetAfterGuest;

    /** What startGuest() did. */
    enum Start {
        STARTED,
        /** This receiver is ending; ask the next one. */
        ENDING,
        /** Another sender or a cast came later and has the screen. */
        TAKEN
    }

    private final Runnable closeScreen = new Runnable() {
        @Override
        public void run() {
            if (!mirroring) closeScreen(null);
        }
    };

    Receiver(Context context, Runnable restart) {
        this.context = context;
        this.restart = restart;
        settings = Settings.load(context);
        audio = new AudioOut(settings.audioDelayMs);
    }

    /** @return null, or why it did not start. */
    String start() {
        File key = new File(context.getFilesDir(), "airplay.pem");
        handle = Native.create(this, settings.mac, settings.name, key.getPath(), settings.pi,
                settings.width, settings.height, settings.fps);
        if (handle == 0) return "the AirPlay library did not start";
        port = 0;
        for (int i = 0; i < Settings.PORT_TRIES && port <= 0; i++) {
            int base = Settings.PORT + i * Settings.PORT_STEP;
            if (Net.portsFree(base)) port = Native.start(handle, base, base + 1);
            if (port <= 0) L.i("port " + base + " or one of the next four is used by another app");
        }
        if (port <= 0) {
            Native.destroy(handle);
            handle = 0;
            return "no free ports from " + Settings.PORT + " on";
        }
        mdns = new Mdns(Mdns.hostLabel(settings.mac));
        mdns.add("_airplay", settings.name, port, Native.txt(handle, false));
        mdns.add("_raop", Native.raopName(handle), port, Native.txt(handle, true));
        mdns.add("_opencast", settings.name, MirrorServer.PORT, new String[]{"v=1"});     // for the Android phone app
        mdns.start();
        L.i("ready as \"" + settings.name + "\" on port " + port);
        return null;
    }

    void stop() {
        closing = true;
        if (mdns != null) mdns.stop();
        VideoOut v = video;
        if (v != null) v.abort();
        synchronized (LOCK) {
            LOCK.notifyAll();
        }
        if (handle != 0) Native.destroy(handle);                    // ends the library's threads
        handle = 0;
        synchronized (turn) {                                       // a guest may still be starting or ending
            v = video;
            video = null;
            if (v != null) v.release();
            audio.release();
            mirroring = false;
            if (decoderUser == this) decoderUser = null;
        }
        main.removeCallbacks(closeScreen);
        main.post(new Runnable() {
            @Override
            public void run() {
                closeScreen(null);
            }
        });
    }

    /** False when the library's server thread has ended by itself. Worker thread only. */
    boolean listening() {
        return handle != 0 && Native.listening(handle);
    }

    boolean announcing() {
        return mdns != null && mdns.isListening();
    }

    boolean isMirroring() {
        return mirroring;
    }

    /** From now on no session can start or go on here; stop() has to follow. */
    void refuse() {
        closing = true;
    }

    static boolean usesDecoder() {
        return decoderUser != null;
    }

    /** True when a session is open but its sender has said nothing for a while. */
    boolean senderGone() {
        return mirroring && System.nanoTime() / 1000000 - lastSignMs > SILENT_SENDER_MS;
    }

    // ------------------------------------------------------------------- screen

    static void setScreen(Screen s) {
        synchronized (LOCK) {
            screen = s;
            if (s != null) s.pictureSize(lastW, lastH);
        }
    }

    static void clearScreen(Screen s) {
        synchronized (LOCK) {
            if (screen == s) screen = null;
        }
    }

    static void setSurface(Surface s) {
        synchronized (LOCK) {
            surface = s;
            LOCK.notifyAll();
        }
    }

    /** Only if it is still this one: a new player may have opened before the old one is gone. */
    static void clearSurface(Surface s) {
        synchronized (LOCK) {
            if (surface == s) surface = null;
        }
    }

    static void closeScreen(String why) {
        Screen s;
        synchronized (LOCK) {
            s = screen;
        }
        if (s != null) s.close(why);
    }

    private Surface waitSurface() {
        long end = System.nanoTime() / 1000000 + SURFACE_WAIT_MS;
        synchronized (LOCK) {
            while (surface == null && !closing && mirroring) {
                long left = end - System.nanoTime() / 1000000;
                if (left <= 0) break;
                try {
                    LOCK.wait(left);
                } catch (InterruptedException e) {
                    break;
                }
            }
            return surface;
        }
    }

    // ---------------------------------------------------------------- callbacks

    /**
     * A sender that does not speak AirPlay takes the screen. Once STARTED, isGuest() tells
     * whether it still has it. casts is AirPlayService.casts from when the sender came.
     */
    Start startGuest(Object g, int casts) {
        synchronized (turn) {
            if (closing) return Start.ENDING;
            if (mirroring || casts != AirPlayService.casts) return Start.TAKEN;
            guest = g;
            audio.flush();                                          // AirPlay music has to wait
            audio.resetVolume();
            mirror(true);
            return Start.STARTED;
        }
    }

    boolean isGuest(Object g) {
        return !closing && guest == g;
    }

    void endGuest(Object g) {
        synchronized (turn) {
            if (guest != g) return;
            guest = null;
            audio.volume(airplayDb);
            if (closing) return;
            mirror(false);
            if (resetAfterGuest) restart.run();
        }
    }

    void guestVideo(Object g, byte[] d, long ptsNs) {
        VideoOut v = video;
        if (isGuest(g)) show(v, d, ptsNs);                          // asked after reading video: v is the guest's
    }

    void guestAudio(Object g, byte[] pcm, long ptsNs) {
        if (!isGuest(g)) return;
        lastSignMs = System.nanoTime() / 1000000;
        audio.packet(pcm, ptsNs);
    }

    void guestAlive(Object g) {
        if (isGuest(g)) lastSignMs = System.nanoTime() / 1000000;
    }

    @Override
    public void onMirror(boolean running) {
        synchronized (turn) {
            if (running && guest != null) {
                guest = null;
                resetAfterGuest = false;
                audio.flush();
                audio.volume(airplayDb);
            } else if (guest != null) {
                return;                                             // the end of a session that lost the screen
            }
            mirror(running);
        }
    }

    private void mirror(boolean running) {
        L.i(running ? "mirroring started" : "mirroring stopped");
        lastSignMs = System.nanoTime() / 1000000;
        if (closing) return;
        if (running) {
            synchronized (Player.HANDOVER) {                        // the last one to start gets the screen
                if (closing) return;
                mirroring = true;
                decoderUser = this;
                Player.I.stopForMirroring();
            }
            Player.I.waitUntilReleased(5000);
            if (closing) return;                                    // DLNA started again meanwhile
            sessions++;
            main.removeCallbacks(closeScreen);
            VideoOut old = video;
            VideoOut v = new VideoOut(this, audio, settings);
            video = v;
            audio.follow(v);
            if (old != null) old.release();
            warnedNoSurface = false;
            context.startActivity(new Intent(context, PlayerActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } else {
            mirroring = false;
            VideoOut v = video;
            video = null;
            audio.follow(null);
            audio.flush();
            if (v != null) v.release();
            decoderUser = null;
            main.postDelayed(closeScreen, 700);                     // a sender may reconnect at once
        }
    }

    @Override
    public void onVideo(byte[] d, long ptsNs) {
        VideoOut v = video;
        if (guest == null) show(v, d, ptsNs);
    }

    private void show(VideoOut v, byte[] d, long ptsNs) {
        lastSignMs = System.nanoTime() / 1000000;
        if (v == null || closing) return;
        Surface s = waitSurface();
        if (s == null) {
            if (!closing && !warnedNoSurface) {
                warnedNoSurface = true;
                L.w("the player did not open; ending the session", null);
                restart.run();
            }
            return;
        }
        v.feed(d, ptsNs, s);
    }

    @Override
    public void onAudio(byte[] pcm, long ptsNs) {
        if (!closing && guest == null) audio.packet(pcm, ptsNs);
    }

    @Override
    public void onSize(int sw, int sh, int w, int h) {
        L.i("sender picture " + sw + "x" + sh + ", sent as " + w + "x" + h);
    }

    @Override
    public void onVolume(float db) {
        airplayDb = db;
        if (guest == null) audio.volume(db);
    }

    @Override
    public void onEvent(int what, int arg) {
        boolean hasScreen = guest == null;                          // or an AirPlay sender plays music, unheard
        if (hasScreen) lastSignMs = System.nanoTime() / 1000000;
        switch (what) {
            case Native.EV_FEEDBACK:
                break;
            case Native.EV_SENDER:                                  // its first SETUP, before any volume
                airplayDb = 0;
                if (hasScreen) audio.resetVolume();
                break;
            case Native.EV_CONNECT:
                L.i("a sender connected");
                break;
            case Native.EV_DISCONNECT:
                L.i("a connection closed");
                break;
            case Native.EV_RESET:
                L.i("connection reset (" + arg + ")");
                if (!hasScreen) resetAfterGuest = true;
                else if (!closing) restart.run();
                break;
            case Native.EV_AUDIO_STOP:
            case Native.EV_AUDIO_FLUSH:
                if (hasScreen) audio.flush();
                break;
            case Native.EV_BAD_VIDEO:
                if (badVideo++ % 100 == 0) L.w("video could not be decrypted", null);
                break;
        }
    }

    @Override
    public void onPicture() {
        main.post(new Runnable() {
            @Override
            public void run() {
                Screen s;
                synchronized (LOCK) {
                    s = screen;
                }
                if (s != null) s.picture();
            }
        });
    }

    @Override
    public void onPictureSize(final int w, final int h) {
        main.post(new Runnable() {
            @Override
            public void run() {
                Screen s;
                synchronized (LOCK) {
                    lastW = w;
                    lastH = h;
                    s = screen;
                }
                if (s != null) s.pictureSize(w, h);
            }
        });
    }

    @Override
    public void onVideoFailed(String why) {
        if (!closing) restart.run();
    }

    // ------------------------------------------------------------------- status

    String status() {
        StringBuilder b = new StringBuilder("{");
        put(b, "version", BuildInfo.VERSION);
        put(b, "name", settings.name);
        put(b, "android", android.os.Build.VERSION.RELEASE + " " + android.os.Build.MODEL);
        num(b, "port", port);
        num(b, "announcing", announcing() ? 1 : 0);
        num(b, "mirroring", mirroring ? 1 : 0);
        num(b, "sessions", sessions);
        num(b, "badVideo", badVideo);
        num(b, "width", settings.width);
        num(b, "height", settings.height);
        num(b, "maxFps", settings.fps);
        VideoOut v = video;
        if (v != null) {
            put(b, "decoder", v.decoder);
            put(b, "sps", v.sps);
            num(b, "frames", v.frames);
            num(b, "shown", v.shown);
            num(b, "skipped", v.skipped);
            num(b, "pending", v.pending);
            num(b, "keyframes", v.keyframes);
            num(b, "biggestFrame", v.biggest);
            num(b, "fps", v.fps);
            num(b, "delayMs", v.decodeMs);
            num(b, "delayMaxMs", v.maxDecodeMs);
            num(b, "screenMinusStampMs", v.offsetUs / 1000);
        }
        num(b, "audioPackets", audio.packets);
        num(b, "audioPlayed", audio.played);
        num(b, "audioDropped", audio.dropped);
        num(b, "audioResyncs", audio.silences);
        num(b, "audioErrorMs", audio.errorMs);
        num(b, "audioLatencyMs", audio.latencyMs);
        long need = audio.neededOffsetUs();
        if (need != AudioOut.UNKNOWN) num(b, "audioNeedsMs", need / 1000);
        b.setCharAt(b.length() - 1, '}');
        return b.toString();
    }

    private static void put(StringBuilder b, String k, String v) {
        b.append('"').append(k).append("\":\"");
        for (char c : v.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\');
            b.append(c < 32 ? ' ' : c);
        }
        b.append("\",");
    }

    private static void num(StringBuilder b, String k, long v) {
        b.append('"').append(k).append("\":").append(v).append(',');
    }
}
