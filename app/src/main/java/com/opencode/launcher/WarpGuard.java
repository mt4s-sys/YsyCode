package com.opencode.launcher;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * WarpGuard: recuperacion automatica cuando un modelo free de opencode.ai
 * agota el limite diario de uso.
 *
 * Flujo:
 *  1. AgentEventWatcher ve un evento SSE "session.execution.failed" con un
 *     error que parece de limite/cuota (p. ej. provider.free-limit, 429,
 *     "Free usage limit reached", "usage limit", "quota"...).
 *  2. Si WARP esta activo (WarpClient.enabled + running) y WarpGuard esta
 *     habilitado, se rota la IP de WARP evitando las IPs ya quemadas.
 *  3. Cuando la rotacion termina bien, se manda un mensaje de continuacion a
 *     la misma sesion por la API local de opencode (Basic auth).
 *
 * Seguridad:
 *  - solo un intento a la vez;
 *  - enfriamiento minimo entre rotaciones (30 s por defecto);
 *  - maximo de intentos por sesion (8 por defecto) y 3 fallos seguidos de
 *    WARP; al agotarse se avisa con una notificacion y se deja de rotar;
 *  - las IPs de salida que chocaron con el limite se guardan como quemadas
 *    y se evitan en las siguientes rotaciones;
 *  - los errores genericos de limite solo disparan si la sesion usa un
 *    modelo free de opencode (providerID "opencode" o id con "free").
 *
 * Ajustes en SharedPreferences "app":
 *   warp_guard_enabled       (boolean, true por defecto)
 *   warp_guard_cooldown_sec  (int, 30)
 *   warp_guard_max_attempts  (int, 8)
 *   warp_guard_reset_sec     (int, 21600 = 6 h sin intentos reinicia contadores)
 *   warp_guard_extra_patterns (string, patrones extra separados por comas)
 */
final class WarpGuard {
    private static final String TAG = "OpenCodeWarpGuard";
    private static final String CHANNEL = "oc-agent";
    private static final int NOTIFY_ID = 5201;
    private static final String APP_PREFS = "app";
    private static final String STATE_PREFS = "warp_guard";

    static final String PREF_ENABLED = "warp_guard_enabled";
    static final String PREF_COOLDOWN_SEC = "warp_guard_cooldown_sec";
    static final String PREF_MAX_ATTEMPTS = "warp_guard_max_attempts";
    static final String PREF_RESET_SEC = "warp_guard_reset_sec";
    static final String PREF_EXTRA_PATTERNS = "warp_guard_extra_patterns";

    private static final int DEFAULT_COOLDOWN_SEC = 30;
    private static final int DEFAULT_MAX_ATTEMPTS = 8;
    private static final int DEFAULT_RESET_SEC = 6 * 3600;
    private static final int MAX_FAIL_STREAK = 3;
    private static final int MAX_BURNED = 64;

    private static final String KEY_BURNED = "burned_ips";
    private static final String KEY_ATTEMPTS = "attempts";
    private static final String KEY_LAST_ROTATE = "last_rotate_at";
    private static final String KEY_FAIL_STREAK = "rotate_fail_streak";

    static final String RESUME_TEXT = "The free usage limit was hit. The IP has been changed "
            + "and the limit is gone. Continue the previous request from where it stopped, "
            + "without repeating completed work.";

    // Senales fuertes: especificas del limite de modelos free de opencode.ai.
    private static final String[] STRONG_PATTERNS = {
            "provider.free-limit",
            "free-limit",
            "free_limit",
            "free limit",
            "free usage",
            "freeusagelimit",
            "free models work in opencode",
            "subscribe to opencode go",
            "opencode.ai/go"
    };

    // Senales genericas de limite/cuota: solo disparan si la sesion usa un
    // modelo free de opencode (si no, solo se registran).
    private static final String[] GENERIC_PATTERNS = {
            "usage limit",
            "usage_limit",
            "usagelimit",
            "daily limit",
            "quota",
            "rate limit",
            "rate_limit",
            "rate-limit",
            "ratelimit",
            "too many requests",
            "insufficient_quota"
    };

    private static final Object LOCK = new Object();
    private static Context app;
    private static boolean loaded;
    private static boolean handling;
    private static boolean retryScheduled;
    private static long lastRotateAt;
    private static long lastAttemptAt;
    private static int failStreak;
    private static final Map<String, Integer> attempts = new HashMap<>();
    private static final Set<String> exhausted = new HashSet<>();
    private static final LinkedHashSet<String> burned = new LinkedHashSet<>();

    private WarpGuard() {
    }

