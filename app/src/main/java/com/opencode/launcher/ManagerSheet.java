package com.opencode.launcher;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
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
import com.google.android.material.materialswitch.MaterialSwitch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Gerenciador nativo do runtime local:
 *  - Agentes: lista /api/agent, cria/clona/edita/exclui ficheiros em
 *    ~/.config/opencode-android/agents/<id>.md.
 *  - Skills: lista /api/skill e liga/desliga a invocacao automatica.
 *  - MCP: lista /api/mcp, adiciona/remove/conecta/desconecta servidores.
 */
final class ManagerSheet {
    private final Activity act;
    private final YsySheet.Strings s;
    private final YsySheet.Layout lay;
    private final LinearLayout content;
    private final MaterialButton[] tabs = new MaterialButton[3];
    private int current = 0;
    private int generation = 0;

    private static final String[] MODE_VALUES = {"primary", "subagent", "all"};
    private static final String[] EFFECT_VALUES = {"", "allow", "ask", "deny"};
    private static final String[] MCP_TYPES = {"local", "remote"};

    private ManagerSheet(Activity act, YsySheet.Strings s, YsySheet.Layout lay) {
        this.act = act;
        this.s = s;
        this.lay = lay;
        this.content = new LinearLayout(act);
        this.content.setOrientation(LinearLayout.VERTICAL);
    }

    static void show(Activity act, YsySheet.Strings s) {
        YsySheet.Layout lay = YsySheet.sheet(act,
                s.t("Gerenciador", "Manager"),
                s.t("Agentes, skills e servidores MCP do runtime local",
                        "Agents, skills and MCP servers of the local runtime"));
        ManagerSheet sheet = new ManagerSheet(act, s, lay);
        sheet.build();
        lay.dialog.show();
    }

    private void build() {
        LinearLayout root = lay.body;
        LinearLayout tabRow = YsySheet.row(act);
        String[] labels = {s.t("Agentes", "Agents"), s.t("Skills", "Skills"), "MCP"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            MaterialButton b = YsySheet.button(act, labels[i], false);
            b.setAllCaps(false);
            b.setOnClickListener(v -> {
                try {
                    if (act.getCurrentFocus() != null) {
                        android.view.inputmethod.InputMethodManager imm =
                                (android.view.inputmethod.InputMethodManager)
                                        act.getSystemService(Context.INPUT_METHOD_SERVICE);
                        if (imm != null) imm.hideSoftInputFromWindow(b.getWindowToken(), 0);
                    }
                } catch (Exception ignored) {
                }
                selectTab(idx);
            });
            tabs[i] = b;
            tabRow.addView(b, YsySheet.rowBtnParams(act, i > 0));
        }
        root.addView(tabRow, YsySheet.matchParams(12, act));
        root.addView(content, YsySheet.matchParams(4, act));
        selectTab(0);
    }

    private void selectTab(int idx) {
        current = idx;
        generation++;
        for (int i = 0; i < tabs.length; i++) {
            if (tabs[i] == null) continue;
            boolean on = i == idx;
            tabs[i].setTextColor(on ? YsySheet.accentColor(act) : YsySheet.mutedColor(act));
            tabs[i].setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
        }
        content.removeAllViews();
        content.addView(YsySheet.hint(act, s.t("Carregando…", "Loading…")));
        final int gen = generation;
        if (idx == 0) loadAgents(gen);
        else if (idx == 1) loadSkills(gen);
        else loadMcp(gen);
    }

    private void showError(int gen, String what, Exception e) {
        String msg = e == null ? "" : (e.getMessage() == null ? e.toString() : e.getMessage());
        act.runOnUiThread(() -> {
            if (gen != generation || act.isFinishing()) return;
            content.removeAllViews();
            content.addView(YsySheet.hint(act, s.t("Falha ao carregar ", "Failed to load ")
                    + what + ": " + msg));
            MaterialButton retry = YsySheet.button(act, s.t("Tentar de novo", "Try again"), true);
            retry.setOnClickListener(v -> selectTab(current));
            content.addView(retry, YsySheet.wrapParams(act, 8));
        });
    }

    // ================================================================ AGENTES

    private void loadAgents(int gen) {
        new Thread(() -> {
            try {
                JSONArray arr = AgentStore.list(act);
                act.runOnUiThread(() -> {
                    if (gen != generation || act.isFinishing()) return;
                    renderAgents(arr);
                });
            } catch (Exception e) {
                showError(gen, "agentes", e);
            }
        }, "manager-agents").start();
    }

