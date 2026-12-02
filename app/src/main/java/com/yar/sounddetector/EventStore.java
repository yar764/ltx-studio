package com.yar.sounddetector;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Saved list of detected events, kept as JSON in the app's private storage. */
public final class EventStore {
    public static final class Ev {
        public long time;
        public String type;   // "sound" or "mag"
        public float hz, db, mag, dur;
        public String guess;
        public String file;   // WAV path, sound events only
    }

    public static final List<Ev> list = new ArrayList<>();
    private static boolean loaded;
    private static final int MAX = 200;

    public static synchronized void load(Context c) {
        if (loaded) return;
        loaded = true;
        try {
            File f = new File(c.getFilesDir(), "events.json");
            if (!f.exists()) return;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[8192];
                int r;
                while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            }
            JSONArray a = new JSONArray(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Ev e = new Ev();
                e.time = o.getLong("time");
                e.type = o.getString("type");
                e.hz = (float) o.optDouble("hz", 0);
                e.db = (float) o.optDouble("db", 0);
                e.mag = (float) o.optDouble("mag", 0);
                e.dur = (float) o.optDouble("dur", 0);
                e.guess = o.optString("guess", "");
                e.file = o.has("file") ? o.getString("file") : null;
                list.add(e);
            }
        } catch (Exception ignored) {
        }
    }

    public static synchronized void add(Context c, Ev e) {
        list.add(e);
        while (list.size() > MAX) {
            Ev old = list.remove(0);
            if (old.file != null) //noinspection ResultOfMethodCallIgnored
                new File(old.file).delete();
        }
        save(c);
    }

    public static synchronized void clear(Context c) {
        for (Ev e : list) {
            if (e.file != null) //noinspection ResultOfMethodCallIgnored
                new File(e.file).delete();
        }
        list.clear();
        save(c);
    }

    private static void save(Context c) {
        try {
            JSONArray a = new JSONArray();
            for (Ev e : list) {
                JSONObject o = new JSONObject();
                o.put("time", e.time);
                o.put("type", e.type);
                o.put("hz", e.hz);
                o.put("db", e.db);
                o.put("mag", e.mag);
                o.put("dur", e.dur);
                o.put("guess", e.guess);
                if (e.file != null) o.put("file", e.file);
                a.put(o);
            }
            try (FileOutputStream out = new FileOutputStream(new File(c.getFilesDir(), "events.json"))) {
                out.write(a.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }
}
