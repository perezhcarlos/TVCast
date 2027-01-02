package org.opencast.media.airplay;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;
import java.util.UUID;

/** Identity of this receiver and the values that can be tuned through the status page. */
final class Settings {
    /** RTSP; the four stream ports follow it (UDP +1 to +3, TCP +4). Moves up when another app has one. */
    static final int PORT = 7100;
    static final int PORT_STEP = 10, PORT_TRIES = 10;
    static final int HTTP_PORT = 8091;

    final String name;
    final int width, height, fps;
    /** Added to the sound's play time; positive = later. */
    final int audioDelayMs;
    /** Show only every few frames while far behind (see VideoOut). */
    final boolean skipWhenLate;
    /** Empty units after each of the first pictures; -1 = what the decoder needs (see VideoOut). */
    final int startMarkers;
    /** The Konka TV's own decoder switch: without it a picture comes out only after the next one. */
    final boolean lowLatency;
    final byte[] mac = new byte[6];
    final String pi;

    private Settings(SharedPreferences p) {
        name = p.getString("name", BuildInfo.NAME + " (OpenCast)");
        width = p.getInt("width", 1920);
        height = p.getInt("height", 1080);
        fps = p.getInt("fps", BuildInfo.FPS);
        audioDelayMs = p.getInt("audio_delay_ms", 0);
        skipWhenLate = p.getInt("skip_when_late", 1) != 0;
        startMarkers = p.getInt("start_markers", -1);
        lowLatency = p.getInt("low_latency", 1) != 0;
        String id = p.getString("device", null);
        String uuid = p.getString("pi", null);
        if (id == null || uuid == null) {
            long r = new SecureRandom().nextLong();
            id = Long.toHexString(r & 0xffffffffffL | 0x10000000000L).substring(1);
            uuid = UUID.randomUUID().toString();
            p.edit().putString("device", id).putString("pi", uuid).apply();
        }
        mac[0] = 0x02;                          // locally administered address
        for (int i = 0; i < 5; i++) mac[i + 1] = (byte) Integer.parseInt(id.substring(i * 2, i * 2 + 2), 16);
        pi = uuid;
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("airplay", Context.MODE_PRIVATE);
    }

    static Settings load(Context c) {
        return new Settings(prefs(c));
    }

    /** Puts a checked value into e. @return null, or what is wrong. */
    static String set(SharedPreferences.Editor e, String key, String value) {
        if (key.equals("name")) {
            String v = value.trim();
            if (v.isEmpty() || v.getBytes().length > 50) return "name must be 1 to 50 bytes";
            e.putString(key, v);
        } else {
            int v;
            try {
                v = Integer.parseInt(value);
            } catch (NumberFormatException x) {
                return "not a number";
            }
            int lo, hi;
            if (key.equals("width")) { lo = 640; hi = 1920; }
            else if (key.equals("height")) { lo = 360; hi = 1080; }
            else if (key.equals("fps")) { lo = 10; hi = 60; }
            else if (key.equals("audio_delay_ms")) { lo = -500; hi = 500; }
            else if (key.equals("skip_when_late")) { lo = 0; hi = 1; }
            else if (key.equals("start_markers")) { lo = -1; hi = 9; }
            else if (key.equals("low_latency")) { lo = 0; hi = 1; }
            else return "unknown setting";
            if (v < lo || v > hi) return key + " must be " + lo + " to " + hi;
            e.putInt(key, v);
        }
        return null;
    }
}
