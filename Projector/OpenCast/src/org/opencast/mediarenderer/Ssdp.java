package org.opencast.mediarenderer;

import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.TimeZone;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * SSDP: answers M-SEARCH and announces the renderer. The listening socket is
 * bound to 0.0.0.0:1900 with SO_REUSEADDR so it shares the port with other
 * UPnP software on the device (HappyCast); multicast datagrams reach every
 * socket that joined the group.
 */
final class Ssdp {
    private static final String TAG = "OpenCast.Ssdp";
    private static final String GROUP = "239.255.255.250";
    private static final int PORT = 1900;
    private static final int MAX_AGE = 1800;
    private static final int ALIVE_PERIOD_S = 300;

    private final String udn;
    private final int httpPort;
    private final Random random = new Random();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    private volatile boolean running;
    private volatile MulticastSocket listen;
    private volatile String joinedIp = "";
    private Thread thread;

    Ssdp(String udn, int httpPort) {
        this.udn = udn;
        this.httpPort = httpPort;
    }

    void start() {
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                listenLoop();
            }
        }, "ssdp");
        thread.setDaemon(true);
        thread.start();
        timer.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                announce("ssdp:alive");
            }
        }, ALIVE_PERIOD_S, ALIVE_PERIOD_S, TimeUnit.SECONDS);
    }

    /** Sends byebye and closes the sockets. Blocks briefly; call off the UI thread. */
    void stop() {
        if (!running) return;
        announce("ssdp:byebye");
        running = false;
        timer.shutdownNow();
        MulticastSocket s = listen;
        if (s != null) s.close();
    }

    boolean isListening() {
        MulticastSocket s = listen;
        return running && s != null && !s.isClosed() && !joinedIp.isEmpty();
    }

    /** The network came up or changed: rejoin the group on the new interface and re-announce. */
    void networkChanged() {
        if (!running) return;
        timer.execute(new Runnable() {
            @Override
            public void run() {
                String ip = Net.ip();
                if (!ip.equals(joinedIp)) {
                    Log.i(TAG, "network changed (" + joinedIp + " -> " + ip + "), rejoining");
                    MulticastSocket s = listen;
                    if (s != null) s.close();              // listenLoop reopens
                }
            }
        });
        // Twice: right after a reconnect the first datagrams are often lost.
        for (int delay : new int[]{1500, 5000}) {
            timer.schedule(new Runnable() {
                @Override
                public void run() {
                    announce("ssdp:alive");
                }
            }, delay, TimeUnit.MILLISECONDS);
        }
    }

    private List<String[]> targets() {
        List<String[]> t = new ArrayList<String[]>();
        t.add(new String[]{"upnp:rootdevice", udn + "::upnp:rootdevice"});
        t.add(new String[]{udn, udn});
        t.add(new String[]{Dlna.DEVICE_TYPE, udn + "::" + Dlna.DEVICE_TYPE});
        for (String s : Dlna.SERVICES) t.add(new String[]{s, udn + "::" + s});
        return t;
    }

    private String location(String ip) {
        return "http://" + ip + ":" + httpPort + Dlna.DESCRIPTION_PATH;
    }

    private void listenLoop() {
        byte[] buf = new byte[4096];
        while (running) {
            MulticastSocket s = null;
            try {
                NetworkInterface ni = Net.lanInterface();
                Inet4Address ip = Net.ipv4Of(ni);
                if (ip == null) {
                    joinedIp = "";
                    Thread.sleep(3000);
                    continue;
                }
                s = new MulticastSocket((SocketAddress) null);
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(PORT));
                s.setNetworkInterface(ni);
                s.joinGroup(new InetSocketAddress(InetAddress.getByName(GROUP), PORT), ni);
                listen = s;
                joinedIp = ip.getHostAddress();
                Log.i(TAG, "listening on " + ni.getName() + " " + joinedIp);
                announce("ssdp:alive");
                while (running) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    s.receive(p);
                    onDatagram(new String(p.getData(), p.getOffset(), p.getLength(), "UTF-8"),
                            p.getAddress(), p.getPort());
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                if (running) Log.w(TAG, "listener restarting: " + e);
            } finally {
                listen = null;
                if (s != null) s.close();
            }
            if (running) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
    }

    private void onDatagram(String text, final InetAddress from, final int port) {
        if (!text.startsWith("M-SEARCH")) return;
        String st = null;
        String man = null;
        int mx = 1;
        for (String line : text.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String k = line.substring(0, colon).trim().toUpperCase(Locale.US);
            String v = line.substring(colon + 1).trim();
            if (k.equals("ST")) st = v;
            else if (k.equals("MAN")) man = v;
            else if (k.equals("MX")) {
                try {
                    mx = Integer.parseInt(v);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (st == null || man == null || !man.contains("ssdp:discover")) return;
        final List<String[]> answers = new ArrayList<String[]>();
        for (String[] t : targets()) {
            if (st.equals("ssdp:all") || st.equalsIgnoreCase(t[0])) answers.add(t);
        }
        if (answers.isEmpty()) return;
        // MX is the longest the searcher waits; spread answers over it (capped) to avoid bursts.
        int window = Math.max(0, Math.min(mx, 3)) * 1000 * 2 / 5;
        int delay = window == 0 ? 0 : random.nextInt(window);
        try {
            timer.schedule(new Runnable() {
                @Override
                public void run() {
                    respond(answers, from, port);
                }
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
        }
    }

    private static String httpDate() {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        return f.format(new Date());
    }

    private void respond(List<String[]> answers, InetAddress to, int port) {
        String ip = Net.ip();
        if (ip.isEmpty()) return;
        DatagramSocket out = null;
        try {
            out = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(ip), 0));
            for (String[] t : answers) {
                String msg = "HTTP/1.1 200 OK\r\n"
                        + "CACHE-CONTROL: max-age=" + MAX_AGE + "\r\n"
                        + "DATE: " + httpDate() + "\r\n"
                        + "EXT:\r\n"
                        + "LOCATION: " + location(ip) + "\r\n"
                        + "SERVER: " + HttpServer.SERVER_HEADER + "\r\n"
                        + "ST: " + t[0] + "\r\n"
                        + "USN: " + t[1] + "\r\n"
                        + "Content-Length: 0\r\n\r\n";
                byte[] b = msg.getBytes("UTF-8");
                out.send(new DatagramPacket(b, b.length, to, port));
            }
        } catch (Exception e) {
            Log.d(TAG, "response to " + to + " failed: " + e);
        } finally {
            if (out != null) out.close();
        }
    }

    private void announce(String nts) {
        NetworkInterface ni = Net.lanInterface();
        Inet4Address addr = Net.ipv4Of(ni);
        if (addr == null) return;
        String ip = addr.getHostAddress();
        MulticastSocket out = null;
        try {
            out = new MulticastSocket(new InetSocketAddress(addr, 0));
            out.setNetworkInterface(ni);
            out.setTimeToLive(2);
            InetAddress group = InetAddress.getByName(GROUP);
            for (int round = 0; round < 2; round++) {
                for (String[] t : targets()) {
                    StringBuilder sb = new StringBuilder(320);
                    sb.append("NOTIFY * HTTP/1.1\r\nHOST: ").append(GROUP).append(':').append(PORT).append("\r\n");
                    if (nts.equals("ssdp:alive")) {
                        sb.append("CACHE-CONTROL: max-age=").append(MAX_AGE).append("\r\n")
                                .append("LOCATION: ").append(location(ip)).append("\r\n")
                                .append("SERVER: ").append(HttpServer.SERVER_HEADER).append("\r\n");
                    }
                    sb.append("NT: ").append(t[0]).append("\r\nNTS: ").append(nts)
                            .append("\r\nUSN: ").append(t[1]).append("\r\n\r\n");
                    byte[] b = sb.toString().getBytes("UTF-8");
                    out.send(new DatagramPacket(b, b.length, group, PORT));
                }
                Thread.sleep(120);
            }
        } catch (Exception e) {
            Log.d(TAG, nts + " failed: " + e);
        } finally {
            if (out != null) out.close();
        }
    }
}
