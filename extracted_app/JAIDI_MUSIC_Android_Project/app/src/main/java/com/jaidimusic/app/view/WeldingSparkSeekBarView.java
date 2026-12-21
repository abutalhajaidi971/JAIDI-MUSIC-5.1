package com.jaidimusic.app.view;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

import java.util.Random;

/**
 * High-intensity realistic "Welding Spark" Seekbar View:
 * - Core Flash: bright white (#FFFFFF) center fading into electric cyan-blue (#00E5FF)
 * - 12 sharp glowing golden-orange & warm-white spark streaks (#FFB300, #FF6D00, #FFF8E1)
 *   shooting outward/downward with gravity & fade trails while playing
 * - Pause Behavior: smoothly extinguishes flying sparks while keeping a subtle glowing ember
 * - Theme-adaptive colors across Default, Extra Black (AMOLED), and White themes
 */
public class WeldingSparkSeekBarView extends View {
    private static final int SPARK_COUNT = 12;
    private static final int[] SPARK_COLORS = new int[]{
            0xFFB300, // Golden amber
            0xFF6D00, // Hot orange
            0xFFF8E1  // Warm white-gold
    };

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint beamPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint filamentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint emberPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sparkStreakPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sparkTipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final float[] sx = new float[SPARK_COUNT];
    private final float[] sy = new float[SPARK_COUNT];
    private final float[] px = new float[SPARK_COUNT];
    private final float[] py = new float[SPARK_COUNT];
    private final float[] svx = new float[SPARK_COUNT];
    private final float[] svy = new float[SPARK_COUNT];
    private final float[] slife = new float[SPARK_COUNT];
    private final float[] smax = new float[SPARK_COUNT];
    private final float[] swidth = new float[SPARK_COUNT];
    private final int[] scolor = new int[SPARK_COUNT];

