package org.opencast.media.airplay;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * H.264 to the screen with as little delay as the decoder allows.
 *
 * An AirPlay sender sends one keyframe at the start (and when the picture size
 * changes) and none after that, so a frame must never be dropped before the decoder:
 * when the decoder is busy, feed() waits and TCP slows the sender down. Frames that
 * are already late are decoded but not shown, which lets the decoder catch up.
 *
 * feed() runs on the sender's thread, output on "video-out". Any thread may release().
 */
final class VideoOut {
    interface Listener {
        void onPicture();

        void onPictureSize(int w, int h);

        void onVideoFailed(String why);
    }

    private static final long JITTER_WINDOW_US = 250000;
    private static final long LATE_US = 120000;
    /** At most this much is added to the picture's delay to wait for the sound. */
    private static final long MAX_HOLD_US = 150000;
    /** Sound may trail the picture by this much without being noticed. */
    private static final long SOUND_MAY_TRAIL_US = 45000;

    private final Listener listener;
    private final boolean skipWhenLate;
    private final int startMarkers;
    private final boolean lowLatency;
    private final AudioOut audio;

    private volatile boolean running = true;
    /** Held while the codec is opened, fed or closed, so that none is closed in use or left behind. */
    private final Object codecLock = new Object();
    private volatile MediaCodec codec;
    private Thread out;
    private int width, height;
    private int sinceOpen;

    private final long[] statPts = new long[128];
    private final long[] statArrival = new long[128];
    private int statHead;
    private long lastPtsUs;

    // what the status page shows
    volatile int frames, shown, skipped, fps, decodeMs, maxDecodeMs, pending, keyframes, biggest;
    volatile long offsetUs;             // screen time minus the sender's time stamp
    volatile boolean offsetKnown;
    private volatile long firstFedMs;
    volatile String decoder = "", sps = "";

    VideoOut(Listener listener, AudioOut audio, Settings settings) {
        this.listener = listener;
        this.audio = audio;
        skipWhenLate = settings.skipWhenLate;
        startMarkers = settings.startMarkers;
        lowLatency = settings.lowLatency;
    }

    /** The sender sent its first picture a while ago and the delay is still unknown: nothing moves. */
    boolean isStill() {
        long t = firstFedMs;
        return t != 0 && System.nanoTime() / 1000000 - t > 700;
    }

    /** Unblocks feed(); then release() may be called. */
    void abort() {
        running = false;
    }

    void release() {
        running = false;                                            // feed() notices within 10 ms
        synchronized (codecLock) {
            closeCodec();
        }
    }

