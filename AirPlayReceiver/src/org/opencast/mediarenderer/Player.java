package org.opencast.mediarenderer;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.opencast.media.airplay.AirPlayService;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The renderer's single source of truth: what is loaded, the transport state and
 * the position. DLNA, the portal API and the remote control all go through here;
 * PlayerActivity does the actual playing and reports back.
 */
public final class Player {
    private static final String TAG = "OpenCast.Player";
    public static final Player I = new Player();
    /**
     * Held while DLNA playback or an AirPlay session claims the screen, so that the last one wins.
     * Always taken before the Player's own lock; never wait for the main thread with it.
     */
    public static final Object HANDOVER = new Object();

    static final String NO_MEDIA = "NO_MEDIA_PRESENT";
    static final String STOPPED = "STOPPED";
    static final String TRANSITIONING = "TRANSITIONING";
    static final String PLAYING = "PLAYING";
    static final String PAUSED = "PAUSED_PLAYBACK";

    interface Listener {
        /** transport = AVTransport state changed; otherwise volume/mute changed. */
        void onPlayerChanged(boolean transport);
    }

    static final class Media {
        String uri = "";
        String meta = "";
        String title = "";
        /** "video", "audio", "image" or "" when unknown. */
        String kind = "";
        String mime = "";
        /** "dlna" or "web". */
        String source = "none";
    }

    /** Immutable copy of the state for the HTTP threads. */
    static final class Snapshot {
        String state;
        String status;
        Media media;
        Media next;
        String kind;
        long positionMs;
        long durationMs;
        boolean live;
        int session;
        String error;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    private Context app;

    private String state = NO_MEDIA;
    private String status = "OK";
    private String error = "";
    private Media media;
    private Media next;
    /** What was playing when AirPlay mirroring took the screen. */
    private Media lost;
    private String kind = "none";
    private long posMs;
    private long posStamp;
    private long durMs;
    private boolean live;
    private int session;
    private PlayerActivity activity;
    private volatile int lastAudibleVolume;

    private Player() {
    }

    synchronized void init(Context context) {
        if (app == null) app = context.getApplicationContext();
    }

