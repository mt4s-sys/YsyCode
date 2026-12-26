package com.opencode.launcher;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Hoja "Equipe": escolhe/edita uma predefinicao de equipa (ate 3 papeis) e
 * lanca os subagentes na conversa atual. Os resultados chegam a sessao pai
 * como <background-result kind="subagent">.
 */
final class TeamSheet {
    private static final int MAX_ROLES = 3;
    private static final String NEW_OPTION = "＋ Nova equipe…";

    private TeamSheet() {
    }

    static void show(final Activity act, final YsySheet.Strings s, final String parentSessionId) {
        final YsySheet.Layout lay = YsySheet.sheet(act,
                s.t("Equipe", "Team"),
                s.t("Até 3 subagentes em paralelo nesta conversa. O limite de 3 trabalhos "
                                + "simultâneos é compartilhado com as tarefas em segundo plano.",
                        "Up to 3 subagents in parallel in this chat. The 3-simultaneous-work "
                                + "limit is shared with background tasks."));
        final LinearLayout root = lay.body;
        final Context ctx = act;

        final List<JSONObject> presets = new ArrayList<>();
        final List<String> presetItems = new ArrayList<>();
        final Spinner spin = YsySheet.spinner(ctx);
        final ArrayAdapter<String> spinAdapter = YsySheet.adapter(ctx, presetItems);
        spin.setAdapter(spinAdapter);
        root.addView(YsySheet.sectionTitle(ctx, s.t("EQUIPE", "TEAM")));
        root.addView(spin);

        final TextView descView = YsySheet.hint(ctx, "");
        root.addView(descView);

        final EditText edtName = YsySheet.field(ctx, s.t("Nome da equipe", "Team name"), "", false);
        root.addView(YsySheet.fieldLabel(ctx, s.t("Nome", "Name")));
        root.addView(edtName);
        final EditText edtDesc = YsySheet.field(ctx, s.t("Descrição curta", "Short description"), "", false);
        root.addView(YsySheet.fieldLabel(ctx, s.t("Descrição", "Description")));
        root.addView(edtDesc);

        final List<String> agentItems = new ArrayList<>(Arrays.asList(
                "general", "explore", "plan", "build"));
        final EditText[] roleTitle = new EditText[MAX_ROLES];
        final EditText[] rolePrompt = new EditText[MAX_ROLES];
        final EditText[] roleModel = new EditText[MAX_ROLES];
        final Spinner[] roleAgent = new Spinner[MAX_ROLES];
        final ArrayAdapter<String>[] roleAgentAdapters = new ArrayAdapter[MAX_ROLES];

        for (int i = 0; i < MAX_ROLES; i++) {
            final int idx = i;
            root.addView(YsySheet.sectionTitle(ctx, s.t("PAPEL " + (i + 1), "ROLE " + (i + 1))));
            roleTitle[i] = YsySheet.field(ctx, s.t("Título (ex.: Revisor)", "Title (e.g. Reviewer)"), "", false);
            root.addView(roleTitle[i]);
            ArrayAdapter<String> aa = YsySheet.adapter(ctx, agentItems);
            roleAgentAdapters[i] = aa;
            Spinner sp = YsySheet.spinner(ctx);
            sp.setAdapter(aa);
            roleAgent[i] = sp;
            root.addView(YsySheet.fieldLabel(ctx, s.t("Agente", "Agent")));
            root.addView(sp);
            roleModel[i] = YsySheet.field(ctx,
                    s.t("Modelo (vazio = herdar; ex.: opencode/big-pickle)",
                            "Model (empty = inherit; e.g. opencode/big-pickle)"), "", false);
            root.addView(YsySheet.fieldLabel(ctx, s.t("Modelo (opcional)", "Model (optional)")));
            root.addView(roleModel[i]);
            rolePrompt[i] = YsySheet.field(ctx,
                    s.t("O que este agente deve fazer? (vazio = papel desativado)",
                            "What should this agent do? (empty = role disabled)"),
                    "", true);
            rolePrompt[i].setMinLines(3);
            rolePrompt[i].setMaxLines(7);
            rolePrompt[i].setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            root.addView(rolePrompt[i]);
        }

        root.addView(YsySheet.sectionTitle(ctx, s.t("PEDIDO PARA A EQUIPE", "REQUEST FOR THE TEAM")));
        final EditText edtRequest = YsySheet.field(ctx,
                s.t("Descreva o objetivo, ficheiros ou limites…", "Describe the goal, files or limits…"),
                "", true);
        edtRequest.setMinLines(3);
        root.addView(edtRequest);
        root.addView(YsySheet.hint(ctx, s.t(
                "Cada papel recebe o seu prompt + este pedido. O agente principal consolida as respostas.",
                "Each role gets its prompt + this request. The main agent consolidates the replies.")));

        final String[] currentPreset = {""};
        final boolean[] loading = {false};
        final AdapterView.OnItemSelectedListener[] roleListeners = new AdapterView.OnItemSelectedListener[MAX_ROLES];

        final Runnable[] loadSelected = new Runnable[1];
        final Runnable[] reloadPresets = new Runnable[1];

        final Runnable clearEditor = () -> {
            currentPreset[0] = "";
            edtName.setText("");
            edtDesc.setText("");
            descView.setText("");
            for (int i = 0; i < MAX_ROLES; i++) {
                roleTitle[i].setText("");
                rolePrompt[i].setText("");
                roleModel[i].setText("");
                setAgentSelection(roleAgent[i], agentItems, "general");
            }
        };

        loadSelected[0] = () -> {
            int pos = spin.getSelectedItemPosition();
            if (pos < 0 || pos >= presets.size()) {
                clearEditor.run();
                return;
            }
            JSONObject p = presets.get(pos);
            currentPreset[0] = p.optString("name", "");
            edtName.setText(currentPreset[0]);
            edtDesc.setText(p.optString("description", ""));
            String desc = p.optString("description", "");
            descView.setText(desc);
            JSONArray roles = p.optJSONArray("roles");
            for (int i = 0; i < MAX_ROLES; i++) {
                JSONObject r = roles == null ? null : roles.optJSONObject(i);
                roleTitle[i].setText(r == null ? "" : r.optString("title", ""));
                rolePrompt[i].setText(r == null ? "" : r.optString("prompt", ""));
                roleModel[i].setText(r == null ? "" : r.optString("model", ""));
                String agent = r == null ? "general" : r.optString("agent", "general");
                if (agent.trim().isEmpty()) agent = "general";
                ensureAgentOption(agentItems, roleAgentAdapters, agent);
                setAgentSelection(roleAgent[i], agentItems, agent);
            }
        };

        reloadPresets[0] = () -> {
            loading[0] = true;
            presets.clear();
            presetItems.clear();
            JSONArray arr = TeamPresets.all(ctx);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                presets.add(o);
                presetItems.add(o.optString("name", "?"));
            }
            presetItems.add(NEW_OPTION);
            spinAdapter.notifyDataSetChanged();
            int select = 0;
            if (!currentPreset[0].isEmpty()) {
                for (int i = 0; i < presets.size(); i++) {
                    if (presets.get(i).optString("name", "").equalsIgnoreCase(currentPreset[0])) {
                        select = i;
                        break;
                    }
                }
            }
            spin.setSelection(select, false);
            loading[0] = false;
            if (select < presets.size()) loadSelected[0].run();
            else clearEditor.run();
        };