    private void closeCodec() {
        MediaCodec c = codec;
        codec = null;
        Thread t = out;
        out = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(1500);
            } catch (InterruptedException ignored) {
            }
        }
        if (c == null) return;
        try {
            c.stop();
        } catch (RuntimeException ignored) {
        }
        try {
            c.release();
        } catch (RuntimeException ignored) {
        }
        pending = 0;
    }

    void feed(byte[] d, long ptsNs, Surface surface) {
        synchronized (codecLock) {
            if (running) decode(d, ptsNs, surface);
        }
    }

    private void decode(byte[] d, long ptsNs, Surface surface) {
        long arrived = System.nanoTime() / 1000;
        long ptsUs = ptsNs > 0 ? ptsNs / 1000 : arrived;
        if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1;              // some decoders need rising times
        lastPtsUs = ptsUs;
        biggest = Math.max(biggest, d.length);
        try {
            int[] s = parameterSets(d);
            if (s != null) {
                keyframes++;
                int[] dim = H264.dimensions(d, s[0], s[1]);
                int w = dim == null ? 1920 : dim[0], h = dim == null ? 1080 : dim[1];
                if (codec == null || w != width || h != height) {
                    closeCodec();
                    if (!running) return;
                    open(d, s, w, h, surface);
                }
            }
            if (codec == null) return;                              // nothing to start from yet
            queue(d, ptsUs, arrived);
            if (sinceOpen < 3) {
                sinceOpen++;
                for (int i = 0; i < markers(); i++) marker(ptsUs);
            }
            if (frames++ == 0) firstFedMs = System.nanoTime() / 1000000;
        } catch (Exception e) {
            if (!running) return;
            L.w("video decoder failed", e);
            running = false;
            listener.onVideoFailed(String.valueOf(e.getMessage()));
        }
    }

    /** An access unit delimiter: no picture, no effect on the ones that follow. */
    private static final byte[] MARKER = {0, 0, 0, 1, 9, (byte) 0xf0};

    /**
     * The projector's decoder shows nothing until it has been given several buffers, and a
     * screen on which nothing moves is a single picture. Empty units get it going. Only
     * there: others can stop working after them (the one of the Android 14 emulator does).
     */
    private int markers() {
        return startMarkers >= 0 ? startMarkers : decoder.toLowerCase(Locale.US).startsWith("omx.hisi") ? 5 : 0;
    }

    private void marker(long ptsUs) {
        while (running) {
            MediaCodec c = codec;
            if (c == null) return;
            int idx = c.dequeueInputBuffer(10000);
            if (idx < 0) continue;
            ByteBuffer b = input(c, idx);
            b.clear();
            b.put(MARKER);
            c.queueInputBuffer(idx, 0, MARKER.length, ptsUs, 0);
            return;
        }
    }

    private void queue(byte[] d, long ptsUs, long arrived) throws IOException {
        int from = 0;
        while (running && from < d.length) {
            MediaCodec c = codec;
            if (c == null) return;
            int idx = c.dequeueInputBuffer(10000);
            if (idx < 0) continue;
            ByteBuffer b = input(c, idx);
            int to = d.length;
            if (to - from > b.capacity()) {                         // split between NAL units
                to = from;
                int next;
                while ((next = startCode(d, to + 4)) >= 0 && next - from <= b.capacity()) to = next;
                if (to == from) {
                    c.queueInputBuffer(idx, 0, 0, ptsUs, 0);
                    throw new IOException("a picture of " + d.length + " bytes does not fit the decoder input ("
                            + b.capacity() + ")");
                }
            }
            b.clear();
            b.put(d, from, to - from);
            if (from == 0) {
                synchronized (statPts) {
                    statPts[statHead] = ptsUs;
                    statArrival[statHead] = arrived;
                    statHead = (statHead + 1) % statPts.length;
                    pending++;
                }
            }
            c.queueInputBuffer(idx, 0, to - from, ptsUs, 0);
            from = to;
        }
    }

    @SuppressWarnings("deprecation")
    private static ByteBuffer input(MediaCodec c, int idx) {
        return Build.VERSION.SDK_INT >= 21 ? c.getInputBuffer(idx) : c.getInputBuffers()[idx];
    }

    /** Index of the next 00 00 00 01 at or after from, or -1. */
    static int startCode(byte[] d, int from) {
        for (int i = from; i + 4 <= d.length; i++) {
            if (d[i + 3] == 1 && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0) return i;
        }
        return -1;
    }

    /** {spsStart, spsEnd, ppsStart, ppsEnd} without start codes, or null. They are always in front. */
    static int[] parameterSets(byte[] d) {
        if (d.length < 5 || (d[4] & 0x1f) != 7) return null;
        int a = startCode(d, 4);
        if (a < 0 || a + 4 >= d.length || (d[a + 4] & 0x1f) != 8) return null;
        int b = startCode(d, a + 4);
        return new int[]{4, a, a + 4, b < 0 ? d.length : b};
    }

    private void open(byte[] d, int[] s, int w, int h, Surface surface) throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
        // Android 4.4 aborts the whole process when the decoder refuses this size (the Konka TV
        // does for 720p), so there the decoder keeps its own default.
        if (Build.VERSION.SDK_INT >= 21) f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
        f.setByteBuffer("csd-0", annexB(d, s[0], s[1]));
        f.setByteBuffer("csd-1", annexB(d, s[2], s[3]));
        // Hints; the "fast-output-mode" keys are HiSilicon's. Unknown keys are ignored.
        f.setInteger("low-latency", 1);
        f.setInteger("priority", 0);
        f.setInteger("fast-output-mode", 1);
        f.setString("vendor.hisi.fast-output-mode", "true");
        if (lowLatency) f.setInteger("lowlatency", 1);               // the Konka TV's
        MediaCodec c = MediaCodec.createDecoderByType("video/avc");
        try {
            c.configure(f, surface, null, 0);
            c.start();
        } catch (RuntimeException e) {
            c.release();
            throw e;
        }
        sinceOpen = 0;
        width = w;
        height = h;
        decoder = c.getName();
        StringBuilder hex = new StringBuilder();
        for (int i = s[0]; i < s[1]; i++) hex.append(String.format("%02x", d[i]));
        sps = hex.toString();
        L.i("video decoder " + decoder + " " + w + "x" + h + ", sps " + sps);
        codec = c;
        listener.onPictureSize(w, h);
        out = new Thread(new Runnable() {
            @Override
            public void run() {
                output();
            }
        }, "video-out");
        out.start();
    }

    private static ByteBuffer annexB(byte[] d, int start, int end) {
        ByteBuffer b = ByteBuffer.allocate(4 + end - start);
        b.put(new byte[]{0, 0, 0, 1});
        b.put(d, start, end - start);
        b.flip();
        return b;
    }

    /**
     * Shows each frame at its time stamp plus an offset that follows the stream: a late
     * frame pushes it out at once, and when every frame of the last quarter second was
     * early it is pulled back in. While frames are ready without any wait (a backlog),
     * they are not paced at all.
     */
    private void output() {
        MediaCodec c = codec;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean catchingUp = true, ranDry = false, windowRanDry = false, first = true;
        long offset = 0, windowStart = 0, windowMinEarly = Long.MAX_VALUE;
        long bestLate = Long.MAX_VALUE, held = 0;
        int skippedInRow = 0;
        long since = System.nanoTime() / 1000, sum = 0, max = 0;
        int n = 0;
        try {
            while (running && c != null && codec == c) {
                int idx = c.dequeueOutputBuffer(info, 8000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputSize(c.getOutputFormat());
                    continue;
                }
                if (idx < 0) {
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) ranDry = windowRanDry = true;
                    continue;
                }
                long pts = info.presentationTimeUs;
                long now = System.nanoTime() / 1000;
                long late = now - pts;
                // bestLate creeps up (200 ppm) to follow a drift between the clocks
                bestLate = late < bestLate ? late : bestLate + 7;
                long arrival = arrivalOf(pts);

                if (skipWhenLate && !first && !ranDry && late - bestLate > LATE_US + held && skippedInRow < 5) {
                    c.releaseOutputBuffer(idx, false);
                    skippedInRow++;
                    skipped++;
                    catchingUp = true;
                    continue;
                }
                skippedInRow = 0;
                held = 0;

                if (catchingUp) {
                    if (ranDry && !first) {                         // caught up: this frame is live
                        catchingUp = false;
                        offset = late;
                        windowStart = now;
                        windowMinEarly = Long.MAX_VALUE;
                        windowRanDry = false;
                    }
                } else {
                    long early = pts + offset - now;
                    if (early < 0 || early > 1000000) {
                        offset = late;
                        early = 0;
                    }
                    windowMinEarly = Math.min(windowMinEarly, early);
                    if (now - windowStart > JITTER_WINDOW_US) {
                        if (windowMinEarly > 8000) {
                            if (!windowRanDry) {
                                catchingUp = true;                  // a backlog, not jitter
                                early = 0;
                            } else {
                                offset -= windowMinEarly - 3000;
                                early -= windowMinEarly - 3000;
                            }
                        }
                        windowStart = now;
                        windowMinEarly = Long.MAX_VALUE;
                        windowRanDry = false;
                    }
                    long forSound = audio.neededOffsetUs();
                    if (!catchingUp && forSound != AudioOut.UNKNOWN) {
                        long hold = Math.min(forSound - SOUND_MAY_TRAIL_US - offset, MAX_HOLD_US);
                        if (hold > 0) {
                            early += hold;
                            held = hold;                            // the next ones wait behind it: not late
                        }
                    }
                    if (early > 1500) Thread.sleep(early / 1000, (int) (early % 1000) * 1000);
                }
                ranDry = false;
                c.releaseOutputBuffer(idx, true);
                shown++;
                long at = System.nanoTime() / 1000;
                if (!catchingUp) {
                    long o = at - pts;
                    offsetUs = offsetKnown && Math.abs(o - offsetUs) < 200000 ? offsetUs + (o - offsetUs) / 16 : o;
                    offsetKnown = true;
                }
                if (arrival > 0) {
                    sum += at - arrival;
                    max = Math.max(max, at - arrival);
                }
                n++;
                if (at - since > 2000000) {
                    fps = (int) Math.round(n * 1e6 / (at - since));
                    decodeMs = (int) (sum / n / 1000);
                    maxDecodeMs = (int) (max / 1000);
                    since = at;
                    sum = max = 0;
                    n = 0;
                }
                if (first) {
                    first = false;
                    L.i("first picture, " + late / 1000 + " ms after its time stamp, "
                            + (arrival > 0 ? (at - arrival) / 1000 : -1) + " ms after it arrived");
                    listener.onPicture();
                }
            }
        } catch (InterruptedException ignored) {
        } catch (RuntimeException e) {
            if (running && codec == c) {
                L.w("video output failed", e);
                running = false;
                listener.onVideoFailed(String.valueOf(e));
            }
        }
    }

    private long arrivalOf(long pts) {
        synchronized (statPts) {
            if (pending > 0) pending--;
            for (int i = 0; i < statPts.length; i++) if (statPts[i] == pts) return statArrival[i];
        }
        return 0;
    }

    private void outputSize(MediaFormat f) {
        int w = f.getInteger(MediaFormat.KEY_WIDTH), h = f.getInteger(MediaFormat.KEY_HEIGHT);
        if (f.containsKey("crop-right") && f.containsKey("crop-left")) {
            w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
        }
        if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) {
            h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
        }
        if (w > 0 && h > 0) listener.onPictureSize(w, h);
    }
}
