package org.opencast.share;

import android.annotation.TargetApi;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.util.Log;

/** What other apps play (Android 10 and later), as 16-bit stereo at 44100 Hz. Never the microphone. */
@TargetApi(29)
final class Sound implements Runnable {
    private static final int RATE = 44100, FRAMES = 1024;

    private final MediaProjection projection;
    private AudioRecord record;
    private final Link link;
    private final Runnable lost;
    private volatile boolean running = true;

    /** lost runs on the sound's thread, when there will be no more. */
    Sound(MediaProjection projection, Link link, Runnable lost) {
        this.lost = lost;
        this.link = link;
        this.projection = projection;
        record = create();
    }

    @SuppressWarnings("MissingPermission")                  // ShareService checks it
    private AudioRecord create() {
        AudioFormat f = new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
        return new AudioRecord.Builder().setAudioFormat(f).setBufferSizeInBytes(FRAMES * 4 * 4)
                .setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build())
                .build();
    }

    @Override
    public void run() {
        byte[] b = new byte[FRAMES * 4];
        long start = 0, frames = 0;
        try {
            record.startRecording();
            while (running) {
                int read = record.read(b, 0, b.length), n = read / 4;
                if (read < 0) {                             // Android's sound system started again
                    Log.w("OpenCastShare", "sound stopped with " + read + "; starting it again");
                    again();
                    continue;
                }
                // Count samples, so that the time stamps do not jitter; follow the clock when they drift apart.
                long began = Link.nowUs() - n * 1000000L / RATE, at = start + frames * 1000000L / RATE;
                if (Math.abs(began - at) > 60000) {
                    start = at = began;
                    frames = 0;
                }
                frames += n;
                link.audio(b, n * 4, at);
            }
        } catch (RuntimeException | InterruptedException e) {
            Log.w("OpenCastShare", "sound failed", e);
            if (running) lost.run();
        } finally {
            record.release();
        }
    }

    private void again() throws InterruptedException {
        for (int left = 10; running; left--) {
            record.release();
            Thread.sleep(1000);
            try {
                record = create();
                record.startRecording();
                return;
            } catch (RuntimeException e) {                  // not back yet
                if (left == 0) throw e;
            }
        }
    }

    void stop() {
        running = false;
    }
}