        spin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (loading[0]) return;
                if (pos < presets.size()) loadSelected[0].run();
                else {
                    currentPreset[0] = "";
                    edtName.setText("");
                    edtDesc.setText("");
                    descView.setText(s.t("Nova equipe personalizada", "New custom team"));
                    // Mantem os papeis atuais para editar em cima, mas limpa o nome.
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        // Carrega nomes de agentes extras (personalizados) sem travar a hoja.
        new Thread(() -> {
            try {
                JSONArray live = new LocalApi(ctx).agents();
                ArrayList<String> extra = new ArrayList<>();
                for (int i = 0; i < live.length(); i++) {
                    JSONObject a = live.optJSONObject(i);
                    if (a == null) continue;
                    String id = a.optString("id", a.optString("name", "")).trim();
                    if (id.isEmpty() || agentItems.contains(id)) continue;
                    if (!"subagent".equals(a.optString("mode", ""))
                            && !"all".equals(a.optString("mode", ""))
                            && !"primary".equals(a.optString("mode", ""))) continue;
                    extra.add(id);
                }
                if (extra.isEmpty()) return;
                act.runOnUiThread(() -> {
                    for (String id : extra) {
                        if (!agentItems.contains(id)) agentItems.add(id);
                    }
                    for (ArrayAdapter<String> aa : roleAgentAdapters) {
                        if (aa != null) aa.notifyDataSetChanged();
                    }
                });
            } catch (Exception ignored) {
            }
        }, "team-agents").start();

        final MaterialButton[] btnSave = new MaterialButton[1];
        final MaterialButton[] btnReset = new MaterialButton[1];
        final MaterialButton[] btnLaunch = new MaterialButton[1];

        final Runnable saveCurrent = () -> {
            String name = edtName.getText().toString().trim();
            if (name.isEmpty()) return;
            JSONArray roles = new JSONArray();
            for (int i = 0; i < MAX_ROLES; i++) {
                String title = roleTitle[i].getText().toString().trim();
                String prompt = rolePrompt[i].getText().toString().trim();
                if (prompt.isEmpty()) continue;
                if (title.isEmpty()) title = s.t("Agente ", "Agent ") + (i + 1);
                String agent = selectedAgent(roleAgent[i]);
                String model = roleModel[i].getText().toString().trim();
                JSONObject r = new JSONObject();
                try {
                    r.put("title", title);
                    r.put("agent", agent);
                    r.put("model", model);
                    r.put("prompt", prompt);
                    roles.put(r);
                } catch (Exception ignored) {
                }
            }
            TeamPresets.save(ctx, name, edtDesc.getText().toString().trim(), roles);
            currentPreset[0] = name;
        };

        final LinearLayout actions = YsySheet.row(ctx);
        btnSave[0] = YsySheet.button(ctx, s.t("Salvar equipe", "Save team"), false);
        btnReset[0] = YsySheet.button(ctx, s.t("Restaurar/Excluir", "Reset/Delete"), false);
        actions.addView(btnSave[0], YsySheet.rowBtnParams(ctx, false));
        actions.addView(btnReset[0], YsySheet.rowBtnParams(ctx, true));
        LinearLayout.LayoutParams al = YsySheet.matchParams(14, ctx);
        actions.setLayoutParams(al);
        root.addView(actions);

        btnLaunch[0] = YsySheet.button(ctx, s.t("Lançar equipe", "Launch team"), true);
        LinearLayout.LayoutParams ll = YsySheet.matchParams(8, ctx);
        root.addView(btnLaunch[0], ll);

        btnSave[0].setOnClickListener(v -> {
            if (edtName.getText().toString().trim().isEmpty()) {
                YsySheet.toast(ctx, s.t("Escreva um nome para a equipe.", "Write a team name."));
                return;
            }
            saveCurrent.run();
            reloadPresets[0].run();
            YsySheet.toast(ctx, s.t("Equipe salva", "Team saved"));
        });

        btnReset[0].setOnClickListener(v -> {
            String target = currentPreset[0];
            if (target.isEmpty()) {
                YsySheet.toast(ctx, s.t("Escolha uma equipe existente.", "Choose an existing team."));
                return;
            }
            boolean builtin = TeamPresets.isBuiltin(target);
            new androidx.appcompat.app.AlertDialog.Builder(act)
                    .setTitle(builtin ? s.t("Restaurar equipe", "Reset team")
                            : s.t("Excluir equipe", "Delete team"))
                    .setMessage(builtin
                            ? s.t("Voltar ao texto original de “", "Restore the original text of “")
                            + target + "”?"
                            : s.t("Excluir a equipe personalizada “", "Delete custom team “")
                            + target + "”?")
                    .setPositiveButton(builtin ? s.t("Restaurar", "Reset") : s.t("Excluir", "Delete"),
                            (d, w) -> {
                                TeamPresets.removeOrReset(ctx, target);
                                currentPreset[0] = target;
                                reloadPresets[0].run();
                                YsySheet.toast(ctx, builtin
                                        ? s.t("Equipe restaurada", "Team reset")
                                        : s.t("Equipe excluída", "Team deleted"));
                            })
                    .setNegativeButton(s.t("Cancelar", "Cancel"), null)
                    .show();
        });

        btnLaunch[0].setOnClickListener(v -> {
            if (parentSessionId == null || parentSessionId.trim().isEmpty()) {
                YsySheet.toast(ctx, s.t(
                        "Abra uma conversa antes de lançar a equipe.",
                        "Open a conversation before launching the team."));
                return;
            }
            String name = edtName.getText().toString().trim();
            if (name.isEmpty()) {
                YsySheet.toast(ctx, s.t("Escreva um nome para a equipe.", "Write a team name."));
                return;
            }
            boolean anyRole = false;
            for (int i = 0; i < MAX_ROLES; i++) {
                if (!rolePrompt[i].getText().toString().trim().isEmpty()) {
                    anyRole = true;
                    break;
                }
            }
            if (!anyRole) {
                YsySheet.toast(ctx, s.t("Escreva o prompt de pelo menos um papel.",
                        "Write the prompt of at least one role."));
                return;
            }
            saveCurrent.run();
            final String request = edtRequest.getText().toString().trim();
            btnLaunch[0].setEnabled(false);
            new Thread(() -> {
                try {
                    List<String> ids = MultiAgentManager.addTeam(ctx, parentSessionId, name, request);
                    act.runOnUiThread(() -> {
                        YsySheet.toast(ctx, s.t("Equipe lançada: ", "Team launched: ")
                                + ids.size() + s.t(" trabalho(s) na fila", " job(s) queued"));
                        lay.dialog.dismiss();
                    });
                } catch (Exception e) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    act.runOnUiThread(() -> {
                        btnLaunch[0].setEnabled(true);
                        YsySheet.toast(ctx, s.t("Não foi possível lançar: ", "Could not launch: ") + msg);
                    });
                }
            }, "team-launch").start();
        });

        reloadPresets[0].run();
        lay.dialog.show();
    }

    private static void ensureAgentOption(List<String> items, ArrayAdapter<String>[] adapters, String agent) {
        if (agent == null || agent.trim().isEmpty() || items.contains(agent)) return;
        items.add(agent);
        for (ArrayAdapter<String> aa : adapters) {
            if (aa != null) aa.notifyDataSetChanged();
        }
    }

    private static void setAgentSelection(Spinner spinner, List<String> items, String agent) {
        int pos = items.indexOf(agent);
        if (pos < 0) pos = 0;
        spinner.setSelection(pos, false);
    }

    private static String selectedAgent(Spinner spinner) {
        Object o = spinner.getSelectedItem();
        return o == null ? "general" : String.valueOf(o);
    }
}
