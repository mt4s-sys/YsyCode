package com.opencode.launcher;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Cliente WARP propio, sin la app oficial de Cloudflare y sin root.
 *
 * Registra una identidad WARP nueva contra la API publica, escribe una
 * configuracion de WireGuard y arranca wireproxy (binario arm64 empaquetado
 * como libwireproxy.so) en espacio de usuario. wireproxy expone un proxy HTTP
 * solo en loopback; LocalNetworkProxy manda por ahi el trafico de opencode.ai.
 *
 * Asi el cupo free se cuenta contra la IP de WARP, no contra la del WiFi, y
 * cambiar de identidad cambia tambien la IP de salida.
 *
 * Endurecimiento (YsyCode):
 *  - todas las operaciones (iniciar / rotar / parar) pasan por un unico hilo
 *    en orden de llegada, sin carreras entre reinicios y paradas;
 *  - un tunel solo se da por bueno cuando el trace de Cloudflare confirma
 *    IP nueva y warp=on; si no, se descarta y se prueba otra identidad;
 *  - los registros con 429/5xx/red se reintentan con espera corta;
 *  - nunca se reutiliza una IP repetida, ya quemada por WarpGuard ni de la
 *    misma subred IPv6 /64; la identidad guardada recuerda su ultima IP;
 *  - al cambiar de tunel, LocalNetworkProxy cierra las conexiones abiertas
 *    hacia opencode.ai para que el runtime reconecte por la IP nueva.
 */
public final class WarpClient {

    public interface Callback {
        void done(boolean ok, String message, String before, String after);
    }

    private static final String TAG = "OpenCodeWarp";
    private static final String API = "https://api.cloudflareclient.com/v0a2158/reg";
    private static final String TRACE = "https://connectivity.cloudflareclient.com/cdn-cgi/trace";
    /**
     * Endpoints publicos de WARP. Si un intento no da salida (p. ej. el
     * operador bloquea un PoP o el puerto), el siguiente candidato prueba
     * otro antes de rendirse.
     */
    private static final String[] ENDPOINTS = {
            "162.159.192.1:2408",
            "162.159.193.10:2408",
            "162.159.195.1:2408",
            "162.159.192.1:500"
    };
    private static final String IDENTITY = "identity.json";
    private static final String CONFIG = "wireproxy.conf";
    private static final String LOG = "wireproxy.log";
    private static final String ROTATE_CONFIG = "wireproxy.rotate.conf";
    private static final String ROTATE_LOG = "wireproxy.rotate.log";
    private static final String PREF = "warp_enabled";

    private static final int START_TRIES = 4;
    private static final int ROTATE_TRIES = 4;
    private static final int REGISTER_TRIES = 3;
    private static final long START_BUDGET_MS = 80000L;
    private static final long ROTATE_BUDGET_MS = 75000L;
    private static final long ENSURE_COOLDOWN_MS = 6000L;
    private static final long TUNNEL_FAIL_WINDOW_MS = 10000L;
    private static final long TUNNEL_RECOVER_COOLDOWN_MS = 20000L;
    private static final int REGISTER_CONNECT_TIMEOUT_MS = 7000;
    private static final int REGISTER_READ_TIMEOUT_MS = 10000;
    private static final int TRACE_CONNECT_TIMEOUT_MS = 3000;
    private static final int TRACE_READ_TIMEOUT_MS = 10000;
    private static final int OPEN_CANDIDATE_TIMEOUT_MS = 9000;

    private static final Object LOCK = new Object();
    private static final Object FLAGS = new Object();
    private static Context app;
    private static volatile Process process;
    private static volatile int proxyPort;
    private static volatile String state = "off";
    private static volatile String lastError = "";
    private static volatile String lastEgress = "";
    /** Numero de arranques encolados/en curso (puede haber uno tras una parada). */
    private static volatile int startOps;
    private static volatile boolean rotating;
    private static volatile int stopPending;
    private static volatile boolean cancelRequested;
    private static volatile long lastEnsureAt;
    private static volatile long lastTunnelFailAt;
    private static volatile int tunnelFailBurst;
    private static volatile long lastRecoveryAt;

