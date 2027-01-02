package org.opencast.media.airplay;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Log to logcat and to a short buffer that the status page shows (the TV has no ADB). */
final class L {
    private static final String TAG = "OpenCast.AirPlay";
    private static final ArrayDeque<String> LINES = new ArrayDeque<String>();

    private L() {
    }

    static void i(String s) {
        Log.i(TAG, s);
        add(s);
    }

    static void w(String s, Throwable t) {
        Log.w(TAG, s, t);
        add("! " + s + (t == null ? "" : ": " + t));
    }

    private static void add(String s) {
        synchronized (LINES) {
            LINES.add(new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + "  " + s);
            while (LINES.size() > 300) LINES.poll();
        }
    }

    static String text() {
        StringBuilder b = new StringBuilder();
        synchronized (LINES) {
            for (String s : LINES) b.append(s).append('\n');
        }
        return b.toString();
    }
}
