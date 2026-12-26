package com.opencode.launcher;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Central de tarefas nativa: lanca tarefas em segundo plano (sessao sem pai,
 * com pasta propria), mostra a fila/atuais/recentes e permite cancelar,
 * abrir, repetir ou remover. O limite de 3 trabalhos e compartilhado pelo
 * MultiAgentManager.
 */
final class TaskCenterSheet {
    interface SessionOpener {
        void open(String sessionId);
    }

    private TaskCenterSheet() {
    }

    static void show(final Activity act, final YsySheet.Strings s, final SessionOpener opener) {
        final YsySheet.Layout lay = YsySheet.sheet(act,
                s.t("Central de tarefas", "Task center"),
                s.t("Tarefas em segundo plano e equipes: até 3 em execução, o resto em fila. "
                                + "A fila aguarda uma rota WARP/WarpGuard estável.",
                        "Background tasks and teams: up to 3 running, the rest queued. "
                                + "The queue waits for a stable WARP/WarpGuard route."));
        final LinearLayout root = lay.body;
        final Context ctx = act;

        // ------------------------------------------------ nova tarefa
        root.addView(YsySheet.sectionTitle(ctx, s.t("NOVA TAREFA EM SEGUNDO PLANO",
                "NEW BACKGROUND TASK")));
        final EditText edtTitle = YsySheet.field(ctx,
                s.t("Título (opcional)", "Title (optional)"), "", false);
        root.addView(edtTitle);
        final EditText edtPrompt = YsySheet.field(ctx,
                s.t("O que o agente deve fazer?", "What should the agent do?"), "", true);
        edtPrompt.setMinLines(3);
        edtPrompt.setMaxLines(8);
        root.addView(edtPrompt);

        final List<String> agentItems = new ArrayList<>();
        agentItems.add("general");
        agentItems.add("build");
        agentItems.add("plan");
        agentItems.add("explore");
        final Spinner spinAgent = YsySheet.spinner(ctx);
        final ArrayAdapter<String> agentAdapter = YsySheet.adapter(ctx, agentItems);
        spinAgent.setAdapter(agentAdapter);
        root.addView(YsySheet.fieldLabel(ctx, s.t("Agente", "Agent")));
        root.addView(spinAgent);

        final EditText edtModel = YsySheet.field(ctx,
                s.t("Modelo (vazio = herdar; ex.: opencode/big-pickle)", "Model (empty = inherit; e.g. opencode/big-pickle)"),
                "", false);
        root.addView(edtModel);

        // Locais: HOME + projetos recordados.
        final List<String> locValues = new ArrayList<>();
        final List<String> locLabels = new ArrayList<>();
        final Set<String> seenDirs = new LinkedHashSet<>();
        String home = LocalRuntime.homeDir(ctx).getAbsolutePath();
        locValues.add(home);
        locLabels.add(s.t("Início (HOME)", "Home (HOME)"));
        seenDirs.add(canonical(home));
        for (String dir : LocalRuntime.rememberedProjectDirs(ctx)) {
            if (dir == null || dir.isEmpty()) continue;
            String canon = canonical(dir);
            if (!seenDirs.add(canon)) continue;
            locValues.add(canon);
            File f = new File(canon);
            String name = f.getName();
            if (name == null || name.isEmpty()) name = canon;
            locLabels.add(s.t("Projeto: ", "Project: ") + name + " — " + canon);
        }
        final Spinner spinLoc = YsySheet.spinner(ctx);
        spinLoc.setAdapter(YsySheet.adapter(ctx, locLabels));
        root.addView(YsySheet.fieldLabel(ctx, s.t("Pasta do projeto", "Project folder")));
        root.addView(spinLoc);

        final MaterialButton btnAdd = YsySheet.button(ctx,
                s.t("Lançar tarefa", "Launch task"), true);
        root.addView(btnAdd, YsySheet.matchParams(10, ctx));

        // Carrega agentes extras (personalizados) no spinner.
        new Thread(() -> {
            try {
                JSONArray live = new LocalApi(ctx).agents();
                ArrayList<String> extra = new ArrayList<>();
                for (int i = 0; i < live.length(); i++) {
                    JSONObject a = live.optJSONObject(i);
                    if (a == null) continue;
                    String id = a.optString("id", a.optString("name", "")).trim();
                    if (id.isEmpty() || agentItems.contains(id)) continue;
                    extra.add(id);
                }
                if (extra.isEmpty()) return;
                act.runOnUiThread(() -> {
                    for (String id : extra) if (!agentItems.contains(id)) agentItems.add(id);
                    agentAdapter.notifyDataSetChanged();
                });
            } catch (Exception ignored) {
            }
        }, "task-agents").start();

        // ------------------------------------------------ lista
        root.addView(YsySheet.sectionTitle(ctx, s.t("TRABALHOS", "JOBS")));
        final LinearLayout listBox = new LinearLayout(ctx);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox, YsySheet.matchParams(2, ctx));
        final TextView empty = YsySheet.hint(ctx, s.t(
                "Nenhum trabalho ainda. Lance uma tarefa acima ou uma equipe pelo botão Equipe do compositor.",
                "No jobs yet. Launch a task above or a team from the composer's Team button."));

