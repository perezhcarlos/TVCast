package org.opencast.mediarenderer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.IOException;
import java.util.UUID;

/**
 * Foreground service that keeps the receiver alive: the HTTP server (DLNA and
 * portal), SSDP discovery, and the locks they need. Started at boot and
 * whenever the app is opened.
 */
public final class CastService extends Service {
    private static final String TAG = "OpenCast.Service";
    private static final String CHANNEL = "receiver";
    private static volatile CastService instance;

    private final Handler handler = new Handler();
    private HttpServer http;
    private Ssdp ssdp;
    private Dlna dlna;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;
    private volatile String httpError = "";

    static void start(Context context) {
        Intent i = new Intent(context, CastService.class);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i);
        else context.startService(i);
    }

    /** One line per component for the home screen; null when the service is not running. */
    static String[] status() {
        CastService s = instance;
        if (s == null) return null;
        boolean web = s.http != null && s.http.isRunning();
        boolean disc = s.ssdp != null && s.ssdp.isListening();
        return new String[]{
                web ? "Web page and DLNA: running"
                        : "Web page and DLNA: NOT running" + (s.httpError.isEmpty() ? "" : " (" + s.httpError + ")"),
                disc ? "Discovery: running" : "Discovery: waiting for the network"};
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ConnectivityManager.CONNECTIVITY_ACTION.equals(action)
                    || WifiManager.NETWORK_STATE_CHANGED_ACTION.equals(action)) {
                if (ssdp != null) ssdp.networkChanged();
            } else if ("android.media.VOLUME_CHANGED_ACTION".equals(action)
                    || "android.media.STREAM_MUTE_CHANGED_ACTION".equals(action)) {
                Player.I.volumeChangedExternally();
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onCreate() {
        super.onCreate();
        Tls12.enableOnOldAndroid();
        Player.I.init(this);
        startForeground(1, notification());

        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            multicastLock = wifi.createMulticastLock("opencast-ssdp");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
            // Keeps Wi-Fi out of power save: matters for mirroring latency.
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "opencast");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "opencast:receiver");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }

        SharedPreferences prefs = getSharedPreferences("opencast", MODE_PRIVATE);
        String uuid = prefs.getString("uuid", null);
        if (uuid == null) {
            uuid = UUID.randomUUID().toString();
            prefs.edit().putString("uuid", uuid).apply();
        }
        dlna = new Dlna(uuid);
        http = new HttpServer(Config.HTTP_PORT, new WebApi(this, dlna));
        startHttp();
        ssdp = new Ssdp(dlna.udn(), Config.HTTP_PORT);
        ssdp.start();

        IntentFilter f = new IntentFilter();
        f.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
        f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        f.addAction("android.media.VOLUME_CHANGED_ACTION");
        f.addAction("android.media.STREAM_MUTE_CHANGED_ACTION");
        registerReceiver(receiver, f);
        instance = this;
        Log.i(TAG, "started, uuid " + uuid);
    }

    /** Binds the port, retrying while something else still holds it. */
    private void startHttp() {
        try {
            http.start();
            httpError = "";
        } catch (IOException e) {
            httpError = String.valueOf(e.getMessage());
            Log.w(TAG, "port " + Config.HTTP_PORT + " not available yet: " + e);
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (instance == CastService.this) startHttp();
                }
            }, 5000);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        instance = null;
        handler.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(receiver);
        } catch (RuntimeException ignored) {
        }
        final Ssdp s = ssdp;
        final Dlna d = dlna;
        final HttpServer h = http;
        final WifiManager.MulticastLock ml = multicastLock;
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (s != null) s.stop();                // sends ssdp:byebye first
                if (h != null) h.stop();
                if (d != null) d.shutdown();
                if (ml != null && ml.isHeld()) ml.release();
            }
        }, "shutdown").start();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private Notification notification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Cast receiver", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, HomeActivity.class), 0);
        return b.setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(Config.FRIENDLY_NAME)
                .setContentText("Ready to receive casts")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }
}
