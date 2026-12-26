package com.opencode.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

import java.util.Random;

/** Fundo do splash YsyCode: gradiente Midnight Teal, grade de pontos,
 *  brilhos radiais suaves e particulas teal flutuando devagar.
 *
 *  A animacao roda a ~30 fps e so enquanto o splash esta visivel na janela;
 *  ao esconder/destacar, o loop e cancelado sozinho e nao consome CPU/GPU
 *  durante o resto do uso do app. */
public class SplashBackdropView extends View {

    private static final int PARTICLE_COUNT = 16;
    /** ~30 fps: movimento suave sem segurar o compositor a 60/120 Hz. */
    private static final long FRAME_MS = 33L;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint particlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float[] gridPoints = new float[0];
    private final float[] px = new float[PARTICLE_COUNT];
    private final float[] py = new float[PARTICLE_COUNT];
    private final float[] pr = new float[PARTICLE_COUNT];
    private final float[] ps = new float[PARTICLE_COUNT];
    private final float[] pa = new float[PARTICLE_COUNT];
    private final float[] pp = new float[PARTICLE_COUNT];
    private final int[] pc = new int[PARTICLE_COUNT];

    private Shader glowTopShader;
    private Shader glowBottomShader;
    private float glowTopCx, glowTopCy, glowTopR;
    private float glowBottomCx, glowBottomCy, glowBottomR;

    private float density;
    private long lastFrame;

    public SplashBackdropView(Context context) {
        super(context);
        init(context);
    }

    public SplashBackdropView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public SplashBackdropView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        density = context.getResources().getDisplayMetrics().density;
        setWillNotDraw(false);

        dotPaint.setColor(0x1894A3B8);
        dotPaint.setStrokeWidth(1.9f * density);
        dotPaint.setStrokeCap(Paint.Cap.ROUND);

        particlePaint.setStyle(Paint.Style.FILL);

        Random rnd = new Random(0x59535959L);
        for (int i = 0; i < PARTICLE_COUNT; i++) {
            px[i] = rnd.nextFloat();
            py[i] = rnd.nextFloat();
            pr[i] = (1.1f + rnd.nextFloat() * 2.0f) * density;
            ps[i] = 0.008f + rnd.nextFloat() * 0.018f;
            pa[i] = 0.06f + rnd.nextFloat() * 0.20f;
            pp[i] = rnd.nextFloat() * 6.2831853f;
            // 3 de cada 4 particulas em teal; o resto branco suave.
            pc[i] = (i % 4 == 0) ? 0xE6EDF3 : 0x5EEAD4;
        }
        lastFrame = 0L;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;

        bgPaint.setShader(new LinearGradient(
                0f, 0f, 0f, h,
                new int[]{0xFF07090B, 0xFF0B0D10, 0xFF0C1114},
                new float[]{0f, 0.46f, 1f},
                Shader.TileMode.CLAMP));

        glowTopCx = w * 0.5f;
        glowTopCy = h * 0.34f;
        glowTopR = Math.max(w * 0.78f, h * 0.34f);
        glowTopShader = new RadialGradient(
                glowTopCx, glowTopCy, glowTopR,
                new int[]{0x3014B8A6, 0x145EEAD4, 0x000B0D10},
                new float[]{0f, 0.46f, 1f},
                Shader.TileMode.CLAMP);

        glowBottomCx = w * 0.88f;
        glowBottomCy = h * 0.92f;
        glowBottomR = w * 0.85f;
        glowBottomShader = new RadialGradient(
                glowBottomCx, glowBottomCy, glowBottomR,
                new int[]{0x240F766E, 0x0007090B},
                new float[]{0f, 1f},
                Shader.TileMode.CLAMP);

        float spacing = 26f * density;
        int cols = (int) Math.ceil(w / spacing) + 1;
        int rows = (int) Math.ceil(h / spacing) + 1;
        float offX = (w - (cols - 1) * spacing) * 0.5f;
        float offY = (h - (rows - 1) * spacing) * 0.5f;
        gridPoints = new float[cols * rows * 2];
        int k = 0;
        for (int r = 0; r < rows; r++) {
            float y = offY + r * spacing;
            for (int c = 0; c < cols; c++) {
                gridPoints[k++] = offX + c * spacing;
                gridPoints[k++] = y;
            }
        }
    }

    private boolean canAnimate() {
        return isAttachedToWindow() && getWindowVisibility() == VISIBLE && isShown();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        lastFrame = 0L;
        if (visibility == VISIBLE) invalidate();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        lastFrame = 0L;
        if (visibility == VISIBLE) invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        canvas.drawRect(0f, 0f, w, h, bgPaint);

        long now = SystemClock.uptimeMillis();
        float dt = 0f;
        if (lastFrame != 0L) {
            dt = Math.min(0.05f, (now - lastFrame) / 1000f);
        }
        lastFrame = now;

        // Brilho radial respirando devagar (periodos longos, sem piscar).
        float topA = 0.80f + 0.20f * (float) Math.sin(now * 0.00072f);
        float bottomA = 0.80f + 0.20f * (float) Math.sin(now * 0.00056f + 1.7f);
        glowPaint.setShader(glowTopShader);
        glowPaint.setAlpha(Math.max(0, Math.min(255, Math.round(topA * 255f))));
        canvas.drawCircle(glowTopCx, glowTopCy, glowTopR, glowPaint);
        glowPaint.setShader(glowBottomShader);
        glowPaint.setAlpha(Math.max(0, Math.min(255, Math.round(bottomA * 255f))));
        canvas.drawCircle(glowBottomCx, glowBottomCy, glowBottomR, glowPaint);
        glowPaint.setShader(null);
        glowPaint.setAlpha(255);

        if (gridPoints.length >= 2) {
            canvas.drawPoints(gridPoints, 0, gridPoints.length, dotPaint);
        }

        for (int i = 0; i < PARTICLE_COUNT; i++) {
            if (dt > 0f) {
                py[i] -= ps[i] * dt;
                if (py[i] < -0.02f) {
                    py[i] += 1.04f;
                    px[i] = (px[i] + 0.371f) % 1f;
                }
            }
            float sway = (float) Math.sin(now * 0.00042f + pp[i]) * 7f * density;
            float alpha = pa[i] * (0.55f + 0.45f * (float) Math.sin(now * 0.0011f + pp[i] * 1.7f));
            int a = Math.max(0, Math.min(255, (int) (alpha * 255f)));
            int base = pc[i];
            particlePaint.setColor(Color.argb(a,
                    (base >> 16) & 0xFF, (base >> 8) & 0xFF, base & 0xFF));
            canvas.drawCircle(px[i] * w + sway, py[i] * h, pr[i], particlePaint);
        }

        if (canAnimate()) postInvalidateDelayed(FRAME_MS);
    }
}
