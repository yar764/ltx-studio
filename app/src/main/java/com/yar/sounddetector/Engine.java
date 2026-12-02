package com.yar.sounddetector;

import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Microphone + magnetometer analysis and event detection. Runs inside MonitorService. */
public final class Engine {
    public static final int SR = 44100;
    public static final int N = 8192;      // FFT size -> 5.4 Hz bins, refined by interpolation
    public static final int HOP = 2048;    // ~21 analyses per second

    private static final float[] SOUND_THR = {18f, 12f, 8f};  // dB above noise floor
    private static final float[] MAG_THR = {12f, 6f, 3f};     // microtesla change

    private static Engine inst;

    public static synchronized Engine get() {
        if (inst == null) inst = new Engine();
        return inst;
    }

    public interface Listener {
        void onEvent();
    }

    public volatile boolean running;
    public volatile int sensitivity = 1;
    public volatile String status = "";
    public volatile Listener listener;

    public volatile float levelDb = -120f, floorDb = -90f, peakHz = 0f, peakDb = -140f;
    public volatile boolean hasMag;
    public volatile float magUT = 0f, magBase = 0f;

    private final float[] spectrum = new float[N / 2];
    private final Handler main = new Handler(Looper.getMainLooper());
    private Context app;
    private Thread thread;
    private SensorManager sm;
    private SensorEventListener sensorListener;

    private long startMs, lastSoundEvent, lastMagEvent, lastMove;
    private float prevAcc = 9.81f;

    public void copySpectrum(float[] out) {
        synchronized (spectrum) {
            System.arraycopy(spectrum, 0, out, 0, Math.min(out.length, spectrum.length));
        }
    }

    public synchronized void start(Context c) {
        if (running) return;
        app = c.getApplicationContext();
        running = true;
        status = "";
        startMs = SystemClock.elapsedRealtime();
        floorDb = -90f;
        magBase = 0f;
        thread = new Thread(this::audioLoop, "audio");
        thread.start();
        startSensors();
    }

    public synchronized void stop() {
        running = false;
        if (thread != null) {
            try {
                thread.join(600);
            } catch (InterruptedException ignored) {
            }
            thread = null;
        }
        if (sm != null && sensorListener != null) sm.unregisterListener(sensorListener);
        sensorListener = null;
    }

    // ---------------- sensors ----------------

