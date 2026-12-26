package com.opencode.launcher;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import android.view.Display;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Diagnostico de ~30 s: FPS y frames perdidos del hilo de UI (Choreographer)
 * y del WebView (requestAnimationFrame), memoria PSS, datos de app/WebView y
 * las ultimas lineas del buffer YsyLog (launcher + consola WebView).
 *
 * No usa root ni logcat: mide lo que el propio proceso puede ver y guarda un
 * informe de texto compartible.
 */
final class DiagnosticsRecorder {
    static final int DURATION_MS = 30_000;

    interface Listener {
        void onProgress(int secondsLeft);
        void onFinished(String report, File file);
        void onCancelled();
    }

    private final Activity activity;
    private final WebView web;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String extraInfo;

    private boolean running;
    private boolean finishing;
    private long startWall;
    private long startNs;
    private long lastFrameNs;
    private long frameCount;
    private final List<Float> frameMs = new ArrayList<>();
    private float refreshRate = 60f;
    private int worstFrames;
    private int framesOver2x;
    private int framesOver3x;
    private int droppedNative;

    private long memStartKb = -1;
    private long memPeakKb;
    private long memSumKb;
    private int memSamples;
    private long memEndKb = -1;
    private long availStartMb = -1;
    private long availMinMb = Long.MAX_VALUE;

