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
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
 *  2. Si WARP esta habilitado y WarpGuard esta habilitado, se rota la IP de
 *     WARP evitando las IPs ya quemadas. Si WARP no esta corriendo o esta
 *     ocupado, se espera y se reintenta; no se descarta el fallo.
 *  3. Cuando la rotacion termina bien, se manda un mensaje de continuacion a
 *     la misma sesion (y a las que quedaron en cola) por la API local.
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
    private static final int MAX_PENDING = 16;
    private static final long HANDLING_STALE_MS = 180000L;
    private static final long BUSY_RETRY_MS = 1800L;
    private static final long FAIL_BACKOFF_1_MS = 5000L;
    private static final long FAIL_BACKOFF_2_MS = 15000L;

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
    private static long handlingSince;
    private static long handlingToken;
    private static boolean retryScheduled;
    private static long lastRotateAt;
    private static long lastAttemptAt;
    private static long retryNotBefore;
    private static int failStreak;
    private static final Map<String, Integer> attempts = new HashMap<>();
    private static final Set<String> exhausted = new HashSet<>();
    private static final LinkedHashSet<String> burned = new LinkedHashSet<>();
    private static final LinkedHashMap<String, Pending> pending = new LinkedHashMap<>();

    private WarpGuard() {
    }

    private static final class Pending {
        final String sessionId;
        final int port;
        final String password;
        final String ipAtLimit;

        Pending(String sessionId, int port, String password, String ipAtLimit) {
            this.sessionId = sessionId;
            this.port = port;
            this.password = password;
            this.ipAtLimit = ipAtLimit == null ? "" : ipAtLimit;
        }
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
        if (!on) {
            synchronized (LOCK) {
                pending.clear();
                retryScheduled = false;
                if (handling) {
                    handling = false;
                    handlingSince = 0;
                    handlingToken++;
                }
            }
        }
    }

    /**
     * true mientras WarpGuard/WARP estan rotando, reanudando o tienen
     * sesiones esperando ruta. El planificador de multiagente lo consulta
     * antes de arrancar un trabajo en cola: no gasta cupo en una ruta a
     * medio cambiar.
     */
    static boolean routeBusy() {
        synchronized (LOCK) {
            if (handling || retryScheduled || !pending.isEmpty()) return true;
        }
        return WarpClient.busy() || WarpClient.rotatingNow();
    }

    /** Al parar el runtime se cancela cualquier rotacion/reanudacion pendiente. */
    static void onRuntimeStopped() {
        synchronized (LOCK) {
            pending.clear();
            retryScheduled = false;
            if (handling) {
                handling = false;
                handlingSince = 0;
                handlingToken++;
            }
        }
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

    /** Copia de las IPs quemadas, para que WarpClient no las reutilice. */
    static Set<String> burnedSnapshot(Context ctx) {
        if (ctx != null) init(ctx);
        synchronized (LOCK) {
            return new HashSet<>(burned);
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
        if (!WarpClient.enabled(app)) {
            Log.i(TAG, "WARP desactivado; no se rota");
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
            pending.remove(sessionId);
            if (changed) {
                persistAttemptsLocked();
                Log.i(TAG, "sesion " + sessionId + " termino bien; contador de intentos reiniciado");
            }
        }
    }

    // ------------------------------------------------------------ rotacion

    private static boolean handleLimit(int port, String password, String sessionId) {
        if (app == null) return false;
        if (!LocalRuntime.running()) {
            Log.i(TAG, "runtime parado; no se rota");
            onRuntimeStopped();
            return false;
        }
        if (!enabled(app)) {
            Log.i(TAG, "WarpGuard desactivado; no se rota");
            synchronized (LOCK) {
                pending.clear();
                retryScheduled = false;
            }
            return false;
        }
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
        boolean warpDisabled = false;
        boolean resumeOnly = false;
        Pending current = null;
        List<Pending> resumeBatch = null;
        String resumeIp = "";
        long token = 0;

        synchronized (LOCK) {
            if (!enabled(app)) {
                Log.i(TAG, "WarpGuard desactivado; no se rota");
                pending.clear();
                retryScheduled = false;
                warpDisabled = true;
            } else if (!WarpClient.enabled(app)) {
                Log.i(TAG, "WARP desactivado; no se rota");
                pending.clear();
                retryScheduled = false;
                warpDisabled = true;
            } else {
                if (handling && handlingSince > 0 && now - handlingSince > HANDLING_STALE_MS) {
                    Log.w(TAG, "rotacion anterior quedo colgada; se libera el estado");
                    handling = false;
                    handlingSince = 0;
                    handlingToken++;
                }
                if (lastAttemptAt > 0 && now - lastAttemptAt > resetMs) {
                    Log.i(TAG, "ventana de reinicio vencida; se limpian intentos");
                    attempts.clear();
                    exhausted.clear();
                    failStreak = 0;
                    lastAttemptAt = 0;
                    retryNotBefore = 0;
                    persistAttemptsLocked();
                    persistFailStreakLocked();
                }
                int count = attempts.containsKey(sessionId) ? attempts.get(sessionId) : 0;
                Pending queued = pending.get(sessionId);
                String currentIp = WarpClient.egress() == null ? "" : WarpClient.egress();
                if (queued != null && !handling && !WarpClient.busy()
                        && WarpClient.running()
                        && !queued.ipAtLimit.isEmpty()
                        && !currentIp.isEmpty()
                        && !WarpClient.sameRoute(currentIp, queued.ipAtLimit)
                        && !isBurnedRouteLocked(currentIp)) {
                    // Otra ruta (p. ej. una rotacion manual) ya cambio la IP
                    // mientras esta sesion esperaba: solo hay que retomar las
                    // sesiones que fallaron en una ruta anterior. Las que ya
                    // fallaron en la ruta actual quedan para el proximo ciclo.
                    pending.remove(sessionId);
                    resumeBatch = new ArrayList<>();
                    resumeBatch.add(queued);
                    addBurnedLocked(queued.ipAtLimit);
                    Iterator<Map.Entry<String, Pending>> it = pending.entrySet().iterator();
                    while (it.hasNext()) {
                        Pending other = it.next().getValue();
                        if (!other.ipAtLimit.isEmpty()
                                && !WarpClient.sameRoute(other.ipAtLimit, currentIp)) {
                            resumeBatch.add(other);
                            addBurnedLocked(other.ipAtLimit);
                            it.remove();
                        }
                    }
                    handling = true;
                    handlingSince = now;
                    token = ++handlingToken;
                    resumeOnly = true;
                    resumeIp = currentIp;
                } else if (handling) {
                    // Un fallo mientras se rota o se reanuda no se pierde:
                    // queda en cola y se retoma con la IP nueva.
                    queuePendingLocked(port, password, sessionId);
                    Log.i(TAG, "rotacion en curso; sesion en cola " + sessionId
                            + " (cola=" + pending.size() + ")");
                    return true;
                } else if (count >= maxAttempts) {
                    pending.remove(sessionId);
                    if (exhausted.add(sessionId)) {
                        exhaustedNow = true;
                    } else {
                        Log.i(TAG, "sesion " + sessionId + " ya agotada (" + count + "/"
                                + maxAttempts + "); sin cambios");
                    }
                    if (!pending.isEmpty()) {
                        long earliest = lastRotateAt > 0 ? lastRotateAt + cooldownMs : 0;
                        if (retryNotBefore > earliest) earliest = retryNotBefore;
                        waitMs = Math.max(250L, earliest - now);
                        if (!retryScheduled) {
                            retryScheduled = true;
                            schedule = true;
                        }
                    } else {
                        retryScheduled = false;
                    }
                } else if (WarpClient.busy()) {
                    queuePendingLocked(port, password, sessionId);
                    waitMs = BUSY_RETRY_MS;
                    if (retryScheduled) {
                        Log.i(TAG, "WARP ocupado; ya hay un reintento programado");
                        return true;
                    }
                    retryScheduled = true;
                    schedule = true;
                } else {
                    long earliest = lastRotateAt > 0 ? lastRotateAt + cooldownMs : 0;
                    if (retryNotBefore > earliest) earliest = retryNotBefore;
                    if (earliest > now) {
                        queuePendingLocked(port, password, sessionId);
                        waitMs = earliest - now;
                        if (retryScheduled) {
                            Log.i(TAG, "enfriamiento activo (" + waitMs
                                    + " ms); ya hay un reintento programado");
                            return true;
                        }
                        retryScheduled = true;
                        schedule = true;
                    } else {
                        current = pending.remove(sessionId);
                        if (current == null) {
                            current = new Pending(sessionId, port, password, currentIp);
                        }
                        handling = true;
                        handlingSince = now;
                        retryScheduled = false;
                        token = ++handlingToken;
                        lastRotateAt = now;
                        lastAttemptAt = now;
                        attempt = count + 1;
                        attempts.put(sessionId, attempt);
                        persistAttemptsLocked();
                        saveLastRotateLocked(now);
                    }
                }
            }
        }

        if (warpDisabled) return false;

        if (resumeOnly) {
            Log.i(TAG, "la IP ya cambio (" + resumeBatch.get(0).ipAtLimit + " -> " + resumeIp
                    + "); se retoma " + resumeBatch.get(0).sessionId + " sin rotar de nuevo"
                    + " (sesiones=" + resumeBatch.size() + ")");
            startResumeOnly(ctx(), resumeBatch, resumeIp, token);
            return true;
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
            if (!schedule) return true;
        }

        if (schedule) {
            Log.i(TAG, "reintento en " + waitMs + " ms ("
                    + (exhaustedNow ? "otras sesiones en cola"
                    : handling ? "rotacion en curso"
                    : WarpClient.busy() ? "WARP ocupado" : "enfriamiento")
                    + ") para " + sessionId);
            startRetryThread(waitMs);
            return true;
        }

        if (attempt > 0 && current != null) {
            Log.i(TAG, "rotando WARP: intento " + attempt + "/" + maxAttempts + " para "
                    + sessionId + " (egress actual=" + WarpClient.egress() + ")");
            startRotation(current, attempt, maxAttempts, token);
        }
        return true;
    }

    private static Context ctx() {
        return app;
    }

    private static boolean isBurnedRouteLocked(String ip) {
        if (ip == null || ip.isEmpty()) return false;
        for (String b : burned) {
            if (WarpClient.sameRoute(ip, b)) return true;
        }
        return false;
    }

    private static boolean queuePendingLocked(int port, String password, String sessionId) {
        boolean existed = pending.containsKey(sessionId);
        if (!existed && pending.size() >= MAX_PENDING) {
            Iterator<String> it = pending.keySet().iterator();
            if (it.hasNext()) {
                String oldest = it.next();
                it.remove();
                Log.w(TAG, "cola de WarpGuard llena; se descarta la sesion mas antigua "
                        + oldest);
            }
        }
        String ip = WarpClient.egress();
        // Si la sesion vuelve a fallar, se guarda la IP mas reciente en la
        // que fallo (LinkedHashMap conserva el orden de llegada al reemplazar).
        pending.put(sessionId, new Pending(sessionId, port, password, ip == null ? "" : ip));
        return !existed;
    }

    private static void queuePendingObjectLocked(Pending p) {
        if (p == null || pending.containsKey(p.sessionId)) return;
        if (pending.size() >= MAX_PENDING) {
            Iterator<String> it = pending.keySet().iterator();
            if (it.hasNext()) {
                it.remove();
            }
        }
        pending.put(p.sessionId, p);
    }

    /**
     * Despierta al vencer el enfriamiento o al desocuparse WARP. No saca la
     * sesion de la cola: handleLimit la reclama y puede reutilizar su IP
     * original para detectar que la ruta ya cambio.
     */
    private static void startRetryThread(long waitMs) {
        Thread t = new Thread(() -> {
            long remaining = Math.max(250, waitMs);
            while (true) {
                try {
                    Thread.sleep(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    synchronized (LOCK) {
                        retryScheduled = false;
                    }
                    return;
                }
                Pending next = null;
                long again = 0;
                synchronized (LOCK) {
                    if (app == null || !enabled(app) || !WarpClient.enabled(app)
                            || !LocalRuntime.running()) {
                        pending.clear();
                        retryScheduled = false;
                        return;
                    }
                    if (handling) {
                        retryScheduled = false;
                        return;
                    }
                    if (pending.isEmpty()) {
                        retryScheduled = false;
                        return;
                    }
                    long now = System.currentTimeMillis();
                    long cooldownMs = 1000L * clamp(app.getSharedPreferences(APP_PREFS,
                            Context.MODE_PRIVATE).getInt(PREF_COOLDOWN_SEC, DEFAULT_COOLDOWN_SEC),
                            0, 3600);
                    long earliest = lastRotateAt > 0 ? lastRotateAt + cooldownMs : 0;
                    if (retryNotBefore > earliest) earliest = retryNotBefore;
                    if (WarpClient.busy()) {
                        again = BUSY_RETRY_MS;
                    } else if (earliest > now) {
                        again = Math.min(earliest - now, 10000L);
                    } else {
                        Iterator<Pending> it = pending.values().iterator();
                        next = it.next();
                        retryScheduled = false;
                    }
                }
                if (next != null) {
                    handleLimit(next.port, next.password, next.sessionId);
                    return;
                }
                remaining = Math.max(250, again);
            }
        }, "warp-guard-retry");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable e) {
            synchronized (LOCK) {
                retryScheduled = false;
            }
            Log.w(TAG, "no se pudo programar reintento: " + e);
        }
    }

    private static void startRotation(final Pending current, final int attempt,
                                      final int maxAttempts, final long token) {
        final Context ctx = app;
        if (ctx == null) return;
        final Set<String> avoid;
        synchronized (LOCK) {
            avoid = new HashSet<>(burned);
        }
        if (!current.ipAtLimit.isEmpty()) avoid.add(current.ipAtLimit);
        try {
            WarpClient.rotateAsync(ctx, avoid, (ok, message, before, after) ->
                    onRotationDone(ctx, current, attempt, maxAttempts,
                            ok, message, before, after, token));
        } catch (Throwable t) {
            Log.w(TAG, "no se pudo iniciar rotacion: " + t);
            onRotationDone(ctx, current, attempt, maxAttempts, false,
                    String.valueOf(t.getMessage()), WarpClient.egress(), WarpClient.egress(),
                    token);
        }
    }

    private static void onRotationDone(final Context ctx, final Pending current,
                                       final int attempt, final int maxAttempts,
                                       boolean ok, String message, String before,
                                       String after, final long token) {
        final String beforeIp = before == null ? "" : before.trim();
        final String afterIp = after == null ? "" : after.trim();
        final String sessionId = current.sessionId;
        synchronized (LOCK) {
            if (!handling || token != handlingToken) {
                Log.w(TAG, "callback de rotacion obsoleto ignorado para " + sessionId);
                return;
            }
        }
        if (ctx == null || !enabled(ctx) || !WarpClient.enabled(ctx)
                || !LocalRuntime.running()) {
            Log.i(TAG, "WARP/WarpGuard/runtime desactivado durante la rotacion; no se reintenta");
            synchronized (LOCK) {
                if (token == handlingToken) {
                    handling = false;
                    handlingSince = 0;
                    handlingToken++;
                    pending.clear();
                    retryScheduled = false;
                }
            }
            return;
        }
        if (!ok) {
            int streak;
            boolean giveUp = false;
            long waitMs = 0;
            boolean schedule = false;
            synchronized (LOCK) {
                if (token != handlingToken) {
                    Log.w(TAG, "callback de rotacion obsoleto ignorado para " + sessionId);
                    return;
                }
                handling = false;
                handlingSince = 0;
                handlingToken++;
                failStreak++;
                streak = failStreak;
                persistFailStreakLocked();
                if (streak >= MAX_FAIL_STREAK) {
                    failStreak = 0;
                    persistFailStreakLocked();
                    pending.clear();
                    retryScheduled = false;
                    retryNotBefore = 0;
                    giveUp = true;
                } else {
                    long now = System.currentTimeMillis();
                    retryNotBefore = now + (streak == 1 ? FAIL_BACKOFF_1_MS : FAIL_BACKOFF_2_MS);
                    Pending again = current;
                    if (!beforeIp.isEmpty() && !WarpClient.sameRoute(beforeIp, current.ipAtLimit)) {
                        again = new Pending(current.sessionId, current.port, current.password,
                                beforeIp);
                    }
                    queuePendingObjectLocked(again);
                    long cooldownMs = 1000L * clamp(app.getSharedPreferences(APP_PREFS,
                            Context.MODE_PRIVATE).getInt(PREF_COOLDOWN_SEC, DEFAULT_COOLDOWN_SEC),
                            0, 3600);
                    long earliest = lastRotateAt > 0 ? lastRotateAt + cooldownMs : 0;
                    if (retryNotBefore > earliest) earliest = retryNotBefore;
                    waitMs = earliest - now;
                    if (!retryScheduled) {
                        retryScheduled = true;
                        schedule = true;
                    }
                }
            }
            Log.w(TAG, "rotacion fallida para " + sessionId + " (antes=" + beforeIp + "): "
                    + message + " [fallos seguidos=" + streak
                    + (giveUp ? ", WarpGuard se detiene]" : ", reintento en " + Math.max(0, waitMs) + " ms]"));
            if (giveUp) {
                notifyStopped(ctx, sessionId, ServerWatch.t(ctx,
                        "O WARP falhou " + MAX_FAIL_STREAK + " vezes seguidas; o WarpGuard parou. "
                                + message,
                        "WARP failed " + MAX_FAIL_STREAK + " times in a row; WarpGuard stopped. "
                                + message));
            } else if (schedule) {
                startRetryThread(waitMs);
            }
            return;
        }

        boolean reused;
        List<Pending> batch;
        synchronized (LOCK) {
            if (token != handlingToken) {
                Log.w(TAG, "callback de rotacion obsoleto ignorado para " + sessionId);
                return;
            }
            failStreak = 0;
            persistFailStreakLocked();
            retryNotBefore = 0;
            if (!beforeIp.isEmpty()) addBurnedLocked(beforeIp);
            if (!current.ipAtLimit.isEmpty()) addBurnedLocked(current.ipAtLimit);
            reused = !afterIp.isEmpty() && isBurnedRouteLocked(afterIp);
            // La cola que se reanuda es la de este ciclo. Lo que falle mientras
            // se reanuda queda en "pending" para la proxima rotacion.
            batch = new ArrayList<>();
            batch.add(current);
            batch.addAll(pending.values());
            pending.clear();
            handlingSince = System.currentTimeMillis();
        }
        Log.i(TAG, "IP rotada para " + sessionId + " (intento " + attempt + "/"
                + maxAttempts + "): " + beforeIp + " -> " + afterIp + " (" + message + ")"
                + (reused ? " [AVISO: la IP nueva ya estaba en la lista de quemadas]" : "")
                + " (sesiones en cola=" + batch.size() + ")");

        startResumeOnly(ctx, batch, afterIp, token);
    }

    private static void startResumeOnly(final Context ctx, final List<Pending> batch,
                                        final String ip, final long token) {
        if (batch == null || batch.isEmpty()) return;
        resumeWithNewIp(ctx, batch, ip, token);
    }

    /**
     * Manda el prompt de continuacion a las sesiones de este ciclo (la que
     * disparo el cambio y las que esperaban mientras se rotaba). Mantiene
     * "handling" durante el envio para que un limite nuevo espere en la cola
     * en vez de rotar otra vez sobre la misma IP recien estrenada; al
     * terminar, la cola pendiente se reprograma para el siguiente ciclo.
     */
    private static void resumeWithNewIp(final Context ctx, final List<Pending> batch,
                                        final String afterIp, final long token) {
        Thread t = new Thread(() -> {
            Set<String> done = new HashSet<>();
            try {
                for (Pending current : batch) {
                    synchronized (LOCK) {
                        if (token != handlingToken) return;
                    }
                    if (!LocalRuntime.running()) return;
                    String sid = current.sessionId;
                    if (sid == null || !done.add(sid)) continue;
                    boolean sent = sendResumePrompt(current.port, current.password, sid);
                    if (sent) {
                        Log.i(TAG, "sesion " + sid + " reanudada con la IP nueva " + afterIp);
                    } else {
                        Log.w(TAG, "no se pudo reanudar " + sid + " tras rotar a " + afterIp);
                        notifyStopped(ctx, sid, ServerWatch.t(ctx,
                                "O IP mudou para " + afterIp
                                        + " mas não foi possível retomar a sessão. Toque para abrir.",
                                "IP changed to " + afterIp
                                        + " but the session could not be resumed. Tap to open."));
                    }
                    synchronized (LOCK) {
                        if (token != handlingToken) return;
                        handlingSince = System.currentTimeMillis();
                    }
                }
            } catch (Throwable e) {
                Log.w(TAG, "fallo en reanudacion: " + e);
            } finally {
                long waitMs = 0;
                boolean schedule = false;
                synchronized (LOCK) {
                    if (token == handlingToken) {
                        handling = false;
                        handlingSince = 0;
                        handlingToken++;
                        boolean can = app != null && enabled(app) && WarpClient.enabled(app)
                                && LocalRuntime.running();
                        if (can && !pending.isEmpty()) {
                            if (retryScheduled) {
                                Log.i(TAG, "quedan " + pending.size()
                                        + " sesiones en cola; ya hay reintento programado");
                            } else {
                                long now = System.currentTimeMillis();
                                long cooldownMs = 1000L * clamp(app.getSharedPreferences(
                                        APP_PREFS, Context.MODE_PRIVATE)
                                        .getInt(PREF_COOLDOWN_SEC, DEFAULT_COOLDOWN_SEC), 0, 3600);
                                long earliest = lastRotateAt > 0 ? lastRotateAt + cooldownMs : 0;
                                if (retryNotBefore > earliest) earliest = retryNotBefore;
                                waitMs = Math.max(250L, earliest - now);
                                retryScheduled = true;
                                schedule = true;
                            }
                        } else if (!can || pending.isEmpty()) {
                            retryScheduled = false;
                            if (!pending.isEmpty()) pending.clear();
                        }
                    }
                }
                if (schedule) {
                    Log.i(TAG, "quedan sesiones en cola tras reanudar; siguiente ciclo en "
                            + waitMs + " ms");
                    startRetryThread(waitMs);
                }
            }
        }, "warp-guard-resume");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable e) {
            Log.w(TAG, "no se pudo iniciar el hilo de reanudacion: " + e);
            synchronized (LOCK) {
                if (token == handlingToken) {
                    handling = false;
                    handlingSince = 0;
                    handlingToken++;
                }
            }
            if (ctx != null) {
                notifyStopped(ctx, batch.get(0).sessionId, ServerWatch.t(ctx,
                        "O IP mudou para " + afterIp
                                + " mas não foi possível retomar a sessão. Toque para abrir.",
                        "IP changed to " + afterIp
                                + " but the session could not be resumed. Tap to open."));
            }
        }
    }

    // ------------------------------------------------------------ API local

    private static boolean sendResumePrompt(int port, String password, String sessionId) {
        for (int attempt = 0; attempt < 2; attempt++) {
            int code = sendResumePromptOnce(port, password, sessionId);
            if (code >= 200 && code < 300) return true;
            if (attempt == 0 && (code < 0 || code == 429 || code >= 500)) {
                Log.w(TAG, "prompt de continuacion fallo (codigo " + code + "); reintento");
                try {
                    Thread.sleep(1200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                continue;
            }
            return false;
        }
        return false;
    }

    private static int sendResumePromptOnce(int port, String password, String sessionId) {
        // API v2 actual (opencode 2.5.x): POST /api/session/:id/prompt {"text": ...}
        try {
            JSONObject body = new JSONObject().put("text", RESUME_TEXT);
            int code = postJson(port, password,
                    "/api/session/" + enc(sessionId) + "/prompt", body, 15000, 30000);
            if (code >= 200 && code < 300) {
                Log.i(TAG, "prompt de continuacion enviado (API v2) session=" + sessionId);
                return code;
            }
            if (code != 404 && code != 405) return code;
            Log.i(TAG, "API v2 no disponible (HTTP " + code + "); se prueba la API antigua");
        } catch (Exception e) {
            Log.w(TAG, "prompt API v2: " + e);
            return -1;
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
                return code;
            }
            if (code == 404) {
                int code2 = postJson(port, password, path + "/message", body, 15000, 60000);
                if (code2 >= 200 && code2 < 300) {
                    Log.i(TAG, "prompt de continuacion enviado (message) session=" + sessionId);
                }
                return code2;
            }
            return code;
        } catch (Exception e) {
            Log.w(TAG, "prompt API antigua: " + e);
            return -1;
        }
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