    private static final ExecutorService OPS = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "warp-ops");
        t.setDaemon(true);
        return t;
    });

    private WarpClient() {
    }

    public static void init(Context ctx) {
        if (ctx == null) return;
        Context c = ctx.getApplicationContext();
        if (c == null) c = ctx;
        app = c;
        try {
            LocalNetworkProxy.setWarpRequired(enabled(c));
        } catch (Throwable ignored) {
        }
    }

    public static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
                .getBoolean(PREF, false);
    }

    public static void setEnabled(Context ctx, boolean on) {
        if (ctx == null) return;
        Context c = ctx.getApplicationContext();
        if (c == null) c = ctx;
        app = c;
        c.getSharedPreferences("app", Context.MODE_PRIVATE).edit()
                .putBoolean(PREF, on).apply();
        try {
            LocalNetworkProxy.setWarpRequired(on);
        } catch (Throwable ignored) {
        }
    }

    public static boolean running() {
        try {
            Process p = process;
            return p != null && p.isAlive() && proxyPort > 0 && "on".equals(state);
        } catch (Throwable e) {
            return false;
        }
    }

    /** Hay un arranque, cambio de IP o parada en curso. */
    public static boolean busy() {
        synchronized (FLAGS) {
            return startOps > 0 || rotating || stopPending > 0;
        }
    }

    static boolean rotatingNow() {
        return rotating;
    }

    static String stateName() {
        return state;
    }

    public static String egress() {
        return lastEgress;
    }

    static String lastError() {
        return lastError == null ? "" : lastError;
    }

    public static String status() {
        try {
            JSONObject o = new JSONObject();
            o.put("running", running());
            o.put("state", state);
            o.put("port", proxyPort);
            o.put("egress", lastEgress == null ? "" : lastEgress);
            o.put("error", lastError == null ? "" : lastError);
            o.put("rotating", rotating);
            o.put("starting", startOps > 0);
            o.put("busy", busy());
            return o.toString();
        } catch (Exception e) {
            return "{\"running\":false}";
        }
    }

    /** Reintento automatico si el trafico de opencode.ai necesita WARP y no esta activo. */
    static void ensureRunningAsync() {
        final Context c = app;
        if (c == null || !enabled(c)) return;
        synchronized (FLAGS) {
            if (startOps > 0 || rotating || stopPending > 0) return;
            if (running()) return;
            long now = System.currentTimeMillis();
            if (now - lastEnsureAt < ENSURE_COOLDOWN_MS) return;
            lastEnsureAt = now;
        }
        Log.i(TAG, "WARP no activo; reintento automatico");
        startAsync(c, null);
    }

    /**
     * Si el proxy local no consigue abrir un tunel por wireproxy, se pide una
     * recuperacion: si el proceso murio se relanza; si sigue vivo pero el
     * tunel no responde tras varios fallos, se rota a una ruta nueva.
     */
    static void reportTunnelFailure(int failedPort) {
        if (failedPort <= 0 || failedPort != proxyPort) return;
        final Context c = app;
        if (c == null || !enabled(c)) return;
        if (!running()) {
            ensureRunningAsync();
            return;
        }
        long now = System.currentTimeMillis();
        boolean recover = false;
        synchronized (FLAGS) {
            if (failedPort != proxyPort) return;
            if (now - lastTunnelFailAt > TUNNEL_FAIL_WINDOW_MS) tunnelFailBurst = 0;
            tunnelFailBurst++;
            lastTunnelFailAt = now;
            if (tunnelFailBurst >= 3 && now - lastRecoveryAt >= TUNNEL_RECOVER_COOLDOWN_MS
                    && startOps == 0 && !rotating && stopPending == 0) {
                tunnelFailBurst = 0;
                lastRecoveryAt = now;
                recover = true;
            }
        }
        if (recover) {
            Log.w(TAG, "tunel WARP fallo repetidamente; se pide nueva ruta");
            rotateAsync(c, (Callback) null);
        }
    }

    /** Arranca WARP si hace falta. No bloquea la UI. */
    public static void startAsync(Context ctx, Callback cb) {
        init(ctx);
        final String before = lastEgress == null ? "" : lastEgress;
        boolean rejected = false;
        boolean alreadyRunning = false;
        Throwable enqueueErr = null;
        synchronized (FLAGS) {
            // Si hay una parada pendiente, el arranque se encola detras de
            // ella (orden de llegada) para que un reinicio no deje WARP apagado.
            if ((startOps > 0 || rotating) && stopPending == 0) {
                alreadyRunning = running();
                rejected = !alreadyRunning;
            } else {
                startOps++;
                try {
                    // Se encola bajo el mismo cerrojo que fija las banderas
                    // para respetar el orden parar -> arrancar.
                    OPS.execute(() -> runStart(before, cb));
                } catch (Throwable t) {
                    if (startOps > 0) startOps--;
                    enqueueErr = t;
                }
            }
        }
        if (enqueueErr != null) {
            notifyDone(cb, false, msg("Não foi possível ativar o WARP: ",
                    "Could not enable WARP: ") + enqueueErr.getMessage(), before, null);
            return;
        }
        if (rejected || alreadyRunning) {
            if (alreadyRunning) {
                notifyDone(cb, true, msg("WARP ativo", "WARP active"), before, lastEgress);
            } else {
                notifyDone(cb, false, msg("O WARP já está ocupado; aguarde um momento",
                        "WARP is busy; wait a moment"), before, null);
            }
        }
    }

    private static void runStart(String before, Callback cb) {
        String err = null;
        String after = null;
        try {
            synchronized (FLAGS) {
                if (stopPending == 0) cancelRequested = false;
            }
            Set<String> avoid = WarpGuard.burnedSnapshot(app);
            after = startBlockingInternal(avoid, null);
        } catch (Throwable t) {
            err = String.valueOf(t.getMessage());
            Log.w(TAG, "start", t);
            synchronized (LOCK) {
                if (!running()) {
                    lastError = err;
                    state = enabled(app) ? "error" : "off";
                }
            }
        } finally {
            synchronized (FLAGS) {
                if (startOps > 0) startOps--;
            }
        }
        if (err == null) {
            notifyDone(cb, true, msg("WARP ativo", "WARP active"), before, after);
        } else {
            notifyDone(cb, false, msg("Não foi possível ativar o WARP: ",
                    "Could not enable WARP: ") + err, before, null);
        }
    }

    /**
     * Cambia la identidad sin cortar el servicio: el tunel viejo sigue activo
     * hasta que el nuevo arranca y da una IP distinta. Si Cloudflare limita el
     * registro (429), se reintenta con espera corta y se mantiene el tunel
     * anterior mientras tanto.
     */
    public static void rotateAsync(Context ctx, Callback cb) {
        rotateAsync(ctx, null, cb);
    }

    /**
     * Igual que rotateAsync(ctx, cb), pero rechaza tambien las IPs de salida
     * de "avoid" (las IPs ya quemadas por el limite free de WarpGuard).
     */
    public static void rotateAsync(Context ctx, Set<String> avoid, Callback cb) {
        init(ctx);
        final Set<String> avoidCopy = new HashSet<>();
        if (avoid != null) avoidCopy.addAll(avoid);
        final String before = lastEgress == null ? "" : lastEgress;
        boolean busyReject = false;
        Throwable enqueueErr = null;
        synchronized (FLAGS) {
            if (startOps > 0 || rotating || stopPending > 0) {
                busyReject = true;
            } else {
                rotating = true;
                try {
                    OPS.execute(() -> runRotate(avoidCopy, before, cb));
                } catch (Throwable t) {
                    rotating = false;
                    enqueueErr = t;
                }
            }
        }
        if (enqueueErr != null) {
            notifyDone(cb, false, rotateMessage(enqueueErr, true), before, before);
            return;
        }
        if (busyReject) {
            notifyDone(cb, false, msg("O WARP está ocupado; tente novamente",
                    "WARP is busy; try again"), before, before);
        }
    }

    private static void runRotate(Set<String> avoidCopy, String fallbackBefore, Callback cb) {
        boolean ok = false;
        String message = "";
        String outBefore = fallbackBefore;
        String outAfter = fallbackBefore;
        try {
            synchronized (FLAGS) {
                if (stopPending == 0) cancelRequested = false;
            }
            Set<String> avoid = new HashSet<>(avoidCopy);
            avoid.addAll(WarpGuard.burnedSnapshot(app));
            synchronized (LOCK) {
                if (running()) {
                    String cur = lastEgress == null ? "" : lastEgress;
                    if (cur.isEmpty()) {
                        String probed = egressIp(proxyPort);
                        if (probed != null && !probed.isEmpty()) {
                            cur = probed;
                            lastEgress = probed;
                        }
                    }
                    outBefore = cur;
                    try {
                        String after = rotateRunningLocked(avoid, cur);
                        ok = true;
                        outAfter = after;
                        message = msg("IP trocado", "IP changed");
                    } catch (Throwable t) {
                        Log.w(TAG, "rotate", t);
                        message = rotateMessage(t, true);
                        outAfter = cur;
                    }
                } else {
                    // Sin tunel activo no hay nada que conservar: arranque
                    // normal pero con identidad nueva si la anterior estaba
                    // quemada o repetia la ultima IP conocida.
                    Set<String> startAvoid = new HashSet<>(avoid);
                    String reject = outBefore == null ? "" : outBefore;
                    if (!reject.isEmpty()) startAvoid.add(reject);
                    try {
                        String after = startBlockingInternal(startAvoid, reject);
                        ok = true;
                        outAfter = after;
                        message = msg("WARP ativo", "WARP active");
                    } catch (Throwable t) {
                        Log.w(TAG, "rotate-start", t);
                        message = rotateMessage(t, false);
                        outAfter = null;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "rotate-run", t);
            message = rotateMessage(t, running());
            outAfter = ok ? outAfter : outBefore;
        } finally {
            synchronized (FLAGS) {
                rotating = false;
            }
        }
        notifyDone(cb, ok, message, outBefore, outAfter);
    }

    public static void stopAsync(Callback cb) {
        final String before = lastEgress == null ? "" : lastEgress;
        Throwable enqueueErr = null;
        synchronized (FLAGS) {
            stopPending++;
            cancelRequested = true;
            try {
                OPS.execute(() -> runStop(before, cb));
            } catch (Throwable t) {
                if (stopPending > 0) stopPending--;
                if (stopPending == 0) cancelRequested = false;
                enqueueErr = t;
            }
        }
        if (enqueueErr != null) {
            notifyDone(cb, false, msg("Erro ao parar o WARP: ", "Error stopping WARP: ")
                    + enqueueErr.getMessage(), before, null);
        }
    }

    private static void runStop(String before, Callback cb) {
        boolean ok = true;
        String err = null;
        try {
            synchronized (LOCK) {
                stopBlockingLocked();
            }
        } catch (Throwable t) {
            ok = false;
            err = String.valueOf(t.getMessage());
            Log.w(TAG, "stop", t);
        } finally {
            synchronized (FLAGS) {
                if (stopPending > 0) stopPending--;
                if (stopPending == 0) cancelRequested = false;
            }
        }
        if (ok) {
            notifyDone(cb, true, msg("WARP desativado", "WARP disabled"), before, null);
        } else {
            notifyDone(cb, false, msg("Erro ao parar o WARP: ", "Error stopping WARP: ") + err,
                    before, null);
        }
    }

    // ------------------------------------------------------------ ciclo de vida

    private static boolean isCancelled() {
        if (cancelRequested) return true;
        Context c = app;
        return c != null && !enabled(c);
    }

    /**
     * Arranca un tunel verificado y devuelve su IP de salida. Nunca reutiliza
     * una identidad cuya ultima IP conocida este en avoid/rejectIp.
     */
    private static String startBlockingInternal(Set<String> avoidIn, String rejectIp)
            throws Exception {
        synchronized (LOCK) {
            if (running()) return lastEgress == null ? "" : lastEgress;
            if (app == null) throw new IOException(msg("contexto no disponible", "context unavailable"));
            if (!enabled(app)) throw new IOException(msg("WARP desativado", "WARP disabled"));
            LocalNetworkProxy.setWarpRequired(true);
            state = "starting";
            lastError = "";
            try {
                Set<String> avoid = new HashSet<>();
                if (avoidIn != null) avoid.addAll(avoidIn);
                if (rejectIp != null && !rejectIp.isEmpty()) avoid.add(rejectIp);
                long deadline = System.currentTimeMillis() + START_BUDGET_MS;
                JSONObject saved = loadIdentity();
                boolean firstTrySaved = saved != null;
                if (saved != null) {
                    String savedIp = saved.optString("egress", "");
                    if (!savedIp.isEmpty() && isRejected(savedIp, rejectIp, avoid)) {
                        Log.i(TAG, "identidad guardada con IP repetido/quemado (" + savedIp
                                + "); se descarta");
                        deleteIdentity();
                        saved = null;
                        firstTrySaved = false;
                    }
                }
                Exception last = null;
                int tries = 0;
                while (tries < START_TRIES) {
                    if (isCancelled()) {
                        last = new IOException(msg("cancelado", "cancelled"));
                        break;
                    }
                    if (System.currentTimeMillis() >= deadline) {
                        last = new IOException(msg("tempo esgotado", "timed out"));
                        break;
                    }
                    JSONObject identity;
                    boolean fromSaved = false;
                    if (tries == 0 && firstTrySaved) {
                        identity = saved;
                        fromSaved = true;
                    } else {
                        try {
                            identity = registerWithRetry(deadline);
                        } catch (Exception e) {
                            last = e;
                            Log.w(TAG, "registro WARP fallo: " + e.getMessage());
                            break;
                        }
                    }
                    tries++;
                    String endpoint = endpointFor(tries - 1);
                    Candidate cand = null;
                    try {
                        cand = openCandidate(identity, deadline, endpoint);
                        String ip = egressIp(cand.port);
                        if (ip == null || ip.isEmpty()) {
                            throw new IOException(msg("o túnel não forneceu IP",
                                    "the tunnel did not provide an IP"));
                        }
                        if (isRejected(ip, rejectIp, avoid)) {
                            throw new IOException(msg("IP repetido ou já queimado: ",
                                    "repeated or burned IP: ") + ip);
                        }
                        if (isCancelled()) {
                            throw new IOException(msg("cancelado", "cancelled"));
                        }
                        identity.put("egress", ip);
                        int newPort = cand.port;
                        File newLog = cand.log;
                        writeConfig(identity, newPort, endpoint, new File(warpDir(), CONFIG));
                        saveIdentity(identity);
                        Process old = process;
                        process = cand.process;
                        proxyPort = newPort;
                        state = "on";
                        lastError = "";
                        lastEgress = ip;
                        LocalNetworkProxy.setUpstream(newPort);
                        cand = null; // ya es el proceso activo
                        destroy(old);
                        File activeLog = new File(warpDir(), LOG);
                        //noinspection ResultOfMethodCallIgnored
                        activeLog.delete();
                        //noinspection ResultOfMethodCallIgnored
                        if (newLog != null) newLog.renameTo(activeLog);
                        //noinspection ResultOfMethodCallIgnored
                        new File(warpDir(), ROTATE_CONFIG).delete();
                        Log.i(TAG, "WARP listo en 127.0.0.1:" + newPort
                                + " ip=" + ip + " cliente=" + identity.optString("client_id"));
                        return ip;
                    } catch (Exception e) {
                        last = e;
                        Log.w(TAG, "start intento " + tries + ": " + e.getMessage());
                        if (cand != null) {
                            cand.close();
                            cand = null;
                        }
                        if (fromSaved) {
                            // La identidad guardada no sirvio: se descarta y
                            // el siguiente intento registra una nueva.
                            deleteIdentity();
                        }
                        if (isCancelled()) break;
                        if (System.currentTimeMillis() >= deadline) {
                            last = new IOException(msg("tempo esgotado", "timed out"));
                            break;
                        }
                        if (!sleepQuietly(250)) {
                            last = new IOException(msg("cancelado", "cancelled"));
                            break;
                        }
                    }
                }
                throw last != null ? last
                        : new IOException(msg("WARP não respondeu", "WARP did not respond"));
            } catch (Exception e) {
                lastError = String.valueOf(e.getMessage());
                state = enabled(app) ? "error" : "off";
                proxyPort = 0;
                lastEgress = "";
                stopProcessQuietlyLocked();
                // Si quedo un upstream viejo apuntando a un proceso muerto,
                // se limpia para que opencode.ai espere al tunel nuevo.
                LocalNetworkProxy.clearUpstream();
                throw e;
            }
        }
    }

    /**
     * Genera un candidato nuevo y lo verifica antes de sustituir el activo.
     * El tunel anterior sigue funcionando si todos los intentos fallan.
     */
    private static String rotateRunningLocked(Set<String> avoidIn, String before)
            throws Exception {
        Set<String> avoid = new HashSet<>(avoidIn);
        long deadline = System.currentTimeMillis() + ROTATE_BUDGET_MS;
        Exception last = null;
        int tries = 0;
        while (tries < ROTATE_TRIES) {
            if (isCancelled()) {
                last = new IOException(msg("cancelado", "cancelled"));
                break;
            }
            if (System.currentTimeMillis() >= deadline) {
                last = new IOException(msg("tempo esgotado", "timed out"));
                break;
            }
            JSONObject identity;
            try {
                identity = registerWithRetry(deadline);
            } catch (Exception e) {
                last = e;
                Log.w(TAG, "rotate registro fallo: " + e.getMessage());
                break;
            }
            tries++;
            String endpoint = endpointFor(tries - 1);
            Candidate cand = null;
            try {
                cand = openCandidate(identity, deadline, endpoint);
                String ip = egressIp(cand.port);
                if (ip == null || ip.isEmpty()) {
                    throw new IOException(msg("o novo túnel não forneceu IP",
                            "the new tunnel did not provide an IP"));
                }
                if (isRejected(ip, before, avoid)) {
                    throw new IOException(msg("IP repetido ou já queimado: ",
                            "repeated or burned IP: ") + ip);
                }
                if (isCancelled()) {
                    throw new IOException(msg("cancelado", "cancelled"));
                }

                // El nuevo ya esta verificado: sustituir el activo.
                identity.put("egress", ip);
                int newPort = cand.port;
                File newLog = cand.log;
                writeConfig(identity, newPort, endpoint, new File(warpDir(), CONFIG));
                saveIdentity(identity);
                Process oldProcess = process;
                process = cand.process;
                proxyPort = newPort;
                state = "on";
                lastError = "";
                lastEgress = ip;
                LocalNetworkProxy.setUpstream(newPort);
                cand = null; // ya es el proceso activo
                destroy(oldProcess);

                File activeLog = new File(warpDir(), LOG);
                //noinspection ResultOfMethodCallIgnored
                activeLog.delete();
                //noinspection ResultOfMethodCallIgnored
                if (newLog != null) newLog.renameTo(activeLog);
                //noinspection ResultOfMethodCallIgnored
                new File(warpDir(), ROTATE_CONFIG).delete();

                Log.i(TAG, "IP cambiada: " + before + " -> " + ip + " puerto " + newPort);
                return ip;
            } catch (Exception e) {
                last = e;
                Log.w(TAG, "rotate intento " + tries + ": " + e.getMessage());
                if (cand != null) {
                    cand.close();
                    cand = null;
                }
                if (isCancelled()) break;
                if (System.currentTimeMillis() >= deadline) {
                    last = new IOException(msg("tempo esgotado", "timed out"));
                    break;
                }
                if (!sleepQuietly(250)) {
                    last = new IOException(msg("cancelado", "cancelled"));
                    break;
                }
            }
        }
        throw last != null ? last
                : new IOException(msg("não foi obtido um novo IP", "no fresh IP was obtained"));
    }

    private static void stopBlockingLocked() {
        synchronized (LOCK) {
            state = "off";
            lastError = "";
            proxyPort = 0;
            lastEgress = "";
            Context c = app;
            boolean stillWanted = c != null && enabled(c);
            LocalNetworkProxy.setWarpRequired(stillWanted);
            LocalNetworkProxy.clearUpstream();
            stopProcessQuietlyLocked();
            tunnelFailBurst = 0;
            Log.i(TAG, "WARP detenido");
        }
    }

    private static void stopProcessQuietlyLocked() {
        proxyPort = 0;
        Process p = process;
        process = null;
        destroy(p);
    }

    private static void destroy(Process p) {
        if (p == null) return;
        try {
            p.destroy();
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly();
        } catch (Exception ignored) {
        }
    }

    private static void notifyDone(Callback cb, boolean ok, String message,
                                   String before, String after) {
        if (cb == null) return;
        try {
            cb.done(ok, message, before, after);
        } catch (Throwable ignored) {
        }
    }

    private static String rotateMessage(Throwable t, boolean keepOld) {
        String msg = t == null ? "erro" : String.valueOf(t.getMessage());
        String suffix = keepOld
                ? msg("; mantém o WARP anterior", "; keeping the previous WARP")
                : "";
        String lower = msg.toLowerCase(Locale.ROOT);
        if (msg.contains("HTTP 429") || msg.contains("1015")
                || lower.contains("rate limit")) {
            return msg("A Cloudflare limitou as mudanças; espere um minuto",
                    "Cloudflare rate-limited the changes; wait a minute") + suffix;
        }
        return msg("Não foi possível trocar o IP: ", "Could not change the IP: ") + msg + suffix;
    }

    /** Mismo criterio que MainActivity: portugues por defecto, ingles solo si corresponde. */
    private static boolean useEn() {
        Context ctx = app;
        if (ctx == null) return false;
        String l = ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
                .getString("lang", "auto");
        if ("en".equals(l)) return true;
        if ("pt".equals(l) || "es".equals(l)) return false;
        String dl = Locale.getDefault().getLanguage();
        return dl != null && dl.startsWith("en");
    }

    private static String msg(String es, String en) {
        return useEn() ? en : es;
    }

    private static boolean sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String endpointFor(int attempt) {
        int i = Math.abs(attempt) % ENDPOINTS.length;
        return ENDPOINTS[i];
    }

    private static final class Candidate {
        final JSONObject identity;
        final int port;
        final Process process;
        final File conf;
        final File log;

        Candidate(JSONObject identity, int port, Process process, File conf, File log) {
            this.identity = identity;
            this.port = port;
            this.process = process;
            this.conf = conf;
            this.log = log;
        }

        void close() {
            destroy(process);
            //noinspection ResultOfMethodCallIgnored
            if (conf != null) conf.delete();
        }
    }

    /** Registra y arranca un tunel candidato sin tocar el que ya esta activo. */
    private static Candidate openCandidate(JSONObject identity, long deadline, String endpoint)
            throws Exception {
        int port = freePort();
        File conf = new File(warpDir(), ROTATE_CONFIG);
        File log = new File(warpDir(), ROTATE_LOG);
        //noinspection ResultOfMethodCallIgnored
        conf.delete();
        Process p = null;
        try {
            writeConfig(identity, port, endpoint, conf);
            p = spawnWireproxy(conf, log);
            long remaining = deadline - System.currentTimeMillis();
            long waitMs = Math.min(OPEN_CANDIDATE_TIMEOUT_MS,
                    Math.max(1500L, remaining));
            waitForPort(p, port, waitMs, log);
            return new Candidate(identity, port, p, conf, log);
        } catch (Exception e) {
            destroy(p);
            //noinspection ResultOfMethodCallIgnored
            conf.delete();
            throw e;
        }
    }

    private static File wireproxyBinary() throws IOException {
        File bin = new File(app.getApplicationInfo().nativeLibraryDir,
                "libwireproxy.so");
        if (!bin.isFile()) {
            throw new IOException(msg("falta libwireproxy.so no app",
                    "libwireproxy.so is missing from the app"));
        }
        if (!bin.canExecute()) {
            // En algunas instalaciones el .so extraido no trae +x.
            //noinspection ResultOfMethodCallIgnored
            bin.setExecutable(true, false);
        }
        return bin;
    }

    private static Process spawnWireproxy(File conf, File log) throws IOException {
        File bin = wireproxyBinary();
        ProcessBuilder pb = new ProcessBuilder(
                bin.getAbsolutePath(), "-s", "-c", conf.getAbsolutePath());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.to(log));
        return pb.start();
    }

    // ------------------------------------------------------------ registro

    private static final class HttpStatusException extends IOException {
        final int code;
        final long retryAfterMs;

        HttpStatusException(int code, long retryAfterMs, String message) {
            super(message);
            this.code = code;
            this.retryAfterMs = retryAfterMs;
        }
    }

    private static JSONObject registerWithRetry(long deadline) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < REGISTER_TRIES; attempt++) {
            if (isCancelled()) throw new IOException(msg("cancelado", "cancelled"));
            long left = deadline - System.currentTimeMillis();
            if (left <= 1500L) throw new IOException(msg("tempo esgotado", "timed out"));
            try {
                return register(deadline);
            } catch (Exception e) {
                last = e;
                if (!isRetryableRegister(e) || attempt == REGISTER_TRIES - 1) throw e;
                long wait = 1000L * (attempt + 1);
                if (e instanceof HttpStatusException) {
                    long ra = ((HttpStatusException) e).retryAfterMs;
                    if (ra > 0) wait = Math.max(wait, Math.min(ra, 5000L));
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 1000L) throw e;
                wait = Math.min(wait, Math.max(250L, remaining - 750L));
                Log.w(TAG, "registro WARP fallo (intento " + (attempt + 1) + "): "
                        + e.getMessage() + "; reintento en " + wait + " ms");
                if (!sleepCancellable(wait)) {
                    throw new IOException(msg("cancelado", "cancelled"));
                }
            }
        }
        throw last != null ? last : new IOException(msg("registro WARP falhou", "WARP registration failed"));
    }

    /** Espera corta que reacciona pronto a una parada/cancelacion. */
    private static boolean sleepCancellable(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (true) {
            if (isCancelled()) return false;
            long left = end - System.currentTimeMillis();
            if (left <= 0) return !isCancelled();
            if (!sleepQuietly(Math.min(200L, left))) return false;
        }
    }

    private static boolean isRetryableRegister(Throwable t) {
        if (t instanceof HttpStatusException) {
            int code = ((HttpStatusException) t).code;
            return code == 429 || code == 408 || code == 425 || code >= 500;
        }
        return t instanceof IOException;
    }

    private static JSONObject register(long deadline) throws Exception {
        byte[] priv = new byte[32];
        new SecureRandom().nextBytes(priv);
        clamp(priv);
        byte[] pub = x25519(priv, basePoint());
        String privB64 = Base64.encodeToString(priv, Base64.NO_WRAP);
        String pubB64 = Base64.encodeToString(pub, Base64.NO_WRAP);

        JSONObject body = new JSONObject();
        body.put("key", pubB64);
        body.put("install_id", "");
        body.put("fcm_token", "");
        body.put("to_proxy", false);
        body.put("locale", "en_US");
        body.put("tos", isoNow());

        HttpURLConnection c = null;
        try {
            long budget = Math.max(2000L, deadline - System.currentTimeMillis());
            c = (HttpURLConnection) new URL(API).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setConnectTimeout((int) Math.min(REGISTER_CONNECT_TIMEOUT_MS, budget));
            c.setReadTimeout((int) Math.min(REGISTER_READ_TIMEOUT_MS, budget));
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("CF-Client-Version", "a-6.10-2158");
            c.setRequestProperty("User-Agent", "okhttp/3.12.13");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Connection", "Keep-Alive");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(bytes.length);
            try (java.io.OutputStream out = c.getOutputStream()) {
                out.write(bytes);
                out.flush();
            }
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? c.getInputStream() : c.getErrorStream();
            String text = readAll(in);
            if (code < 200 || code >= 300) {
                long retryAfterMs = 0;
                try {
                    String ra = c.getHeaderField("Retry-After");
                    if (ra != null) retryAfterMs = Long.parseLong(ra.trim()) * 1000L;
                } catch (Exception ignored) {
                }
                throw new HttpStatusException(code, retryAfterMs,
                        msg("registro WARP HTTP ", "WARP registration HTTP ") + code
                                + ": " + shorten(text));
            }
            JSONObject resp = new JSONObject(text);
            JSONObject cfg = resp.getJSONObject("config");
            JSONObject addr = cfg.getJSONObject("interface").getJSONObject("addresses");
            JSONArray peers = cfg.getJSONArray("peers");
            if (peers.length() == 0) throw new IOException(msg("WARP sem peers",
                    "WARP returned no peers"));
            JSONObject peer = peers.getJSONObject(0);

            JSONObject id = new JSONObject();
            id.put("private_key", privB64);
            id.put("peer_public_key", peer.getString("public_key"));
            id.put("v4", addr.getString("v4"));
            id.put("v6", addr.getString("v6"));
            id.put("client_id", resp.optString("id", ""));
            id.put("created", System.currentTimeMillis());
            Log.i(TAG, "identidad WARP registrada");
            return id;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String isoNow() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date());
    }

    // ------------------------------------------------------------ config

    private static void writeConfig(JSONObject id, int port, String endpoint, File conf)
            throws Exception {
        if (endpoint == null || endpoint.isEmpty()) endpoint = ENDPOINTS[0];
        String text = "[Interface]\n"
                + "PrivateKey = " + id.getString("private_key") + "\n"
                + "Address = " + id.getString("v4") + "/32, " + id.getString("v6") + "/128\n"
                + "MTU = 1280\n"
                + "DNS = 1.1.1.1\n"
                + "\n"
                + "[Peer]\n"
                + "PublicKey = " + id.getString("peer_public_key") + "\n"
                + "Endpoint = " + endpoint + "\n"
                + "AllowedIPs = 0.0.0.0/0, ::/0\n"
                + "\n"
                + "[http]\n"
                + "BindAddress = 127.0.0.1:" + port + "\n";
        try (FileOutputStream out = new FileOutputStream(conf)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        //noinspection ResultOfMethodCallIgnored
        conf.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        conf.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        conf.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        conf.setWritable(true, true);
    }

    private static int freePort() throws IOException {
        ServerSocket ss = new ServerSocket();
        try {
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            return ss.getLocalPort();
        } finally {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void waitForPort(Process p, int port, long timeoutMs, File log)
            throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        InetAddress loop = InetAddress.getByName("127.0.0.1");
        while (System.currentTimeMillis() < end) {
            if (isCancelled()) throw new IOException(msg("cancelado", "cancelled"));
            if (!p.isAlive()) {
                throw new IOException(msg("wireproxy terminou: ", "wireproxy exited: ")
                        + logTail(log));
            }
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(loop, port), 300);
                return;
            } catch (IOException ignored) {
            }
            Thread.sleep(150);
        }
        throw new IOException(msg("wireproxy não abriu o proxy: ",
                "wireproxy did not open the proxy: ") + logTail(log));
    }

    // ------------------------------------------------------------ identidad

    private static File warpDir() {
        File dir = new File(app.getFilesDir(), "warp");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    private static JSONObject loadIdentity() {
        File f = new File(warpDir(), IDENTITY);
        if (!f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            JSONObject o = new JSONObject(new String(readAllBytes(in), StandardCharsets.UTF_8));
            if (o.optString("private_key").isEmpty()
                    || o.optString("peer_public_key").isEmpty()
                    || o.optString("v4").isEmpty()
                    || o.optString("v6").isEmpty()) {
                return null;
            }
            return o;
        } catch (Exception e) {
            Log.w(TAG, "identidad ilegible: " + e.getMessage());
            return null;
        }
    }

    private static void saveIdentity(JSONObject id) throws IOException {
        File dir = warpDir();
        File f = new File(dir, IDENTITY);
        File tmp = new File(dir, IDENTITY + ".tmp");
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(id.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        tmp.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        tmp.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        tmp.setWritable(true, true);
        if (!tmp.renameTo(f)) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            if (!tmp.renameTo(f)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException(msg("não foi possível salvar a identidade",
                        "could not save the identity"));
            }
        }
    }

    private static void deleteIdentity() {
        //noinspection ResultOfMethodCallIgnored
        new File(warpDir(), IDENTITY).delete();
    }

    // ------------------------------------------------------------ IP publica

    /** Pregunta la IP de salida al trace de Cloudflare a traves del tunel. */
    public static String egressIp() {
        return egressIp(proxyPort);
    }

    private static String egressIp(int port) {
        if (port <= 0) return null;
        HttpURLConnection c = null;
        try {
            Proxy proxy = new Proxy(Proxy.Type.HTTP,
                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            c = (HttpURLConnection) new URL(TRACE).openConnection(proxy);
            c.setConnectTimeout(TRACE_CONNECT_TIMEOUT_MS);
            c.setReadTimeout(TRACE_READ_TIMEOUT_MS);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", "opencode-android-warp");
            String ip = null;
            String warp = null;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("ip=")) ip = line.substring(3).trim();
                    else if (line.startsWith("warp=")) warp = line.substring(5).trim();
                }
            }
            if (ip == null || ip.isEmpty()) {
                Log.w(TAG, "trace sin ip (warp=" + warp + ")");
                return null;
            }
            if (!"on".equalsIgnoreCase(warp)) {
                Log.w(TAG, "trace no es WARP (warp=" + warp + " ip=" + ip + ")");
                return null;
            }
            Log.i(TAG, "salida WARP: " + ip + " warp=" + warp);
            return ip;
        } catch (Exception e) {
            Log.w(TAG, "trace: " + e.getMessage());
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ------------------------------------------------------------ IPs repetidas/quemadas

    private static boolean isRejected(String ip, String before, Set<String> avoid) {
        if (ip == null || ip.isEmpty()) return true;
        if (before != null && !before.isEmpty() && sameRoute(ip, before)) return true;
        if (avoid != null) {
            for (String b : avoid) {
                if (b != null && !b.isEmpty() && sameRoute(ip, b)) return true;
            }
        }
        return false;
    }

    /**
     * Dos IPs son la misma ruta si son iguales o, siendo IPv6, comparten el
     * prefijo /64 (Cloudflare asigna la salida dentro de una /64).
     */
    static boolean sameRoute(String a, String b) {
        if (a == null || b == null) return false;
        a = a.trim().toLowerCase(Locale.ROOT);
        b = b.trim().toLowerCase(Locale.ROOT);
        if (a.equals(b)) return true;
        String pa = ipv6Prefix64(a);
        String pb = ipv6Prefix64(b);
        return pa != null && pa.equals(pb);
    }

    private static String ipv6Prefix64(String ip) {
        if (ip == null || ip.indexOf(':') < 0) return null;
        String s = ip;
        int zone = s.indexOf('%');
        if (zone >= 0) s = s.substring(0, zone);
        String[] full = new String[8];
        int dbl = s.indexOf("::");
        if (dbl >= 0) {
            if (s.indexOf("::", dbl + 2) >= 0) return null;
            String h = s.substring(0, dbl);
            String t = s.substring(dbl + 2);
            String[] head = h.isEmpty() ? new String[0] : h.split(":", -1);
            String[] tail = t.isEmpty() ? new String[0] : t.split(":", -1);
            if (head.length + tail.length > 7) return null;
            for (int i = 0; i < head.length; i++) full[i] = head[i];
            int tailStart = 8 - tail.length;
            for (int i = 0; i < tail.length; i++) full[tailStart + i] = tail[i];
        } else {
            String[] parts = s.split(":", -1);
            if (parts.length != 8) return null;
            for (int i = 0; i < 8; i++) full[i] = parts[i];
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            String g = full[i];
            if (g == null || g.isEmpty() || g.length() > 4) return null;
            try {
                int v = Integer.parseInt(g, 16);
                if (v < 0 || v > 0xffff) return null;
                sb.append(Integer.toHexString(v));
            } catch (NumberFormatException e) {
                return null;
            }
            if (i < 3) sb.append(':');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ utilidades

    private static String logTail(File f) {
        try {
            if (!f.isFile()) return msg("(sem log)", "(no log)");
            long len = f.length();
            try (FileInputStream in = new FileInputStream(f)) {
                long skip = Math.max(0, len - 800);
                //noinspection ResultOfMethodCallIgnored
                in.skip(skip);
                return new String(readAllBytes(in), StandardCharsets.UTF_8).trim();
            }
        } catch (Exception e) {
            return msg("(log ilegível)", "(unreadable log)");
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream i = in) {
            return new String(readAllBytes(i), StandardCharsets.UTF_8);
        }
    }

    private static String shorten(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ');
        return s.length() <= 300 ? s : s.substring(0, 300) + "...";
    }

    // ------------------------------------------------------------ X25519

    private static final BigInteger P =
            BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger A24 = BigInteger.valueOf(121665);

    private static byte[] basePoint() {
        byte[] b = new byte[32];
        b[0] = 9;
        return b;
    }

    private static void clamp(byte[] k) {
        k[0] &= (byte) 248;
        k[31] &= (byte) 127;
        k[31] |= (byte) 64;
    }

    /** X25519 en Java puro (Montgomery ladder), valido desde API 26. */
    private static byte[] x25519(byte[] scalar, byte[] u) {
        BigInteger x1 = decodeLE(u);
        BigInteger x2 = BigInteger.ONE;
        BigInteger z2 = BigInteger.ZERO;
        BigInteger x3 = x1;
        BigInteger z3 = BigInteger.ONE;
        int swap = 0;

        for (int t = 254; t >= 0; t--) {
            int kt = (scalar[t >> 3] >> (t & 7)) & 1;
            swap ^= kt;
            if (swap != 0) {
                BigInteger tmp = x2;
                x2 = x3;
                x3 = tmp;
                tmp = z2;
                z2 = z3;
                z3 = tmp;
            }
            swap = kt;

            BigInteger a = x2.add(z2).mod(P);
            BigInteger aa = a.multiply(a).mod(P);
            BigInteger b = x2.subtract(z2).mod(P);
            BigInteger bb = b.multiply(b).mod(P);
            BigInteger e = aa.subtract(bb).mod(P);
            BigInteger c = x3.add(z3).mod(P);
            BigInteger d = x3.subtract(z3).mod(P);
            BigInteger da = d.multiply(a).mod(P);
            BigInteger cb = c.multiply(b).mod(P);

            BigInteger t1 = da.add(cb).mod(P);
            x3 = t1.multiply(t1).mod(P);
            BigInteger t2 = da.subtract(cb).mod(P);
            z3 = x1.multiply(t2.multiply(t2).mod(P)).mod(P);
            x2 = aa.multiply(bb).mod(P);
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(P)).mod(P);
        }

        if (swap != 0) {
            BigInteger tmp = x2;
            x2 = x3;
            x3 = tmp;
            tmp = z2;
            z2 = z3;
            z3 = tmp;
        }

        BigInteger inv = z2.modPow(P.subtract(BigInteger.valueOf(2)), P);
        return encodeLE(x2.multiply(inv).mod(P));
    }

    private static BigInteger decodeLE(byte[] b) {
        byte[] r = new byte[b.length];
        for (int i = 0; i < b.length; i++) r[i] = b[b.length - 1 - i];
        return new BigInteger(1, r);
    }

    private static byte[] encodeLE(BigInteger v) {
        byte[] b = v.toByteArray();
        byte[] out = new byte[32];
        for (int i = 0; i < 32 && i < b.length; i++) {
            out[i] = b[b.length - 1 - i];
        }
        return out;
    }
}
