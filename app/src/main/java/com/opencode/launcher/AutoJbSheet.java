package com.opencode.launcher;

import android.app.Activity;
import android.content.Context;
import android.view.View;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Editor do Auto JB: prompt global, predefinicoes integradas/editaveis e
 * atribuicao de uma predefinicao por projeto (bloco em <projeto>/AGENTS.md).
 */
final class AutoJbSheet {
    private AutoJbSheet() {
    }

    static void show(final Activity act, final YsySheet.Strings s, final Runnable onClosed) {
        final YsySheet.Layout lay = YsySheet.sheet(act,
                s.t("Auto JB", "Auto JB"),
                s.t("Prompt injetado em AGENTS.md (global e por projeto). As predefinições "
                                + "ficam só neste aparelho.",
                        "Prompt injected into AGENTS.md (global and per project). Presets "
                                + "stay only on this device."));
        final LinearLayout root = lay.body;
        final Context ctx = act;

        // Interruptor geral
        LinearLayout top = YsySheet.card(ctx);
        LinearLayout topRow = YsySheet.row(ctx);
        LinearLayout topCopy = new LinearLayout(ctx);
        topCopy.setOrientation(LinearLayout.VERTICAL);
        topCopy.addView(YsySheet.text(ctx, s.t("Ativar Auto JB", "Enable Auto JB"), 15,
                YsySheet.textColor(ctx)));
        final TextView warn = YsySheet.hint(ctx, "");
        topCopy.addView(warn);
        topRow.addView(topCopy, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final MaterialSwitch sw = new MaterialSwitch(ctx);
        topRow.addView(sw, YsySheet.wrapParams(ctx, 0));
        top.addView(topRow);
        root.addView(top);

        root.addView(YsySheet.sectionTitle(ctx, s.t("PROMPT GLOBAL (AGENTS.MD)", "GLOBAL PROMPT (AGENTS.MD)")));
        final EditText edt = YsySheet.field(ctx, s.t("Cola aqui o teu prompt…", "Paste your prompt here…"),
                AutoJb.prompt(ctx), true);
        edt.setMinLines(5);
        root.addView(edt);
        root.addView(YsySheet.hint(ctx, s.t(
                "O bloco global é escrito nos três AGENTS.md geridos pelo launcher, "
                        + "dentro de <!-- ysycode:auto-jb -->. Desligar remove todos os blocos.",
                "The global block is written to the three AGENTS.md managed by the launcher, "
                        + "inside <!-- ysycode:auto-jb -->. Turning it off removes every block.")));

        // Predefinicoes
        root.addView(YsySheet.sectionTitle(ctx, s.t("PREDEFINIÇÕES", "PRESETS")));
        final List<String> presetNames = new ArrayList<>();
        final List<String> presetRealNames = new ArrayList<>();
        final List<String> presetPrompts = new ArrayList<>();
        final Spinner spin = YsySheet.spinner(ctx);
        final ArrayAdapter<String> adapter = YsySheet.adapter(ctx, presetNames);
        spin.setAdapter(adapter);
        root.addView(spin);

        final String[] loadedPreset = {""};
        final Runnable[] reloadPresets = new Runnable[1];
        reloadPresets[0] = () -> {
            presetNames.clear();
            presetRealNames.clear();
            presetPrompts.clear();
            presetNames.add(s.t("Escolher predefinição…", "Choose preset…"));
            presetRealNames.add("");
            presetPrompts.add(null);
            JSONArray arr = AutoJb.allPresets(ctx);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String n = o.optString("name", "?");
                presetRealNames.add(n);
                presetNames.add(n + (o.optBoolean("builtin", false)
                        ? " · " + s.t("integrada", "built-in") : ""));
                presetPrompts.add(o.optString("prompt", ""));
            }
            adapter.notifyDataSetChanged();
            spin.setSelection(0, false);
            loadedPreset[0] = "";
        };
        reloadPresets[0].run();

        spin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (pos <= 0 || pos >= presetPrompts.size()) return;
                String p = presetPrompts.get(pos);
                if (p == null) return;
                loadedPreset[0] = pos < presetRealNames.size() ? presetRealNames.get(pos) : "";
                edt.setText(p);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        LinearLayout presetRow = YsySheet.row(ctx);
        MaterialButton btnSavePreset = YsySheet.button(ctx, s.t("Salvar predefinição", "Save preset"), false);
        MaterialButton btnDeletePreset = YsySheet.button(ctx, s.t("Restaurar/Excluir", "Reset/Delete"), false);
        presetRow.addView(btnSavePreset, YsySheet.rowBtnParams(ctx, false));
        presetRow.addView(btnDeletePreset, YsySheet.rowBtnParams(ctx, true));
        LinearLayout.LayoutParams prl = YsySheet.matchParams(8, ctx);
        root.addView(presetRow, prl);

        // Projetos
        root.addView(YsySheet.sectionTitle(ctx, s.t("POR PROJETO", "PER PROJECT")));
        root.addView(YsySheet.hint(ctx, s.t(
                "Escolha uma predefinição para cada projeto: ela é injetada em "
                        + "<projeto>/AGENTS.md, sem mexer no prompt global dos outros projetos.",
                "Choose a preset for each project: it is injected into <project>/AGENTS.md "
                        + "without changing the global prompt of other projects.")));

        final Map<String, String> assignments = new LinkedHashMap<>();
        final Set<String> projectDirs = new LinkedHashSet<>();
        JSONObject existingMap = AutoJb.projectAssignments(ctx);
        Iterator<String> oldKeys = existingMap.keys();
        while (oldKeys.hasNext()) {
            String k = oldKeys.next();
            String v = existingMap.optString(k, "");
            if (k == null || k.isEmpty()) continue;
            String canon = canonical(k);
            projectDirs.add(canon);
            if (!v.trim().isEmpty()) assignments.put(canon, v.trim());
        }
        for (String dir : LocalRuntime.rememberedProjectDirs(ctx)) {
            if (dir != null && !dir.trim().isEmpty()) projectDirs.add(canonical(dir));
        }

        final LinearLayout projectBox = new LinearLayout(ctx);
        projectBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(projectBox, YsySheet.matchParams(4, ctx));

        final Runnable[] rebuildProjects = new Runnable[1];
        final Runnable[] updateWarnRef = new Runnable[1];
        rebuildProjects[0] = () -> {
            projectBox.removeAllViews();
            if (projectDirs.isEmpty()) {
                projectBox.addView(YsySheet.hint(ctx, s.t(
                        "Nenhum projeto recordado ainda. Abra um projeto no chat ou adicione uma pasta.",
                        "No remembered projects yet. Open a project in chat or add a folder.")));
                return;
            }
            List<String> options = new ArrayList<>();
            options.add(s.t("(nenhuma)", "(none)"));
            JSONArray arr = AutoJb.allPresets(ctx);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) options.add(o.optString("name", "?"));
            }
            for (String dir : projectDirs) {
                LinearLayout card = YsySheet.card(ctx);
                File f = new File(dir);
                String label = f.getName();
                if (label == null || label.isEmpty()) label = dir;
                card.addView(YsySheet.text(ctx, label, 14, YsySheet.textColor(ctx)));
                TextView pathView = YsySheet.hint(ctx, dir);
                pathView.setTextSize(11);
                card.addView(pathView);
                Spinner sp = YsySheet.spinner(ctx);
                ArrayAdapter<String> aa = YsySheet.adapter(ctx, options);
                sp.setAdapter(aa);
                String assigned = assignments.get(dir);
                int sel = 0;
                if (assigned != null && !assigned.isEmpty()) {
                    for (int i = 1; i < options.size(); i++) {
                        if (options.get(i).equalsIgnoreCase(assigned)) {
                            sel = i;
                            break;
                        }
                    }
                }
                sp.setSelection(sel, false);
                sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                        if (pos <= 0) {
                            assignments.remove(dir);
                        } else if (pos < options.size()) {
                            assignments.put(dir, options.get(pos));
                        }
                        if (updateWarnRef[0] != null) updateWarnRef[0].run();
                    }

