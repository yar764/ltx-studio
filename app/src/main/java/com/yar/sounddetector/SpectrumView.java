package com.yar.sounddetector;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.View;

import java.util.Arrays;
import java.util.Locale;

/** Live spectrum on a logarithmic frequency axis, 20 Hz - 20 kHz. */
public class SpectrumView extends View {
    private static final float F_MIN = 20f, F_MAX = 20000f, DB_MIN = -130f, DB_MAX = -30f;
    private static final int[] GRID = {50, 100, 200, 500, 1000, 2000, 5000, 10000};

    private final float[] disp = new float[Engine.N / 2];
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint peak = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Path area = new Path();
    private final float dens;
    private float peakHz;
    private boolean showPeak;

    public SpectrumView(Context c) {
        super(c);
        dens = c.getResources().getDisplayMetrics().density;
        Arrays.fill(disp, DB_MIN);
        line.setColor(0xFF3DDC97);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(1.6f * dens);
        fill.setStyle(Paint.Style.FILL);
        grid.setColor(0x22FFFFFF);
        grid.setStrokeWidth(dens);
        text.setColor(0xFF8B949E);
        text.setTextSize(11 * dens);
        peak.setColor(0xFFFFC857);
        peak.setStrokeWidth(1.2f * dens);
        peak.setTextSize(12 * dens);
    }

    public void update(float[] src, float hz, boolean show) {
        for (int i = 0; i < disp.length; i++) {
            float decayed = disp[i] - 2.5f;
            disp[i] = Math.max(src[i], decayed);
        }
        peakHz = hz;
        showPeak = show;
        invalidate();
    }

    private float xOf(float f, float left, float w) {
        return left + (float) (Math.log10(f / F_MIN) / Math.log10(F_MAX / F_MIN)) * w;
    }

    @Override
    protected void onDraw(Canvas cv) {
        float W = getWidth(), H = getHeight();
        float left = 4 * dens, right = W - 4 * dens, top = 8 * dens, bottom = H - 18 * dens;
        float w = right - left, h = bottom - top;
        if (w <= 0 || h <= 0) return;

        for (int g : GRID) {
            float x = xOf(g, left, w);
            cv.drawLine(x, top, x, bottom, grid);
            String lab = g >= 1000 ? (g / 1000) + "k" : String.valueOf(g);
            if (W < 420 * dens && (g == 200 || g == 2000)) continue;
            cv.drawText(lab, x - text.measureText(lab) / 2, H - 4 * dens, text);
        }
        cv.drawText("Hz", right - text.measureText("Hz"), H - 4 * dens, text);

        path.reset();
        area.reset();
        int px = (int) w;
        double ratio = F_MAX / F_MIN;
        for (int i = 0; i <= px; i++) {
            double f0 = F_MIN * Math.pow(ratio, i / (double) px);
            double f1 = F_MIN * Math.pow(ratio, (i + 1) / (double) px);
            int k0 = (int) (f0 * Engine.N / Engine.SR);
            int k1 = Math.max(k0, (int) (f1 * Engine.N / Engine.SR));
            k0 = Math.max(1, Math.min(disp.length - 1, k0));
            k1 = Math.max(1, Math.min(disp.length - 1, k1));
            float m = DB_MIN;
            for (int k = k0; k <= k1; k++) if (disp[k] > m) m = disp[k];
            float t = (m - DB_MIN) / (DB_MAX - DB_MIN);
            t = Math.max(0f, Math.min(1f, t));
            float x = left + i, y = bottom - t * h;
            if (i == 0) {
                path.moveTo(x, y);
                area.moveTo(x, bottom);
            }
            path.lineTo(x, y);
            area.lineTo(x, y);
        }
        area.lineTo(right, bottom);
        area.close();
        fill.setShader(new LinearGradient(0, top, 0, bottom, 0x663DDC97, 0x003DDC97, Shader.TileMode.CLAMP));
        cv.drawPath(area, fill);
        cv.drawPath(path, line);

        if (showPeak && peakHz >= F_MIN && peakHz <= F_MAX) {
            float x = xOf(peakHz, left, w);
            cv.drawLine(x, top, x, bottom, peak);
            String lab = String.format(Locale.US, "%.1f Hz", peakHz);
            float tw = peak.measureText(lab);
            float tx = x + 6 * dens;
            if (tx + tw > right) tx = x - 6 * dens - tw;
            cv.drawText(lab, tx, top + 14 * dens, peak);
        }
    }
}