    static boolean enabled(Context ctx) {
        try {
            return ctx.getApplicationContext()
                    .getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                    .getBoolean(PREF_ENABLED, true);
        } catch (Exception e) {
            return true;
        }
    }

    static void setEnabled(Context ctx, boolean on) {
        ctx.getApplicationContext().getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_ENABLED, on).apply();
    }

    static void init(Context ctx) {
        if (ctx == null) return;
        synchronized (LOCK) {
            if (app == null) app = ctx.getApplicationContext();
            if (loaded) return;
            loaded = true;
            try {
                SharedPreferences sp = state();
                lastRotateAt = sp.getLong(KEY_LAST_ROTATE, 0);
                lastAttemptAt = lastRotateAt;
                failStreak = sp.getInt(KEY_FAIL_STREAK, 0);
                JSONObject map = new JSONObject(sp.getString(KEY_ATTEMPTS, "{}"));
                Iterator<String> it = map.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    int v = map.optInt(k, 0);
                    if (v > 0) attempts.put(k, v);
                }
                JSONArray arr = new JSONArray(sp.getString(KEY_BURNED, "[]"));
                for (int i = 0; i < arr.length(); i++) {
                    String ip = arr.optString(i, "").trim();
                    if (!ip.isEmpty()) burned.add(ip);
                }
                Log.i(TAG, "estado cargado: intentos=" + attempts.size()
                        + " ip_quemadas=" + burned.size() + " fallos_seguidos=" + failStreak);
            } catch (Exception e) {
                Log.w(TAG, "estado ilegible: " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ detector

    static boolean isStrongLimitText(String lower) {
        for (String p : STRONG_PATTERNS) {
            if (lower.contains(p)) return true;
        }
        return false;
    }

    static boolean isLimitErrorText(String lower, int status, String extraPatterns) {
        if (status == 429) return true;
        for (String p : STRONG_PATTERNS) {
            if (lower.contains(p)) return true;
        }
        for (String p : GENERIC_PATTERNS) {
            if (lower.contains(p)) return true;
        }
        if (extraPatterns != null && !extraPatterns.isEmpty()) {
            for (String p : extraPatterns.split(",")) {
                String q = p.trim().toLowerCase(Locale.ROOT);
                if (!q.isEmpty() && lower.contains(q)) return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------ hooks SSE

    /**
     * Llamado desde AgentEventWatcher con cada "session.execution.failed".
     * Devuelve true si WarpGuard se hace cargo del fallo (para que el vigilante
     * no mande ademas el aviso generico de "el agente fallo").
     */
    static boolean onExecutionFailed(Context ctx, int port, String password,
                                     String sessionId, Object error) {
        if (ctx == null || sessionId == null || sessionId.isEmpty()) return false;
        if (error == null || error == JSONObject.NULL) return false;
        init(ctx);
        String raw = String.valueOf(error);
        String lower = raw.toLowerCase(Locale.ROOT);
        int status = 0;
        if (error instanceof JSONObject) status = ((JSONObject) error).optInt("status", 0);

        // Se registra todo fallo con su texto para poder afinar los patrones.
        Log.i(TAG, "execution.failed session=" + sessionId + " status=" + status
                + " error=" + shorten(raw, 700));

        SharedPreferences prefs = app.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
        String extra = prefs.getString(PREF_EXTRA_PATTERNS, "");
        boolean strong = isStrongLimitText(lower);
        if (!isLimitErrorText(lower, status, extra)) {
            return false;
        }
        Log.i(TAG, "error de limite detectado (" + (strong ? "free" : "generico")
                + ") session=" + sessionId + " status=" + status);
        if (!prefs.getBoolean(PREF_ENABLED, true)) {
            Log.i(TAG, "WarpGuard desactivado (" + PREF_ENABLED + "=false)");
            return false;
        }
        synchronized (LOCK) {
            if (handling) {
                Log.i(TAG, "rotacion en curso; evento ignorado para " + sessionId);
                return true;
            }
        }
        if (!WarpClient.enabled(app)) {
            Log.i(TAG, "WARP desactivado; no se rota");
            return false;
        }
        if (!WarpClient.running()) {
            Log.i(TAG, "WARP no esta activo; no se rota");
            return false;
        }
        if (WarpClient.busy()) {
            Log.i(TAG, "WARP ocupado; no se rota");
            return false;
        }
        if (!strong && !isFreeSession(port, password, sessionId)) {
            Log.i(TAG, "limite generico pero la sesion no usa modelo free de opencode; no se rota");
            return false;
        }
        return handleLimit(port, password, sessionId);
    }

    /** Llamado cuando una ejecucion termina bien: reinicia el contador de la sesion. */
    static void onExecutionSucceeded(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return;
        synchronized (LOCK) {
            boolean changed = attempts.remove(sessionId) != null;
            exhausted.remove(sessionId);
            if (changed) {
                persistAttemptsLocked();
                Log.i(TAG, "sesion " + sessionId + " termino bien; contador de intentos reiniciado");
            }
        }
    }

    // ------------------------------------------------------------ rotacion

    private static boolean handleLimit(int port, String password, String sessionId) {
        long now = System.currentTimeMillis();
        SharedPreferences prefs = app.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
        long cooldownMs = 1000L * clamp(prefs.getInt(PREF_COOLDOWN_SEC, DEFAULT_COOLDOWN_SEC),
                0, 3600);
        int maxAttempts = clamp(prefs.getInt(PREF_MAX_ATTEMPTS, DEFAULT_MAX_ATTEMPTS), 1, 100);
        long resetMs = 1000L * clamp(prefs.getInt(PREF_RESET_SEC, DEFAULT_RESET_SEC),
                60, 7 * 24 * 3600);

        boolean schedule = false;
        long waitMs = 0;
        int attempt = 0;
        boolean exhaustedNow = false;
        synchronized (LOCK) {
            if (handling) {
                Log.i(TAG, "rotacion en curso; limite ignorado para " + sessionId);
                return true;
            }
            boolean warpEnabled = WarpClient.enabled(app);
            boolean warpRunning = WarpClient.running();
            boolean warpBusy = WarpClient.busy();
            if (!warpEnabled || !warpRunning || warpBusy) {
                Log.i(TAG, "WARP no disponible para rotar (enabled=" + warpEnabled
                        + " running=" + warpRunning + " busy=" + warpBusy + ")");
                return false;
            }
            if (lastAttemptAt > 0 && now - lastAttemptAt > resetMs) {
                Log.i(TAG, "ventana de reinicio vencida; se limpian intentos");
                attempts.clear();
                exhausted.clear();
                failStreak = 0;
                lastAttemptAt = 0;
                persistAttemptsLocked();
                persistFailStreakLocked();
            }
            int count = attempts.containsKey(sessionId) ? attempts.get(sessionId) : 0;
            if (count >= maxAttempts) {
                if (exhausted.add(sessionId)) {
                    exhaustedNow = true;
                } else {
                    Log.i(TAG, "sesion " + sessionId + " ya agotada (" + count + "/"
                            + maxAttempts + "); sin cambios");
                    return true;
                }
            } else if (lastRotateAt > 0 && now - lastRotateAt < cooldownMs) {
                waitMs = cooldownMs - (now - lastRotateAt);
                if (retryScheduled) {
                    Log.i(TAG, "enfriamiento activo (" + waitMs
                            + " ms); ya hay un reintento programado");
                    return true;
                }
                retryScheduled = true;
                schedule = true;
            } else {
                handling = true;
                lastRotateAt = now;
                lastAttemptAt = now;
                attempt = count + 1;
                attempts.put(sessionId, attempt);
                persistAttemptsLocked();
                saveLastRotateLocked(now);
            }
        }

        if (exhaustedNow) {
            String reason = ServerWatch.t(app,
                    "Esgotaram as tentativas (" + maxAttempts + ") para " + sessionId
                            + "; o limite free continua ativo. Não troca mais.",
                    "Gave up after " + maxAttempts + " attempts for " + sessionId
                            + "; the free limit is still active. Not rotating anymore.");
            Log.w(TAG, "maximo de intentos alcanzado para " + sessionId
                    + " (" + maxAttempts + "); WarpGuard se detiene");
            notifyStopped(app, sessionId, reason);
            return true;
        }

        if (schedule) {
            Log.i(TAG, "enfriamiento activo; reintento en " + waitMs + " ms para " + sessionId);
            final int p = port;
            final String pw = password;
            final String sid = sessionId;
            final long delay = Math.max(250, waitMs);
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                synchronized (LOCK) {
                    retryScheduled = false;
                }
                handleLimit(p, pw, sid);
            }, "warp-guard-retry");
            t.setDaemon(true);
            t.start();
            return true;
        }

        if (attempt > 0) {
            Log.i(TAG, "rotando WARP: intento " + attempt + "/" + maxAttempts + " para "
                    + sessionId + " (egress actual=" + WarpClient.egress() + ")");
            startRotation(sessionId, port, password, attempt, maxAttempts);
        }
        return true;
    }

    private static void startRotation(final String sessionId, final int port,
                                      final String password, final int attempt,
                                      final int maxAttempts) {
        final Context ctx = app;
        final Set<String> avoid;
        synchronized (LOCK) {
            avoid = new HashSet<>(burned);
        }
        WarpClient.rotateAsync(ctx, avoid, (ok, message, before, after) ->
                onRotationDone(ctx, port, password, sessionId, attempt, maxAttempts,
                        ok, message, before, after));
    }

    private static void onRotationDone(final Context ctx, final int port,
                                       final String password, final String sessionId,
                                       final int attempt, final int maxAttempts,
                                       boolean ok, String message, String before,
                                       String after) {
        final String beforeIp = before == null ? "" : before.trim();
        final String afterIp = after == null ? "" : after.trim();
        if (!ok) {
            int streak;
            synchronized (LOCK) {
                handling = false;
                failStreak++;
                streak = failStreak;
                persistFailStreakLocked();
            }
            Log.w(TAG, "rotacion fallida para " + sessionId + " (antes=" + beforeIp + "): "
                    + message + " [fallos seguidos=" + streak + "]");
            if (streak >= MAX_FAIL_STREAK) {
                synchronized (LOCK) {
                    failStreak = 0;
                    persistFailStreakLocked();
                }
                notifyStopped(ctx, sessionId, ServerWatch.t(ctx,
                        "O WARP falhou " + MAX_FAIL_STREAK + " vezes seguidas; o WarpGuard parou. "
                                + message,
                        "WARP failed " + MAX_FAIL_STREAK + " times in a row; WarpGuard stopped. "
                                + message));
            }
            return;
        }

        boolean reused;
        synchronized (LOCK) {
            failStreak = 0;
            persistFailStreakLocked();
            if (!beforeIp.isEmpty()) addBurnedLocked(beforeIp);
            reused = !afterIp.isEmpty() && burned.contains(afterIp);
        }
        Log.i(TAG, "IP rotada para " + sessionId + " (intento " + attempt + "/"
                + maxAttempts + "): " + beforeIp + " -> " + afterIp + " (" + message + ")"
                + (reused ? " [AVISO: la IP nueva ya estaba en la lista de quemadas]" : ""));

        Thread t = new Thread(() -> {
            boolean sent = false;
            String err = "";
            try {
                sent = sendResumePrompt(port, password, sessionId);
            } catch (Throwable e) {
                err = String.valueOf(e.getMessage());
                Log.w(TAG, "prompt de continuacion: " + e);
            } finally {
                synchronized (LOCK) {
                    handling = false;
                }
            }
            if (sent) {
                Log.i(TAG, "sesion " + sessionId + " reanudada con la IP nueva " + afterIp);
            } else {
                Log.w(TAG, "no se pudo reanudar " + sessionId + " tras rotar a " + afterIp
                        + (err.isEmpty() ? "" : ": " + err));
                notifyStopped(ctx, sessionId, ServerWatch.t(ctx,
                        "O IP mudou para " + afterIp
                                + " mas não foi possível retomar a sessão. Toque para abrir.",
                        "IP changed to " + afterIp
                                + " but the session could not be resumed. Tap to open."));
            }
        }, "warp-guard-resume");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------ API local

    private static boolean sendResumePrompt(int port, String password, String sessionId) {
        // API v2 actual (opencode 2.5.x): POST /api/session/:id/prompt {"text": ...}
        try {
            JSONObject body = new JSONObject().put("text", RESUME_TEXT);
            int code = postJson(port, password,
                    "/api/session/" + enc(sessionId) + "/prompt", body, 15000, 30000);
            if (code >= 200 && code < 300) {
                Log.i(TAG, "prompt de continuacion enviado (API v2) session=" + sessionId);
                return true;
            }
            if (code != 404 && code != 405) return false;
            Log.i(TAG, "API v2 no disponible (HTTP " + code + "); se prueba la API antigua");
        } catch (Exception e) {
            Log.w(TAG, "prompt API v2: " + e);
        }

        // API antigua (opencode 2.2.x, como MainActivity.sendSharePrompt).
        try {
            JSONArray parts = new JSONArray();
            parts.put(new JSONObject().put("type", "text").put("text", RESUME_TEXT));
            JSONObject body = new JSONObject().put("parts", parts);
            String path = "/session/" + enc(sessionId);
            int code = postJson(port, password, path + "/prompt_async", body, 15000, 30000);
            if (code >= 200 && code < 300) {
                Log.i(TAG, "prompt de continuacion enviado (prompt_async) session=" + sessionId);
                return true;
            }
            if (code == 404) {
                int code2 = postJson(port, password, path + "/message", body, 15000, 60000);
                if (code2 >= 200 && code2 < 300) {
                    Log.i(TAG, "prompt de continuacion enviado (message) session=" + sessionId);
                    return true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "prompt API antigua: " + e);
        }
        return false;
    }

    private static int postJson(int port, String password, String path, JSONObject body,
                                int connectMs, int readMs) throws Exception {
        HttpURLConnection c = null;
        try {
            URL url = new URL("http://127.0.0.1:" + port + path);
            c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setUseCaches(false);
            c.setDoOutput(true);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "opencode-android-warpguard");
            c.setRequestProperty("Authorization", authHeader(password));
            byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(data.length);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream os = c.getOutputStream()) {
                os.write(data);
                os.flush();
            }
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            String text = readAll(in);
            if (code < 200 || code >= 300) {
                Log.w(TAG, "HTTP " + code + " en " + path + ": " + shorten(text, 300));
            }
            return code;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static boolean isFreeSession(int port, String password, String sessionId) {
        HttpURLConnection c = null;
        try {
            URL url = new URL("http://127.0.0.1:" + port + "/api/session/" + enc(sessionId));
            c = (HttpURLConnection) url.openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(2500);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Authorization", authHeader(password));
            int code = c.getResponseCode();
            if (code != 200) {
                Log.i(TAG, "consulta de sesion HTTP " + code);
                return false;
            }
            JSONObject o = new JSONObject(readAll(c.getInputStream()));
            JSONObject d = o.optJSONObject("data");
            JSONObject m = d == null ? null : d.optJSONObject("model");
            if (m == null) return false;
            String provider = m.optString("providerID", "");
            String model = m.optString("id", "");
            boolean free = "opencode".equalsIgnoreCase(provider)
                    || model.toLowerCase(Locale.ROOT).contains("free");
            Log.i(TAG, "modelo de la sesion: provider=" + provider + " model=" + model
                    + " free=" + free);
            return free;
        } catch (Exception e) {
            Log.i(TAG, "consulta de sesion: " + e);
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String authHeader(String password) {
        String raw = "opencode:" + password;
        return "Basic " + Base64.getEncoder()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }

    private static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    // ------------------------------------------------------------ estado

    private static SharedPreferences state() {
        return app.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
    }

    private static void persistAttemptsLocked() {
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, Integer> e : attempts.entrySet()) {
                o.put(e.getKey(), e.getValue());
            }
            state().edit().putString(KEY_ATTEMPTS, o.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "guardar intentos: " + e);
        }
    }

    private static void saveLastRotateLocked(long at) {
        try {
            state().edit().putLong(KEY_LAST_ROTATE, at).apply();
        } catch (Exception ignored) {
        }
    }

    private static void persistFailStreakLocked() {
        try {
            state().edit().putInt(KEY_FAIL_STREAK, failStreak).apply();
        } catch (Exception ignored) {
        }
    }

    private static void addBurnedLocked(String ip) {
        if (ip == null || ip.isEmpty()) return;
        if (!burned.add(ip)) return;
        Iterator<String> it = burned.iterator();
        while (burned.size() > MAX_BURNED && it.hasNext()) {
            it.next();
            it.remove();
        }
        try {
            JSONArray arr = new JSONArray();
            for (String s : burned) arr.put(s);
            state().edit().putString(KEY_BURNED, arr.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "guardar IPs quemadas: " + e);
        }
        Log.i(TAG, "IP marcada como quemada: " + ip + " (total=" + burned.size() + ")");
    }

    // ------------------------------------------------------------ aviso

    private static void notifyStopped(Context ctx, String sessionId, String reason) {
        if (ctx == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx,
                    android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "sin permiso de notificaciones; no se avisa: " + reason);
                return;
            }
            ensureChannel(ctx);
            Intent open = new Intent(ctx, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            open.putExtra("session_id", sessionId);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(ctx,
                    sessionId == null ? 0 : sessionId.hashCode(), open, flags);
            String title = ServerWatch.t(ctx, "WarpGuard parado", "WarpGuard stopped");
            NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_opencode)
                    .setContentTitle(title)
                    .setContentText(reason)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(reason))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setCategory(NotificationCompat.CATEGORY_ERROR)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT);
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFY_ID, b.build());
                Log.w(TAG, "aviso WarpGuard: " + reason);
            }
        } catch (Exception e) {
            Log.w(TAG, "aviso WarpGuard: " + e);
        }
    }

    private static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                ServerWatch.t(ctx, "Agente", "Agent"),
                NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription(ServerWatch.t(ctx, "Avisos quando o agente termina",
                "Alerts when the agent finishes"));
        nm.createNotificationChannel(ch);
    }
}
