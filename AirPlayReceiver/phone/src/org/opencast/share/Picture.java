package org.opencast.share;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Encodes the phone's screen as H.264. All on one thread, run(). */
final class Picture implements Runnable {
    private static final int FPS = 30, MAX_RATE = 8000000, MIN_RATE = 1500000;
    private static final long RECOVER_US = 30000000;

    private final MediaProjection projection;
    private final Link link;
    private final int dpi;
    private volatile boolean running = true;
    private volatile long wantSize;                         // width << 32 | height of what is shared
    private volatile boolean behind;

    private MediaCodec codec;
    private Surface input;
    private VirtualDisplay display;
    private int rate = MAX_RATE;
    /** Encoders fail in many ways: 0 = 1080 lines, 1 = 720 lines, 2 = another encoder, no special wishes. */
    private int plan;

    Picture(MediaProjection projection, Link link, int w, int h, int dpi) {
        this.projection = projection;
        this.link = link;
        this.dpi = dpi;
        size(w, h);
    }

    /** The phone was turned, or the shared app changed its size. */
    void size(int w, int h) {
        if (w > 0 && h > 0) wantSize = (long) w << 32 | h;
    }

    void behind() {
        behind = true;
    }

    void stop() {
        running = false;
    }

    @Override
    public void run() {
        while (running) {
            try {
                encode();
            } catch (IOException e) {
                simpler(new IllegalStateException(e));
            } catch (SecurityException e) {
                throw e;                                    // the consent is gone
            } catch (RuntimeException e) {
                if (running) simpler(e);
            }
        }
    }

    private void simpler(RuntimeException e) {
        if (++plan > 2) throw e;
        Log.w("OpenCastShare", "the encoder failed; plan " + plan, e);
    }

    /** Until stop(), or until the encoder fails. */
    private void encode() throws IOException {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] config = new byte[0];
        long size = 0, rateSince = Link.nowUs();
        while (running) {
            if (size != wantSize) {
                size = wantSize;
                open((int) (size >> 32), (int) size);
            }
            if (behind) {
                behind = false;
                setRate(Math.max(MIN_RATE, rate / 2));
                rateSince = Link.nowUs();
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(b);
            } else if (rate < MAX_RATE && Link.nowUs() - rateSince > RECOVER_US) {
                setRate(Math.min(MAX_RATE, rate * 2));
                rateSince = Link.nowUs();
            }
            int i = codec.dequeueOutputBuffer(info, 50000);
            if (i < 0) continue;
            ByteBuffer b = codec.getOutputBuffer(i);
            byte[] d = new byte[0];
            if (b != null && info.size > 0) {
                b.position(info.offset).limit(info.offset + info.size);
                d = new byte[info.size];
                b.get(d);
            }
            codec.releaseOutputBuffer(i, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                config = d;                                 // SPS and PPS; the screen wants them with the keyframe
                continue;
            }
            if (d.length == 0) continue;
            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            if (key && (d.length < 5 || (d[4] & 31) != 7)) {
                byte[] both = new byte[config.length + d.length];
                System.arraycopy(config, 0, both, 0, config.length);
                System.arraycopy(d, 0, both, config.length, d.length);
                d = both;
            }
            long now = Link.nowUs(), pts = info.presentationTimeUs;
            if (Math.abs(now - pts) > 2000000) pts = now;    // some encoders count from zero
            link.video(d, pts, key);
        }
    }

    private void setRate(int r) {
        rate = r;
        Bundle b = new Bundle();
        b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, r);
        codec.setParameters(b);
        Log.i("OpenCastShare", "bit rate " + r);
    }

    private MediaCodec create() throws IOException {
        MediaCodec c = MediaCodec.createEncoderByType("video/avc");
        if (plan < 2) return c;
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!i.isEncoder() || i.getName().equals(c.getName())) continue;
            for (String type : i.getSupportedTypes()) {
                if (!type.equalsIgnoreCase("video/avc")) continue;
                c.release();
                return MediaCodec.createByCodecName(i.getName());
            }
        }
        return c;
    }

    private void open(int w, int h) throws IOException {
        if (display != null) display.setSurface(null);
        closeCodec();                                        // first: some phones have only one encoder
        int lines = plan == 0 ? 1080 : 720;
        MediaCodec c = create();
        Surface s = null;
        try {
            MediaCodecInfo.VideoCapabilities can = c.getCodecInfo().getCapabilitiesForType("video/avc").getVideoCapabilities();
            double k = Math.min(1, Math.min(lines * 16 / 9.0 / w, (double) lines / h));
            int ew = round(w * k, can.getWidthAlignment()), eh = round(h * k, can.getHeightAlignment());
            MediaFormat f = MediaFormat.createVideoFormat("video/avc", ew, eh);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, rate);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10);
            f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200000);     // a still screen sends nothing new
            if (plan < 2) {
                f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                f.setFloat("max-fps-to-encoder", FPS);
                f.setInteger("max-bframes", 0);
                f.setInteger("latency", 1);
                f.setInteger("priority", 0);
            }
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            s = c.createInputSurface();
            c.start();
            if (display == null) {                           // Android 14 allows this once per consent
                display = projection.createVirtualDisplay("OpenCast", ew, eh, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, null);
            } else {
                display.resize(ew, eh, dpi);
                display.setSurface(s);
            }
            Log.i("OpenCastShare", c.getName() + " " + ew + "x" + eh + " for a screen of " + w + "x" + h);
        } catch (RuntimeException e) {
            c.release();
            if (s != null) s.release();
            throw e;
        }
        codec = c;
        input = s;
    }

    private static int round(double v, int to) {
        to = Math.max(2, to);
        return Math.max(to, (int) Math.round(v / to) * to);
    }

    private void closeCodec() {
        if (codec == null) return;
        try {
            codec.stop();
        } catch (RuntimeException ignored) {
        }
        codec.release();
        input.release();
        codec = null;
    }

    /** After run() has returned. */
    void release() {
        if (display != null) display.release();
        closeCodec();
    }
}