    private final Random random = new Random();
    private float progress = 0f;
    private boolean playing = false;
    private String themeMode = "default";
    private boolean hasLiveSparks = false;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            invalidate();
            if (playing || hasLiveSparks) {
                postOnAnimation(this);
            }
        }
    };

    public WeldingSparkSeekBarView(Context context) {
        this(context, null);
    }

    public WeldingSparkSeekBarView(Context context, AttributeSet attrs) {
        super(context, attrs);
        float d = context.getResources().getDisplayMetrics().density;

        trackPaint.setStrokeCap(Paint.Cap.ROUND);
        trackPaint.setStrokeWidth(4f * d);
        glowTrackPaint.setStrokeCap(Paint.Cap.ROUND);
        glowTrackPaint.setStrokeWidth(8.5f * d);
        beamPaint.setStrokeCap(Paint.Cap.ROUND);
        beamPaint.setStrokeWidth(4f * d);
        filamentPaint.setStrokeCap(Paint.Cap.ROUND);
        filamentPaint.setStrokeWidth(1.6f * d);

        thumbPaint.setColor(Color.WHITE);
        thumbBorderPaint.setStyle(Paint.Style.STROKE);
        thumbBorderPaint.setStrokeWidth(1.6f * d);

        sparkStreakPaint.setStrokeCap(Paint.Cap.ROUND);

        for (int i = 0; i < SPARK_COUNT; i++) {
            slife[i] = 999f;
            smax[i] = 24f;
            swidth[i] = (1.0f + (i % 3) * 0.45f) * d;
            scolor[i] = SPARK_COLORS[i % SPARK_COLORS.length];
        }
        applyThemeColors();
    }

    public void setTheme(String theme) {
        if (theme == null) theme = "default";
        this.themeMode = theme;
        applyThemeColors();
        invalidate();
    }

    private void applyThemeColors() {
        if ("amoled".equals(themeMode)) {
            trackPaint.setColor(0xFF2A2A2A);
            glowTrackPaint.setColor(0x6600E5FF);
            filamentPaint.setColor(0xF0FFFFFF);
            thumbBorderPaint.setColor(0xFF00E5FF);
        } else if ("white".equals(themeMode)) {
            trackPaint.setColor(0xFFCBD5E1);
            glowTrackPaint.setColor(0x470284C7);
            filamentPaint.setColor(0xD9FFFFFF);
            thumbBorderPaint.setColor(0xFF0284C7);
        } else {
            trackPaint.setColor(0x478892B0);
            glowTrackPaint.setColor(0x5C00E5FF);
            filamentPaint.setColor(0xF0F0FDFF);
            thumbBorderPaint.setColor(0xFF00E5FF);
        }
    }

    public void setProgress(float ratio) {
        this.progress = Math.max(0f, Math.min(1f, ratio));
        invalidate();
    }

    public void setPlaying(boolean isPlaying) {
        if (this.playing == isPlaying) return;
        this.playing = isPlaying;
        removeCallbacks(ticker);
        postOnAnimation(ticker);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(ticker);
        super.onDetachedFromWindow();
    }

    private void spawnSpark(int i, float headX, float cy, float d) {
        float dirSign = random.nextFloat() < 0.72f ? 1f : -0.45f;
        double angle = Math.PI * (0.2 + random.nextFloat() * 0.95) * dirSign;
        float speed = (1.1f + random.nextFloat() * 2.4f) * d;
        sx[i] = headX + (random.nextFloat() - 0.5f) * 2f * d;
        sy[i] = cy + (random.nextFloat() - 0.5f) * 2f * d;
        px[i] = headX;
        py[i] = cy;
        svx[i] = (float) Math.cos(angle) * speed;
        svy[i] = (float) Math.sin(angle) * speed;
        slife[i] = 0f;
        smax[i] = 18f + random.nextFloat() * 22f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float d = getResources().getDisplayMetrics().density;
        float padX = 10f * d;
        float usableW = Math.max(1f, getWidth() - padX * 2f);
        float cy = getHeight() * 0.42f;
        float headX = padX + progress * usableW;

        canvas.drawLine(padX, cy, padX + usableW, cy, trackPaint);

        if (headX > padX + d) {
            int cStart = "white".equals(themeMode) ? 0xFF0F172A : ("amoled".equals(themeMode) ? 0xFF0077B6 : 0xFF0068FF);
            int cMid = "white".equals(themeMode) ? 0xFF0284C7 : 0xFF00E5FF;
            int cTip = "white".equals(themeMode) ? 0xFF38BDF8 : ("amoled".equals(themeMode) ? 0xFFFFFFFF : 0xFFECFCFF);
            beamPaint.setShader(new LinearGradient(
                    padX, cy, headX, cy,
                    new int[]{cStart, cMid, cTip},
                    new float[]{0f, 0.7f, 1f},
                    Shader.TileMode.CLAMP
            ));
            canvas.drawLine(padX, cy, headX, cy, glowTrackPaint);
            canvas.drawLine(padX, cy, headX, cy, beamPaint);
            float coreStart = Math.max(padX, headX - 32f * d);
            canvas.drawLine(coreStart, cy, headX, cy, filamentPaint);
        }

        // Core Flash RadialGradient (#FFFFFF -> #00E5FF)
        float glowRadius = (playing ? 21f : 13f) * d;
        int outerArc = "white".equals(themeMode) ? 0x7A0284C7 : 0x8A00E5FF;
        int outerClear = "white".equals(themeMode) ? 0x000284C7 : 0x0000E5FF;
        arcPaint.setShader(new RadialGradient(
                headX, cy, glowRadius,
                new int[]{0xFFFFFFFF, 0xEBCFFBFE, outerArc, outerClear},
                new float[]{0f, 0.24f, 0.54f, 1f},
                Shader.TileMode.CLAMP
        ));
        canvas.drawCircle(headX, cy, glowRadius, arcPaint);

        // Subtle warm ember glow (persists gently when paused)
        float emberR = (playing ? 10f : 8.5f) * d;
        emberPaint.setShader(new RadialGradient(
                headX, cy, emberR,
                new int[]{0xE6FFF8E1, playing ? 0x59FFB300 : 0x47FF6D00, 0x00FF6D00},
                new float[]{0f, 0.5f, 1f},
                Shader.TileMode.CLAMP
        ));
        canvas.drawCircle(headX, cy, emberR, emberPaint);

        // 12 flying golden-orange & warm-white spark streaks
        boolean alive = false;
        for (int i = 0; i < SPARK_COUNT; i++) {
            if (slife[i] >= smax[i] || sx[i] == 0f) {
                if (playing) {
                    spawnSpark(i, headX, cy, d);
                    alive = true;
                }
                continue;
            }
            px[i] = sx[i];
            py[i] = sy[i];
            sx[i] += svx[i];
            sy[i] += svy[i];
            svy[i] += (playing ? 0.085f : 0.11f) * d;
            svx[i] *= 0.985f;
            slife[i] += playing ? 1f : 2.1f;

            float alpha = Math.max(0f, 1f - (slife[i] / smax[i]));
            if (alpha > 0.02f) {
                alive = true;
                int aInt = Math.min(255, Math.max(0, (int) (alpha * 255f)));
                sparkStreakPaint.setColor((aInt << 24) | scolor[i]);
                sparkStreakPaint.setStrokeWidth(swidth[i]);
                canvas.drawLine(px[i] - svx[i] * 1.6f, py[i] - svy[i] * 1.6f, sx[i], sy[i], sparkStreakPaint);

                int tipA = Math.min(255, (int) (alpha * 1.2f * 255f));
                sparkTipPaint.setColor((tipA << 24) | 0xFFF8E1);
                canvas.drawCircle(sx[i], sy[i], Math.max(0.55f * d, swidth[i] * 0.52f), sparkTipPaint);
            }
        }
        hasLiveSparks = alive;

        // Crisp circular thumb knob core
        float thumbR = 5.5f * d;
        canvas.drawCircle(headX, cy, thumbR, thumbPaint);
        canvas.drawCircle(headX, cy, thumbR, thumbBorderPaint);
    }
}