    private String webJson = "";
    private boolean webCollected;
    private boolean jsSamplerRequested;
    private final StringBuilder progress = new StringBuilder();
    private String errorText = "";

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            sampleMemory();
            long leftMs = startWall + DURATION_MS - System.currentTimeMillis();
            int left = (int) Math.max(0, Math.ceil(leftMs / 1000.0));
            if (listener != null) listener.onProgress(left);
            main.postDelayed(this, 1000);
        }
    };

    private final Runnable finishTask = new Runnable() {
        @Override
        public void run() {
            if (running) finish();
        }
    };

    private final Choreographer.FrameCallback frameCb = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running) return;
            if (lastFrameNs != 0L) {
                float dtMs = (frameTimeNanos - lastFrameNs) / 1_000_000f;
                if (dtMs > 0f && dtMs < 5000f) {
                    frameCount++;
                    frameMs.add(dtMs);
                    if (dtMs > worstFrames) worstFrames = (int) dtMs;
                    float budget = 1000f / Math.max(30f, refreshRate);
                    if (dtMs > budget * 2f) {
                        framesOver2x++;
                        droppedNative += Math.max(1, Math.round(dtMs / budget) - 1);
                    }
                    if (dtMs > budget * 3f) framesOver3x++;
                }
            }
            lastFrameNs = frameTimeNanos;
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    DiagnosticsRecorder(Activity activity, WebView web, String extraInfo, Listener listener) {
        this.activity = activity;
        this.web = web;
        this.extraInfo = extraInfo == null ? "" : extraInfo;
        this.listener = listener;
    }

    boolean isRunning() {
        return running;
    }

    void start() {
        if (running) return;
        running = true;
        finishing = false;
        startWall = System.currentTimeMillis();
        startNs = System.nanoTime();
        lastFrameNs = 0L;
        frameMs.clear();
        frameCount = 0;
        worstFrames = 0;
        framesOver2x = 0;
        framesOver3x = 0;
        droppedNative = 0;
        memStartKb = -1;
        memEndKb = -1;
        memPeakKb = 0;
        memSumKb = 0;
        memSamples = 0;
        availStartMb = -1;
        availMinMb = Long.MAX_VALUE;
        webJson = "";
        webCollected = false;
        progress.setLength(0);
        errorText = "";
        detectRefreshRate();
        sampleMemory();
        Choreographer.getInstance().postFrameCallback(frameCb);
        startWebSampler();
        main.post(tick);
        main.postDelayed(finishTask, DURATION_MS);
    }

    /** Cancela sin generar informe. */
    void cancel() {
        if (!running && !finishing) return;
        running = false;
        finishing = false;
        main.removeCallbacks(tick);
        main.removeCallbacks(finishTask);
        try {
            Choreographer.getInstance().removeFrameCallback(frameCb);
        } catch (Exception ignored) {
        }
        stopWebSampler();
        if (listener != null) listener.onCancelled();
    }

    private void detectRefreshRate() {
        refreshRate = 60f;
        try {
            Display d = null;
            if (Build.VERSION.SDK_INT >= 30) d = activity.getDisplay();
            if (d == null) d = activity.getWindowManager().getDefaultDisplay();
            if (d != null && d.getRefreshRate() > 0f) refreshRate = d.getRefreshRate();
        } catch (Exception ignored) {
        }
    }

    private void startWebSampler() {
        if (web == null) return;
        try {
            String js = "(function(){try{"
                    + "var s=window.__ysyDiag={start:performance.now(),last:performance.now(),"
                    + "frames:0,worst:0,over2x:0,dropped:0,active:true};"
                    + "function f(t){try{if(!s.active)return;var dt=t-s.last;s.last=t;"
                    + "if(dt>0&&dt<5000){s.frames++;if(dt>s.worst)s.worst=dt;"
                    + "if(dt>33.4){s.over2x++;s.dropped+=Math.max(1,Math.round(dt/16.667)-1);}}"
                    + "requestAnimationFrame(f);}catch(e){s.active=false;}}"
                    + "requestAnimationFrame(f);return 'ok';"
                    + "}catch(e){return 'ERR:'+e;}})()";
            web.evaluateJavascript(js, v -> jsSamplerRequested = true);
        } catch (Exception e) {
            jsSamplerRequested = false;
        }
    }

    private static final String STOP_WEB_JS =
            "(function(){try{var s=window.__ysyDiag;if(!s)return '';s.active=false;"
                    + "var dur=Math.max(1,performance.now()-s.start);"
                    + "return JSON.stringify({frames:s.frames,dur:dur,worst:s.worst,"
                    + "over2x:s.over2x,dropped:s.dropped});}catch(e){return '';}})()";

    private void stopWebSampler() {
        if (web == null) return;
        try {
            web.evaluateJavascript(STOP_WEB_JS, null);
        } catch (Exception ignored) {
        }
    }

    private void sampleMemory() {
        try {
            Debug.MemoryInfo mi = new Debug.MemoryInfo();
            Debug.getMemoryInfo(mi);
            long pss = mi.getTotalPss();
            if (memStartKb < 0) memStartKb = pss;
            if (pss > memPeakKb) memPeakKb = pss;
            memEndKb = pss;
            memSumKb += pss;
            memSamples++;
        } catch (Exception ignored) {
        }
        try {
            ActivityManager am = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(info);
                long mb = info.availMem / (1024L * 1024L);
                if (availStartMb < 0) availStartMb = mb;
                if (mb < availMinMb) availMinMb = mb;
            }
        } catch (Exception ignored) {
        }
    }

    private void finish() {
        if (!running || finishing) return;
        finishing = true;
        running = false;
        main.removeCallbacks(tick);
        main.removeCallbacks(finishTask);
        try {
            Choreographer.getInstance().removeFrameCallback(frameCb);
        } catch (Exception ignored) {
        }
        sampleMemory();
        if (web == null) {
            webCollected = true;
            completeReport();
            return;
        }
        final Runnable fallback = () -> {
            if (!webCollected) {
                webCollected = true;
                completeReport();
            }
        };
        main.postDelayed(fallback, 1400);
        try {
            web.evaluateJavascript(STOP_WEB_JS, value -> {
                webJson = decodeJsString(value);
                webCollected = true;
                completeReport();
            });
        } catch (Exception e) {
            if (!webCollected) {
                webCollected = true;
                completeReport();
            }
        }
    }

    private static String decodeJsString(String value) {
        if (value == null) return "";
        String v = value.trim();
        if (v.isEmpty() || "null".equals(v) || "undefined".equals(v)) return "";
        try {
            JSONArray wrapper = new JSONArray("[" + v + "]");
            Object o = wrapper.opt(0);
            return o == null || o == JSONObject.NULL ? "" : String.valueOf(o);
        } catch (Exception e) {
            // Algunos WebView devuelven el JSON ya sin comillas.
            if (v.startsWith("{") && v.endsWith("}")) return v;
            return "";
        }
    }

    private void completeReport() {
        if (finishing && listener == null) return;
        // Evita completar dos veces (callback + fallback).
        if (!finishing) return;
        finishing = false;
        long elapsedMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        String report = buildReport(elapsedMs);
        File file = null;
        try {
            file = writeReport(activity, report);
        } catch (Exception e) {
            errorText = e.getMessage() == null ? e.toString() : e.getMessage();
        }
        if (listener != null) listener.onFinished(report, file);
    }

    private String buildReport(long elapsedMs) {
        double elapsedSec = elapsedMs / 1000.0;
        float budget = 1000f / Math.max(30f, refreshRate);
        double fps = frameCount / elapsedSec;
        StringBuilder sb = new StringBuilder();
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US);
        sb.append("YsyCode — Diagnóstico de desempenho\n");
        sb.append("Gerado em: ").append(iso.format(new Date())).append('\n');
        sb.append("Duração: ").append(String.format(Locale.US, "%.2f", elapsedSec)).append(" s\n");

        try {
            Context ctx = activity;
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            String ver = pi.versionName == null ? "?" : pi.versionName;
            long code = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            sb.append("App: ").append(ver).append(" (").append(code).append(") ")
                    .append(ctx.getPackageName()).append('\n');
        } catch (Exception e) {
            sb.append("App: ").append(activity.getPackageName()).append('\n');
        }
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (SDK ")
                .append(Build.VERSION.SDK_INT).append(") · ").append(Build.MANUFACTURER)
                .append(' ').append(Build.MODEL).append('\n');
        try {
            PackageInfo wp = WebView.getCurrentWebViewPackage();
            if (wp != null) {
                sb.append("WebView: ").append(wp.packageName).append(' ')
                        .append(wp.versionName).append('\n');
            }
        } catch (Exception ignored) {
        }
        try {
            String ua = WebSettings.getDefaultUserAgent(activity);
            if (ua != null && !ua.isEmpty()) {
                String shortUa = ua.length() > 180 ? ua.substring(0, 180) + "…" : ua;
                sb.append("WebView UA: ").append(shortUa).append('\n');
            }
        } catch (Exception ignored) {
        }
        if (!extraInfo.isEmpty()) {
            sb.append("Runtime/Servidor: ").append(extraInfo.replace('\n', ' ')).append('\n');
        }
        sb.append(String.format(Locale.US, "Tela: %.1f Hz (orçamento %.2f ms/frame)%n",
                refreshRate, budget));
        sb.append('\n');

        sb.append("[FPS — thread de UI nativa / Choreographer]\n");
        sb.append(String.format(Locale.US,
                "Frames: %d em %.2f s · FPS médio: %.1f%n", frameCount, elapsedSec, fps));
        sb.append(String.format(Locale.US,
                "Pior frame: %d ms · frames >2x orçamento: %d · >3x: %d · perdidos (est.): %d%n",
                worstFrames, framesOver2x, framesOver3x, droppedNative));
        int over = 0;
        double sumMs = 0;
        for (float f : frameMs) {
            sumMs += f;
            if (f > budget * 1.5f) over++;
        }
        sb.append(String.format(Locale.US,
                "Frame médio: %.2f ms · frames acima de 1,5x orçamento: %d de %d%n",
                frameCount > 0 ? sumMs / frameCount : 0.0, over, frameCount));

        sb.append("\n[FPS — WebView (requestAnimationFrame)]\n");
        if (webJson != null && !webJson.isEmpty()) {
            try {
                JSONObject w = new JSONObject(webJson);
                double dur = w.optDouble("dur", 0);
                long frames = w.optLong("frames", 0);
                double wfps = dur > 0 ? frames / (dur / 1000.0) : 0;
                sb.append(String.format(Locale.US,
                        "Frames: %d em %.2f s · FPS médio: %.1f%n", frames, dur / 1000.0, wfps));
                sb.append(String.format(Locale.US,
                        "Pior frame: %.1f ms · >33 ms: %d · perdidos (est.): %d%n",
                        w.optDouble("worst", 0), w.optLong("over2x", 0), w.optLong("dropped", 0)));
            } catch (Exception e) {
                sb.append("Resposta inválida do WebView: ").append(webJson).append('\n');
            }
        } else {
            sb.append("Não disponível (a página não respondeu ao rAF ou o WebView não estava carregado).\n");
        }

        sb.append("\n[Memória do app]\n");
        if (memStartKb >= 0 && memSamples > 0) {
            sb.append(String.format(Locale.US,
                    "PSS: início %.1f MB · pico %.1f MB · fim %.1f MB · média %.1f MB (%d amostras)%n",
                    memStartKb / 1024.0, memPeakKb / 1024.0, memEndKb / 1024.0,
                    (memSumKb / (double) memSamples) / 1024.0, memSamples));
        } else {
            sb.append("PSS não disponível.\n");
        }
        Runtime rt = Runtime.getRuntime();
        sb.append(String.format(Locale.US,
                "Heap Java: usado %.1f MB · total %.1f MB · máx %.1f MB%n",
                (rt.totalMemory() - rt.freeMemory()) / 1048576.0,
                rt.totalMemory() / 1048576.0, rt.maxMemory() / 1048576.0));
        if (availStartMb >= 0) {
            sb.append("Memória livre do sistema: início ").append(availStartMb)
                    .append(" MB · mínima ").append(availMinMb).append(" MB\n");
        }

        sb.append("\n[Logs recentes do app / consola WebView]\n");
        List<String> logs = YsyLog.recent(180);
        if (logs.isEmpty()) {
            sb.append("(sem linhas registadas nesta sessão)\n");
        } else {
            for (String l : logs) sb.append(l).append('\n');
        }
        if (errorText != null && !errorText.isEmpty()) {
            sb.append("\nNota ao guardar: ").append(errorText).append('\n');
        }
        return sb.toString();
    }

    /** Guarda el informe en files/diagnostics (compartible via FileProvider). */
    static File writeReport(Context ctx, String report) throws Exception {
        File dir = new File(ctx.getFilesDir(), "diagnostics");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new Exception("Não foi possível criar a pasta de diagnósticos");
        }
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        File out = new File(dir, "ysycode-diagnostics-" + f.format(new Date()) + ".txt");
        try (FileOutputStream fos = new FileOutputStream(out, false)) {
            fos.write((report == null ? "" : report).getBytes(StandardCharsets.UTF_8));
        }
        try {
            out.setReadable(true, false);
        } catch (Exception ignored) {
        }
        // Mantem no maximo os 10 ultimos informes.
        try {
            File[] all = dir.listFiles();
            if (all != null && all.length > 10) {
                java.util.Arrays.sort(all, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                for (int i = 0; i < all.length - 10; i++) {
                    //noinspection ResultOfMethodCallIgnored
                    all[i].delete();
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }
}
