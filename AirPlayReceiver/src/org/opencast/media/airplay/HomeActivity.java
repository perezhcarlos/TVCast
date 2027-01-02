package org.opencast.media.airplay;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.opencast.mediarenderer.CastService;
import org.opencast.mediarenderer.Config;

import io.nayuki.qrcodegen.QrCode;

/** What the screen shows when OpenCast is opened: where to connect and how to cast. */
public final class HomeActivity extends Activity {
    /** Screen mirroring comes first: it is what people want most. */
    private final String[][] mirror = Config.TV ? new String[][]{
            {"iPhone / iPad / Mac", ""},
            {"Mac with the TVCast app", "TVCast in the menu bar \u2192 " + Config.FRIENDLY_NAME},
            {"Windows PC", ""},
            {"Android phone", ""},
    } : new String[][]{
            {"iPhone / iPad / Mac", ""},
            {"Mac with the TVCast app", "TVCast in the menu bar \u2192 " + Config.FRIENDLY_NAME},
            {"Windows PC", ""},
            {"Android phone", ""},
    };
    private static final String[][] MORE = Config.TV ? new String[][]{
            {"Video apps with a cast button", "DLNA apps such as BubbleUPnP or Web Video Caster: pick " + Config.FRIENDLY_NAME + "."},
            {"Using a VPN?", "Turn on its \u201cAllow LAN access\u201d option."},
    } : new String[][]{
            {"Video apps with a cast button", "DLNA apps such as BubbleUPnP or Web Video Caster: pick " + Config.FRIENDLY_NAME + "."},
            {"YouTube", "Open SmartTube here \u2192 Settings \u2192 Remote control, then link the phone\u2019s YouTube app with the TV code."},
            {"Using a VPN?", "Turn on its \u201cAllow LAN access\u201d option."},
    };

    private final Handler ui = new Handler();
    private TextView urlView;
    private TextView ipView;
    private TextView statusView;
    private ImageView qrView;
    private String shownUrl = "";

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            update();
            ui.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        mirror[0][1] = "Control Center \u2192 Screen Mirroring \u2192 " + Settings.load(this).name
                + ". The whole screen with sound. Back on the remote ends it.";
        mirror[2][1] = "Open the web address on the right in Chrome or Edge, then click Share this computer\u2019s screen.";
        mirror[3][1] = "Scan the code on the right, then tap Share this phone\u2019s screen.";
        setContentView(build());
    }

    @Override
    protected void onResume() {
        super.onResume();
        AirPlayService.start(this);
        CastService.start(this);
        ui.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refresh);
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xff0b1830, 0xff0a3350}));
        root.setPadding(dp(56), dp(44), dp(48), dp(30));

        // Left: who we are and how to mirror a screen.
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.addView(text(Config.APP_NAME, 24, 0xff7fd4ea, true));
        left.addView(text(Config.FRIENDLY_NAME, 44, Color.WHITE, true));
        TextView ready = text("No ads, no limits. Version " + BuildInfo.VERSION, 20, 0xffb8c7d9, false);
        ready.setPadding(0, dp(4), 0, dp(22));
        left.addView(ready);
        left.addView(text("Mirror your screen", 26, 0xff7fd4ea, true));
        addEntries(left, mirror, 22, 19, 14);
        statusView = text("", 16, 0xff9fe0a8, false);
        statusView.setPadding(0, dp(24), 0, 0);
        statusView.setLineSpacing(dp(4), 1f);
        left.addView(statusView);
        root.addView(left, new LinearLayout.LayoutParams(0, -1, 11));

        // Right: the browser page, then everything else.
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setPadding(dp(36), 0, 0, 0);
        right.addView(text("Send a link or file from any browser", 24, 0xff7fd4ea, true));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(12), 0, dp(6));
        qrView = new ImageView(this);
        qrView.setBackgroundColor(Color.WHITE);
        row.addView(qrView, new LinearLayout.LayoutParams(dp(170), dp(170)));
        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setPadding(dp(22), 0, 0, 0);
        urlView = text("", 26, Color.WHITE, true);
        urlView.setSingleLine(true);
        side.addView(urlView);
        ipView = text("", 16, 0xffb8c7d9, false);
        ipView.setPadding(0, dp(8), 0, 0);
        side.addView(ipView);
        row.addView(side);
        right.addView(row);
        addEntries(right, MORE, 19, 16, 11);
        root.addView(right, new LinearLayout.LayoutParams(0, -1, 10));
        return root;
    }

    private void addEntries(LinearLayout to, String[][] entries, float headSp, float bodySp, int gapDp) {
        for (String[] e : entries) {
            TextView head = text(e[0], headSp, Color.WHITE, true);
            head.setPadding(0, dp(gapDp), 0, 0);
            to.addView(head);
            TextView body = text(e[1], bodySp, 0xffc9d6e4, false);
            body.setLineSpacing(dp(1), 1f);
            to.addView(body);
        }
    }

    private void update() {
        String ip = Net.ip();
        String url = ip.isEmpty() ? "" : "http://" + ip + ":" + Config.HTTP_PORT;
        if (!url.equals(shownUrl)) {
            shownUrl = url;
            urlView.setText(url.isEmpty() ? "No network" : url);
            ipView.setText(ip.isEmpty() ? "Connect the " + Config.DEVICE + " to Wi-Fi first."
                    : "Scan the code or type this address.\nSame Wi-Fi as the " + Config.DEVICE + ".");
            qrView.setImageBitmap(url.isEmpty() ? null : qr(url));
        }
        String[] cast = CastService.status();
        Receiver r = AirPlayService.receiver();
        String why = AirPlayService.problem();
        String airplay = why != null ? "NOT ready (" + why + ")"
                : r != null && r.announcing() ? "ready" : "waiting for the network";
        boolean ok = airplay.equals("ready") && !cast[0].contains("NOT") && !cast[1].contains("waiting");
        statusView.setTextColor(ok ? 0xff9fe0a8 : 0xffffc36b);
        String page = AirPlayService.pageProblem();
        if (page != null) statusView.setTextColor(0xffffc36b);
        statusView.setText("\u25cf Screen Mirroring: " + airplay + "\n\u25cf " + cast[0] + "\n\u25cf " + cast[1]
                + (page == null ? "" : "\n\u25cf Screen sharing from a PC: NOT ready (" + page + ")"));
    }

    /** QR code with the mandatory 4-module quiet zone, drawn at 8 pixels per module. */
    private static Bitmap qr(String text) {
        QrCode code = QrCode.encodeText(text, QrCode.Ecc.MEDIUM);
        int quiet = 4, scale = 8;
        int n = code.size + quiet * 2;
        int[] px = new int[n * scale * n * scale];
        for (int y = 0; y < n * scale; y++) {
            for (int x = 0; x < n * scale; x++) {
                boolean dark = code.getModule(x / scale - quiet, y / scale - quiet);
                px[y * n * scale + x] = dark ? Color.BLACK : Color.WHITE;
            }
        }
        Bitmap b = Bitmap.createBitmap(px, n * scale, n * scale, Bitmap.Config.RGB_565);
        return b;
    }
}