        final Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            JSONObject snap = MultiAgentManager.snapshot(ctx);
            JSONArray jobs = snap.optJSONArray("jobs");
            listBox.removeAllViews();
            if (jobs == null || jobs.length() == 0) {
                listBox.addView(empty);
                return;
            }
            int active = snap.optInt("active", 0);
            int queued = snap.optInt("queued", 0);
            boolean routeBusy = snap.optBoolean("routeBusy", false);
            StringBuilder sum = new StringBuilder();
            sum.append(s.t("Ativos: ", "Active: ")).append(active)
                    .append("/").append(snap.optInt("max", 3));
            if (queued > 0) sum.append(s.t(" · em fila: ", " · queued: ")).append(queued);
            if (routeBusy) sum.append(s.t(" · rota WARP ocupada", " · WARP route busy"));
            TextView summary = YsySheet.text(ctx, sum.toString(), 12, YsySheet.accentColor(ctx));
            listBox.addView(summary, YsySheet.matchParams(2, ctx));

            List<JSONObject> items = new ArrayList<>();
            for (int i = 0; i < jobs.length(); i++) {
                JSONObject o = jobs.optJSONObject(i);
                if (o != null) items.add(o);
            }
            Collections.sort(items, (a, b) -> {
                boolean ta = terminal(a.optString("status", ""));
                boolean tb = terminal(b.optString("status", ""));
                if (ta != tb) return ta ? 1 : -1;
                long ca = a.optLong("createdAt", 0);
                long cb = b.optLong("createdAt", 0);
                return ta ? Long.compare(cb, ca) : Long.compare(ca, cb);
            });
            for (JSONObject j : items) listBox.addView(jobCard(act, ctx, s, lay, j, refresh[0], opener));
        };

        btnAdd.setOnClickListener(v -> {
            String prompt = edtPrompt.getText().toString().trim();
            if (prompt.isEmpty()) {
                YsySheet.toast(ctx, s.t("Escreva o pedido da tarefa.", "Write the task request."));
                return;
            }
            String title = edtTitle.getText().toString().trim();
            if (title.isEmpty()) title = s.t("Tarefa em segundo plano", "Background task");
            Object ao = spinAgent.getSelectedItem();
            String agent = ao == null ? "general" : String.valueOf(ao);
            String model = edtModel.getText().toString().trim();
            int lpos = spinLoc.getSelectedItemPosition();
            String loc = (lpos >= 0 && lpos < locValues.size()) ? locValues.get(lpos) : home;
            MultiAgentManager.addTask(ctx, title, prompt, agent, model, loc);
            edtTitle.setText("");
            edtPrompt.setText("");
            YsySheet.toast(ctx, s.t("Tarefa adicionada à fila", "Task added to the queue"));
            refresh[0].run();
        });

        // Receptor de mudancas enquanto a hoja esta aberta.
        final BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                if (act.isFinishing()) return;
                act.runOnUiThread(() -> {
                    if (refresh[0] != null) refresh[0].run();
                });
            }
        };
        boolean registered = false;
        try {
            ContextCompat.registerReceiver(act, receiver,
                    new IntentFilter(MultiAgentManager.ACTION_JOBS_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
            registered = true;
        } catch (Exception ignored) {
        }
        final boolean wasRegistered = registered;
        lay.dialog.setOnDismissListener(d -> {
            if (!wasRegistered) return;
            try {
                act.unregisterReceiver(receiver);
            } catch (Exception ignored) {
            }
        });

        refresh[0].run();
        lay.dialog.show();
    }

    private static View jobCard(final Activity act, final Context ctx, final YsySheet.Strings s,
                                final YsySheet.Layout lay, final JSONObject j,
                                final Runnable refresh, final SessionOpener opener) {
        LinearLayout card = YsySheet.card(ctx);
        final String id = j.optString("id", "");
        final String status = j.optString("status", "queued");
        String kind = j.optString("kind", "task");
        String title = j.optString("title", "");
        if (title.isEmpty()) title = "task".equals(kind)
                ? s.t("Tarefa", "Task") : s.t("Subagente", "Subagent");
        String agent = j.optString("agent", "");
        String model = j.optString("model", "");
        String preset = j.optString("preset", "");
        String sessionId = j.optString("sessionId", "");
        String error = j.optString("error", "");
        String result = j.optString("result", "");

        LinearLayout head = YsySheet.row(ctx);
        TextView titleView = YsySheet.text(ctx, title, 15, YsySheet.textColor(ctx));
        titleView.setMaxLines(2);
        head.addView(titleView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView badge = YsySheet.text(ctx, statusLabel(s, status, sessionId), 11,
                statusColor(ctx, status));
        badge.setPadding(YsySheet.dp(ctx, 8), YsySheet.dp(ctx, 3),
                YsySheet.dp(ctx, 8), YsySheet.dp(ctx, 3));
        badge.setBackgroundResource(R.drawable.bg_ysy_chip);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.leftMargin = YsySheet.dp(ctx, 8);
        head.addView(badge, bl);
        card.addView(head);

        StringBuilder sub = new StringBuilder();
        sub.append("task".equals(kind) ? s.t("Segundo plano", "Background") : s.t("Equipe", "Team"));
        if (!preset.isEmpty()) sub.append(" · ").append(preset);
        if (!agent.isEmpty()) sub.append(" · ").append(agent);
        if (!model.isEmpty()) sub.append(" · ").append(model);
        long created = j.optLong("createdAt", 0);
        if (created > 0) {
            sub.append(" · ").append(new SimpleDateFormat("HH:mm", Locale.US)
                    .format(new Date(created)));
        }
        card.addView(YsySheet.hint(ctx, sub.toString()));

        if (!error.isEmpty() && !"cancelled".equals(status)) {
            TextView err = YsySheet.text(ctx, error, 12,
                    YsySheet.color(ctx, com.google.android.material.R.attr.colorError));
            err.setLineSpacing(0, 1.1f);
            card.addView(err);
        }
        if (!result.isEmpty() && ("done".equals(status) || "running".equals(status))) {
            TextView res = YsySheet.text(ctx, result, 12, YsySheet.mutedColor(ctx));
            res.setLineSpacing(0, 1.1f);
            card.addView(res, YsySheet.matchParams(4, ctx));
        }
        if ("waiting_route".equals(status) && !sessionId.isEmpty()) {
            card.addView(YsySheet.hint(ctx, s.t(
                    "O WarpGuard vai trocar a rota e retomar esta sessão automaticamente.",
                    "WarpGuard will rotate the route and resume this session automatically.")));
        }

        boolean term = terminal(status);
        boolean any = false;
        LinearLayout actions = YsySheet.row(ctx);
        if (!sessionId.isEmpty()) {
            MaterialButton open = YsySheet.button(ctx, s.t("Abrir", "Open"), false);
            open.setOnClickListener(v -> {
                lay.dialog.dismiss();
                if (opener != null) opener.open(sessionId);
            });
            actions.addView(open, YsySheet.rowBtnParams(ctx, any));
            any = true;
        }
        if (!term) {
            MaterialButton cancel = YsySheet.button(ctx, s.t("Cancelar", "Cancel"), false);
            cancel.setOnClickListener(v -> {
                MultiAgentManager.cancel(ctx, id);
                refresh.run();
            });
            actions.addView(cancel, YsySheet.rowBtnParams(ctx, any));
            any = true;
        } else {
            MaterialButton retry = YsySheet.button(ctx, s.t("Repetir", "Retry"), false);
            retry.setOnClickListener(v -> {
                MultiAgentManager.retry(ctx, id);
                refresh.run();
            });
            actions.addView(retry, YsySheet.rowBtnParams(ctx, any));
            any = true;
            MaterialButton remove = YsySheet.button(ctx, s.t("Remover", "Remove"), false);
            remove.setOnClickListener(v -> {
                MultiAgentManager.remove(ctx, id);
                refresh.run();
            });
            actions.addView(remove, YsySheet.rowBtnParams(ctx, any));
            any = true;
        }
        if (any) {
            LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            al.topMargin = YsySheet.dp(ctx, 4);
            card.addView(actions, al);
        }
        return card;
    }

    private static boolean terminal(String status) {
        return "done".equals(status) || "failed".equals(status) || "cancelled".equals(status);
    }

    private static String statusLabel(YsySheet.Strings s, String status, String sessionId) {
        switch (status) {
            case "queued":
                return s.t("Na fila", "Queued");
            case "waiting_route":
                return sessionId != null && !sessionId.isEmpty()
                        ? s.t("Retomando rota", "Resuming route")
                        : s.t("Aguardando rota", "Waiting for route");
            case "starting":
                return s.t("Iniciando", "Starting");
            case "running":
                return s.t("Em execução", "Running");
            case "done":
                return s.t("Concluído", "Done");
            case "failed":
                return s.t("Falhou", "Failed");
            case "cancelled":
                return s.t("Cancelado", "Cancelled");
            default:
                return status;
        }
    }

    private static int statusColor(Context ctx, String status) {
        switch (status) {
            case "running":
            case "starting":
                return YsySheet.accentColor(ctx);
            case "done":
                return YsySheet.okColor(ctx);
            case "failed":
                return YsySheet.color(ctx, com.google.android.material.R.attr.colorError);
            case "waiting_route":
                return YsySheet.warnColor(ctx);
            default:
                return YsySheet.mutedColor(ctx);
        }
    }

    private static String canonical(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (Exception e) {
            return path;
        }
    }
}
