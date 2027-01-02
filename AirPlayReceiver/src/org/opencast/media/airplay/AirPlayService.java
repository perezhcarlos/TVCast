package org.opencast.media.airplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.opencast.mediarenderer.Config;

/** Foreground service that keeps the AirPlay server and the status page running. */
public final class AirPlayService extends Service {
    private static final String CHANNEL = "receiver";
    private static final long CHECK_MS = 5000;
    private static volatile AirPlayService instance;
    /** How often DLNA took the screen. Written with HANDOVER held. */
    static volatile int casts;

    private HandlerThread thread;
    private Handler worker;
    private volatile Receiver receiver;             // replaced on the worker thread only
    private volatile String problem = "starting";
    private WebApi web;
    private MirrorServer page;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;

    static void start(Context c) {
        Intent i = new Intent(c, AirPlayService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    static Receiver receiver() {
        AirPlayService s = instance;
        return s == null ? null : s.receiver;
    }

    static String problem() {
        AirPlayService s = instance;
        return s == null ? "not running" : s.problem;
    }

    /** Ends a mirroring session because DLNA plays something now. Does not wait. Call it with HANDOVER held. */
    public static void endSession() {
        casts++;
        // Also after a session: its screen stays open for a moment, and being covered by the
        // DLNA player would end the next session.
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                Receiver.closeScreen(null);
            }
        });
        Receiver r = receiver();
        if (r == null || !r.isMirroring()) return;
        L.i("DLNA playback takes the screen");
        r.refuse();
        restart();
    }

    /** Ends any other session and gives the screen to this sender. Null when that does not work out. */
    static Receiver receiverFor(Object guest) {
        int before = casts;
        Receiver old = receiver();
        if (old != null && old.isMirroring()) {
            old.refuse();
            restart();
        } else {
            old = null;
        }
        for (int i = 0; i < 100; i++) {
            Receiver r = receiver();
            if (r != null && r != old) {
                Receiver.Start s = r.startGuest(guest, before);
                if (s == Receiver.Start.STARTED) return r;
                if (s == Receiver.Start.TAKEN) return null;         // the last one to start keeps the screen
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                break;
            }
        }
        return null;
    }

    static String pageProblem() {
        AirPlayService s = instance;
        return s == null || s.page == null ? "not running" : s.page.problem;
    }

    public static boolean isMirroring() {
        Receiver r = receiver();
        return r != null && r.isMirroring();
    }

    /** Waits until the video decoder of the last session is free. Not on the main thread. */
    public static void waitUntilReleased(long ms) throws InterruptedException {
        long end = System.nanoTime() + ms * 1000000;
        while (Receiver.usesDecoder()) {
            if (System.nanoTime() > end) {
                L.w("the mirroring session is slow to end", null);
                return;
            }
            Thread.sleep(20);
        }
    }

    /** Ends the session, if any, and starts again with the saved settings. */
    static void restart() {
        AirPlayService s = instance;
        if (s == null) return;
        s.worker.removeCallbacks(s.open);
        s.worker.post(s.open);
    }

    private final Runnable open = new Runnable() {
        @Override
        public void run() {
            close();
            if (instance != AirPlayService.this) return;
            Receiver r = new Receiver(AirPlayService.this, new Runnable() {
                @Override
                public void run() {
                    restart();
                }
            });
            receiver = r;                           // callbacks may come before start() returns
            String why;
            try {
                why = r.start();
            } catch (Throwable t) {
                L.w("start failed", t);
                why = t instanceof LinkageError ? "the AirPlay library could not be loaded" : String.valueOf(t);
            }
            problem = why;
            if (why != null) {
                L.w(why + "; trying again", null);
                receiver = null;
                r.stop();
                worker.postDelayed(this, CHECK_MS);
            }
        }
    };

    private final Runnable check = new Runnable() {
        @Override
        public void run() {
            Receiver r = receiver;
            if (r != null && r.senderGone()) {
                L.i("the sender went away");
                restart();
            } else if (r != null && !r.listening()) {
                L.w("the server stopped by itself", null);
                restart();
            }
            worker.postDelayed(this, CHECK_MS);
        }
    };

    private void close() {
        Receiver r = receiver;
        receiver = null;
        if (r != null) r.stop();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onCreate() {
        super.onCreate();
        startForeground(1, notification(this));
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            multicastLock = wifi.createMulticastLock("opencast-airplay");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "opencast-airplay");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "opencast:airplay");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        thread = new HandlerThread("airplay-service");
        thread.start();
        worker = new Handler(thread.getLooper());
        instance = this;
        web = new WebApi(this);
        page = new MirrorServer(this);
        page.start();
        web.start();
        worker.post(open);
        worker.postDelayed(check, CHECK_MS);
    }

    @Override
    public void onDestroy() {
        instance = null;
        worker.removeCallbacksAndMessages(null);
        web.stop();
        page.stop();
        worker.post(new Runnable() {
            @Override
            public void run() {
                close();
                if (multicastLock != null) multicastLock.release();
                thread.quit();
            }
        });
        if (wifiLock != null) wifiLock.release();
        if (wakeLock != null) wakeLock.release();
        super.onDestroy();
    }

    /** Both services use this one with the same id, so that there is a single notification. */
    @SuppressWarnings("deprecation")
    public static Notification notification(Context c) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Cast receiver",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(ch);
            b = new Notification.Builder(c, CHANNEL);
        } else {
            b = new Notification.Builder(c);
        }
        return b.setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(Config.FRIENDLY_NAME)
                .setContentText("Ready for mirroring and casts")
                .setContentIntent(PendingIntent.getActivity(c, 0, new Intent(c, HomeActivity.class), 0))
                .setOngoing(true)
                .build();
    }
}
