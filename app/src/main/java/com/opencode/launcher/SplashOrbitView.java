package com.opencode.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/** Aneis orbitais do splash: circulos concentricos, arcos girando em
 *  direcoes opostas, anel tracejado e pontos orbitando o logo Ysy. */
public class SplashOrbitView extends View {

    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcSoftPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();

    private float density;

    public SplashOrbitView(Context context) {
        super(context);
        init(context);
    }

    public SplashOrbitView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public SplashOrbitView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        density = context.getResources().getDisplayMetrics().density;
        setWillNotDraw(false);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(1f * density);

        dashPaint.setStyle(Paint.Style.STROKE);
        dashPaint.setStrokeWidth(1.2f * density);
        dashPaint.setColor(0x3D5EEAD4);
        dashPaint.setPathEffect(new DashPathEffect(
                new float[]{2.5f * density, 7.5f * density}, 0f));

        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeWidth(2.4f * density);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        arcPaint.setColor(0xD95EEAD4);

        arcSoftPaint.setStyle(Paint.Style.STROKE);
        arcSoftPaint.setStrokeWidth(1.6f * density);
        arcSoftPaint.setStrokeCap(Paint.Cap.ROUND);
        arcSoftPaint.setColor(0x59E6EDF3);

        glowPaint.setStyle(Paint.Style.FILL);
        dotPaint.setStyle(Paint.Style.FILL);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float u = Math.min(w, h) / 168f;
        float rInner = 56f * u;
        float rMid = 66f * u;
        float rOuter = 77f * u;

        long now = SystemClock.uptimeMillis();
        float deg = (now % 18000L) / 18000f * 360f;

        // Aneis estaticos bem discretos.
        ringPaint.setColor(0x265EEAD4);
        canvas.drawCircle(cx, cy, rInner, ringPaint);
        ringPaint.setColor(0x14FFFFFF);
        canvas.drawCircle(cx, cy, rMid, ringPaint);
        ringPaint.setColor(0x1F5EEAD4);
        canvas.drawCircle(cx, cy, rOuter, ringPaint);

        // Anel tracejado girando devagar.
        canvas.save();
        canvas.rotate(deg * 0.55f, cx, cy);
        canvas.drawCircle(cx, cy, rMid, dashPaint);
        canvas.restore();

        // Arco principal teal (gira no sentido horario).
        oval.set(cx - rOuter, cy - rOuter, cx + rOuter, cy + rOuter);
        canvas.drawArc(oval, -90f + deg, 88f, false, arcPaint);

        // Arco secundario claro (gira ao contrario).
        oval.set(cx - rInner, cy - rInner, cx + rInner, cy + rInner);
        canvas.drawArc(oval, 40f - deg * 1.35f, 46f, false, arcSoftPaint);

        // Ponto orbitando no anel externo, na cabeca do arco principal.
        double a1 = Math.toRadians(-90f + deg);
        float x1 = cx + (float) Math.cos(a1) * rOuter;
        float y1 = cy + (float) Math.sin(a1) * rOuter;
        glowPaint.setColor(0x335EEAD4);
        canvas.drawCircle(x1, y1, 7.5f * u, glowPaint);
        dotPaint.setColor(0xFF5EEAD4);
        canvas.drawCircle(x1, y1, 3f * u, dotPaint);

        // Ponto menor no anel interno, na cabeca do arco secundario.
        double a2 = Math.toRadians(40f - deg * 1.35f + 46f);
        float x2 = cx + (float) Math.cos(a2) * rInner;
        float y2 = cy + (float) Math.sin(a2) * rInner;
        glowPaint.setColor(0x22E6EDF3);
        canvas.drawCircle(x2, y2, 5f * u, glowPaint);
        dotPaint.setColor(0xCCE6EDF3);
        canvas.drawCircle(x2, y2, 1.9f * u, dotPaint);

        if (isShown()) postInvalidateOnAnimation();
    }
}
