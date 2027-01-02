package org.opencast.media.airplay;

/** native/bridge.c: the AirPlay protocol (UxPlay) and the audio decoder (FFmpeg). */
final class Native {
    static {
        System.loadLibrary("opencast_airplay");
    }

    /** Called on the library's own threads. Times are System.nanoTime(), 0 when not known yet. */
    interface Callbacks {
        void onVideo(byte[] accessUnit, long ptsNs);

        /** 44.1 kHz stereo, 16 bit. */
        void onAudio(byte[] pcm, long ptsNs);

        void onMirror(boolean running);

        void onSize(int sourceW, int sourceH, int w, int h);

        void onVolume(float db);

        void onEvent(int what, int arg);
    }

    static final int EV_CONNECT = 1, EV_DISCONNECT = 2, EV_FEEDBACK = 3, EV_RESET = 4,
            EV_AUDIO_STOP = 5, EV_AUDIO_FLUSH = 6, EV_BAD_VIDEO = 7, EV_SENDER = 8;

    private Native() {
    }

    static native long create(Callbacks cb, byte[] mac, String name, String keyFile, String pi,
                              int width, int height, int fps);

    /** @return the TCP port, or -1. base is the first of 4 fixed stream ports, 0 for any. */
    static native int start(long handle, int port, int base);

    /** False once the server thread has ended by itself. */
    static native boolean listening(long handle);

    /** Ends any session and joins the library's threads; not from a callback. */
    static native void destroy(long handle);

    static native String[] txt(long handle, boolean raop);

    static native String raopName(long handle);

    // For MirrorServer: touching every byte of a stream in Java is too slow on Android 4.4.

    /** Takes the WebSocket mask off d. mask is its four bytes, the first one lowest. */
    static native void unmask(byte[] d, int mask);

    /** Index of the next 00 00 01 at or after from, or d.length. */
    static native int startCode(byte[] d, int from);
}