                    @Override
                    public void onNothingSelected(AdapterView<?> parent) {
                    }
                });
                card.addView(sp);
                projectBox.addView(card);
            }
        };

        final Runnable updateWarn = () -> {
            boolean on = sw.isChecked();
            String p = edt.getText().toString().trim();
            boolean hasProjectPrompt = false;
            for (Map.Entry<String, String> e : assignments.entrySet()) {
                if (!AutoJb.presetPrompt(ctx, e.getValue()).trim().isEmpty()) {
                    hasProjectPrompt = true;
                    break;
                }
            }
            if (on && p.isEmpty() && !hasProjectPrompt) {
                warn.setText(s.t("Ligado sem prompt ativo: nada será injetado.",
                        "On without an active prompt: nothing will be injected."));
                warn.setTextColor(YsySheet.color(ctx, com.google.android.material.R.attr.colorError));
            } else if (on && p.isEmpty()) {
                warn.setText(s.t("Prompt global vazio; só os projetos com predefinição recebem bloco.",
                        "Global prompt empty; only projects with a preset get a block."));
                warn.setTextColor(YsySheet.mutedColor(ctx));
            } else if (on) {
                warn.setText(s.t("Ativo: o bloco global e os projetos com predefinição serão gravados.",
                        "Active: the global block and projects with a preset will be written."));
                warn.setTextColor(YsySheet.mutedColor(ctx));
            } else {
                warn.setText(s.t("Desligado: todos os blocos Auto JB são removidos.",
                        "Off: all Auto JB blocks are removed."));
                warn.setTextColor(YsySheet.mutedColor(ctx));
            }
        };
        updateWarnRef[0] = updateWarn;

        sw.setChecked(AutoJb.enabled(ctx));
        sw.setOnCheckedChangeListener((b, checked) -> updateWarn.run());
        edt.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable text) {
                updateWarn.run();
            }
        });

        MaterialButton btnAddFolder = YsySheet.button(ctx,
                s.t("Adicionar pasta…", "Add folder…"), false);
        root.addView(btnAddFolder, YsySheet.matchParams(8, ctx));
        btnAddFolder.setOnClickListener(v -> {
            final EditText input = YsySheet.field(ctx,
                    s.t("Caminho absoluto da pasta", "Absolute folder path"), "", false);
            LinearLayout wrap = new LinearLayout(ctx);
            wrap.setOrientation(LinearLayout.VERTICAL);
            int pad = YsySheet.dp(ctx, 20);
            wrap.setPadding(pad, YsySheet.dp(ctx, 6), pad, 0);
            wrap.addView(input);
            new androidx.appcompat.app.AlertDialog.Builder(act)
                    .setTitle(s.t("Adicionar pasta", "Add folder"))
                    .setView(wrap)
                    .setPositiveButton(s.t("Adicionar", "Add"), (d, w) -> {
                        String raw = input.getText().toString().trim();
                        if (raw.isEmpty()) return;
                        File dir = new File(raw);
                        if (!dir.isDirectory()) {
                            YsySheet.toast(ctx, s.t("A pasta não existe: ", "Folder not found: ") + raw);
                            return;
                        }
                        String canon = canonical(raw);
                        projectDirs.add(canon);
                        if (!assignments.containsKey(canon)) {
                            String def = "";
                            if (loadedPreset[0] != null && !loadedPreset[0].isEmpty()) {
                                def = loadedPreset[0];
                            } else {
                                JSONArray arr = AutoJb.allPresets(ctx);
                                JSONObject first = arr.optJSONObject(0);
                                if (first != null) def = first.optString("name", "");
                            }
                            if (!def.isEmpty()) assignments.put(canon, def);
                        }
                        rebuildProjects[0].run();
                        updateWarn.run();
                    })
                    .setNegativeButton(s.t("Cancelar", "Cancel"), null)
                    .show();
        });

        rebuildProjects[0].run();
        updateWarn.run();

        btnSavePreset.setOnClickListener(v -> {
            final String p = edt.getText().toString();
            if (p.trim().isEmpty()) {
                YsySheet.toast(ctx, s.t("Escreva o prompt antes de salvar.",
                        "Write the prompt before saving."));
                return;
            }
            final EditText nameIn = YsySheet.field(ctx, s.t("Nome da predefinição", "Preset name"),
                    loadedPreset[0], false);
            LinearLayout wrap = new LinearLayout(ctx);
            wrap.setOrientation(LinearLayout.VERTICAL);
            int pad = YsySheet.dp(ctx, 20);
            wrap.setPadding(pad, YsySheet.dp(ctx, 6), pad, 0);
            wrap.addView(nameIn);
            new androidx.appcompat.app.AlertDialog.Builder(act)
                    .setTitle(s.t("Salvar predefinição", "Save preset"))
                    .setView(wrap)
                    .setPositiveButton(s.t("Salvar", "Save"), (d, w) -> {
                        String name = nameIn.getText().toString().trim();
                        if (name.isEmpty()) return;
                        AutoJb.savePreset(ctx, name, p);
                        reloadPresets[0].run();
                        rebuildProjects[0].run();
                        updateWarn.run();
                        YsySheet.toast(ctx, s.t("Predefinição salva", "Preset saved"));
                    })
                    .setNegativeButton(s.t("Cancelar", "Cancel"), null)
                    .show();
        });

        btnDeletePreset.setOnClickListener(v -> {
            int pos = spin.getSelectedItemPosition();
            if (pos <= 0 || pos >= presetPrompts.size() || presetPrompts.get(pos) == null
                    || pos >= presetRealNames.size()) {
                YsySheet.toast(ctx, s.t("Escolha uma predefinição para restaurar ou excluir.",
                        "Choose a preset to reset or delete."));
                return;
            }
            final String name = presetRealNames.get(pos);
            boolean builtin = AutoJb.isBuiltinPreset(name);
            new androidx.appcompat.app.AlertDialog.Builder(act)
                    .setTitle(builtin ? s.t("Restaurar predefinição", "Reset preset")
                            : s.t("Excluir predefinição", "Delete preset"))
                    .setMessage(builtin
                            ? s.t("Voltar ao texto original de “", "Restore the original text of “")
                            + name + "”? " + s.t("Projetos que usam esta predefinição passam a usar o texto restaurado.",
                                    "Projects using this preset will use the restored text.")
                            : s.t("Excluir a predefinição personalizada “", "Delete custom preset “")
                            + name + "”? " + s.t("Projetos que a usam deixam de receber bloco até escolher outra.",
                                    "Projects using it stop receiving a block until another is chosen."))
                    .setPositiveButton(builtin ? s.t("Restaurar", "Reset") : s.t("Excluir", "Delete"),
                            (d, w) -> {
                                AutoJb.deletePreset(ctx, name);
                                reloadPresets[0].run();
                                rebuildProjects[0].run();
                                updateWarn.run();
                                YsySheet.toast(ctx, builtin
                                        ? s.t("Predefinição restaurada", "Preset reset")
                                        : s.t("Predefinição excluída", "Preset deleted"));
                            })
                    .setNegativeButton(s.t("Cancelar", "Cancel"), null)
                    .show();
        });

        LinearLayout footer = YsySheet.row(ctx);
        MaterialButton btnCancel = YsySheet.button(ctx, s.t("Cancelar", "Cancel"), false);
        MaterialButton btnSave = YsySheet.button(ctx, s.t("Salvar", "Save"), true);
        footer.addView(btnCancel, YsySheet.rowBtnParams(ctx, false));
        footer.addView(btnSave, YsySheet.rowBtnParams(ctx, true));
        root.addView(footer, YsySheet.matchParams(16, ctx));

        btnCancel.setOnClickListener(v -> {
            lay.dialog.dismiss();
            if (onClosed != null) onClosed.run();
        });
        btnSave.setOnClickListener(v -> {
            boolean on = sw.isChecked();
            String p = edt.getText().toString();
            // Guarda apenas atribuicoes de pastas que continuam valendo.
            JSONObject map = new JSONObject();
            try {
                for (Map.Entry<String, String> e : assignments.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isEmpty()
                            && e.getValue() != null && !e.getValue().trim().isEmpty()) {
                        String prompt = AutoJb.presetPrompt(ctx, e.getValue());
                        if (!prompt.trim().isEmpty()) map.put(e.getKey(), e.getValue());
                    }
                }
            } catch (Exception ignored) {
            }
            AutoJb.setEnabled(ctx, on);
            AutoJb.setPrompt(ctx, p);
            AutoJb.setProjectAssignments(ctx, map);
            AutoJb.apply(ctx);
            lay.dialog.dismiss();
            if (on && !AutoJb.active(ctx)) {
                YsySheet.toast(ctx, s.t("Auto JB ativado sem prompt: nada será injetado.",
                        "Auto JB on with no prompt: nothing will be injected."));
            } else if (on) {
                YsySheet.toast(ctx, s.t("Auto JB ativo no AGENTS.md", "Auto JB active in AGENTS.md"));
            } else {
                YsySheet.toast(ctx, s.t("Auto JB desativado: blocos removidos",
                        "Auto JB off: blocks removed"));
            }
            if (onClosed != null) onClosed.run();
        });

        lay.dialog.show();
    }

    private static String canonical(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (Exception e) {
            return path;
        }
    }
}
