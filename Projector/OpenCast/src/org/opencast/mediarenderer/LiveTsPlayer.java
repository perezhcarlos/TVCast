package org.opencast.mediarenderer;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Low-latency player for a live, never-ending MPEG-TS stream (H.264 or HEVC video,
 * AAC audio), which is what screen mirroring sends. The framework MediaPlayer
 * buffers seconds of such a stream; here the TS is demuxed in Java and every
 * frame goes straight to MediaCodec and is shown as soon as it is decoded, with a
 * small adaptive jitter buffer.
 *
 * Threads: "ts-reader" (network, demux, video decoder input), "ts-video-out"
 * (decoder output to the Surface) and "ts-audio" (AAC decode and AudioTrack).
 */
final class LiveTsPlayer {
    private static final String TAG = "OpenCast.LiveTs";

    interface Listener {
        void onLiveVideoSize(int width, int height);

        /** First frame is on screen. */
        void onLiveStarted();

        /** Stream ended or failed; error is null for a clean end. */
        void onLiveEnded(String error, boolean hadPicture);
    }

    private static final int TS = 188;
    private static final int TYPE_H264 = 0x1b;
    private static final int TYPE_HEVC = 0x24;
    private static final int TYPE_AAC_ADTS = 0x0f;
    /** Give up when this much stream went by without a decodable picture. */
    private static final long NO_PICTURE_LIMIT_BYTES = 24L * 1024 * 1024;
    /** How long every frame must have been early before the jitter buffer is tightened. */
    private static final long JITTER_WINDOW_US = 250000;
    /** How often the receive-to-screen timing is written to logcat. */
    private static final long STATS_PERIOD_US = 5000000;
    private static final int[] AAC_RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350};

    private final InputStream in;
    private final Runnable closeConnection;
    private final Surface surface;
    private final Listener listener;

    private volatile boolean running;
    private volatile boolean paused;
    private volatile boolean rendered;
    private volatile boolean endReported;
    private volatile long startedAt;
    private Thread reader;
    private Thread videoOut;
    private Thread audioThread;

    // demux state (reader thread)
    private int pmtPid = -1;
    private int videoPid = -1;
    private int audioPid = -1;
    private int videoType;
    private final Pes videoPes = new Pes(true);
    private final Pes audioPes = new Pes(false);
    private long bytesIn;

    // video (codec is written by the reader thread, read by the output thread)
    private volatile MediaCodec videoCodec;
    private boolean waitKey = true;
    private long lastVideoPtsUs;
    private int droppedInputs;
    // Receive-to-screen timing, logged every few seconds (arrival time per queued pts).
    private final long[] statPts = new long[64];
    private final long[] statArrival = new long[64];
    private int statHead;

    // audio
    private final ArrayBlockingQueue<AudioFrame> audioQueue = new ArrayBlockingQueue<AudioFrame>(96);
    private volatile int audioRate;
    private volatile int audioChannels;
    private volatile int audioObjectType;

    private static final class AudioFrame {
        final byte[] data;
        final long ptsUs;

        AudioFrame(byte[] data, long ptsUs) {
            this.data = data;
            this.ptsUs = ptsUs;
        }
    }

    /** Reassembles one elementary stream's PES packets. */
    private final class Pes {
        final boolean video;
        byte[] data = new byte[256 * 1024];
        int size;
        int expected = -1;
        long pts = -1;
        long arrivedUs;
        boolean open;

        Pes(boolean video) {
            this.video = video;
        }

        void append(byte[] b, int off, int len) {
            if (len <= 0) return;
            if (size + len > data.length) {
                if (size + len > 8 * 1024 * 1024) {      // runaway: not a sane access unit
                    size = 0;
                    open = false;
                    return;
                }
                byte[] bigger = new byte[Math.max(data.length * 2, size + len)];
                System.arraycopy(data, 0, bigger, 0, size);
                data = bigger;
            }
            System.arraycopy(b, off, data, size, len);
            size += len;
        }

        void packet(boolean start, byte[] b, int p, int end) {
            if (start) {
                if (open && size > 0) flush();
                open = false;
                size = 0;
                if (end - p < 9 || b[p] != 0 || b[p + 1] != 0 || b[p + 2] != 1) return;
                int pesLen = ((b[p + 4] & 0xff) << 8) | (b[p + 5] & 0xff);
                int flags = b[p + 7] & 0xff;
                int hdr = b[p + 8] & 0xff;
                pts = -1;
                if ((flags & 0x80) != 0 && end - p >= 14) {
                    pts = ((long) (b[p + 9] & 0x0e) << 29) | ((b[p + 10] & 0xff) << 22)
                            | ((b[p + 11] & 0xfe) << 14) | ((b[p + 12] & 0xff) << 7) | ((b[p + 13] & 0xfe) >> 1);
                }
                expected = pesLen == 0 ? -1 : pesLen - 3 - hdr;
                arrivedUs = System.nanoTime() / 1000;
                open = true;
                append(b, p + 9 + hdr, end - (p + 9 + hdr));
            } else if (open) {
                append(b, p, end - p);
            }
            // A PES with a known length is complete as soon as its bytes are in:
            // no need to wait for the next one (saves a frame of latency).
            if (open && expected > 0 && size >= expected) {
                flush();
                open = false;
                size = 0;
            }
        }

        void flush() {
            if (video) onVideoUnit(data, size, pts, arrivedUs);
            else onAudioPes(data, size, pts);
        }
    }

    LiveTsPlayer(InputStream in, Runnable closeConnection, Surface surface, Listener listener) {
        this.in = in;
        this.closeConnection = closeConnection;
        this.surface = surface;
        this.listener = listener;
    }

    void start() {
        running = true;
        startedAt = SystemClock.elapsedRealtime();
        reader = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "ts-reader");
        reader.start();
        audioThread = new Thread(new Runnable() {
            @Override
            public void run() {
                audioLoop();
            }
        }, "ts-audio");
        audioThread.start();
    }

    void setPaused(boolean p) {
        paused = p;
    }

    long positionMs() {
        return SystemClock.elapsedRealtime() - startedAt;
    }

    /** Stops everything and frees the decoder (so the Surface can be reused). */
    void release() {
        running = false;
        endReported = true;
        try {
            closeConnection.run();
        } catch (RuntimeException ignored) {
        }
        join(reader);
        join(videoOut);
        join(audioThread);
        MediaCodec c = videoCodec;
        videoCodec = null;
        if (c != null) {
            try {
                c.stop();
            } catch (RuntimeException ignored) {
            }
            try {
                c.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void join(Thread t) {
        if (t == null || t == Thread.currentThread()) return;
        t.interrupt();
        try {
            t.join(1500);
        } catch (InterruptedException ignored) {
        }
    }

    private void end(String error) {
        if (endReported) return;
        endReported = true;
        running = false;
        listener.onLiveEnded(error, rendered);
    }

    // ------------------------------------------------------------------- demux

    private void readLoop() {
        byte[] buf = new byte[TS * 512];
        int have = 0;
        String error = null;
        try {
            while (running) {
                int n = in.read(buf, have, buf.length - have);
                if (n < 0) break;
                have += n;
                bytesIn += n;
                int off = 0;
                while (have - off >= TS) {
                    if (buf[off] != 0x47 || (have - off >= 2 * TS && buf[off + TS] != 0x47)) {
                        off++;                              // lost sync: slide to the next 0x47
                        continue;
                    }
                    tsPacket(buf, off);
                    off += TS;
                }
                if (off > 0) {
                    have -= off;
                    if (have > 0) System.arraycopy(buf, off, buf, 0, have);
                }
                if (!rendered && bytesIn > NO_PICTURE_LIMIT_BYTES) {
                    error = "no decodable video in the stream";
                    break;
                }
            }
        } catch (IOException e) {
            if (running) error = "stream ended: " + e.getMessage();
        } catch (RuntimeException e) {
            Log.w(TAG, "reader failed", e);
            if (running) error = "decoder error: " + e;
        }
        if (running) end(error);
    }

    private void tsPacket(byte[] b, int o) {
        int pid = ((b[o + 1] & 0x1f) << 8) | (b[o + 2] & 0xff);
        if (pid == 0x1fff) return;                          // null packet (CBR padding)
        boolean start = (b[o + 1] & 0x40) != 0;
        int afc = (b[o + 3] >> 4) & 3;
        int p = o + 4;
        int end = o + TS;
        if ((afc & 2) != 0) p += 1 + (b[o + 4] & 0xff);
        if ((afc & 1) == 0 || p >= end) return;
        if (pid == videoPid) {
            videoPes.packet(start, b, p, end);
        } else if (pid == audioPid) {
            audioPes.packet(start, b, p, end);
        } else if (pid == 0) {
            if (start) parsePat(b, p, end);
        } else if (pid == pmtPid) {
            if (start) parsePmt(b, p, end);
        }
    }

    private void parsePat(byte[] b, int p, int end) {
        p += 1 + (b[p] & 0xff);
        if (p + 8 > end || b[p] != 0) return;
        int sectionEnd = Math.min(end, p + 3 + (((b[p + 1] & 0x0f) << 8) | (b[p + 2] & 0xff)) - 4);
        for (int i = p + 8; i + 4 <= sectionEnd; i += 4) {
            int program = ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
            if (program != 0) {
                pmtPid = ((b[i + 2] & 0x1f) << 8) | (b[i + 3] & 0xff);
                return;
            }
        }
    }

    private void parsePmt(byte[] b, int p, int end) {
        p += 1 + (b[p] & 0xff);
        if (p + 12 > end || b[p] != 2) return;
        int sectionEnd = Math.min(end, p + 3 + (((b[p + 1] & 0x0f) << 8) | (b[p + 2] & 0xff)) - 4);
        int i = p + 12 + (((b[p + 10] & 0x0f) << 8) | (b[p + 11] & 0xff));
        int v = -1, a = -1, vt = 0;
        while (i + 5 <= sectionEnd) {
            int type = b[i] & 0xff;
            int pid = ((b[i + 1] & 0x1f) << 8) | (b[i + 2] & 0xff);
            if (v < 0 && (type == TYPE_H264 || type == TYPE_HEVC)) {
                v = pid;
                vt = type;
            } else if (a < 0 && type == TYPE_AAC_ADTS) {
                a = pid;
            }
            i += 5 + (((b[i + 3] & 0x0f) << 8) | (b[i + 4] & 0xff));
        }
        if (videoPid < 0 && v >= 0) {
            videoPid = v;
            videoType = vt;
            Log.i(TAG, "video pid " + v + " type 0x" + Integer.toHexString(vt) + ", audio pid " + a);
        }
        if (audioPid < 0 && a >= 0) audioPid = a;
    }

    // ------------------------------------------------------------------- video

    private void onVideoUnit(byte[] d, int size, long pts, long arrivedUs) {
        if (size < 5 || !running) return;
        boolean hevc = videoType == TYPE_HEVC;
        boolean key = false;
        int spsStart = -1, spsEnd = -1, ppsStart = -1, ppsEnd = -1;
        // Walk the NAL units up to the first slice: parameter sets come before it.
        int i = 0;
        int prevStart = -1, prevType = -1;
        boolean done = false;
        while (!done) {
            int sc = findStartCode(d, i, size);
            int nalStart = sc < 0 ? -1 : sc + 3;
            if (prevStart >= 0) {
                int nalEnd = sc < 0 ? size : (sc > 0 && d[sc - 1] == 0 ? sc - 1 : sc);
                if (!hevc && prevType == 7) {
                    spsStart = prevStart;
                    spsEnd = nalEnd;
                } else if (!hevc && prevType == 8) {
                    ppsStart = prevStart;
                    ppsEnd = nalEnd;
                }
            }
            if (nalStart < 0 || nalStart >= size) break;
            int type = hevc ? (d[nalStart] >> 1) & 0x3f : d[nalStart] & 0x1f;
            if (hevc) {
                if (type <= 31) {
                    key = type >= 16 && type <= 23;
                    done = true;
                }
            } else if (type >= 1 && type <= 5) {
                key = type == 5;
                done = true;
            }
            prevStart = nalStart;
            prevType = type;
            i = nalStart;
        }

        if (paused) {
            waitKey = true;
            return;
        }
        long ptsUs = pts >= 0 ? pts * 100 / 9 : lastVideoPtsUs + 33333;
        lastVideoPtsUs = ptsUs;

        if (videoCodec == null) {
            if (!key) return;
            if (!hevc && (spsStart < 0 || ppsStart < 0)) return;
            try {
                openVideo(hevc, d, spsStart, spsEnd, ppsStart, ppsEnd);
            } catch (Exception e) {
                Log.e(TAG, "cannot open video decoder", e);
                end("cannot open the video decoder: " + e.getMessage());
                return;
            }
            waitKey = false;
        } else if (waitKey) {
            if (!key) return;
            waitKey = false;
        }

        MediaCodec c = videoCodec;
        if (c == null) return;
        long deadline = SystemClock.elapsedRealtime() + 1000;
        while (running) {
            int idx = c.dequeueInputBuffer(10000);
            if (idx >= 0) {
                ByteBuffer ib = c.getInputBuffer(idx);
                if (ib == null || ib.capacity() < size) {
                    c.queueInputBuffer(idx, 0, 0, ptsUs, 0);
                    waitKey = true;
                    Log.w(TAG, "access unit of " + size + " bytes does not fit the decoder input");
                    return;
                }
                ib.clear();
                ib.put(d, 0, size);
                synchronized (statPts) {
                    statPts[statHead] = ptsUs;
                    statArrival[statHead] = arrivedUs;
                    statHead = (statHead + 1) % statPts.length;
                }
                c.queueInputBuffer(idx, 0, size, ptsUs, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                return;
            }
            if (SystemClock.elapsedRealtime() > deadline) {
                // Decoder is not taking input: drop until the next keyframe instead of stalling the socket.
                waitKey = true;
                if (++droppedInputs % 30 == 1) Log.w(TAG, "decoder input stalled; dropping to next keyframe");
                return;
            }
        }
    }

    private static int findStartCode(byte[] d, int from, int size) {
        for (int i = from; i + 3 <= size; i++) {
            if (d[i + 2] > 1) {
                i += 2;
            } else if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                return i;
            }
        }
        return -1;
    }

    private void openVideo(boolean hevc, byte[] d, int spsStart, int spsEnd, int ppsStart, int ppsEnd)
            throws IOException {
        int w = 1920, h = 1080;
        String mime = hevc ? "video/hevc" : "video/avc";
        if (!hevc) {
            int[] dim = H264.dimensions(d, spsStart, spsEnd);
            if (dim != null) {
                w = dim[0];
                h = dim[1];
            }
        }
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
        if (!hevc) {
            f.setByteBuffer("csd-0", annexB(d, spsStart, spsEnd));
            f.setByteBuffer("csd-1", annexB(d, ppsStart, ppsEnd));
        }
        // Hints only; decoders that do not know them ignore them. The two
        // "fast-output-mode" keys are HiSilicon's (its ACodec and its OMX vendor
        // extension): the decoder hands frames out without holding them back.
        f.setInteger("low-latency", 1);
        f.setInteger("priority", 0);
        f.setInteger("fast-output-mode", 1);
        f.setString("vendor.hisi.fast-output-mode", "true");
        MediaCodec c = MediaCodec.createDecoderByType(mime);
        c.configure(f, surface, null, 0);
        c.start();
        Log.i(TAG, "video decoder " + c.getName() + " " + w + "x" + h);
        videoCodec = c;
        listener.onLiveVideoSize(w, h);
        videoOut = new Thread(new Runnable() {
            @Override
            public void run() {
                videoOutLoop();
            }
        }, "ts-video-out");
        videoOut.start();
    }

    private static ByteBuffer annexB(byte[] d, int start, int end) {
        ByteBuffer b = ByteBuffer.allocate(4 + end - start);
        b.put(new byte[]{0, 0, 0, 1});
        b.put(d, start, end - start);
        b.flip();
        return b;
    }

    /**
     * Shows each decoded frame at pts + offset. The offset follows the stream:
     * a late frame pushes it out at once (so it equals the worst recent delay),
     * and when every frame of the last quarter second was early it is pulled
     * back in, which keeps the picture smooth with the smallest buffer the
     * network allows.
     *
     * Backlog is handled separately: a sender delivers everything since its last
     * keyframe on connect, and a Wi-Fi stall delivers a burst afterwards. Pacing
     * that at normal speed would leave us behind for good, so while decoded
     * frames keep being available without any wait they are shown at once
     * (a short fast-forward) until the decoder runs dry, which is the live edge.
     */
    private void videoOutLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean catchingUp = true;          // show frames as they come until the queue is empty
        boolean ranDry = false;             // the decoder had nothing ready since the last frame
        boolean windowRanDry = false;
        long offsetUs = 0;
        long windowStart = 0;
        long windowMinEarly = Long.MAX_VALUE;
        long statSince = System.nanoTime() / 1000, statSum = 0, statMax = 0;
        int statFrames = 0;
        try {
            while (running) {
                MediaCodec c = videoCodec;
                if (c == null) break;
                int idx = c.dequeueOutputBuffer(info, 8000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = c.getOutputFormat();
                    int w = f.getInteger(MediaFormat.KEY_WIDTH);
                    int h = f.getInteger(MediaFormat.KEY_HEIGHT);
                    if (f.containsKey("crop-right") && f.containsKey("crop-left")) {
                        w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
                    }
                    if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) {
                        h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
                    }
                    if (w > 0 && h > 0) listener.onLiveVideoSize(w, h);
                    continue;
                }
                if (idx < 0) {
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        ranDry = true;
                        windowRanDry = true;
                    }
                    continue;
                }
                if (paused || info.size == 0) {
                    c.releaseOutputBuffer(idx, false);
                    catchingUp = true;
                    ranDry = false;
                    continue;
                }
                long now = System.nanoTime() / 1000;
                long early = 0;
                if (catchingUp) {
                    if (ranDry && rendered) {               // caught up: this frame is live
                        catchingUp = false;
                        offsetUs = now - info.presentationTimeUs;
                        windowStart = now;
                        windowMinEarly = Long.MAX_VALUE;
                        windowRanDry = false;
                    }
                } else {
                    early = info.presentationTimeUs + offsetUs - now;
                    if (early < 0 || early > 1000000) {     // late, or a timestamp jump
                        offsetUs = now - info.presentationTimeUs;
                        early = 0;
                    }
                    if (early < windowMinEarly) windowMinEarly = early;
                    if (now - windowStart > JITTER_WINDOW_US) {
                        if (windowMinEarly > 8000) {
                            if (!windowRanDry) {
                                catchingUp = true;          // a backlog, not jitter
                                early = 0;
                            } else {
                                offsetUs -= windowMinEarly - 3000;
                                early -= windowMinEarly - 3000;
                            }
                        }
                        windowStart = now;
                        windowMinEarly = Long.MAX_VALUE;
                        windowRanDry = false;
                    }
                    if (early > 1500) {
                        try {
                            Thread.sleep(early / 1000, (int) (early % 1000) * 1000);
                        } catch (InterruptedException e) {
                            break;
                        }
                    }
                }
                ranDry = false;
                c.releaseOutputBuffer(idx, true);
                long shown = System.nanoTime() / 1000;
                synchronized (statPts) {
                    for (int k = 0; k < statPts.length; k++) {
                        if (statPts[k] == info.presentationTimeUs) {
                            long d = shown - statArrival[k];
                            statSum += d;
                            if (d > statMax) statMax = d;
                            statFrames++;
                            break;
                        }
                    }
                }
                if (shown - statSince > STATS_PERIOD_US && statFrames > 0) {
                    Log.i(TAG, "receive-to-screen " + statSum / statFrames / 1000 + " ms avg, " + statMax / 1000
                            + " ms max, " + statFrames * 1000000L / (shown - statSince) + " fps; pts "
                            + info.presentationTimeUs / 1000 + " ms shown at " + System.currentTimeMillis());
                    statSince = shown;
                    statSum = 0;
                    statMax = 0;
                    statFrames = 0;
                }
                if (!rendered) {
                    rendered = true;
                    listener.onLiveStarted();
                }
            }
        } catch (RuntimeException e) {
            if (running) {
                Log.w(TAG, "video output failed", e);
                end("video decoder error: " + e);
            }
        }
    }

    // ------------------------------------------------------------------- audio

    /** Splits a PES into ADTS frames and hands the raw AAC to the audio thread. */
    private void onAudioPes(byte[] d, int size, long pts) {
        long ptsUs = pts >= 0 ? pts * 100 / 9 : -1;
        int i = 0;
        int n = 0;
        while (i + 7 <= size) {
            if ((d[i] & 0xff) != 0xff || (d[i + 1] & 0xf0) != 0xf0) {
                i++;
                continue;
            }
            int header = (d[i + 1] & 1) != 0 ? 7 : 9;
            int frameLen = ((d[i + 3] & 0x03) << 11) | ((d[i + 4] & 0xff) << 3) | ((d[i + 5] & 0xe0) >> 5);
            if (frameLen < header || i + frameLen > size) break;
            int rateIdx = (d[i + 2] >> 2) & 0x0f;
            if (audioRate == 0 && rateIdx < AAC_RATES.length) {
                audioObjectType = ((d[i + 2] >> 6) & 3) + 1;
                audioChannels = ((d[i + 2] & 1) << 2) | ((d[i + 3] >> 6) & 3);
                audioRate = AAC_RATES[rateIdx];
            }
            if (!paused && audioRate > 0) {
                byte[] raw = new byte[frameLen - header];
                System.arraycopy(d, i + header, raw, 0, raw.length);
                long t = ptsUs < 0 ? -1 : ptsUs + n * 1024L * 1000000L / audioRate;
                if (!audioQueue.offer(new AudioFrame(raw, t))) {
                    audioQueue.clear();                    // audio thread is stuck: start over
                }
            }
            n++;
            i += frameLen;
        }
    }

    private void audioLoop() {
        MediaCodec codec = null;
        AudioTrack track = null;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] pcm = new byte[16384];
        long fallbackPts = 0;
        try {
            while (running) {
                AudioFrame f = audioQueue.poll(50, TimeUnit.MILLISECONDS);
                if (paused) {
                    audioQueue.clear();
                    if (track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause();
                        track.flush();
                    }
                    continue;
                }
                if (f == null) continue;
                // More than ~0.3 s waiting means we fell behind real time: skip ahead.
                if (audioQueue.size() > 14) {
                    while (audioQueue.size() > 2) audioQueue.poll();
                    continue;
                }
                if (codec == null) {
                    int rateIdx = 3;
                    for (int k = 0; k < AAC_RATES.length; k++) if (AAC_RATES[k] == audioRate) rateIdx = k;
                    int ch = audioChannels == 0 ? 2 : audioChannels;
                    MediaFormat mf = MediaFormat.createAudioFormat("audio/mp4a-latm", audioRate, ch);
                    byte[] asc = {(byte) ((audioObjectType << 3) | (rateIdx >> 1)),
                            (byte) (((rateIdx & 1) << 7) | (ch << 3))};
                    mf.setByteBuffer("csd-0", ByteBuffer.wrap(asc));
                    codec = MediaCodec.createDecoderByType("audio/mp4a-latm");
                    codec.configure(mf, null, null, 0);
                    codec.start();
                    Log.i(TAG, "audio decoder " + codec.getName() + " " + audioRate + " Hz x" + ch);
                }
                int idx = codec.dequeueInputBuffer(20000);
                if (idx >= 0) {
                    ByteBuffer ib = codec.getInputBuffer(idx);
                    long t = f.ptsUs >= 0 ? f.ptsUs : fallbackPts;
                    fallbackPts = t + 21333;
                    if (ib != null && ib.capacity() >= f.data.length) {
                        ib.clear();
                        ib.put(f.data);
                        codec.queueInputBuffer(idx, 0, f.data.length, t, 0);
                    } else {
                        codec.queueInputBuffer(idx, 0, 0, t, 0);
                    }
                }
                while (running) {
                    int o = codec.dequeueOutputBuffer(info, 0);
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = codec.getOutputFormat();
                        int rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        int ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        if (track != null) track.release();
                        track = openTrack(rate, ch);
                        continue;
                    }
                    if (o < 0) break;
                    ByteBuffer ob = codec.getOutputBuffer(o);
                    if (ob != null && info.size > 0 && track != null) {
                        if (pcm.length < info.size) pcm = new byte[info.size];
                        ob.position(info.offset);
                        ob.get(pcm, 0, info.size);
                        if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) track.play();
                        track.write(pcm, 0, info.size);
                    }
                    codec.releaseOutputBuffer(o, false);
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            // Audio trouble must not take the picture down with it.
            Log.w(TAG, "audio stopped", e);
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (RuntimeException ignored) {
                }
                codec.release();
            }
            if (track != null) {
                try {
                    track.pause();
                    track.flush();
                } catch (RuntimeException ignored) {
                }
                track.release();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static AudioTrack openTrack(int rate, int channels) {
        int mask;
        switch (channels) {
            case 1: mask = AudioFormat.CHANNEL_OUT_MONO; break;
            case 6: mask = AudioFormat.CHANNEL_OUT_5POINT1; break;
            default: mask = AudioFormat.CHANNEL_OUT_STEREO;
        }
        int min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(min, rate * channels * 2 / 10);       // at least 100 ms
        Log.i(TAG, "audio track " + rate + " Hz x" + channels + ", buffer " + size + " bytes (min " + min + ")");
        return new AudioTrack(AudioManager.STREAM_MUSIC, rate, mask, AudioFormat.ENCODING_PCM_16BIT,
                size, AudioTrack.MODE_STREAM);
    }
}
