package org.opencast.mediarenderer;

import android.os.Build;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Android 4.4 can speak TLS 1.1 and 1.2 but leaves them off for clients, and most
 * servers now refuse anything older. Certificate checks are the platform's own.
 */
final class Tls12 extends SSLSocketFactory {
    private final SSLSocketFactory base;

    private Tls12(SSLSocketFactory base) {
        this.base = base;
    }

    static void enableOnOldAndroid() {
        if (Build.VERSION.SDK_INT >= 21) return;
        try {
            SSLContext c = SSLContext.getInstance("TLSv1.2");
            c.init(null, null, null);
            HttpsURLConnection.setDefaultSSLSocketFactory(new Tls12(c.getSocketFactory()));
        } catch (Exception e) {
            Log.w("OpenCast.Tls", "TLS 1.2 not available", e);
        }
    }

    private static Socket modern(Socket s) {
        if (s instanceof SSLSocket) {
            ((SSLSocket) s).setEnabledProtocols(new String[]{"TLSv1", "TLSv1.1", "TLSv1.2"});
        }
        return s;
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return base.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return base.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket() throws IOException {
        return modern(base.createSocket());
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        return modern(base.createSocket(s, host, port, autoClose));
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return modern(base.createSocket(host, port));
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
        return modern(base.createSocket(host, port, local, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return modern(base.createSocket(host, port));
    }

    @Override
    public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
        return modern(base.createSocket(host, port, local, localPort));
    }
}
