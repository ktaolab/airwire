package com.ktaolab.airwire;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayDeque;
import java.util.Locale;

public class MainActivity extends Activity implements BleServer.Listener {

    private static final int REQ_PERMS = 1;
    private static final int REQ_ENABLE_BT = 2;
    private static final int MAX_LOG_LINES = 500;

    private static final int BG = Color.parseColor("#0F1720");
    private static final int CARD = Color.parseColor("#17222D");
    private static final int TEXT = Color.parseColor("#E8F4F2");
    private static final int MUTED = Color.parseColor("#8AA0A8");
    private static final int ACCENT = Color.parseColor("#38D6C4");
    private static final int WARN = Color.parseColor("#F2B84B");

    private BleServer ble;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> logLines = new ArrayDeque<>();

    private TextView status, counters, lastText, lastBurst, log;
    private ScrollView logScroll;
    private Button toggle;

    private long prevBytes, prevTickMs;
    private double rateKBs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ble = new BleServer(this, this);
        setContentView(buildUi());
        ensurePermissionsThenStart();
        ui.post(tick);
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(tick);
        ble.close();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- startup

    private void ensurePermissionsThenStart() {
        String[] perms = {Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT};
        for (String p : perms) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(perms, REQ_PERMS);
                return;
            }
        }
        startServer();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode != REQ_PERMS) return;
        for (int r : results) {
            if (r != PackageManager.PERMISSION_GRANTED) {
                onLog(ble.trace.line("Nearby devices permission denied: allow it in Settings › Apps › Airwire"));
                return;
            }
        }
        startServer();
    }

    private void startServer() {
        BluetoothAdapter adapter = getSystemService(BluetoothManager.class).getAdapter();
        if (adapter == null) {
            onLog(ble.trace.line("This device has no Bluetooth"));
            return;
        }
        if (!adapter.isEnabled()) {
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT);
            } catch (SecurityException e) {
                onLog(ble.trace.line("Turn Bluetooth on, then tap Start"));
            }
            return;
        }
        ble.start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_ENABLE_BT) {
            if (resultCode == RESULT_OK) startServer();
            else onLog(ble.trace.line("Bluetooth is off — turn it on, then tap Start"));
        }
    }

    // ---------------------------------------------------------------- UI

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        int pad = dp(16);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom);
            return WindowInsets.CONSUMED;
        });

        TextView title = text(26, TEXT, true);
        title.setText("Airwire");
        root.addView(title);
        TextView sub = text(14, MUTED, false);
        sub.setText("BLE receive test · connect from your Mac");
        root.addView(sub);

        status = text(16, TEXT, true);
        root.addView(card(status), lp(dp(14)));

        counters = text(14, TEXT, false);
        counters.setTypeface(Typeface.MONOSPACE);
        root.addView(card(counters), lp(dp(10)));

        lastText = text(14, TEXT, false);
        lastBurst = text(14, TEXT, false);
        LinearLayout results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        results.addView(label("LAST MESSAGE"));
        results.addView(lastText);
        TextView l2 = label("LAST BURST");
        l2.setPadding(0, dp(10), 0, 0);
        results.addView(l2);
        results.addView(lastBurst);
        root.addView(card(results), lp(dp(10)));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        toggle = button("Stop", v -> {
            if (ble.isRunning()) {
                ble.stop();
            } else {
                ensurePermissionsThenStart();
            }
        });
        Button clear = button("Clear", v -> {
            logLines.clear();
            log.setText("");
        });
        Button share = button("Share log", v -> shareLog());
        LinearLayout.LayoutParams third = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        LinearLayout.LayoutParams third2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        LinearLayout.LayoutParams third3 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        third2.leftMargin = dp(8);
        third3.leftMargin = dp(8);
        buttons.addView(toggle, third);
        buttons.addView(clear, third2);
        buttons.addView(share, third3);
        root.addView(buttons, lp(dp(10)));

        root.addView(label("BLUETOOTH TRACE"), lp(dp(12)));
        TextView path = text(10, MUTED, false);
        path.setText("Full trace: " + ble.trace.file().getAbsolutePath());
        path.setTextIsSelectable(true);
        root.addView(path);
        log = text(12, MUTED, false);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.addView(log);
        LinearLayout.LayoutParams fill = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1);
        fill.topMargin = dp(4);
        root.addView(logScroll, fill);
        return root;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            render();
            ui.postDelayed(this, 250);
        }
    };

    private void render() {
        BleServer.Stats s = ble.stats;
        long now = System.currentTimeMillis();
        if (prevTickMs > 0) {
            double inst = (s.bytes - prevBytes) / 1024.0 / ((now - prevTickMs) / 1000.0);
            rateKBs = rateKBs * 0.6 + inst * 0.4;
        }
        prevBytes = s.bytes;
        prevTickMs = now;

        if (!ble.isRunning()) {
            status.setText("○  Stopped");
            status.setTextColor(MUTED);
            toggle.setText("Start");
        } else if (s.peer != null) {
            status.setText("●  Connected  " + s.peer + (s.subscribed ? "" : "  (no replies yet)"));
            status.setTextColor(ACCENT);
            toggle.setText("Stop");
        } else if (s.advertising) {
            status.setText("◌  Advertising — waiting for the Mac");
            status.setTextColor(WARN);
            toggle.setText("Stop");
        } else {
            status.setText("◌  Starting…");
            status.setTextColor(MUTED);
            toggle.setText("Stop");
        }

        String burst = s.bursting
                ? String.format(Locale.US, "\nburst     %d / %d", s.burstReceived, s.burstExpected)
                : "";
        counters.setText(String.format(Locale.US,
                "frames    %d\nbytes     %s\nrate      %.1f KB/s\nMTU       %d (%d B payload)\nmessages  %d   pings %d\nreplies   %d queued · %d sent · %d failed%s",
                s.frames, human(s.bytes), Math.max(0, rateKBs), s.mtu, s.mtu - 3, s.texts, s.pings,
                s.repliesQueued, s.repliesConfirmed, s.repliesFailed, burst));
        lastText.setText(s.lastText == null ? "—" : s.lastText);
        lastBurst.setText(s.lastBurst == null ? "—" : s.lastBurst);
    }

    @Override
    public void onLog(String line) {
        ui.post(() -> {
            logLines.addLast(line);
            while (logLines.size() > MAX_LOG_LINES) logLines.removeFirst();
            log.setText(String.join("\n", logLines));
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void shareLog() {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "Airwire trace " + ble.trace.file().getName());
        send.putExtra(Intent.EXTRA_TEXT, ble.trace.tail(400_000));
        startActivity(Intent.createChooser(send, "Share Bluetooth trace"));
    }

    // ---------------------------------------------------------------- view helpers

    private TextView text(int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private TextView label(String s) {
        TextView t = text(11, MUTED, true);
        t.setLetterSpacing(0.08f);
        t.setText(s);
        return t;
    }

    private View card(View child) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(14));
        c.setBackground(bg);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        c.addView(child);
        return c;
    }

    private Button button(String label, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(BG);
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ACCENT);
        bg.setCornerRadius(dp(12));
        b.setBackground(bg);
        b.setOnClickListener(onClick);
        return b;
    }

    private LinearLayout.LayoutParams lp(int topMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = topMargin;
        return p;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static String human(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        return String.format(Locale.US, "%.2f MB", b / 1048576.0);
    }
}
