package com.opencode.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Planificador compartido de subagentes e tarefas em segundo plano.
 *
 * - No maximo 3 trabalhos geridos em execucao ao mesmo tempo (subagentes +
 *   tarefas de fundo); o resto fica em fila FIFO.
 * - Enquanto o WARP/WarpGuard esta a rodar ou a retomar sessoes, a fila fica
 *   em "waiting_route" e nao arranca nem gasta cupo numa rota instavel.
 * - Se um trabalho em execucao bate no limite free, o AgentEventWatcher chama
 *   primeiro o WarpGuard; aqui fica em "waiting_route" (nao falhado) e volta a
 *   "running" quando a sessao e retomada.
 * - O estado e transmitido por broadcast local para a UI nativa e para o
 *   painel do compositor (via MainActivity/WebView). Persiste-se para
 *   mostrar o historico e marcar trabalhos interrompidos por um reinicio.
 */
final class MultiAgentManager {
    static final String ACTION_JOBS_CHANGED = "com.opencode.launcher.action.JOBS_CHANGED";
    static final int MAX_ACTIVE = 3;

    static final String KIND_SUBAGENT = "subagent";
    static final String KIND_TASK = "task";

    static final String QUEUED = "queued";
    static final String WAITING_ROUTE = "waiting_route";
    static final String STARTING = "starting";
    static final String RUNNING = "running";
    static final String DONE = "done";
    static final String FAILED = "failed";
    static final String CANCELLED = "cancelled";

    private static final String PREFS = "app";
    private static final String KEY_STATE = "multi_agents_state_v1";
    private static final String CHANNEL = "oc-agent";
    private static final int NOTIF_BASE = 3200;
    private static final int MAX_HISTORY = 24;
    private static final long RECOVER_GRACE_MS = 9000L;
    private static final int MAX_RECOVER_ATTEMPTS = 2;

    static final class Job {
        String id;
        String kind = KIND_TASK;
        String title = "";
        String prompt = "";
        String agent = "";
        String model = "";
        String parentId = "";
        String location = "";
        String preset = "";
        String status = QUEUED;
        String serverSessionId = "";
        String error = "";
        String result = "";
        long createdAt;
        long startedAt;
        long finishedAt;
        long waitSince;
        int recoverAttempts;
        boolean cancelRequested;
        boolean recovering;

        boolean terminal() {
            return DONE.equals(status) || FAILED.equals(status) || CANCELLED.equals(status);
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("kind", kind);
                o.put("title", title);
                o.put("prompt", prompt);
                o.put("agent", agent);
                o.put("model", model);
                o.put("parentId", parentId);
                o.put("location", location);
                o.put("preset", preset);
                o.put("status", status);
                o.put("serverSessionId", serverSessionId);
                o.put("error", error);
                o.put("result", result);
                o.put("createdAt", createdAt);
                o.put("startedAt", startedAt);
                o.put("finishedAt", finishedAt);
                o.put("waitSince", waitSince);
                o.put("recoverAttempts", recoverAttempts);
                o.put("cancelRequested", cancelRequested);
            } catch (Exception ignored) {
            }
            return o;
        }