    private void renderAgents(JSONArray arr) {
        content.removeAllViews();
        LinearLayout top = YsySheet.row(act);
        MaterialButton btnNew = YsySheet.button(act, s.t("Novo agente", "New agent"), true);
        MaterialButton btnRefresh = YsySheet.button(act, s.t("Atualizar", "Refresh"), false);
        top.addView(btnNew, YsySheet.rowBtnParams(act, false));
        top.addView(btnRefresh, YsySheet.rowBtnParams(act, true));
        content.addView(top);
        btnNew.setOnClickListener(v -> openAgentForm(AgentStore.newDraft(), true, ""));
        btnRefresh.setOnClickListener(v -> selectTab(0));

        content.addView(YsySheet.hint(act, s.t(
                "Agentes personalizados ficam em ~/.config/opencode-android/agents/<id>.md e são "
                        + "recarregados pelo runtime ao salvar. Os integrados podem ser clonados para editar.",
                "Custom agents live in ~/.config/opencode-android/agents/<id>.md and are "
                        + "hot-reloaded by the runtime on save. Built-ins can be cloned to edit.")));

        boolean any = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a == null) continue;
            String id = a.optString("id", a.optString("name", "")).trim();
            if (id.isEmpty()) continue;
            any = true;
            boolean custom = AgentStore.isFileAgent(act, id);
            LinearLayout card = YsySheet.card(act);

            LinearLayout head = YsySheet.row(act);
            TextView name = YsySheet.text(act, id, 15, YsySheet.textColor(act));
            head.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            String badgeText = custom ? s.t("personalizado", "custom") : s.t("integrado", "built-in");
            TextView badge = YsySheet.text(act, badgeText, 11,
                    custom ? YsySheet.accentColor(act) : YsySheet.mutedColor(act));
            badge.setBackgroundResource(R.drawable.bg_ysy_chip);
            badge.setPadding(YsySheet.dp(act, 8), YsySheet.dp(act, 3),
                    YsySheet.dp(act, 8), YsySheet.dp(act, 3));
            head.addView(badge, YsySheet.wrapParams(act, 0));
            card.addView(head);

            String desc = a.optString("description", "").trim();
            if (!desc.isEmpty()) {
                TextView d = YsySheet.text(act, desc, 12, YsySheet.mutedColor(act));
                d.setLineSpacing(0, 1.1f);
                card.addView(d, YsySheet.matchParams(4, act));
            }
            String mode = a.optString("mode", "all");
            String model = AgentStore.modelString(a.opt("model"));
            StringBuilder meta = new StringBuilder();
            meta.append(s.t("modo: ", "mode: ")).append(mode);
            meta.append(" · ").append(model.isEmpty()
                    ? s.t("modelo herdado", "inherited model") : model);
            if (a.optInt("steps", 0) > 0) meta.append(" · steps ").append(a.optInt("steps", 0));
            if (a.optBoolean("hidden", false)) meta.append(" · ").append(s.t("oculto", "hidden"));
            card.addView(YsySheet.hint(act, meta.toString()));

