package org.opencast.share;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.net.Inet4Address;
import java.util.ArrayDeque;

/** Finds OpenCast screens on the network. Everything here happens on the main thread. */
final class Screens {
    interface Listener {
        void found(String name, String host);
    }

    private final Context context;
    private final NsdManager nsd;
    private NsdManager resolver;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<NsdServiceInfo> waiting = new ArrayDeque<NsdServiceInfo>();
    private NsdServiceInfo resolving;                       // old Android resolves one at a time
    private NsdManager.DiscoveryListener search;

    Screens(Context c, Listener listener) {
        context = c;
        nsd = resolver = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
        this.listener = listener;
    }

    void start() {
        if (nsd == null || search != null) return;
        search = new NsdManager.DiscoveryListener() {
            @Override
            public void onServiceFound(final NsdServiceInfo s) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        waiting.add(s);
                        next();
                    }
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo s) {
            }

            @Override
            public void onDiscoveryStarted(String type) {
            }

            @Override
            public void onDiscoveryStopped(String type) {
            }

            @Override
            public void onStartDiscoveryFailed(String type, int error) {
                Log.w("OpenCastShare", "searching failed: " + error);
            }

            @Override
            public void onStopDiscoveryFailed(String type, int error) {
            }
        };
        nsd.discoverServices("_opencast._tcp", NsdManager.PROTOCOL_DNS_SD, search);
    }

    void stop() {
        if (search == null) return;
        try {
            nsd.stopServiceDiscovery(search);
        } catch (IllegalArgumentException ignored) {        // it never started
        }
        search = null;
        waiting.clear();
    }

    @SuppressWarnings("deprecation")
    private void next() {
        if (resolving != null || waiting.isEmpty()) return;
        final NsdServiceInfo what = resolving = waiting.poll();
        main.postDelayed(new Runnable() {                   // one that was unplugged may never answer
            @Override
            public void run() {
                if (resolving != what) return;
                // The old manager stays busy with it and would refuse the next one.
                resolver = (NsdManager) context.createConfigurationContext(context.getResources().getConfiguration())
                        .getSystemService(Context.NSD_SERVICE);
                done(what, null);
            }
        }, 5000);
        resolver.resolveService(what, new NsdManager.ResolveListener() {
            @Override
            public void onServiceResolved(final NsdServiceInfo s) {
                done(what, s);
            }

            @Override
            public void onResolveFailed(NsdServiceInfo s, int error) {
                Log.w("OpenCastShare", "no address for " + s.getServiceName() + ": " + error);
                done(what, null);
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void done(final NsdServiceInfo what, final NsdServiceInfo s) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (search != null && s != null && s.getHost() instanceof Inet4Address) {
                    listener.found(s.getServiceName(), s.getHost().getHostAddress());
                }
                if (resolving != what) return;              // it was given up, or had answered
                resolving = null;
                next();
            }
        });
    }
}
