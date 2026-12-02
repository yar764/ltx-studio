package com.yar.sounddetector;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements Engine.Listener {
    static final int BG = 0xFF0E1116, CARD = 0xFF161B22, ROW = 0xFF1F2630, INK = 0xFFE6EDF3,
            MUTED = 0xFF8B949E, ACC = 0xFF3DDC97, WARN = 0xFFFFC857, RED = 0xFFFF6B6B, BTN = 0xFF2A3340;
    private static final int REQ = 7;
    private static final String[] SENS = {"Low", "Medium", "High"};

    private TextView freqTv, noteTv, levelTv, magTv, magDevTv, statusTv, emptyTv;
    private ProgressBar magBar;
    private SpectrumView spec;
    private Button startBtn;
    private final Button[] sensBtns = new Button[3];
    private LinearLayout eventsBox;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final float[] buf = new float[Engine.N / 2];
    private MediaPlayer player;
    private SharedPreferences prefs;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            h.postDelayed(this, 60);
        }
    };

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable round(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        return g;
    }

    private TextView tv(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button btn(String s, int bg, int fg) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(fg);
        b.setBackground(round(bg, 12));
        b.setStateListAnimator(null);
        b.setMinHeight(dp(48));
        return b;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(CARD, 16));
        c.setPadding(dp(16), dp(14), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        parent.addView(c, lp);
        return c;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        Engine.get().sensitivity = prefs.getInt("sens", 1);
        EventStore.load(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(20), dp(16), dp(24));
        scroll.addView(root);

        root.addView(tv("Sound & Field Detector", 24, INK, true));
        TextView sub = tv("Shows only what the phone's sensors really measure.", 14, MUTED, false);
        sub.setPadding(0, dp(2), 0, dp(14));
        root.addView(sub);

        // --- sound card
        LinearLayout sc = card(root);
        sc.addView(tv("Dominant frequency", 13, MUTED, false));
        freqTv = tv("—", 40, INK, true);
        sc.addView(freqTv);
        noteTv = tv("Press Start to listen", 15, ACC, false);
        sc.addView(noteTv);
        levelTv = tv("", 13, MUTED, false);
        levelTv.setPadding(0, dp(4), 0, dp(8));
        sc.addView(levelTv);
        spec = new SpectrumView(this);
        sc.addView(spec, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)));

        // --- magnetic card
        LinearLayout mc = card(root);
        mc.addView(tv("Magnetic field", 13, MUTED, false));
        magTv = tv("—", 28, INK, true);
        mc.addView(magTv);
        magBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        magBar.setMax(200);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10));
        bl.topMargin = dp(6);
        mc.addView(magBar, bl);
        magDevTv = tv("Earth's field is normally 25–65 µT.", 13, MUTED, false);
        magDevTv.setPadding(0, dp(6), 0, 0);
        mc.addView(magDevTv);

        // --- controls
        LinearLayout cc = card(root);
        cc.addView(tv("Detection sensitivity", 13, MUTED, false));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, dp(12));
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Button sb = btn(SENS[i], BTN, INK);
            sb.setOnClickListener(v -> setSens(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), 1f);
            if (i > 0) lp.leftMargin = dp(8);
            row.addView(sb, lp);
            sensBtns[i] = sb;
        }
        cc.addView(row);
        startBtn = btn("Start listening", ACC, 0xFF0E1116);
        startBtn.setTypeface(Typeface.DEFAULT_BOLD);
        startBtn.setOnClickListener(v -> toggle());
        cc.addView(startBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        statusTv = tv("", 13, RED, false);
        statusTv.setPadding(0, dp(8), 0, 0);
        statusTv.setVisibility(View.GONE);
        cc.addView(statusTv);
        TextView hint = tv("While running it keeps listening with the screen off and logs every sudden sound "
                + "(with a 5-second recording) and every magnetic change.", 13, MUTED, false);
        hint.setPadding(0, dp(10), 0, 0);
        cc.addView(hint);

        // --- events
        LinearLayout ec = card(root);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView et = tv("Event log", 18, INK, true);
        head.addView(et, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button clr = btn("Clear", BTN, INK);
        clr.setOnClickListener(v -> confirmClear());
        head.addView(clr, new LinearLayout.LayoutParams(dp(90), dp(40)));
        ec.addView(head);
        emptyTv = tv("No events yet. Start listening and leave the phone still in the room.", 14, MUTED, false);
        emptyTv.setPadding(0, dp(10), 0, 0);
        ec.addView(emptyTv);
        eventsBox = new LinearLayout(this);
        eventsBox.setOrientation(LinearLayout.VERTICAL);
        eventsBox.setPadding(0, dp(8), 0, 0);
        ec.addView(eventsBox);

        // --- guide
        LinearLayout gc = card(root);
        gc.addView(tv("Good to know", 16, INK, true));
        TextView g = tv(
                "• Put the phone on a still surface. Moving it changes the magnetic reading, so changes while it moves are ignored.\n"
                        + "• Phone microphones are weak below ~30 Hz and above ~18 kHz.\n"
                        + "• Magnetic readings jump near electrical devices, steel and magnets. That is normal.\n"
                        + "• The \"guess\" is only an estimate from the frequency. Play the recording to judge it yourself.",
                14, MUTED, false);
        g.setLineSpacing(dp(3), 1f);
        g.setPadding(0, dp(6), 0, 0);
        gc.addView(g);

        setContentView(scroll);
        paintSens();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Engine.get().listener = this;
        renderEvents();
        h.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(tick);
        Engine.get().listener = null;
    }

    @Override
    protected void onDestroy() {
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    @Override
    public void onEvent() {
        runOnUiThread(this::renderEvents);
    }

    private void setSens(int i) {
        Engine.get().sensitivity = i;
        prefs.edit().putInt("sens", i).apply();
        paintSens();
    }

    private void paintSens() {
        int s = Engine.get().sensitivity;
        for (int i = 0; i < 3; i++) {
            sensBtns[i].setBackground(round(i == s ? ACC : BTN, 12));
            sensBtns[i].setTextColor(i == s ? 0xFF0E1116 : INK);
        }
    }

    // ---------------- start / stop ----------------

    private void toggle() {
        if (Engine.get().running) {
            stopService(new Intent(this, MonitorService.class));
            return;
        }
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (need.isEmpty()) startMonitor();
        else requestPermissions(need.toArray(new String[0]), REQ);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code != REQ) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startMonitor();
        } else {
            Toast.makeText(this, "Microphone permission is needed to analyse sound.", Toast.LENGTH_LONG).show();
        }
    }

    private void startMonitor() {
        Intent i = new Intent(this, MonitorService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception e) {
            Toast.makeText(this, "Could not start: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ---------------- live view ----------------

    private void refresh() {
        Engine e = Engine.get();
        boolean run = e.running;
        startBtn.setText(run ? "Stop" : "Start listening");
        startBtn.setBackground(round(run ? RED : ACC, 12));

        String st = e.status;
        statusTv.setVisibility(st != null && !st.isEmpty() && !run ? View.VISIBLE : View.GONE);
        statusTv.setText(st);

        if (!run) return;

        boolean audible = e.peakDb > -100f;
        freqTv.setText(audible ? String.format(Locale.US, "%.1f Hz", e.peakHz) : "—");
        noteTv.setText(audible ? Classifier.note(e.peakHz) : "No clear sound");
        levelTv.setText(String.format(Locale.US, "Loudness %.0f dBFS   ·   noise floor %.0f dBFS", e.levelDb, e.floorDb));
        e.copySpectrum(buf);
        spec.update(buf, e.peakHz, audible);

        if (e.hasMag) {
            float dev = e.magUT - e.magBase;
            magTv.setText(String.format(Locale.US, "%.1f µT", e.magUT));
            magBar.setProgress((int) Math.min(200, e.magUT));
            magDevTv.setText(String.format(Locale.US,
                    "Change from normal: %+.1f µT   ·   Earth's field is normally 25–65 µT", dev));
            magDevTv.setTextColor(Math.abs(dev) > 5 ? WARN : MUTED);
        } else {
            magTv.setText("No sensor");
            magDevTv.setText("This phone has no magnetometer.");
        }
    }

    // ---------------- events ----------------

    private void renderEvents() {
        if (eventsBox == null) return;
        eventsBox.removeAllViews();
        List<EventStore.Ev> l = EventStore.list;
        emptyTv.setVisibility(l.isEmpty() ? View.VISIBLE : View.GONE);
        SimpleDateFormat df = new SimpleDateFormat("MMM d, HH:mm:ss", Locale.US);
        for (int i = l.size() - 1; i >= 0; i--) {
            EventStore.Ev ev = l.get(i);
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.VERTICAL);
            r.setBackground(round(ROW, 12));
            r.setPadding(dp(12), dp(10), dp(12), dp(12));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);

            boolean sound = "sound".equals(ev.type);
            r.addView(tv((sound ? "Sound" : "Magnetic change") + "  ·  " + df.format(new Date(ev.time)),
                    15, INK, true));
            String detail = sound
                    ? String.format(Locale.US, "%.0f Hz  ·  %.0f dBFS  ·  loud for %.1f s", ev.hz, ev.db, ev.dur)
                    : String.format(Locale.US, "%+.1f µT from normal", ev.mag);
            r.addView(tv(detail, 13, MUTED, false));
            TextView gs = tv("Guess: " + ev.guess, 14, sound ? ACC : WARN, false);
            gs.setPadding(0, dp(4), 0, 0);
            r.addView(gs);

            if (ev.file != null && new File(ev.file).exists()) {
                Button p = btn("Play recording", BTN, INK);
                p.setOnClickListener(v -> play(ev.file));
                LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
                pl.topMargin = dp(8);
                p.setPadding(dp(16), 0, dp(16), 0);
                r.addView(p, pl);
            }
            eventsBox.addView(r, lp);
        }
    }

    private void play(String path) {
        try {
            if (player != null) player.release();
            player = new MediaPlayer();
            player.setDataSource(path);
            player.prepare();
            player.start();
        } catch (Exception e) {
            Toast.makeText(this, "Could not play the recording.", Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmClear() {
        if (EventStore.list.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setMessage("Delete all events and recordings?")
                .setPositiveButton("Delete", (d, w) -> {
                    EventStore.clear(this);
                    renderEvents();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