    void addListener(Listener l) {
        listeners.addIfAbsent(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void changed(final boolean transport) {
        for (Listener l : listeners) {
            try {
                l.onPlayerChanged(transport);
            } catch (Throwable e) {                // an Error in one listener must not undo the state change
                Log.w(TAG, "listener failed", e);
            }
        }
    }

    synchronized Snapshot snapshot() {
        Snapshot s = new Snapshot();
        s.state = state;
        s.status = status;
        s.media = media;
        s.next = next;
        s.kind = media == null ? "none" : kind;
        s.durationMs = durMs;
        s.live = live;
        s.session = session;
        s.error = error;
        long p = posMs;
        if (PLAYING.equals(state) && !"image".equals(kind)) {
            p += SystemClock.elapsedRealtime() - posStamp;
            if (durMs > 0 && p > durMs) p = durMs;
        }
        s.positionMs = Math.max(0, p);
        return s;
    }

    /** State name used by the portal API. */
    static String apiState(String dlnaState) {
        if (PLAYING.equals(dlnaState)) return "PLAYING";
        if (PAUSED.equals(dlnaState)) return "PAUSED";
        if (TRANSITIONING.equals(dlnaState)) return "LOADING";
        if (STOPPED.equals(dlnaState)) return "STOPPED";
        return "IDLE";
    }

    // ------------------------------------------------------------------ commands

    void setMedia(Media m) {
        boolean restart;
        synchronized (this) {
            media = m;
            next = null;
            kind = m.kind.isEmpty() ? "none" : m.kind;
            posMs = 0;
            durMs = 0;
            live = false;
            status = "OK";
            error = "";
            restart = PLAYING.equals(state) || TRANSITIONING.equals(state) || PAUSED.equals(state);
            if (!restart) state = STOPPED;
        }
        if (restart) startPlayback();
        else changed(true);
    }

    synchronized void setNext(Media m) {
        next = m;
    }

    /** Loads and plays in one step (portal, uploads). */
    void open(Media m) {
        synchronized (this) {
            media = m;
            next = null;
            kind = m.kind.isEmpty() ? "none" : m.kind;
            status = "OK";
            error = "";
        }
        startPlayback();
    }

    /** @return false when there is nothing to play. */
    boolean play() {
        boolean resume;
        synchronized (this) {
            if (media == null) return false;
            if (PLAYING.equals(state) || TRANSITIONING.equals(state)) return true;
            resume = PAUSED.equals(state) && activity != null;
            if (resume) {
                state = PLAYING;
                posStamp = SystemClock.elapsedRealtime();
            }
        }
        if (resume) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    PlayerActivity a = currentActivity();
                    if (a != null) a.resumePlayback();
                }
            });
            changed(true);
        } else {
            startPlayback();
        }
        return true;
    }

    private void startPlayback() {
        synchronized (HANDOVER) {
            AirPlayService.endSession();
            beginSession();
        }
        changed(true);
        openPlayer();
    }

    private void beginSession() {
        synchronized (this) {
            session++;
            state = TRANSITIONING;
            status = "OK";
            error = "";
            posMs = 0;
            durMs = 0;
            live = false;
            posStamp = SystemClock.elapsedRealtime();
        }
    }

    private void openPlayer() {
        main.post(new Runnable() {
            @Override
            public void run() {
                PlayerActivity a = currentActivity();
                if (a != null) {
                    a.loadCurrent();
                } else {
                    Intent i = new Intent(app, PlayerActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        app.startActivity(i);
                    } catch (RuntimeException e) {
                        Log.e(TAG, "cannot start player", e);
                        fail(session, "cannot open the player: " + e.getMessage());
                    }
                }
            }
        });
    }

    boolean pause() {
        synchronized (this) {
            if (PAUSED.equals(state)) return true;
            if (!PLAYING.equals(state)) return false;
            if ("image".equals(kind)) return true;
            posMs += SystemClock.elapsedRealtime() - posStamp;
            state = PAUSED;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                PlayerActivity a = currentActivity();
                if (a != null) a.pausePlayback();
            }
        });
        changed(true);
        return true;
    }

    void toggle() {
        String s;
        synchronized (this) {
            s = state;
        }
        if (PLAYING.equals(s)) pause();
        else if (PAUSED.equals(s) || STOPPED.equals(s)) play();
    }

    void stop() {
        synchronized (this) {
            if (NO_MEDIA.equals(state)) return;
            if (STOPPED.equals(state) && activity == null) return;
            session++;
            state = STOPPED;
            posMs = 0;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                PlayerActivity a = currentActivity();
                if (a != null) a.finishPlayback();
            }
        });
        changed(true);
    }

    /** AirPlay mirroring takes the screen. Call it with HANDOVER held, then waitUntilReleased(). */
    public void stopForMirroring() {
        synchronized (this) {
            if (PLAYING.equals(state) || TRANSITIONING.equals(state) || PAUSED.equals(state)) lost = media;
        }
        stop();
    }

    /** Waits until the main thread has done what stop() gave it and the decoder is free. */
    public void waitUntilReleased(long ms) {
        final CountDownLatch done = new CountDownLatch(1);
        main.post(new Runnable() {
            @Override
            public void run() {
                done.countDown();
            }
        });
        try {
            if (!done.await(ms, TimeUnit.MILLISECONDS)) Log.w(TAG, "the player is slow to stop");
            PlayerActivity.waitUntilReleased(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /**
     * True while AirPlay mirrors and the media is still what it interrupted. TVCast sends Play again by
     * itself when the TV stops; that must not take the screen back. New media may.
     */
    boolean lostToMirroring() {
        synchronized (this) {
            if (media == null || media != lost) return false;
        }
        return AirPlayService.isMirroring();
    }

    /** @return false when the current media cannot seek. */
    boolean seekTo(long ms) {
        final long target;
        synchronized (this) {
            if (media == null || live || "image".equals(kind)) return false;
            if (!PLAYING.equals(state) && !PAUSED.equals(state)) return false;
            if (durMs <= 0) return false;
            target = Math.max(0, Math.min(ms, durMs));
            posMs = target;
            posStamp = SystemClock.elapsedRealtime();
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                PlayerActivity a = currentActivity();
                if (a != null) a.seekPlayback(target);
            }
        });
        changed(true);
        return true;
    }

    boolean seekBy(long deltaMs) {
        return seekTo(snapshot().positionMs + deltaMs);
    }

    // ------------------------------------------------- reports from PlayerActivity

    private synchronized PlayerActivity currentActivity() {
        return activity;
    }

    synchronized void attach(PlayerActivity a) {
        activity = a;
    }

    /**
     * The player screen went away. Playback only counts as stopped when that screen was showing the
     * current session: a newer Play that is already on its way must not be cancelled by it.
     */
    void detach(PlayerActivity a, int shownSession) {
        boolean wasActive;
        synchronized (this) {
            if (activity != a) return;
            activity = null;
            wasActive = shownSession == session
                    && (PLAYING.equals(state) || PAUSED.equals(state) || TRANSITIONING.equals(state));
            if (wasActive) {
                session++;
                state = STOPPED;
                posMs = 0;
            }
        }
        if (wasActive) changed(true);
    }

    /** A file announced as audio turned out to have a picture. */
    void isVideo(int forSession) {
        synchronized (this) {
            if (forSession != session || "video".equals(kind)) return;
            kind = "video";
        }
        changed(true);
    }

    void started(int forSession, String actualKind, long durationMs, boolean isLive) {
        synchronized (this) {
            if (forSession != session) return;
            kind = actualKind;
            durMs = Math.max(0, durationMs);
            live = isLive;
            posMs = 0;
            posStamp = SystemClock.elapsedRealtime();
            state = PLAYING;
            status = "OK";
        }
        changed(true);
    }

    synchronized void position(int forSession, long positionMs, long durationMs) {
        if (forSession != session) return;
        posMs = positionMs;
        posStamp = SystemClock.elapsedRealtime();
        if (durationMs > 0) durMs = durationMs;
    }

    void ended(int forSession) {
        synchronized (this) {
            if (forSession != session) return;
            session++;
            state = STOPPED;
            posMs = 0;
        }
        changed(true);
    }

    void fail(int forSession, String message) {
        synchronized (this) {
            if (forSession != session) return;
            session++;
            state = STOPPED;
            status = "ERROR_OCCURRED";
            error = message == null ? "playback failed" : message;
            posMs = 0;
        }
        Log.w(TAG, "playback failed: " + message);
        changed(true);
    }

    // -------------------------------------------------------------------- volume

    private AudioManager audio() {
        return (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
    }

    /** Volume 0-100. While muted the system reports 0, so the level from before the mute is kept. */
    int volume() {
        AudioManager am = audio();
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (max <= 0) return 0;
        int v = Math.round(am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max);
        if (v == 0 && lastAudibleVolume > 0 && muted()) return lastAudibleVolume;
        if (v > 0) lastAudibleVolume = v;
        return v;
    }

    void setVolume(int percent) {
        AudioManager am = audio();
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int p = Math.max(0, Math.min(100, percent));
        int index = Math.round(p * max / 100f);
        if (p > 0 && index == 0) index = 1;
        am.setStreamVolume(AudioManager.STREAM_MUSIC, index, AudioManager.FLAG_SHOW_UI);
        changed(false);
    }

    boolean muted() {
        AudioManager am = audio();
        if (Build.VERSION.SDK_INT >= 23) return am.isStreamMute(AudioManager.STREAM_MUSIC);
        return am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0;
    }

    void setMuted(boolean mute) {
        if (mute) volume();                 // remember the level before it reads as 0
        AudioManager am = audio();
        if (Build.VERSION.SDK_INT >= 23) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    mute ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI);
        } else {
            // Before Android 6 a stream mute cannot be read back (seen on a Konka TV with 4.4.4),
            // so mute is volume 0 and unmute restores the level from before.
            if (mute) am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI);
            else if (muted() && lastAudibleVolume > 0) setVolume(lastAudibleVolume);
        }
        changed(false);
    }

    void volumeChangedExternally() {
        changed(false);
    }
}
