package com.sloplvi.rescue;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * BleedSeed Rescue: a tiny adb client that talks to this phone's own Wireless debugging,
 * just to switch BleedSeed's launcher icon back on (or open its setup screen).
 */
public class MainActivity extends Activity {
    // BleedSeed 3.0+ (com.sloplvi.bleedseed2) first, then the old 2.0 (com.sloplvi.bleedseed).
    private static String icon(String p) { return "run-as " + p + " pm enable " + p + "/com.sloplvi.vault.LauncherAlias"; }
    private static final String CMD_ICON =
            "if pm path com.sloplvi.bleedseed2 >/dev/null 2>&1; then " + icon("com.sloplvi.bleedseed2") + "; else " + icon("com.sloplvi.bleedseed") + "; fi";
    private static final String CMD_OPEN =
            "if pm path com.sloplvi.bleedseed2 >/dev/null 2>&1; then run-as com.sloplvi.bleedseed2 am start -n com.sloplvi.bleedseed2/com.sloplvi.vault.UnlockActivity; "
            + "else run-as com.sloplvi.bleedseed am start -n com.sloplvi.bleedseed/com.sloplvi.vault.SetupActivity; fi";

    private TextView status, out;
    private EditText port, custom;
    private LinearLayout col;
    private boolean busy;

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        boolean night = (getResources().getConfiguration().uiMode & 0x30) == 0x20;
        int bg = night ? 0xFF161212 : 0xFFFAF7F5, fg = night ? 0xFFF2ECE9 : 0xFF1C1717, dim = night ? 0xFFB7ABA6 : 0xFF6B605C;
        int accent = night ? 0xFFF06A62 : 0xFFC7362F;

        col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(16), dp(20), dp(40));

        TextView title = text("BleedSeed Rescue", 26, fg, true);
        col.addView(title);
        col.addView(text("Brings back BleedSeed's icon using this phone's own Wireless debugging. Nothing leaves your phone.", 15, dim, false), lp(8));

        col.addView(text("1 · Pair (once)", 18, fg, true), lp(24));
        col.addView(text("Tap Start pairing. In Settings, open Developer options → Wireless debugging → turn it on → Pair device with pairing code. "
                + "Keep that box open, pull down the notification from this app, tap Enter code and type the 6 digits.", 14, dim, false), lp(6));
        col.addView(button("Start pairing", accent, v -> startPairing()), lp(10));
        status = text("", 14, accent, false);
        col.addView(status, lp(8));

        col.addView(text("2 · Bring BleedSeed back", 18, fg, true), lp(24));
        col.addView(text("Wireless debugging must be on. Then tap the first button; BleedSeed's icon reappears in your launcher.", 14, dim, false), lp(6));
        col.addView(button("Show BleedSeed's icon", accent, v -> run(CMD_ICON)), lp(10));
        col.addView(button("Open BleedSeed directly", 0xFF555050, v -> run(CMD_OPEN)), lp(8));

        col.addView(text("If it can't connect by itself", 14, fg, true), lp(20));
        port = field("Port from Wireless debugging (the number after the last \":\")", true);
        col.addView(port, lp(6));

        col.addView(text("Any command", 14, fg, true), lp(20));
        custom = field("e.g. id", false);
        col.addView(custom, lp(6));
        col.addView(button("Run", 0xFF555050, v -> run(custom.getText().toString().trim())), lp(8));

        out = text("", 13, fg, false);
        out.setTypeface(Typeface.MONOSPACE);
        out.setTextIsSelectable(true);
        col.addView(out, lp(20));

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(bg);
        sv.addView(col);
        sv.setOnApplyWindowInsetsListener((v, i) -> {
            android.graphics.Insets s = i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(s.left, s.top, s.right, s.bottom);
            return i;
        });
        setContentView(sv);
        Pairing.onChange = () -> status.setText(Pairing.status);
    }

    @Override
    protected void onResume() {
        super.onResume();
        status.setText(Pairing.status);
    }

    private void startPairing() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            return;
        }
        Pairing.start(this);
        try { startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)); } catch (Exception ignored) { }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) startPairing();
        else status.setText("Notifications are needed to type the pairing code. Allow them in Settings → Apps → BleedSeed Rescue.");
    }

    private void run(String cmd) {
        if (busy || cmd.isEmpty()) return;
        busy = true;
        out.setText("$ " + cmd + "\nConnecting…");
        String portText = port.getText().toString().trim();
        new Thread(() -> {
            String result;
            try {
                Adb adb = Adb.get(this);
                if (!adb.isConnected()) {
                    boolean ok;
                    if (!portText.isEmpty()) ok = adb.connect("127.0.0.1", Integer.parseInt(portText));
                    else ok = adb.connectTls(getApplicationContext(), 10_000);
                    if (!ok && !adb.isConnected()) throw new Exception("Couldn't connect.");
                }
                String o = adb.shell(cmd).trim();
                result = "$ " + cmd + "\n" + (o.isEmpty() ? "(done, no output)" : o);
                if (cmd.equals(CMD_ICON) && o.isEmpty()) result += "\n\nBleedSeed's icon should be back. Open it from your launcher.";
            } catch (io.github.muntashirakon.adb.AdbPairingRequiredException e) {
                result = "Not paired yet. Do step 1 first.";
            } catch (Throwable t) {
                result = "$ " + cmd + "\nFailed: " + t + "\n\nCheck that Wireless debugging is on. If it still fails, type the port shown under Wireless debugging into the box above.";
                try { Adb.get(this).disconnect(); } catch (Throwable ignored) { }
            }
            final String r = result;
            runOnUiThread(() -> { out.setText(r); busy = false; });
        }).start();
    }

    // ---- small view helpers ----

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.2f);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String s, int color, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(16);
        b.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(24));
        b.setBackground(g);
        b.setOnClickListener(l);
        return b;
    }

    private EditText field(String hint, boolean number) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextSize(15);
        e.setSingleLine(true);
        e.setInputType(number ? InputType.TYPE_CLASS_NUMBER : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setGravity(Gravity.CENTER_VERTICAL);
        return e;
    }

    private LinearLayout.LayoutParams lp(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(top);
        return p;
    }
}
