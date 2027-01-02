package org.opencast.media.airplay;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/** The mirrored picture. Leaving it (Back or Home) ends the session. */
public final class PlayerActivity extends Activity implements Receiver.Screen, SurfaceHolder.Callback {
    private FrameLayout root;
    private SurfaceView view;
    private TextView message;
    private int videoW = 16, videoH = 9;
    private boolean closing;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        view = new SurfaceView(this);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        message = new TextView(this);
        message.setText("Connecting…");
        message.setTextColor(Color.LTGRAY);
        message.setTextSize(22);
        root.addView(message, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        setContentView(root);
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l != or - ol || b - t != ob - ot) {
                    root.post(new Runnable() {
                        @Override
                        public void run() {
                            fit();
                        }
                    });
                }
            }
        });
        view.getHolder().addCallback(this);
        Receiver.setScreen(this);
        Receiver r = AirPlayService.receiver();
        if (r == null || !r.isMirroring()) close(null);             // ended before we opened
    }

    private void fit() {
        int w = root.getWidth(), h = root.getHeight();
        if (w == 0 || h == 0) return;
        int vw = w, vh = (int) Math.round((double) w * videoH / videoW);
        if (vh > h) {
            vh = h;
            vw = (int) Math.round((double) h * videoW / videoH);
        }
        // 1920x1088 and the like: a few lines are not worth a scaled picture with bars
        if (w - vw <= 16) vw = w;
        if (h - vh <= 16) vh = h;
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (p.width == vw && p.height == vh) return;
        p.width = vw;
        p.height = vh;
        view.setLayoutParams(p);
    }

    @Override
    public void pictureSize(int w, int h) {
        videoW = w;
        videoH = h;
        if (root != null) fit();
    }

    @Override
    public void picture() {
        message.setVisibility(View.GONE);
    }

    @Override
    public void close(String why) {
        closing = true;
        Receiver.clearSurface(view.getHolder().getSurface());
        finish();
        overridePendingTransition(0, 0);
    }

    @Override
    public void surfaceCreated(SurfaceHolder h) {
        if (!closing) Receiver.setSurface(h.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int w, int ht) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        Receiver.clearSurface(h.getSurface());
        // The decoder cannot go on without its surface, and the sender will not send
        // another keyframe: leaving the picture has to end the session.
        Receiver r = AirPlayService.receiver();
        if (!closing && r != null && r.isMirroring()) AirPlayService.restart();
        if (!isFinishing()) finish();
    }

    @Override
    protected void onDestroy() {
        Receiver.clearScreen(this);
        super.onDestroy();
    }
}