    private void startSensors() {
        sm = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) return;
        Sensor mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        Sensor acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        hasMag = mag != null;
        sensorListener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent ev) {
                float[] v = ev.values;
                float m = (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
                long now = SystemClock.elapsedRealtime();
                if (ev.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                    if (Math.abs(m - prevAcc) > 0.5f || Math.abs(m - 9.81f) > 1.5f) lastMove = now;
                    prevAcc = m;
                    return;
                }
                magUT = m;
                boolean moving = now - lastMove < 1500;
                if (magBase == 0f || moving) {
                    magBase = m;   // moving the phone itself changes the reading - ignore
                    return;
                }
                float dev = m - magBase;
                boolean warm = now - startMs > 4000;
                if (warm && Math.abs(dev) > MAG_THR[sensitivity] && now - lastMagEvent > 5000) {
                    lastMagEvent = now;
                    EventStore.Ev e = new EventStore.Ev();
                    e.time = System.currentTimeMillis();
                    e.type = "mag";
                    e.mag = dev;
                    e.guess = Classifier.magnetic(dev);
                    addEvent(e);
                }
                magBase += (m - magBase) * 0.02f;
            }

            @Override
            public void onAccuracyChanged(Sensor s, int a) {
            }
        };
        if (mag != null) sm.registerListener(sensorListener, mag, SensorManager.SENSOR_DELAY_UI);
        if (acc != null) sm.registerListener(sensorListener, acc, SensorManager.SENSOR_DELAY_UI);
    }

    private void addEvent(EventStore.Ev e) {
        main.post(() -> {
            EventStore.add(app, e);
            Listener l = listener;
            if (l != null) l.onEvent();
        });
    }

    // ---------------- audio ----------------

    private AudioRecord openRecorder() {
        int minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(minBuf, HOP * 2 * 4);
        int[] sources;
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        boolean unprocessed = am != null
                && "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        if (unprocessed) {
            sources = new int[]{MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC};
        } else {
            sources = new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC};
        }
        for (int src : sources) {
            try {
                AudioRecord r = new AudioRecord(src, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size);
                if (r.getState() == AudioRecord.STATE_INITIALIZED) return r;
                r.release();
            } catch (SecurityException | IllegalArgumentException ignored) {
            }
        }
        return null;
    }

    private void fail(String msg) {
        status = msg;
        running = false;
        main.post(() -> app.stopService(new Intent(app, MonitorService.class)));
    }

    private void audioLoop() {
        AudioRecord rec = openRecorder();
        if (rec == null) {
            fail("Could not open the microphone (permission denied or in use by another app).");
            return;
        }
        try {
            rec.startRecording();
        } catch (IllegalStateException e) {
            rec.release();
            fail("Could not start the microphone.");
            return;
        }

        FFT fft = new FFT(N);
        short[] hop = new short[HOP];
        float[] win = new float[N];
        double[] re = new double[N], im = new double[N];
        double[] hann = new double[N];
        for (int i = 0; i < N; i++) hann[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (N - 1));
        float[] sp = new float[N / 2];
        double norm = N / 4.0; // Hann coherent gain 0.5, single-sided x2

        short[] ring = new short[SR * 2]; // 2 s before the trigger
        int ringPos = 0;

        short[] capture = null;
        int capPos = 0, capHops = 0, capLoud = 0;
        long capTime = 0;
        float capDb = 0, capHz = 0, capFlat = 0, capFloor = 0;
        boolean capHum = false;

        int kMin = (int) Math.ceil(20.0 * N / SR);
        int kMax = Math.min(N / 2 - 2, (int) (20000.0 * N / SR));
        int fLo = (int) (100.0 * N / SR), fHi = (int) (8000.0 * N / SR);

        while (running) {
            int got = rec.read(hop, 0, HOP);
            if (got < 0) {
                status = "Microphone error (" + got + ")";
                break;
            }
            if (got == 0) continue;

            System.arraycopy(win, got, win, 0, N - got);
            double sum = 0;
            for (int i = 0; i < got; i++) {
                float v = hop[i];
                win[N - got + i] = v;
                sum += (double) v * v;
                ring[ringPos] = hop[i];
                ringPos = (ringPos + 1) % ring.length;
            }
            float db = (float) (20 * Math.log10(Math.sqrt(sum / got) / 32768.0 + 1e-9));

            for (int i = 0; i < N; i++) {
                re[i] = win[i] * hann[i];
                im[i] = 0;
            }
            fft.transform(re, im);
            for (int k = 0; k < N / 2; k++) {
                double amp = Math.sqrt(re[k] * re[k] + im[k] * im[k]) / norm;
                sp[k] = (float) (20 * Math.log10(amp / 32768.0 + 1e-12));
            }

            // dominant frequency with parabolic interpolation on the dB spectrum
            int best = kMin;
            for (int k = kMin + 1; k <= kMax; k++) if (sp[k] > sp[best]) best = k;
            float a = sp[best - 1], b = sp[best], c = sp[best + 1];
            float den = a - 2 * b + c;
            float p = den != 0 ? 0.5f * (a - c) / den : 0f;
            if (p > 0.5f) p = 0.5f;
            if (p < -0.5f) p = -0.5f;
            float hz = (best + p) * SR / (float) N;
            float pk = b - 0.25f * (a - c) * p;

            // spectral flatness 100 Hz - 8 kHz (1 = noise, 0 = pure tone)
            double logSum = 0, linSum = 0;
            for (int k = fLo; k <= fHi; k++) {
                double pw = Math.pow(10, sp[k] / 10.0);
                linSum += pw;
                logSum += Math.log(pw + 1e-30);
            }
            int cnt = fHi - fLo + 1;
            float flat = (float) (Math.exp(logSum / cnt) / (linSum / cnt + 1e-30));
            boolean hum = humAt(sp, 50) || humAt(sp, 60);

            synchronized (spectrum) {
                System.arraycopy(sp, 0, spectrum, 0, sp.length);
            }
            levelDb = db;
            peakHz = hz;
            peakDb = pk;

            // adaptive noise floor: falls quickly, rises slowly
            float fl = floorDb;
            if (db < fl) fl += (db - fl) * 0.2f;
            else fl += (db - fl) * 0.003f;
            floorDb = fl;

            long now = SystemClock.elapsedRealtime();
            boolean warm = now - startMs > 3000;
            float thr = SOUND_THR[sensitivity];

            if (capture != null) {
                int n = Math.min(got, capture.length - capPos);
                System.arraycopy(hop, 0, capture, capPos, n);
                capPos += n;
                capHops++;
                if (db > capFloor + thr / 2) capLoud++;
                if (capHops <= 10 && db > capDb) {
                    capDb = db;
                    capHz = hz;
                    capFlat = flat;
                    capHum = hum;
                }
                if (capPos >= capture.length) {
                    EventStore.Ev e = new EventStore.Ev();
                    e.time = capTime;
                    e.type = "sound";
                    e.hz = capHz;
                    e.db = capDb;
                    e.dur = capLoud * HOP / (float) SR;
                    e.guess = Classifier.sound(capHz, capFlat, capHum, e.dur);
                    try {
                        File dir = new File(app.getFilesDir(), "clips");
                        //noinspection ResultOfMethodCallIgnored
                        dir.mkdirs();
                        File f = new File(dir, "clip_" + capTime + ".wav");
                        writeWav(f, capture, capture.length);
                        e.file = f.getAbsolutePath();
                    } catch (IOException ignored) {
                    }
                    addEvent(e);
                    capture = null;
                    lastSoundEvent = now;
                }
            } else if (warm && db > fl + thr && db > -75f && now - lastSoundEvent > 4000) {
                capture = new short[SR * 5]; // 2 s before + 3 s after
                for (int i = 0; i < ring.length; i++) capture[i] = ring[(ringPos + i) % ring.length];
                capPos = ring.length;
                capTime = System.currentTimeMillis();
                capDb = db;
                capHz = hz;
                capFlat = flat;
                capHum = hum;
                capFloor = fl;
                capHops = 0;
                capLoud = 1;
            }
        }
        try {
            rec.stop();
        } catch (IllegalStateException ignored) {
        }
        rec.release();
    }

    /** True if at least two harmonics of the mains frequency stand out of the spectrum. */
    private static boolean humAt(float[] sp, double base) {
        int c = 0;
        for (int h = 1; h <= 4; h++) {
            int k = (int) Math.round(h * base * N / SR);
            if (k - 6 < 0 || k + 6 >= sp.length) break;
            float side = (sp[k - 5] + sp[k + 5] + sp[k - 6] + sp[k + 6]) / 4f;
            float pk = Math.max(sp[k], Math.max(sp[k - 1], sp[k + 1]));
            if (pk - side > 10 && pk > -100) c++;
        }
        return c >= 2;
    }

    private static void writeWav(File f, short[] d, int n) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        b.putInt(36 + n * 2);
        b.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        b.putInt(16);
        b.putShort((short) 1);
        b.putShort((short) 1);
        b.putInt(SR);
        b.putInt(SR * 2);
        b.putShort((short) 2);
        b.putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII));
        b.putInt(n * 2);
        for (int i = 0; i < n; i++) b.putShort(d[i]);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(b.array());
        }
    }
}