            LinearLayout actions = YsySheet.row(act);
            boolean first = true;
            if (custom) {
                MaterialButton edit = YsySheet.button(act, s.t("Editar", "Edit"), false);
                edit.setOnClickListener(v -> editAgent(id, false));
                actions.addView(edit, YsySheet.rowBtnParams(act, !first));
                first = false;
            }
            MaterialButton clone = YsySheet.button(act, s.t("Clonar", "Clone"), false);
            clone.setOnClickListener(v -> editAgent(id, true));
            actions.addView(clone, YsySheet.rowBtnParams(act, !first));
            first = false;
            if (custom) {
                MaterialButton del = YsySheet.button(act, s.t("Excluir", "Delete"), false);
                del.setOnClickListener(v -> confirmDeleteAgent(id));
                actions.addView(del, YsySheet.rowBtnParams(act, !first));
            }
            LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            al.topMargin = YsySheet.dp(act, 4);
            card.addView(actions, al);
            content.addView(card);
        }
        if (!any) {
            content.addView(YsySheet.hint(act, s.t("Nenhum agente listado pelo runtime.",
                    "No agents returned by the runtime.")));
        }
    }

    private void editAgent(final String id, final boolean clone) {
        new Thread(() -> {
            try {
                final JSONObject draft = AgentStore.draftFor(act, id, clone);
                act.runOnUiThread(() -> {
                    if (act.isFinishing()) return;
                    boolean editableId = clone || !AgentStore.isFileAgent(act, id);
                    openAgentForm(draft, editableId, clone ? "" : id);
                });
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                act.runOnUiThread(() -> YsySheet.toast(act,
                        s.t("Não foi possível abrir o agente: ", "Could not open agent: ") + msg));
            }
        }, "agent-draft").start();
    }

    private void confirmDeleteAgent(final String id) {
        new androidx.appcompat.app.AlertDialog.Builder(act)
                .setTitle(s.t("Excluir agente", "Delete agent"))
                .setMessage(s.t("Excluir o agente personalizado “", "Delete custom agent “")
                        + id + "”? " + s.t("O runtime deixa de listá-lo.",
                        "The runtime will stop listing it."))
                .setPositiveButton(s.t("Excluir", "Delete"), (d, w) -> new Thread(() -> {
                    try {
                        AgentStore.delete(act, id);
                        act.runOnUiThread(() -> {
                            YsySheet.toast(act, s.t("Agente excluído", "Agent deleted"));
                            selectTab(0);
                        });
                    } catch (Exception e) {
                        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                        act.runOnUiThread(() -> YsySheet.toast(act,
                                s.t("Falha ao excluir: ", "Delete failed: ") + msg));
                    }
                }, "agent-delete").start())
                .setNegativeButton(s.t("Cancelar", "Cancel"), null)
                .show();
    }

    private void openAgentForm(final JSONObject draft, final boolean idEditable,
                               final String originalId) {
        final YsySheet.Layout form = YsySheet.sheet(act,
                s.t("Agente", "Agent"),
                s.t("Markdown com frontmatter oficial do OpenCode V2",
                        "Markdown with the official OpenCode V2 frontmatter"));
        final LinearLayout root = form.body;

        final EditText edtId = YsySheet.field(act, s.t("id (minúsculas, - ou _)", "id (lowercase, - or _)"),
                draft.optString("id", ""), false);
        edtId.setEnabled(idEditable);
        root.addView(YsySheet.fieldLabel(act, "ID"));
        root.addView(edtId);

        final EditText edtDesc = YsySheet.field(act, s.t("Descrição", "Description"),
                draft.optString("description", ""), false);
        root.addView(YsySheet.fieldLabel(act, s.t("Descrição", "Description")));
        root.addView(edtDesc);

        root.addView(YsySheet.fieldLabel(act, s.t("Modo", "Mode")));
        final Spinner spinMode = YsySheet.spinner(act);
        spinMode.setAdapter(YsySheet.adapter(act, new ArrayList<>(Arrays.asList(MODE_VALUES))));
        String draftMode = draft.optString("mode", "subagent");
        int modeIdx = 1;
        for (int i = 0; i < MODE_VALUES.length; i++) {
            if (MODE_VALUES[i].equals(draftMode)) modeIdx = i;
        }
        spinMode.setSelection(modeIdx, false);
        root.addView(spinMode);

        final EditText edtModel = YsySheet.field(act,
                s.t("vazio = herdar (ex.: opencode/big-pickle)", "empty = inherit (e.g. opencode/big-pickle)"),
                draft.optString("model", ""), false);
        root.addView(YsySheet.fieldLabel(act, s.t("Modelo", "Model")));
        root.addView(edtModel);

        final EditText edtColor = YsySheet.field(act, "#RRGGBB", draft.optString("color", ""), false);
        root.addView(YsySheet.fieldLabel(act, s.t("Cor (opcional)", "Color (optional)")));
        root.addView(edtColor);

        final EditText edtSteps = YsySheet.field(act, "0", String.valueOf(draft.optInt("steps", 0)), false);
        edtSteps.setInputType(InputType.TYPE_CLASS_NUMBER);
        root.addView(YsySheet.fieldLabel(act, s.t("Máximo de passos (0 = padrão)", "Max steps (0 = default)")));
        root.addView(edtSteps);

        LinearLayout hiddenRow = YsySheet.row(act);
        hiddenRow.addView(YsySheet.text(act, s.t("Oculto na interface", "Hidden from UI"), 13,
                YsySheet.textColor(act)), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final MaterialSwitch swHidden = new MaterialSwitch(act);
        swHidden.setChecked(draft.optBoolean("hidden", false));
        hiddenRow.addView(swHidden);
        root.addView(hiddenRow, YsySheet.matchParams(4, act));

        root.addView(YsySheet.sectionTitle(act, s.t("PROMPT DE SISTEMA", "SYSTEM PROMPT")));
        final EditText edtPrompt = YsySheet.field(act,
                s.t("O corpo Markdown vira o system prompt do agente…",
                        "The Markdown body becomes the agent's system prompt…"),
                draft.optString("prompt", ""), true);
        edtPrompt.setMinLines(5);
        edtPrompt.setMaxLines(12);
        root.addView(edtPrompt);

        root.addView(YsySheet.sectionTitle(act, s.t("PERMISSÕES", "PERMISSIONS")));
        root.addView(YsySheet.hint(act, s.t(
                "Regras na ordem: a última que combinar vale. “Herdar” não grava regra para a ação.",
                "Rules are ordered: the last match wins. “Inherit” writes no rule for that action.")));
        JSONObject std = AgentStore.standardEffects(draft.optJSONArray("permissions"));
        final JSONArray extraRules = AgentStore.extraRules(draft.optJSONArray("permissions"));
        final Spinner[] permSpins = new Spinner[AgentStore.ACTIONS.length];
        String[] effectLabels = {
                s.t("Herdar", "Inherit"), "allow", "ask", "deny"
        };
        for (int i = 0; i < AgentStore.ACTIONS.length; i++) {
            String action = AgentStore.ACTIONS[i];
            LinearLayout row = YsySheet.row(act);
            row.addView(YsySheet.text(act, action, 13, YsySheet.textColor(act)),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Spinner sp = YsySheet.spinner(act);
            sp.setAdapter(YsySheet.adapter(act, new ArrayList<>(Arrays.asList(effectLabels))));
            String eff = std.optString(action, "");
            int sel = 0;
            for (int k = 0; k < EFFECT_VALUES.length; k++) {
                if (EFFECT_VALUES[k].equals(eff)) sel = k;
            }
            sp.setSelection(sel, false);
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(
                    YsySheet.dp(act, 130), YsySheet.dp(act, 44));
            row.addView(sp, sl);
            permSpins[i] = sp;
            root.addView(row, YsySheet.matchParams(2, act));
        }

        LinearLayout footer = YsySheet.row(act);
        MaterialButton btnCancel = YsySheet.button(act, s.t("Cancelar", "Cancel"), false);
        MaterialButton btnSave = YsySheet.button(act, s.t("Salvar", "Save"), true);
        footer.addView(btnCancel, YsySheet.rowBtnParams(act, false));
        footer.addView(btnSave, YsySheet.rowBtnParams(act, true));
        root.addView(footer, YsySheet.matchParams(14, act));

        btnCancel.setOnClickListener(v -> form.dialog.dismiss());
        btnSave.setOnClickListener(v -> {
            String id = edtId.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
            if (id.isEmpty()) {
                YsySheet.toast(act, s.t("Escreva um ID para o agente.", "Write an agent ID."));
                return;
            }
            int steps;
            try {
                steps = Integer.parseInt(edtSteps.getText().toString().trim());
            } catch (Exception e) {
                steps = 0;
            }
            JSONObject effects = new JSONObject();
            try {
                for (int i = 0; i < AgentStore.ACTIONS.length; i++) {
                    String eff = EFFECT_VALUES[permSpins[i].getSelectedItemPosition()];
                    if (!eff.isEmpty()) effects.put(AgentStore.ACTIONS[i], eff);
                }
            } catch (Exception ignored) {
            }
            JSONObject formData = new JSONObject();
            try {
                formData.put("id", id);
                formData.put("description", edtDesc.getText().toString().trim());
                formData.put("mode", MODE_VALUES[Math.max(0, spinMode.getSelectedItemPosition())]);
                formData.put("model", edtModel.getText().toString().trim());
                formData.put("color", edtColor.getText().toString().trim());
                formData.put("steps", steps);
                formData.put("hidden", swHidden.isChecked());
                formData.put("prompt", edtPrompt.getText().toString());
                formData.put("permissions", AgentStore.buildPermissions(effects, extraRules));
            } catch (Exception ignored) {
            }
            // Evita sobrescrever um agente existente sem querer ao criar/clonar.
            boolean exists = false;
            try {
                exists = idEditable && AgentStore.fileFor(act, id).isFile();
            } catch (Exception e) {
                YsySheet.toast(act, e.getMessage() == null ? e.toString() : e.getMessage());
                return;
            }
            if (exists) {
                new androidx.appcompat.app.AlertDialog.Builder(act)
                        .setTitle(s.t("Substituir agente", "Overwrite agent"))
                        .setMessage(s.t("Já existe um agente personalizado com o ID “",
                                "A custom agent with ID “") + id + "”. "
                                + s.t("Substituir o ficheiro?", "Overwrite the file?"))
                        .setPositiveButton(s.t("Substituir", "Overwrite"),
                                (d, w) -> saveAgentForm(form, formData))
                        .setNegativeButton(s.t("Cancelar", "Cancel"), null)
                        .show();
                return;
            }
            saveAgentForm(form, formData);
        });
        form.dialog.show();
    }

    private void saveAgentForm(final YsySheet.Layout form, final JSONObject formData) {
        new Thread(() -> {
            try {
                AgentStore.save(act, formData);
                act.runOnUiThread(() -> {
                    YsySheet.toast(act, s.t("Agente salvo", "Agent saved"));
                    form.dialog.dismiss();
                    selectTab(0);
                });
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                act.runOnUiThread(() -> YsySheet.toast(act,
                        s.t("Não foi possível salvar: ", "Could not save: ") + msg));
            }
        }, "agent-save").start();
    }

    // ================================================================= SKILLS

    private void loadSkills(int gen) {
        new Thread(() -> {
            try {
                JSONArray arr = SkillStore.list(act);
                act.runOnUiThread(() -> {
                    if (gen != generation || act.isFinishing()) return;
                    renderSkills(arr);
                });
            } catch (Exception e) {
                showError(gen, "skills", e);
            }
        }, "manager-skills").start();
    }

    private void renderSkills(JSONArray arr) {
        content.removeAllViews();
        LinearLayout top = YsySheet.row(act);
        MaterialButton btnRefresh = YsySheet.button(act, s.t("Atualizar", "Refresh"), false);
        top.addView(btnRefresh, YsySheet.rowBtnParams(act, false));
        content.addView(top);
        btnRefresh.setOnClickListener(v -> selectTab(1));
        content.addView(YsySheet.hint(act, s.t(
                "Ativar/desativar aqui controla a invocação automática pelo modelo "
                        + "(opencode/autoinvoke / disable-model-invocation). A skill continua podendo "
                        + "ser chamada manualmente. Skills integradas são copiadas para "
                        + "~/.config/opencode-android/skills/<id>/SKILL.md ao desativar.",
                "Enabling/disabling here controls automatic model invocation "
                        + "(opencode/autoinvoke / disable-model-invocation). The skill can still be "
                        + "called manually. Embedded skills are copied to "
                        + "~/.config/opencode-android/skills/<id>/SKILL.md when disabled.")));

        boolean any = false;
        for (int i = 0; i < arr.length(); i++) {
            final JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            final String id = SkillStore.idOf(o);
            if (id.isEmpty()) continue;
            any = true;
            final String name = o.optString("name", id);
            final String desc = o.optString("description", "");
            final String path = o.optString("path", "");
            boolean on = SkillStore.isEnabled(o);
            boolean userFile = SkillStore.findFile(act, id) != null;

            LinearLayout card = YsySheet.card(act);
            LinearLayout head = YsySheet.row(act);
            head.addView(YsySheet.text(act, name, 15, YsySheet.textColor(act)),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView badge = YsySheet.text(act,
                    userFile ? s.t("arquivo local", "local file") : s.t("integrada", "embedded"),
                    11, userFile ? YsySheet.accentColor(act) : YsySheet.mutedColor(act));
            badge.setBackgroundResource(R.drawable.bg_ysy_chip);
            badge.setPadding(YsySheet.dp(act, 8), YsySheet.dp(act, 3),
                    YsySheet.dp(act, 8), YsySheet.dp(act, 3));
            head.addView(badge, YsySheet.wrapParams(act, 0));
            card.addView(head);
            if (!desc.isEmpty()) {
                TextView d = YsySheet.text(act, desc, 12, YsySheet.mutedColor(act));
                d.setLineSpacing(0, 1.1f);
                card.addView(d, YsySheet.matchParams(4, act));
            }
            if (!path.isEmpty() && !path.startsWith("skill://")) {
                TextView p = YsySheet.hint(act, path);
                p.setTextSize(10);
                card.addView(p);
            }
            LinearLayout toggleRow = YsySheet.row(act);
            toggleRow.addView(YsySheet.text(act,
                    s.t("Invocar automaticamente", "Auto-invoke"), 13, YsySheet.textColor(act)),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            final MaterialSwitch sw = new MaterialSwitch(act);
            sw.setChecked(on);
            sw.setOnCheckedChangeListener((btn, checked) -> {
                btn.setEnabled(false);
                new Thread(() -> {
                    try {
                        SkillStore.setEnabled(act, o, checked);
                        act.runOnUiThread(() -> {
                            YsySheet.toast(act, checked
                                    ? s.t("Skill ativada para autoinvocação", "Skill auto-invoke enabled")
                                    : s.t("Skill desativada para autoinvocação", "Skill auto-invoke disabled"));
                            selectTab(1);
                        });
                    } catch (Exception e) {
                        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                        act.runOnUiThread(() -> {
                            YsySheet.toast(act, s.t("Falha na skill: ", "Skill failed: ") + msg);
                            selectTab(1);
                        });
                    }
                }, "skill-toggle").start();
            });
            toggleRow.addView(sw);
            card.addView(toggleRow, YsySheet.matchParams(6, act));
            content.addView(card);
        }
        if (!any) {
            content.addView(YsySheet.hint(act, s.t("Nenhuma skill listada pelo runtime.",
                    "No skills returned by the runtime.")));
        }
    }

    // ==================================================================== MCP

    private void loadMcp(int gen) {
        new Thread(() -> {
            try {
                JSONArray arr = McpStore.list(act);
                act.runOnUiThread(() -> {
                    if (gen != generation || act.isFinishing()) return;
                    renderMcp(arr);
                });
            } catch (Exception e) {
                showError(gen, "MCP", e);
            }
        }, "manager-mcp").start();
    }

    private void renderMcp(JSONArray arr) {
        content.removeAllViews();
        LinearLayout top = YsySheet.row(act);
        MaterialButton btnAdd = YsySheet.button(act, s.t("Adicionar servidor", "Add server"), true);
        MaterialButton btnRefresh = YsySheet.button(act, s.t("Atualizar", "Refresh"), false);
        top.addView(btnAdd, YsySheet.rowBtnParams(act, false));
        top.addView(btnRefresh, YsySheet.rowBtnParams(act, true));
        content.addView(top);
        btnAdd.setOnClickListener(v -> openMcpForm());
        btnRefresh.setOnClickListener(v -> selectTab(2));
        content.addView(YsySheet.hint(act, s.t(
                "Servidores MCP ficam na configuração do runtime local. Se o nome já existir, "
                        + "adicionar substitui a configuração.",
                "MCP servers live in the local runtime configuration. If the name already exists, "
                        + "adding replaces the configuration.")));

        boolean any = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            final String name = o.optString("name", "").trim();
            if (name.isEmpty()) continue;
            any = true;
            final String status = McpStore.statusType(o);
            String statusLabel = McpStore.statusLabel(o, false);
            String detail = McpStore.statusDetail(o);
            String title = o.optString("title", "");

            LinearLayout card = YsySheet.card(act);
            LinearLayout head = YsySheet.row(act);
            head.addView(YsySheet.text(act, name, 15, YsySheet.textColor(act)),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView badge = YsySheet.text(act, statusLabel, 11, mcpStatusColor(status));
            badge.setBackgroundResource(R.drawable.bg_ysy_chip);
            badge.setPadding(YsySheet.dp(act, 8), YsySheet.dp(act, 3),
                    YsySheet.dp(act, 8), YsySheet.dp(act, 3));
            head.addView(badge, YsySheet.wrapParams(act, 0));
            card.addView(head);
            if (!title.isEmpty()) card.addView(YsySheet.hint(act, title));
            if (!detail.isEmpty()) {
                TextView d = YsySheet.text(act, detail, 11, YsySheet.mutedColor(act));
                d.setLineSpacing(0, 1.1f);
                card.addView(d, YsySheet.matchParams(3, act));
            }

            LinearLayout actions = YsySheet.row(act);
            final boolean connected = "connected".equals(status) || "pending".equals(status);
            MaterialButton toggle = YsySheet.button(act,
                    connected ? s.t("Desconectar", "Disconnect") : s.t("Conectar", "Connect"), false);
            toggle.setOnClickListener(v -> mcpAction(name, connected, toggle));
            actions.addView(toggle, YsySheet.rowBtnParams(act, false));
            MaterialButton remove = YsySheet.button(act, s.t("Remover", "Remove"), false);
            remove.setOnClickListener(v -> confirmRemoveMcp(name));
            actions.addView(remove, YsySheet.rowBtnParams(act, true));
            LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            al.topMargin = YsySheet.dp(act, 4);
            card.addView(actions, al);
            content.addView(card);
        }
        if (!any) {
            content.addView(YsySheet.hint(act, s.t("Nenhum servidor MCP configurado.",
                    "No MCP servers configured.")));
        }
    }

    private int mcpStatusColor(String status) {
        switch (status) {
            case "connected":
                return YsySheet.okColor(act);
            case "failed":
                return YsySheet.color(act, com.google.android.material.R.attr.colorError);
            case "pending":
                return YsySheet.accentColor(act);
            case "needs_auth":
                return YsySheet.warnColor(act);
            default:
                return YsySheet.mutedColor(act);
        }
    }

    private void mcpAction(final String name, final boolean disconnect, final MaterialButton btn) {
        btn.setEnabled(false);
        new Thread(() -> {
            try {
                if (disconnect) McpStore.disconnect(act, name);
                else McpStore.connect(act, name);
                act.runOnUiThread(() -> {
                    YsySheet.toast(act, disconnect
                            ? s.t("Desconectando…", "Disconnecting…")
                            : s.t("Conectando…", "Connecting…"));
                    selectTab(2);
                });
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                act.runOnUiThread(() -> {
                    btn.setEnabled(true);
                    YsySheet.toast(act, s.t("Falha no MCP: ", "MCP failed: ") + msg);
                });
            }
        }, "mcp-action").start();
    }

    private void confirmRemoveMcp(final String name) {
        new androidx.appcompat.app.AlertDialog.Builder(act)
                .setTitle(s.t("Remover servidor MCP", "Remove MCP server"))
                .setMessage(s.t("Remover “", "Remove “") + name + "” "
                        + s.t("da configuração do runtime?", "from the runtime configuration?"))
                .setPositiveButton(s.t("Remover", "Remove"), (d, w) -> new Thread(() -> {
                    try {
                        McpStore.remove(act, name);
                        act.runOnUiThread(() -> {
                            YsySheet.toast(act, s.t("Servidor removido", "Server removed"));
                            selectTab(2);
                        });
                    } catch (Exception e) {
                        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                        act.runOnUiThread(() -> YsySheet.toast(act,
                                s.t("Falha ao remover: ", "Remove failed: ") + msg));
                    }
                }, "mcp-remove").start())
                .setNegativeButton(s.t("Cancelar", "Cancel"), null)
                .show();
    }

    private void openMcpForm() {
        final YsySheet.Layout form = YsySheet.sheet(act,
                s.t("Servidor MCP", "MCP server"),
                s.t("Configuração simples: comando local ou URL remota",
                        "Simple configuration: local command or remote URL"));
        final LinearLayout root = form.body;

        final EditText edtName = YsySheet.field(act,
                s.t("nome (letras, números, . - _)", "name (letters, numbers, . - _)"), "", false);
        root.addView(YsySheet.fieldLabel(act, s.t("Nome", "Name")));
        root.addView(edtName);

        root.addView(YsySheet.fieldLabel(act, s.t("Tipo", "Type")));
        final Spinner spinType = YsySheet.spinner(act);
        spinType.setAdapter(YsySheet.adapter(act, new ArrayList<>(Arrays.asList(
                s.t("Local (comando)", "Local (command)"),
                s.t("Remoto (URL)", "Remote (URL)")))));
        root.addView(spinType);

        final LinearLayout localBox = new LinearLayout(act);
        localBox.setOrientation(LinearLayout.VERTICAL);
        final EditText edtCommand = YsySheet.field(act,
                s.t("ex.: npx -y @modelcontextprotocol/server-everything",
                        "e.g. npx -y @modelcontextprotocol/server-everything"), "", false);
        localBox.addView(YsySheet.fieldLabel(act, s.t("Comando", "Command")));
        localBox.addView(edtCommand);
        final EditText edtCwd = YsySheet.field(act,
                s.t("pasta de trabalho (opcional)", "working directory (optional)"), "", false);
        localBox.addView(YsySheet.fieldLabel(act, s.t("Pasta (cwd)", "Folder (cwd)")));
        localBox.addView(edtCwd);
        final EditText edtEnv = YsySheet.field(act,
                s.t("CHAVE=VALOR (uma por linha)", "KEY=VALUE (one per line)"), "", true);
        edtEnv.setMinLines(2);
        localBox.addView(YsySheet.fieldLabel(act, s.t("Variáveis de ambiente", "Environment variables")));
        localBox.addView(edtEnv);
        root.addView(localBox, YsySheet.matchParams(4, act));

        final LinearLayout remoteBox = new LinearLayout(act);
        remoteBox.setOrientation(LinearLayout.VERTICAL);
        final EditText edtUrl = YsySheet.field(act, "https://…", "", false);
        remoteBox.addView(YsySheet.fieldLabel(act, s.t("URL", "URL")));
        remoteBox.addView(edtUrl);
        final EditText edtHeaders = YsySheet.field(act,
                s.t("Authorization=Bearer … (uma por linha)", "Authorization=Bearer … (one per line)"), "", true);
        edtHeaders.setMinLines(2);
        remoteBox.addView(YsySheet.fieldLabel(act, s.t("Cabeçalhos HTTP", "HTTP headers")));
        remoteBox.addView(edtHeaders);
        LinearLayout oauthRow = YsySheet.row(act);
        oauthRow.addView(YsySheet.text(act, s.t("Usar OAuth", "Use OAuth"), 13,
                YsySheet.textColor(act)), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final MaterialSwitch swOauth = new MaterialSwitch(act);
        oauthRow.addView(swOauth);
        remoteBox.addView(oauthRow, YsySheet.matchParams(4, act));
        root.addView(remoteBox, YsySheet.matchParams(4, act));

        spinType.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                localBox.setVisibility(pos == 0 ? View.VISIBLE : View.GONE);
                remoteBox.setVisibility(pos == 1 ? View.VISIBLE : View.GONE);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        localBox.setVisibility(View.VISIBLE);
        remoteBox.setVisibility(View.GONE);

        LinearLayout disabledRow = YsySheet.row(act);
        disabledRow.addView(YsySheet.text(act, s.t("Começar desativado", "Start disabled"), 13,
                YsySheet.textColor(act)), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final MaterialSwitch swDisabled = new MaterialSwitch(act);
        disabledRow.addView(swDisabled);
        root.addView(disabledRow, YsySheet.matchParams(8, act));

        LinearLayout footer = YsySheet.row(act);
        MaterialButton btnCancel = YsySheet.button(act, s.t("Cancelar", "Cancel"), false);
        MaterialButton btnSave = YsySheet.button(act, s.t("Salvar servidor", "Save server"), true);
        footer.addView(btnCancel, YsySheet.rowBtnParams(act, false));
        footer.addView(btnSave, YsySheet.rowBtnParams(act, true));
        root.addView(footer, YsySheet.matchParams(14, act));

        btnCancel.setOnClickListener(v -> form.dialog.dismiss());
        btnSave.setOnClickListener(v -> {
            final String name = edtName.getText().toString().trim();
            final JSONObject cfg;
            try {
                McpStore.validateName(name);
                if (spinType.getSelectedItemPosition() == 0) {
                    cfg = McpStore.buildLocalConfig(edtCommand.getText().toString(),
                            edtEnv.getText().toString(), edtCwd.getText().toString(),
                            swDisabled.isChecked());
                } else {
                    cfg = McpStore.buildRemoteConfig(edtUrl.getText().toString(),
                            edtHeaders.getText().toString(), swOauth.isChecked(),
                            swDisabled.isChecked());
                }
            } catch (Exception e) {
                YsySheet.toast(act, e.getMessage() == null ? e.toString() : e.getMessage());
                return;
            }
            btnSave.setEnabled(false);
            new Thread(() -> {
                try {
                    McpStore.put(act, name, cfg);
                    act.runOnUiThread(() -> {
                        YsySheet.toast(act, s.t("Servidor salvo", "Server saved"));
                        form.dialog.dismiss();
                        selectTab(2);
                    });
                } catch (Exception e) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    act.runOnUiThread(() -> {
                        btnSave.setEnabled(true);
                        YsySheet.toast(act, s.t("Falha ao salvar: ", "Save failed: ") + msg);
                    });
                }
            }, "mcp-save").start();
        });
        form.dialog.show();
    }
}
