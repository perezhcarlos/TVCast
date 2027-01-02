package org.opencast.media.airplay;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Plays PCM so that every sample is heard at its time stamp plus the delay that the
 * picture really has (VideoOut.offsetUs). Large errors are fixed once with silence or
 * by leaving sound out, small ones by a single sample per packet, which is inaudible.
 */
final class AudioOut {
    static final long UNKNOWN = Long.MIN_VALUE;
    private static final int RATE = 44100;
    private static final int FRAME = 4;
    private static final long RESYNC_US = 60000;
    private static final long CUSHION_US = 30000;

    private static final class Packet {
        final byte[] pcm;
        final long ptsUs, arrivedUs;

        Packet(byte[] pcm, long ptsUs, long arrivedUs) {
            this.pcm = pcm;
            this.ptsUs = ptsUs;
            this.arrivedUs = arrivedUs;
        }
    }

    private final ArrayBlockingQueue<Packet> queue = new ArrayBlockingQueue<Packet>(500);
    private final int delayMs;
    private volatile boolean running = true;
    private volatile boolean flush;
    private volatile float gain = 1f;
    private volatile VideoOut video;
    private volatile long neededUs = UNKNOWN;
    private volatile long lastPacketMs;
    private Thread thread;

    volatile int packets, played, dropped, silences, errorMs, latencyMs, bufferMs;

    AudioOut(int delayMs) {
        this.delayMs = delayMs;
    }

    /** While a picture is mirrored, sound follows it; otherwise it plays at its time stamps. */
    void follow(VideoOut v) {
        video = v;
    }

    /** A new sender starts loud, until it says otherwise. */
    void resetVolume() {
        gain = 1f;
    }

    /** Smallest delay at which sound arrives in time, or UNKNOWN when there is no sound. */
    long neededOffsetUs() {
        return System.nanoTime() / 1000000 - lastPacketMs < 500 ? neededUs : UNKNOWN;
    }

    void volume(float db) {
        gain = db <= -30f ? 0f : db >= 0f ? 1f : (float) Math.pow(10, db / 20);
    }

    void flush() {
        flush = true;
    }

