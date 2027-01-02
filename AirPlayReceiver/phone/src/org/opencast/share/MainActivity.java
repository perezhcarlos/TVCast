package org.opencast.share;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pick a screen, allow it, done. */
public final class MainActivity extends Activity {
    private static final int ASK_PERMISSIONS = 1, ASK_SCREEN = 2;

    private final Map<String, String> found = new LinkedHashMap<String, String>();  // address -> name
    private Screens screens;
    private String host = "", name = "";                    // what was picked
    private LinearLayout list, choose;
    private TextView state, looking;
    private Button stop;
    private EditText address;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            host = saved.getString("host", "");
            name = saved.getString("name", "");
        }
        setContentView(build());
        SharedPreferences p = getPreferences(MODE_PRIVATE);
        if (p.contains("host")) found(p.getString("name", ""), p.getString("host", ""));
        screens = new Screens(this, new Screens.Listener() {
            @Override
            public void found(String n, String h) {
                MainActivity.this.found(n, h);
            }
        });
        fromLink(getIntent());
    }

    @Override
    protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putString("host", host);
        b.putString("name", name);
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        fromLink(i);
    }

    /** opencast://192.168.1.28 from the screen's web page. It only adds a button: a page cannot start anything. */
    private void fromLink(Intent i) {
        Uri u = i == null ? null : i.getData();
        String h = u == null ? null : u.getHost();
        if (h != null && h.matches("(10|127|169\\.254|172\\.(1[6-9]|2\\d|3[01])|192\\.168)(\\.\\d{1,3}){2,3}")) found("", h);
    }

    @Override
    protected void onStart() {
        super.onStart();
        ShareService.watcher = new Runnable() {
            @Override
            public void run() {
                update();
            }
        };
        update();
        screens.start();
    }

    @Override
    protected void onStop() {
        super.onStop();
        ShareService.watcher = null;
        screens.stop();
    }

    // ------------------------------------------------------------------ sharing

    private void pick(String h, String n) {
        host = h;
        name = n.isEmpty() ? h : n;
        List<String> ask = new ArrayList<String>();
        if (Build.VERSION.SDK_INT >= 29) want(ask, Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) want(ask, Manifest.permission.POST_NOTIFICATIONS);
        if (ask.isEmpty()) askForScreen();
        else requestPermissions(ask.toArray(new String[0]), ASK_PERMISSIONS);
    }

    private void want(List<String> ask, String permission) {
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) ask.add(permission);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (code == ASK_PERMISSIONS && !host.isEmpty()) askForScreen();     // a no only means: no sound
    }

    private void askForScreen() {
        startActivityForResult(((MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE))
                .createScreenCaptureIntent(), ASK_SCREEN);
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code != ASK_SCREEN) return;
        if (result != RESULT_OK || data == null || host.isEmpty()) {
            state.setText("Nothing is shared.");
            return;
        }
        getPreferences(MODE_PRIVATE).edit().putString("host", host).putString("name", name).apply();
        Intent i = new Intent(this, ShareService.class).putExtra(ShareService.HOST, host).putExtra(ShareService.NAME, name)
                .putExtra(ShareService.CODE, result).putExtra(ShareService.DATA, data);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    // ------------------------------------------------------------------- screen

    private void found(String n, String h) {
        if (h.isEmpty() || n.isEmpty() && found.containsKey(h)) return;
        if (!n.isEmpty()) found.values().remove(n);         // its address changed
        found.put(h, n);
        list.removeAllViews();
        for (final Map.Entry<String, String> e : found.entrySet()) {
            final String label = e.getValue().isEmpty() ? e.getKey() : e.getValue();
            Button b = button("Share to " + label, true);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    pick(e.getKey(), e.getValue());
                }
            });
            list.addView(b, row(10));
        }
        looking.setText("Not in the list? Type the address that the screen shows.");
    }

    private void update() {
        boolean on = ShareService.on;
        choose.setVisibility(on ? View.GONE : View.VISIBLE);
        stop.setVisibility(on ? View.VISIBLE : View.GONE);
        state.setText(ShareService.message);
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private LinearLayout.LayoutParams row(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(top);
        return p;
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private Button button(String s, boolean strong) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(18);
        b.setMinHeight(dp(56));
        b.setTextColor(strong ? 0xff06202c : Color.WHITE);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(10));
        g.setColor(strong ? 0xff7fd4ea : 0xff24506b);
        b.setBackground(g);
        return b;
    }

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(40), dp(24), dp(24));
        TextView title = text("Share this screen", 30, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        state = text("", 17, 0xffc9d6e4);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(state, row(12));

        stop = button("Stop sharing", true);
        stop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startService(new Intent(MainActivity.this, ShareService.class).setAction(ShareService.STOP));
            }
        });
        root.addView(stop, row(20));

        choose = new LinearLayout(this);
        choose.setOrientation(LinearLayout.VERTICAL);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        choose.addView(list, row(8));
        looking = text("Looking for screens on this Wi-Fi\u2026 If none appears, type the address that the screen shows.", 15, 0xffc9d6e4);
        choose.addView(looking, row(24));
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        address = new EditText(this);
        address.setHint("192.168.1.28");
        address.setTextColor(Color.WHITE);
        address.setHintTextColor(0xff8aa0b4);
        address.setSingleLine(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setContentDescription("Address of the screen");
        address.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int action, android.view.KeyEvent e) {
                typed();
                return true;
            }
        });
        line.addView(address, new LinearLayout.LayoutParams(0, -2, 1));
        Button go = button("Share", false);
        go.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                typed();
            }
        });
        line.addView(go);
        choose.addView(line, row(6));
        if (Build.VERSION.SDK_INT >= 29) choose.addView(text("The first time, Android asks about recording audio. That is for the sound "
                + "of your apps. The microphone is never used.", 15, 0xffc9d6e4), row(24));
        root.addView(choose);

        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xff0b1830, 0xff0a3350}));
        s.addView(root);
        return s;
    }

    /** People copy the whole thing: http://192.168.1.28:8090 */
    private void typed() {
        String h = address.getText().toString().trim().replaceFirst("^[a-z]+://", "").replaceFirst("[:/].*$", "");
        if (h.matches("[A-Za-z0-9.-]+")) pick(h, "");
        else state.setText("Type the address that the screen shows, for example 192.168.1.28.");
    }
}
