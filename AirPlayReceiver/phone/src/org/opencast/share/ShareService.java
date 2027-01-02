package org.opencast.share;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;

/** Shares the screen while it runs. One session; its fields belong to the main thread. */
public final class ShareService extends Service implements Link.Listener {
    static final String HOST = "host", NAME = "name", CODE = "code", DATA = "data", STOP = "org.opencast.share.STOP";
    private static final String CHANNEL = "share";

    /** What MainActivity shows. Main thread only. */
    static boolean on;
    static String message = "";
    static Runnable watcher;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private volatile Link link;
    private volatile Picture picture;
    private Sound sound;
    private volatile boolean ending;
    private boolean sizeFromSystem;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    private static void tell(boolean nowOn, String text) {
        on = nowOn;
        message = text;
        if (watcher != null) watcher.run();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    @Override
    public int onStartCommand(Intent i, int flags, int id) {
        if (i == null || STOP.equals(i.getAction())) {
            finish("Sharing has ended.");
            return START_NOT_STICKY;
        }
        final String host = i.getStringExtra(HOST), name = i.getStringExtra(NAME);
        Notification n = notification(name);
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(1, n);
        if (projection != null) return START_NOT_STICKY;
        @SuppressWarnings("deprecation") Intent data = i.getParcelableExtra(DATA);
        try {
            projection = ((MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE))
                    .getMediaProjection(i.getIntExtra(CODE, 0), data);
        } catch (RuntimeException e) {
            Log.w("OpenCastShare", "no permission", e);
        }
        if (projection == null) {
            finish("Android did not allow sharing. Try again.");
            return START_NOT_STICKY;
        }
        projection.registerCallback(stopped, main);
        wake = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "opencast:share");
        wake.acquire();
        wifi = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE))
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "opencast-share");
        wifi.acquire();
        tell(true, "Connecting to " + name + "\u2026");
        final Link l = link = new Link(this);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    l.open(ShareService.this, host);
                } catch (Exception e) {
                    Log.w("OpenCastShare", "cannot connect", e);
                    l.close();
                    ended("Cannot reach " + name + ". Check that it is on and that the phone uses the same Wi-Fi."
                            + " With a VPN, allow local network access in the VPN app.");
                    return;
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!ending) share(name);
                    }
                });
            }
        }, "connect").start();
        return START_NOT_STICKY;
    }

    private final MediaProjection.Callback stopped = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            finish("Sharing has ended.");
        }

        @Override
        public void onCapturedContentResize(int w, int h) {     // Android 14 and later
            sizeFromSystem = true;
            if (picture != null) picture.size(w, h);
        }
    };

    private final DisplayManager.DisplayListener turned = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int id) {
        }

        @Override
        public void onDisplayRemoved(int id) {
        }

        @Override
        public void onDisplayChanged(int id) {
            if (id != Display.DEFAULT_DISPLAY || sizeFromSystem || picture == null) return;
            DisplayMetrics m = screen();
            picture.size(m.widthPixels, m.heightPixels);
        }
    };

    @SuppressWarnings("deprecation")
    private DisplayMetrics screen() {
        DisplayMetrics m = new DisplayMetrics();
        ((DisplayManager) getSystemService(DISPLAY_SERVICE)).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m);
        return m;
    }

    private void share(final String name) {
        DisplayMetrics m = screen();
        final Picture p = picture = new Picture(projection, link, m.widthPixels, m.heightPixels, m.densityDpi);
        ((DisplayManager) getSystemService(DISPLAY_SERVICE)).registerDisplayListener(turned, main);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    p.run();
                } catch (RuntimeException e) {
                    Log.w("OpenCastShare", "picture failed", e);
                    ended("This phone could not encode its screen.");
                } finally {
                    p.release();
                }
            }
        }, "picture").start();

        String about;
        if (Build.VERSION.SDK_INT < 29) {
            about = "Without sound: that needs Android 10 or later.";
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            about = "Without sound: you did not allow audio recording.";
        } else {
            try {
                sound = new Sound(projection, link, new Runnable() {
                    @Override
                    public void run() {
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!ending) tell(true, "Sharing to " + name + ". The sound stopped working; stop and share again to get it back.");
                            }
                        });
                    }
                });
                new Thread(sound, "sound").start();
                about = "With sound, as far as the app you are using allows it. The phone plays it too: turn its volume down.";
            } catch (RuntimeException e) {
                Log.w("OpenCastShare", "no sound", e);
                about = "Without sound: this phone does not allow it.";
            }
        }
        tell(true, "Sharing to " + name + ". " + about);
    }

    @Override
    public void behind() {
        Picture p = picture;
        if (p != null) p.behind();
    }

    /** Any thread. */
    @Override
    public void ended(final String why) {
        main.post(new Runnable() {
            @Override
            public void run() {
                finish(why == null ? "Sharing has ended." : why);
            }
        });
    }

    private void finish(String why) {
        if (ending) return;
        ending = true;
        end();
        tell(false, why);
        stopSelf();
    }

    private void end() {
        if (link != null) link.close();
        if (picture != null) {
            picture.stop();
            ((DisplayManager) getSystemService(DISPLAY_SERVICE)).unregisterDisplayListener(turned);
        }
        if (sound != null) sound.stop();
        if (projection != null) {
            projection.unregisterCallback(stopped);
            projection.stop();
        }
        if (wake != null) wake.release();
        if (wifi != null) wifi.release();
    }

    @Override
    public void onDestroy() {
        finish("Sharing has ended.");
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private Notification notification(String name) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(
                    new NotificationChannel(CHANNEL, "Sharing", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        int f = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        return b.setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Sharing this screen to " + name)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), f))
                .addAction(0, "Stop", PendingIntent.getService(this, 0, new Intent(this, ShareService.class).setAction(STOP), f))
                .setOngoing(true)
                .build();
    }
}