    synchronized void packet(byte[] pcm, long ptsNs) {
        if (!running) return;
        if (thread == null) {
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "audio-out");
            thread.start();
        }
        long now = System.nanoTime() / 1000;
        lastPacketMs = now / 1000;
        packets++;
        if (!queue.offer(new Packet(pcm, ptsNs / 1000, now))) {
            queue.poll();
            dropped++;
        }
    }

    void release() {
        Thread t;
        synchronized (this) {
            running = false;
            t = thread;
        }
        if (t == null) return;
        t.interrupt();
        try {
            t.join(1500);
        } catch (InterruptedException ignored) {
        }
    }

    private void loop() {
        AudioTrack track = null;
        long written = 0;                   // frames
        long headBase = 0, lastHead = 0;
        long hwUs = 0;
        double err = 0;
        boolean synced = false;
        long worstLate = UNKNOWN;
        float appliedGain = -1f;
        byte[] silence = new byte[RATE / 100 * FRAME];
        try {
            while (running) {
                Packet p = queue.poll(2, TimeUnit.SECONDS);
                if (p == null) {
                    if (track != null) {                            // nothing to play: free the output
                        track.release();
                        track = null;
                    }
                    worstLate = UNKNOWN;
                    continue;
                }
                if (flush) {
                    flush = false;
                    queue.clear();
                    synced = false;
                    worstLate = UNKNOWN;
                    continue;
                }
                if (track == null) {
                    track = openTrack();
                    hwUs = hardwareLatencyUs(track);
                    written = headBase = lastHead = 0;
                    synced = false;
                    appliedGain = -1f;
                    track.play();
                    // Old Android starts only when the buffer has been filled once.
                    while (running && track.getPlaybackHeadPosition() == 0 && written < RATE) {
                        written += write(track, silence, silence.length);
                    }
                }
                if (gain != appliedGain) {
                    appliedGain = gain;
                    setGain(track, appliedGain);
                }

                long head = track.getPlaybackHeadPosition() & 0xffffffffL;
                if (head < lastHead) headBase += 1L << 32;
                lastHead = head;
                long queued = written - headBase - head;
                if (queued < 0) {                                   // it ran dry: the head stops or jumps
                    written = headBase + head;
                    queued = 0;
                }
                long now = System.nanoTime() / 1000;
                long playsAt = now + queued * 1000000L / RATE + hwUs;

                VideoOut v = video;
                long late = p.ptsUs > 0 ? p.arrivedUs - p.ptsUs : 0;
                // worst recent arrival, forgetting 1 ms per packet, and a long stall within seconds
                worstLate = worstLate == UNKNOWN ? late : Math.max(late, worstLate - Math.max(1000, (worstLate - late) / 64));
                long need = worstLate + hwUs + CUSHION_US + 10000;
                neededUs = need;
                long offset;
                if (p.ptsUs <= 0) {
                    offset = UNKNOWN;
                } else if (v != null) {
                    if (!v.offsetKnown && !v.isStill()) {           // no picture yet: no sound either
                        synced = false;
                        continue;
                    }
                    offset = Math.max(v.offsetUs, need) + delayMs * 1000L;
                } else {
                    offset = Math.max(0, need) + delayMs * 1000L;
                }
                if (offset != UNKNOWN) {
                    long e = playsAt - (p.ptsUs + offset);          // > 0: would be heard too late
                    if (Math.abs(e) > 5000000) {
                        e = 0;                                      // nonsense time stamps: just play
                    }
                    if (!synced || Math.abs(err) > RESYNC_US || Math.abs(e) > 4 * RESYNC_US) {
                        if (e > 5000) {
                            dropped++;
                            err = 0;
                            synced = false;
                            continue;
                        }
                        for (long f = -e * RATE / 1000000; f > 0 && running && !flush; ) {
                            int k = (int) Math.min(f, silence.length / FRAME);
                            int w = write(track, silence, k * FRAME);
                            if (w <= 0) break;
                            written += w;
                            f -= w;
                        }
                        silences++;
                        synced = true;
                        err = 0;
                    } else {
                        err += (e - err) / 32;
                    }
                }
                played++;
                errorMs = (int) (err / 1000);
                latencyMs = (int) ((playsAt - now) / 1000);

                int len = p.pcm.length;
                if (err > 6000 && len > 2 * FRAME) {
                    len -= FRAME;                                   // a little late: one sample less
                    err -= 1e6 / RATE;
                }
                written += write(track, p.pcm, len);
                if (err < -6000 && len >= FRAME) {                  // a little early: repeat one sample
                    byte[] one = {p.pcm[len - 4], p.pcm[len - 3], p.pcm[len - 2], p.pcm[len - 1]};
                    written += write(track, one, FRAME);
                    err += 1e6 / RATE;
                }
            }
        } catch (InterruptedException ignored) {
        } catch (RuntimeException e) {
            if (running) L.w("audio output failed", e);
        } finally {
            if (track != null) track.release();
            synchronized (this) {
                thread = null;
            }
        }
    }

    private static int write(AudioTrack t, byte[] b, int len) {
        int n = t.write(b, 0, len);
        if (n < 0) throw new IllegalStateException("AudioTrack.write " + n);
        return n / FRAME;
    }

    @SuppressWarnings("deprecation")
    private AudioTrack openTrack() {
        int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(min, RATE * FRAME * 60 / 1000);
        bufferMs = size * 1000 / FRAME / RATE;
        return new AudioTrack(AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT, size, AudioTrack.MODE_STREAM);
    }

    /** Delay after the track's own buffer, from a hidden but long-stable method. */
    private long hardwareLatencyUs(AudioTrack t) {
        long us = 0;
        try {
            int ms = (Integer) AudioTrack.class.getMethod("getLatency").invoke(t);
            us = Math.max(0, Math.min(300, ms - bufferMs)) * 1000L;
        } catch (Exception ignored) {
        }
        L.i("audio output: buffer " + bufferMs + " ms, after it " + us / 1000 + " ms");
        return us;
    }

    @SuppressWarnings("deprecation")
    private static void setGain(AudioTrack t, float g) {
        t.setStereoVolume(g, g);
    }
}