        static Job fromJson(JSONObject o) {
            Job j = new Job();
            j.id = o.optString("id", "");
            j.kind = o.optString("kind", KIND_TASK);
            j.title = o.optString("title", "");
            j.prompt = o.optString("prompt", "");
            j.agent = o.optString("agent", "");
            j.model = o.optString("model", "");
            j.parentId = o.optString("parentId", "");
            j.location = o.optString("location", "");
            j.preset = o.optString("preset", "");
            j.status = o.optString("status", QUEUED);
            j.serverSessionId = o.optString("serverSessionId", "");
            j.error = o.optString("error", "");
            j.result = o.optString("result", "");
            j.createdAt = o.optLong("createdAt", 0);
            j.startedAt = o.optLong("startedAt", 0);
            j.finishedAt = o.optLong("finishedAt", 0);
            j.waitSince = o.optLong("waitSince", 0);
            j.recoverAttempts = o.optInt("recoverAttempts", 0);
            j.cancelRequested = o.optBoolean("cancelRequested", false);
            return j;
        }
    }

    private static final Object LOCK = new Object();
    private static Context app;
    private static final LinkedHashMap<String, Job> JOBS = new LinkedHashMap<>();
    private static boolean loaded;
    private static boolean running;
    private static ScheduledExecutorService scheduler;
    private static ExecutorService workers;
    private static long lastBroadcastAt;
    private static boolean broadcastPending;

    private MultiAgentManager() {
    }

    // ------------------------------------------------------------- ciclo de vida

    /** Inicia (o reanuda) el planificador. Lo llama LocalServerService. */
    static void start(Context ctx) {
        ensure(ctx);
        synchronized (LOCK) {
            running = true;
            if (scheduler != null) scheduler.schedule(MultiAgentManager::tickSafely, 100, TimeUnit.MILLISECONDS);
        }
    }

    /** Inicializacion perezosa desde la UI; no marca trabajos como fallidos. */
    static void ensure(Context ctx) {
        if (ctx == null) return;
        boolean loadNow = false;
        synchronized (LOCK) {
            if (app == null) app = ctx.getApplicationContext();
            if (!loaded) {
                loaded = true;
                loadLocked();
                loadNow = true;
            }
            if (scheduler == null || scheduler.isShutdown()) {
                scheduler = Executors.newSingleThreadScheduledExecutor(daemonFactory("multi-agent-sched"));
                scheduler.scheduleWithFixedDelay(MultiAgentManager::tickSafely, 900, 900, TimeUnit.MILLISECONDS);
            }
            if (workers == null || workers.isShutdown()) {
                workers = Executors.newCachedThreadPool(daemonFactory("multi-agent-work"));
            }
        }
        if (loadNow) notifyChanged();
    }

    /** Parada del servicio: el runtime muere, no quedan trabajos vivos. */
    static void shutdown(Context ctx) {
        ScheduledExecutorService s;
        ExecutorService w;
        synchronized (LOCK) {
            if (ctx != null && app == null) app = ctx.getApplicationContext();
            running = false;
            boolean changed = false;
            long now = System.currentTimeMillis();
            for (Job j : JOBS.values()) {
                if (!j.terminal()) {
                    j.cancelRequested = true;
                    j.status = FAILED;
                    j.finishedAt = now;
                    j.error = "Serviço parado antes de concluir";
                    changed = true;
                }
            }
            if (changed) saveLocked();
            s = scheduler;
            w = workers;
            scheduler = null;
            workers = null;
        }
        if (s != null) s.shutdownNow();
        if (w != null) w.shutdownNow();
        notifyChanged();
    }

    private static ThreadFactory daemonFactory(final String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    private static void loadLocked() {
        JOBS.clear();
        SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_STATE, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Job j = Job.fromJson(o);
                if (j.id == null || j.id.isEmpty()) continue;
                JOBS.put(j.id, j);
            }
        } catch (Exception ignored) {
        }
        // Un proceso nuevo no tiene trabajos vivos: los que quedaron a medias
        // se muestran como interrumpidos en vez de quedar colgados.
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (Job j : JOBS.values()) {
            if (!j.terminal()) {
                j.status = FAILED;
                j.finishedAt = now;
                j.error = "Interrompido: o serviço reiniciou";
                changed = true;
            }
        }
        if (changed) saveLocked();
    }

    private static void saveLocked() {
        if (app == null) return;
        try {
            // Conserva los trabajos activos y los mas recientes del historial.
            List<Job> all = new ArrayList<>(JOBS.values());
            int terminalOver = 0;
            for (Job j : all) if (j.terminal()) terminalOver++;
            int toDrop = Math.max(0, terminalOver - MAX_HISTORY);
            JSONArray arr = new JSONArray();
            for (Job j : all) {
                if (toDrop > 0 && j.terminal()) {
                    toDrop--;
                    continue;
                }
                arr.put(j.toJson());
            }
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_STATE, arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private static void pruneLocked() {
        int terminal = 0;
        for (Job j : JOBS.values()) if (j.terminal()) terminal++;
        int drop = Math.max(0, terminal - MAX_HISTORY);
        if (drop <= 0) return;
        Iterator<Map.Entry<String, Job>> it = JOBS.entrySet().iterator();
        while (it.hasNext() && drop > 0) {
            Map.Entry<String, Job> e = it.next();
            if (e.getValue().terminal()) {
                it.remove();
                drop--;
            }
        }
    }

    // -------------------------------------------------------------- alta nivel

    /** Crea un trabajo de fondo (sin sesion padre) en la cola. */
    static String addTask(Context ctx, String title, String prompt, String agent, String model,
                          String locationDir) {
        ensure(ctx);
        Job j = new Job();
        j.id = newId();
        j.kind = KIND_TASK;
        j.title = cleanTitle(title, "Tarefa em segundo plano");
        j.prompt = prompt == null ? "" : prompt.trim();
        j.agent = agent == null ? "" : agent.trim();
        j.model = model == null ? "" : model.trim();
        j.location = locationDir == null ? "" : locationDir.trim();
        j.status = QUEUED;
        j.createdAt = System.currentTimeMillis();
        synchronized (LOCK) {
            JOBS.put(j.id, j);
            pruneLocked();
            saveLocked();
        }
        notifyChanged();
        tickSoon();
        return j.id;
    }

    /**
     * Lanza una equipa (hasta 3 subagentes) bajo la sesion actual. El runtime
     * entrega a la sesion padre el resultado de cada hijo como
     * <background-result kind="subagent">; el planificador solo los encola y
     * limita la concurrencia.
     */
    static List<String> addTeam(Context ctx, String parentSessionId, String presetName,
                                String userRequest) throws Exception {
        ensure(ctx);
        JSONObject preset = TeamPresets.get(ctx, presetName);
        if (preset == null) throw new Exception("Predefinição de equipe não encontrada");
        if (parentSessionId == null || parentSessionId.trim().isEmpty()) {
            throw new Exception("Abra uma conversa antes de lançar a equipe");
        }
        String request = userRequest == null ? "" : userRequest.trim();
        JSONArray roles = preset.optJSONArray("roles");
        List<Job> created = new ArrayList<>();
        long now = System.currentTimeMillis();
        if (roles != null) {
            for (int i = 0; i < roles.length() && created.size() < MAX_ACTIVE; i++) {
                JSONObject r = roles.optJSONObject(i);
                if (r == null) continue;
                String title = r.optString("title", "").trim();
                String body = r.optString("prompt", "").trim();
                if (title.isEmpty() && body.isEmpty()) continue;
                if (title.isEmpty()) title = "Agente " + (created.size() + 1);
                if (body.isEmpty()) continue;
                Job j = new Job();
                j.id = newId();
                j.kind = KIND_SUBAGENT;
                j.title = title;
                j.prompt = buildRolePrompt(preset.optString("name", presetName), title, body, request);
                j.agent = r.optString("agent", "").trim();
                j.model = r.optString("model", "").trim();
                j.parentId = parentSessionId.trim();
                j.preset = preset.optString("name", presetName);
                j.status = QUEUED;
                j.createdAt = now + created.size();
                created.add(j);
            }
        }
        if (created.isEmpty()) {
            throw new Exception("A predefinição não tem papéis com prompt");
        }
        List<String> ids = new ArrayList<>();
        synchronized (LOCK) {
            for (Job j : created) {
                JOBS.put(j.id, j);
                ids.add(j.id);
            }
            pruneLocked();
            saveLocked();
        }
        notifyChanged();
        tickSoon();
        return ids;
    }

    static String buildRolePrompt(String preset, String title, String rolePrompt, String request) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Equipa: ").append(preset == null ? "" : preset.trim())
                .append(" — papel: ").append(title == null ? "" : title.trim()).append("\n\n");
        sb.append(rolePrompt == null ? "" : rolePrompt.trim());
        if (request != null && !request.isEmpty()) {
            sb.append("\n\n## Pedido do utilizador\n").append(request.trim());
        }
        sb.append("\n\nDevolve um relatório conciso para o agente principal consolidar. "
                + "Não peças confirmação ao utilizador; se faltar algo, indica a premissa usada.");
        return sb.toString();
    }

    private static String newId() {
        return "j-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String cleanTitle(String title, String fallback) {
        String t = title == null ? "" : title.replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) t = fallback;
        if (t.length() > 80) t = t.substring(0, 79) + "…";
        return t;
    }

    /** Reintenta un trabajo terminado creando una copia nueva en la cola. */
    static String retry(Context ctx, String jobId) {
        ensure(ctx);
        if (jobId == null) return null;
        Job copy = null;
        synchronized (LOCK) {
            Job old = JOBS.get(jobId);
            if (old == null || !old.terminal()) return null;
            copy = new Job();
            copy.id = newId();
            copy.kind = old.kind;
            copy.title = old.title;
            copy.prompt = old.prompt;
            copy.agent = old.agent;
            copy.model = old.model;
            copy.parentId = old.parentId;
            copy.location = old.location;
            copy.preset = old.preset;
            copy.status = QUEUED;
            copy.createdAt = System.currentTimeMillis();
            JOBS.put(copy.id, copy);
            pruneLocked();
            saveLocked();
        }
        notifyChanged();
        tickSoon();
        return copy.id;
    }

    /** Cancela un trabajo. Devuelve false si ya habia terminado o no existe. */
    static boolean cancel(Context ctx, String jobId) {
        ensure(ctx);
        if (jobId == null) return false;
        String sid = null;
        boolean changed = false;
        synchronized (LOCK) {
            Job j = JOBS.get(jobId);
            if (j == null || j.terminal()) return false;
            j.cancelRequested = true;
            j.finishedAt = System.currentTimeMillis();
            j.status = CANCELLED;
            j.error = "Cancelado";
            changed = true;
            sid = j.serverSessionId;
            saveLocked();
        }
        if (changed) {
            notifyChanged();
            if (sid != null && !sid.isEmpty()) {
                final String sessionId = sid;
                execute(() -> {
                    try {
                        new LocalApi(app).interrupt(sessionId);
                    } catch (Exception e) {
                        YsyLog.add("MultiAgent", "cancelar " + sessionId + ": " + e.getMessage());
                    }
                });
            }
            tickSoon();
        }
        return changed;
    }

    /** Quita del historial un trabajo ya terminado. */
    static boolean remove(Context ctx, String jobId) {
        ensure(ctx);
        if (jobId == null) return false;
        boolean changed = false;
        synchronized (LOCK) {
            Job j = JOBS.get(jobId);
            if (j != null && j.terminal()) {
                JOBS.remove(jobId);
                changed = true;
                saveLocked();
            }
        }
        if (changed) notifyChanged();
        return changed;
    }

    // -------------------------------------------------------------- planificador

    private static void tickSoon() {
        ScheduledExecutorService s;
        synchronized (LOCK) {
            s = scheduler;
        }
        if (s != null && !s.isShutdown()) {
            try {
                s.schedule(MultiAgentManager::tickSafely, 40, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
            }
        }
    }

    private static void tickSafely() {
        try {
            tick();
        } catch (Throwable t) {
            YsyLog.add("MultiAgent", "tick: " + t);
        }
    }

    private static void tick() {
        List<String> launch = new ArrayList<>();
        List<String> recover = new ArrayList<>();
        List<String> failedNotify = new ArrayList<>();
        boolean changed = false;
        boolean routeBusy;
        try {
            routeBusy = WarpGuard.routeBusy();
        } catch (Throwable t) {
            routeBusy = false;
        }
        synchronized (LOCK) {
            // El agendador se crea tambien desde ensure() (UI); sin el
            // servicio activo no se lanza ni se retoma nada.
            if (!running || app == null) return;
            long now = System.currentTimeMillis();
            for (Job j : JOBS.values()) {
                if (j.terminal()) continue;
                boolean hasSession = j.serverSessionId != null && !j.serverSessionId.isEmpty();
                if (!hasSession) {
                    if (QUEUED.equals(j.status) && routeBusy) {
                        j.status = WAITING_ROUTE;
                        j.error = "Aguardando rota WARP/WarpGuard";
                        j.waitSince = now;
                        changed = true;
                    } else if (WAITING_ROUTE.equals(j.status) && !routeBusy) {
                        j.status = QUEUED;
                        if (j.error.startsWith("Aguardando rota")) j.error = "";
                        changed = true;
                    }
                } else if (WAITING_ROUTE.equals(j.status) && !routeBusy && !j.recovering) {
                    // WarpGuard ya no esta ocupado y la sesion sigue sin
                    // arrancar: tras un margen prudente se reintenta el aviso
                    // de continuacion (maximo dos veces) y, agotadas las
                    // tentativas, el trabajo falla y avisa.
                    if (j.waitSince == 0) {
                        j.waitSince = now;
                        changed = true;
                    }
                    if (now - j.waitSince >= RECOVER_GRACE_MS) {
                        if (j.recoverAttempts < MAX_RECOVER_ATTEMPTS) {
                            j.recovering = true;
                            recover.add(j.id);
                        } else {
                            j.status = FAILED;
                            j.finishedAt = now;
                            j.waitSince = 0;
                            j.recovering = false;
                            j.error = "A sessão não retomou após "
                                    + MAX_RECOVER_ATTEMPTS + " tentativas";
                            failedNotify.add(j.id);
                            changed = true;
                        }
                    }
                } else if (!WAITING_ROUTE.equals(j.status) && j.recovering) {
                    j.recovering = false;
                }
            }
            if (!routeBusy) {
                int active = activeLocked();
                for (Job j : JOBS.values()) {
                    if (active >= MAX_ACTIVE) break;
                    if (QUEUED.equals(j.status) && !j.cancelRequested
                            && (j.serverSessionId == null || j.serverSessionId.isEmpty())) {
                        j.status = STARTING;
                        j.startedAt = now;
                        j.error = "";
                        launch.add(j.id);
                        active++;
                        changed = true;
                    }
                }
            }
            if (changed) {
                saveLocked();
            }
        }
        if (changed) notifyChanged();
        for (String id : launch) {
            final String jobId = id;
            execute(() -> launchJob(jobId));
        }
        for (String id : recover) {
            final String jobId = id;
            execute(() -> recoverJob(jobId));
        }
        for (String id : failedNotify) {
            notifyFailedById(id);
        }
    }

    private static int activeLocked() {
        int n = 0;
        for (Job j : JOBS.values()) {
            if (RUNNING.equals(j.status) || STARTING.equals(j.status)) {
                n++;
            } else if (WAITING_ROUTE.equals(j.status) && j.serverSessionId != null
                    && !j.serverSessionId.isEmpty()) {
                n++;
            }
        }
        return n;
    }

    private static void execute(Runnable r) {
        ExecutorService w;
        synchronized (LOCK) {
            w = workers;
        }
        if (w == null || w.isShutdown()) return;
        try {
            w.execute(r);
        } catch (Exception ignored) {
        }
    }

    private static void launchJob(String jobId) {
        Job snapshot;
        synchronized (LOCK) {
            Job j = JOBS.get(jobId);
            if (j == null || !STARTING.equals(j.status) || j.cancelRequested) return;
            snapshot = j;
        }
        Context ctx = app;
        if (ctx == null) return;
        String sid = null;
        try {
            LocalApi api = new LocalApi(ctx);
            JSONObject modelRef = parseModelRef(snapshot.model);
            boolean subagent = KIND_SUBAGENT.equals(snapshot.kind);
            String parent = subagent ? snapshot.parentId : null;
            String location = subagent ? null
                    : (snapshot.location == null || snapshot.location.isEmpty()
                    ? LocalRuntime.homeDir(ctx).getAbsolutePath() : snapshot.location);
            sid = api.createSession(parent, snapshot.title, snapshot.agent, modelRef, location);
            synchronized (LOCK) {
                Job j = JOBS.get(jobId);
                if (j == null) return;
                j.serverSessionId = sid;
                if (j.cancelRequested || !STARTING.equals(j.status)) {
                    // Cancelado mientras se creaba la sesion.
                    final String created = sid;
                    execute(() -> {
                        try {
                            LocalApi a = new LocalApi(app);
                            a.interrupt(created);
                            a.deleteSession(created);
                        } catch (Exception ignored) {
                        }
                    });
                    saveLocked();
                    return;
                }
            }
            notifyChanged();
            api.prompt(sid, snapshot.prompt);
            synchronized (LOCK) {
                Job j = JOBS.get(jobId);
                if (j != null && STARTING.equals(j.status)) {
                    j.status = RUNNING;
                    saveLocked();
                }
            }
            notifyChanged();
        } catch (Exception e) {
            String msg = errorText(e);
            YsyLog.add("MultiAgent", "iniciar " + snapshot.title + ": " + msg);
            boolean failed = false;
            synchronized (LOCK) {
                Job j = JOBS.get(jobId);
                if (j != null && !j.terminal()) {
                    j.status = FAILED;
                    j.finishedAt = System.currentTimeMillis();
                    j.error = msg;
                    j.recovering = false;
                    if (sid != null) j.serverSessionId = sid;
                    saveLocked();
                    failed = true;
                }
            }
            notifyChanged();
            if (failed) notifyFailedById(jobId);
        }
    }

    private static void recoverJob(String jobId) {
        String sid = null;
        try {
            synchronized (LOCK) {
                Job j = JOBS.get(jobId);
                if (j == null || j.terminal() || !WAITING_ROUTE.equals(j.status)) {
                    if (j != null) j.recovering = false;
                    return;
                }
                sid = j.serverSessionId;
            }
            Context ctx = app;
            if (ctx == null || sid == null || sid.isEmpty()) {
                synchronized (LOCK) {
                    Job j = JOBS.get(jobId);
                    if (j != null) j.recovering = false;
                }
                return;
            }
            new LocalApi(ctx).prompt(sid, WarpGuard.RESUME_TEXT);
            YsyLog.add("MultiAgent", "retomada propria enviada para " + sid);
            boolean changed = false;
            synchronized (LOCK) {
                Job j = JOBS.get(jobId);
                if (j != null) {
                    j.recovering = false;
                    // Solo cuenta la tentativa si la sesion sigue sin
                    // arrancar; si session.execution.started ya llego,
                    // onRuntimeEvent limpio el estado y no se toca.
                    if (WAITING_ROUTE.equals(j.status)) {
                        j.recoverAttempts++;
                        j.waitSince = System.currentTimeMillis();
                        saveLocked();
                        changed = true;
                    }
                }
            }
            if (changed) notifyChanged();
        } catch (Exception e) {
            String msg = errorText(e);
            YsyLog.add("MultiAgent", "retomada " + sid + ": " + msg);
            boolean failed = false;
            boolean changed = false;
            synchronized (LOCK) {
                Job j = JOBS.get(jobId);
                if (j != null) {
                    j.recovering = false;
                    if (WAITING_ROUTE.equals(j.status)) {
                        j.recoverAttempts++;
                        if (j.recoverAttempts >= MAX_RECOVER_ATTEMPTS) {
                            j.status = FAILED;
                            j.finishedAt = System.currentTimeMillis();
                            j.waitSince = 0;
                            j.error = "Não foi possível retomar: " + msg;
                            failed = true;
                        } else {
                            j.waitSince = System.currentTimeMillis();
                        }
                        saveLocked();
                        changed = true;
                    }
                }
            }
            if (changed) notifyChanged();
            if (failed) notifyFailedById(jobId);
        }
    }

    static JSONObject parseModelRef(String model) {
        if (model == null) return null;
        String s = model.trim();
        int slash = s.indexOf('/');
        if (slash <= 0 || slash >= s.length() - 1) return null;
        String provider = s.substring(0, slash).trim();
        String rest = s.substring(slash + 1).trim();
        String variant = "";
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            variant = rest.substring(hash + 1).trim();
            rest = rest.substring(0, hash).trim();
        }
        if (provider.isEmpty() || rest.isEmpty()) return null;
        try {
            JSONObject ref = new JSONObject();
            ref.put("id", rest);
            ref.put("providerID", provider);
            if (!variant.isEmpty()) ref.put("variant", variant);
            return ref;
        } catch (Exception e) {
            return null;
        }
    }

    /** "provider/id" para mostrar; vacio = herdar. */
    static String modelLabel(String model) {
        return model == null ? "" : model.trim();
    }

    // ------------------------------------------------------------- eventos SSE

    /** Eventos no terminales (inicio, texto, cola) de una sesion gestionada. */
    static boolean onRuntimeEvent(String type, String sessionId, JSONObject data) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        boolean changed = false;
        synchronized (LOCK) {
            Job j = findBySessionLocked(sessionId);
            if (j == null) return false;
            if ("session.execution.started".equals(type)) {
                if (!j.terminal() && (WAITING_ROUTE.equals(j.status)
                        || STARTING.equals(j.status))) {
                    j.status = RUNNING;
                    j.recovering = false;
                    j.recoverAttempts = 0;
                    j.waitSince = 0;
                    j.error = "";
                    changed = true;
                    saveLocked();
                } else if (!j.terminal() && RUNNING.equals(j.status) && j.recovering) {
                    j.recovering = false;
                }
            } else if ("session.text.ended".equals(type) && data != null) {
                String text = data.optString("text", "");
                if (!text.isEmpty() && !j.terminal()) {
                    j.result = snippet(text, 900);
                    changed = true;
                }
            }
        }
        if (changed) notifyChanged();
        return true;
    }

    /** La sesion gestionada termino bien: marca done y avisa. */
    static boolean onRuntimeSucceeded(String sessionId, JSONObject data) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        boolean notify = false;
        synchronized (LOCK) {
            Job j = findBySessionLocked(sessionId);
            if (j == null) return false;
            if (!j.terminal()) {
                if (data != null) {
                    String text = data.optString("text", "");
                    if (!text.isEmpty()) j.result = snippet(text, 900);
                }
                if (j.result == null || j.result.isEmpty()) j.result = "Concluído";
                j.status = DONE;
                j.finishedAt = System.currentTimeMillis();
                j.error = "";
                j.recovering = false;
                j.recoverAttempts = 0;
                j.waitSince = 0;
                saveLocked();
                notify = true;
            }
        }
        if (notify) {
            notifyChanged();
            notifyDone(sessionId, false);
        }
        return true;
    }

    /** Fallo gestionado por WarpGuard: sigue vivo, esperando ruta nueva. */
    static boolean onWarpGuardHandled(String sessionId, Object error) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        boolean changed = false;
        synchronized (LOCK) {
            Job j = findBySessionLocked(sessionId);
            if (j == null) return false;
            if (!j.terminal()) {
                j.status = WAITING_ROUTE;
                j.waitSince = System.currentTimeMillis();
                j.recovering = false;
                j.recoverAttempts = 0;
                j.error = "Limite free: WarpGuard vai trocar a rota e retomar";
                changed = true;
                saveLocked();
            }
        }
        if (changed) notifyChanged();
        return true;
    }

    /** Fallo no gestionado por WarpGuard: marca failed y avisa. */
    static boolean onRuntimeFailed(String sessionId, Object error) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        boolean notify = false;
        synchronized (LOCK) {
            Job j = findBySessionLocked(sessionId);
            if (j == null) return false;
            if (!j.terminal()) {
                j.status = FAILED;
                j.finishedAt = System.currentTimeMillis();
                j.error = error == null ? "O agente falhou" : snippet(String.valueOf(error), 500);
                j.recovering = false;
                j.recoverAttempts = 0;
                j.waitSince = 0;
                saveLocked();
                notify = true;
            }
        }
        if (notify) {
            notifyChanged();
            notifyDone(sessionId, true);
        }
        return true;
    }

    private static Job findBySessionLocked(String sessionId) {
        for (Job j : JOBS.values()) {
            if (sessionId.equals(j.serverSessionId)) return j;
        }
        return null;
    }

    // --------------------------------------------------------------- consulta

    /** Instantanea JSON para la UI nativa y el panel del compositor. */
    static JSONObject snapshot(Context ctx) {
        ensure(ctx);
        JSONObject out = new JSONObject();
        synchronized (LOCK) {
            int active = 0;
            int queued = 0;
            JSONArray arr = new JSONArray();
            for (Job j : JOBS.values()) {
                if (!j.terminal()) {
                    if (QUEUED.equals(j.status) || WAITING_ROUTE.equals(j.status)) {
                        boolean started = j.serverSessionId != null && !j.serverSessionId.isEmpty();
                        if (!started) queued++;
                    }
                    if (RUNNING.equals(j.status) || STARTING.equals(j.status)
                            || (WAITING_ROUTE.equals(j.status) && j.serverSessionId != null
                            && !j.serverSessionId.isEmpty())) {
                        active++;
                    }
                }
                arr.put(publicJson(j));
            }
            try {
                out.put("max", MAX_ACTIVE);
                out.put("active", active);
                out.put("queued", queued);
                out.put("routeBusy", WarpGuard.routeBusy());
                out.put("updated", System.currentTimeMillis());
                out.put("jobs", arr);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** Version sin prompt completo para el panel web. */
    private static JSONObject publicJson(Job j) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", j.id);
            o.put("kind", j.kind);
            o.put("title", j.title);
            o.put("agent", j.agent);
            o.put("model", j.model);
            o.put("preset", j.preset);
            o.put("status", j.status);
            o.put("parentId", j.parentId);
            o.put("sessionId", j.serverSessionId);
            o.put("error", snippet(j.error == null ? "" : j.error, 240));
            o.put("result", snippet(j.result == null ? "" : j.result, 260));
            o.put("createdAt", j.createdAt);
            o.put("startedAt", j.startedAt);
            o.put("finishedAt", j.finishedAt);
        } catch (Exception ignored) {
        }
        return o;
    }

    // ------------------------------------------------------------ notificacion

    private static final class NotifySnapshot {
        final String id;
        final String kind;
        final String title;
        final String error;
        final String result;
        final String sessionId;

        NotifySnapshot(Job j) {
            id = j.id == null ? "" : j.id;
            kind = j.kind == null ? KIND_TASK : j.kind;
            title = j.title == null ? "" : j.title;
            error = j.error == null ? "" : j.error;
            result = j.result == null ? "" : j.result;
            sessionId = j.serverSessionId == null ? "" : j.serverSessionId;
        }
    }

    private static void notifyDone(String sessionId, boolean failed) {
        NotifySnapshot snap;
        synchronized (LOCK) {
            Job j = findBySessionLocked(sessionId);
            if (j == null) return;
            snap = new NotifySnapshot(j);
        }
        postJobNotification(snap, failed);
    }

    private static void notifyFailedById(String jobId) {
        NotifySnapshot snap;
        synchronized (LOCK) {
            Job j = JOBS.get(jobId);
            if (j == null) return;
            snap = new NotifySnapshot(j);
        }
        postJobNotification(snap, true);
    }

    private static void postJobNotification(NotifySnapshot j, boolean failed) {
        Context ctx = app;
        if (ctx == null || j == null) return;
        if (MainActivity.isAgentUiVisible()) return;
        try {
            ensureChannel(ctx);
            String prefix = KIND_SUBAGENT.equals(j.kind) ? "Equipe" : "Tarefa";
            String title = prefix + ": " + j.title + (failed ? " falhou" : " concluiu");
            String body = failed ? (j.error.isEmpty() ? "O agente falhou" : j.error)
                    : (j.result.isEmpty() ? "Trabalho concluído" : j.result);
            Intent open = new Intent(ctx, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            open.putExtra("session_id", j.sessionId);
            open.putExtra("job_id", j.id);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            int req = j.id.hashCode();
            PendingIntent pi = PendingIntent.getActivity(ctx, req, open, flags);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL)
                    : new Notification.Builder(ctx);
            b.setSmallIcon(R.drawable.ic_stat_opencode)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_MESSAGE);
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                int id = NOTIF_BASE + (req & 0x3ff);
                nm.notify(id, b.build());
            }
        } catch (Exception e) {
            YsyLog.add("MultiAgent", "aviso: " + e.getMessage());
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
        ch.setDescription(ServerWatch.t(ctx,
                "Avisos quando o agente ou a equipe terminam",
                "Alerts when the agent or the team finishes"));
        nm.createNotificationChannel(ch);
    }

    // ------------------------------------------------------------- utilidades

    private static void notifyChanged() {
        if (app == null) return;
        boolean sendNow = true;
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            // Evita rafagas de broadcasts quando varios jobs cambian a la vez:
            // dentro de 60 ms se programa un unico envio con el estado final.
            if (now - lastBroadcastAt < 60) {
                if (scheduler != null && !scheduler.isShutdown()) {
                    sendNow = false;
                    if (!broadcastPending) {
                        broadcastPending = true;
                        try {
                            scheduler.schedule(MultiAgentManager::flushBroadcast,
                                    70, TimeUnit.MILLISECONDS);
                        } catch (Exception e) {
                            broadcastPending = false;
                            sendNow = true;
                        }
                    }
                }
            } else {
                lastBroadcastAt = now;
            }
        }
        if (sendNow) sendJobsBroadcast();
    }

    private static void flushBroadcast() {
        synchronized (LOCK) {
            broadcastPending = false;
            lastBroadcastAt = System.currentTimeMillis();
        }
        sendJobsBroadcast();
    }

    private static void sendJobsBroadcast() {
        Context ctx = app;
        if (ctx == null) return;
        try {
            Intent i = new Intent(ACTION_JOBS_CHANGED);
            i.setPackage(ctx.getPackageName());
            ctx.sendBroadcast(i);
        } catch (Exception ignored) {
        }
    }

    private static String snippet(String text, int max) {
        if (text == null) return "";
        String s = text.replaceAll("\\s+", " ").trim();
        if (s.length() <= max) return s;
        return s.substring(0, max - 1).trim() + "…";
    }

    private static String errorText(Exception e) {
        String m = e == null ? "" : e.getMessage();
        if (m == null || m.trim().isEmpty()) m = e == null ? "Erro desconhecido" : e.getClass().getSimpleName();
        return snippet(m, 400);
    }
}
