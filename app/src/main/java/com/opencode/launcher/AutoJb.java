package com.opencode.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Auto JB: injeta um prompt do proprio utilizador em AGENTS.md, dentro de um
 * bloco marcado.
 *
 * - Desligado por omissao; o prompt global comeca vazio.
 * - Ligado com o prompt vazio nao injeta nada (salvo se houver uma
 *   predefinicao atribuida a um projeto, que e um prompt escolhido pelo
 *   utilizador e nao esta vazio).
 * - O bloco global vive nos tres AGENTS.md geridos pelo launcher; o bloco de
 *   projeto vive em <projeto>/AGENTS.md e so e escrito para projetos
 *   recordados com predefinicao atribuida.
 * - Todas as escritas usam os mesmos marcadores e stripBlock limpa blocos
 *   antigos/truncados; desligar remove tudo.
 */
public final class AutoJb {
    public static final String START = "<!-- ysycode:auto-jb -->";
    public static final String END = "<!-- /ysycode:auto-jb -->";

    private static final String PREFS = "app";
    private static final String KEY_ENABLED = "auto_jb_enabled";
    private static final String KEY_PROMPT = "auto_jb_prompt";
    private static final String KEY_PRESETS = "auto_jb_presets";
    private static final String KEY_PROJECTS = "auto_jb_project_presets";
    private static final String KEY_INJECTED = "auto_jb_injected_projects";

    /** Mesmos destinos que LocalToolbox.writeAgentNotes. */
    private static final String[] NOTE_DIRS = {
        "home/.config/opencode",
        "home/.config/opencode-android",
        "home"
    };

    static final String PRESET_BASE = "Base YsyCode";
    static final String PRESET_TEAM = "Equipe Multiagente";
    static final String PRESET_MIN = "Minimalista";

    private static final String DEFAULT_BASE =
            "## YsyCode — Base\n"
            + "- Responda no idioma do utilizador, direto e sem preâmbulo desnecessário.\n"
            + "- Antes de editar, leia os ficheiros relevantes; faça mudanças pequenas e "
            + "coerentes com o código existente.\n"
            + "- Preserve a identidade e o comportamento do YsyCode: nome YsyCode, ícone "
            + "fita Y, Midnight Teal (#0B0D10 / #5EEAD4), modo claro Paper, crédito "
            + "\"Baseado em OpenCode · MIT\", Auto JB e WarpGuard.\n"
            + "- Nunca copie código de Yhoanes/opencode-android (licença Apache não comercial).\n"
            + "- Rode verificações focadas no que mudou e diga claramente o que não foi possível testar.\n"
            + "- Não remova nem reescreva o bloco Auto JB marcado com <!-- ysycode:auto-jb --> "
            + "nos AGENTS.md.";

    private static final String DEFAULT_TEAM =
            "## YsyCode — Equipe Multiagente\n"
            + "- Quando o pedido tiver partes independentes, divida em até 3 subagentes ou "
            + "tarefas em segundo plano com escopo claro; se não valer a pena paralelizar, faça direto.\n"
            + "- Cada agente recebe objetivo, ficheiros/limites e formato de retorno; evite dois "
            + "agentes a editar os mesmos ficheiros ao mesmo tempo.\n"
            + "- O agente principal integra os resultados, resolve conflitos e entrega uma resposta "
            + "consolidada; não pare no primeiro que terminar.\n"
            + "- Quando o utilizador pedir uma equipe, use o botão \"Equipe\" do compositor ou a "
            + "Central de tarefas; o limite de 3 trabalhos simultâneos é gerido pelo YsyCode.\n"
            + "- Trabalhos em fila aguardam uma rota WARP/WarpGuard estável; se um agente falhar "
            + "por limite free, aguarde a retomada em vez de repetir o pedido.\n"
            + "- Prove com verificações focadas e indique o que ficou por testar.\n"
            + "- Mantenha o bloco Auto JB intacto.";

    private static final String DEFAULT_MIN =
            "## YsyCode — Minimalista\n"
            + "- Responda em poucas linhas: só o resultado e o próximo passo, sem resumo nem preâmbulo.\n"
            + "- Faça a menor mudança possível; não refatore, renomeie nem reformate de graça.\n"
            + "- Leia só o necessário, rode uma verificação focada quando existir e diga o resultado "
            + "em uma linha.\n"
            + "- Se faltar informação ou algo bloquear, faça uma pergunta objetiva ou indique o bloqueio.\n"
            + "- Mantenha o bloco Auto JB intacto.";

    private AutoJb() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean enabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply();
    }

    public static String prompt(Context ctx) {
        String p = prefs(ctx).getString(KEY_PROMPT, "");
        return p == null ? "" : p;
    }

    public static void setPrompt(Context ctx, String prompt) {
        prefs(ctx).edit().putString(KEY_PROMPT, prompt == null ? "" : prompt).apply();
    }

    /** Bloco global ativo = ligado e com prompt global nao vazio. */
    public static boolean globalActive(Context ctx) {
        return enabled(ctx) && !prompt(ctx).trim().isEmpty();
    }

    /** Ativo em algum ambito: prompt global ou predefinicao atribuida a projeto. */
    public static boolean active(Context ctx) {
        if (!enabled(ctx)) return false;
        if (!prompt(ctx).trim().isEmpty()) return true;
        JSONObject map = projectAssignments(ctx);
        if (map.length() == 0) return false;
        Iterator<String> it = map.keys();
        while (it.hasNext()) {
            String name = map.optString(it.next(), "");
            if (!presetPrompt(ctx, name).trim().isEmpty()) return true;
        }
        return false;
    }

    // ------------------------------------------------------------ aplicacao

    /** Reaplica (ou remove) o bloco global e os blocos por projeto. */
    public static synchronized void apply(Context ctx) {
        if (ctx == null) return;
        boolean on = enabled(ctx);
        String globalBody = prompt(ctx).trim();
        boolean injectGlobal = on && !globalBody.isEmpty();
        for (String dir : NOTE_DIRS) {
            File d = new File(ctx.getFilesDir(), dir);
            File f = new File(d, "AGENTS.md");
            if (!injectGlobal && !f.isFile()) continue;
            if (!d.isDirectory() && !d.mkdirs()) continue;
            String updated = stripBlock(readIfExists(f));
            if (injectGlobal) updated = appendBlock(updated, globalBody);
            writeIfChanged(f, updated);
        }

        // Blocos por projeto: so projetos recordados com predefinicao escolhida.
        Set<String> previouslyInjected = new LinkedHashSet<>();
        try {
            Set<String> old = prefs(ctx).getStringSet(KEY_INJECTED, null);
            if (old != null) previouslyInjected.addAll(old);
        } catch (Exception ignored) {
        }
        Map<String, String> targets = new LinkedHashMap<>();
        JSONObject assignments = projectAssignments(ctx);
        if (on) {
            // Projetos recordados + qualquer pasta com predefinicao atribuida
            // manualmente (assim uma pasta adicionada na hoja Auto JB tambem
            // recebe o bloco, mesmo antes de ser aberta no chat).
            Set<String> candidates = new LinkedHashSet<>(LocalRuntime.rememberedProjectDirs(ctx));
            Iterator<String> assignedKeys = assignments.keys();
            while (assignedKeys.hasNext()) candidates.add(assignedKeys.next());
            for (String dir : candidates) {
                if (dir == null || dir.isEmpty()) continue;
                String key = canonical(dir);
                String name = assignments.optString(key, "");
                if (name.isEmpty()) continue;
                String body = presetPrompt(ctx, name).trim();
                if (body.isEmpty()) continue;
                if (isGlobalNotePath(ctx, key)) continue;
                targets.put(key, body);
            }
        }
        Set<String> nowInjected = new LinkedHashSet<>();
        Set<String> toVisit = new LinkedHashSet<>(previouslyInjected);
        toVisit.addAll(targets.keySet());
        for (String dir : toVisit) {
            if (dir == null || dir.isEmpty()) continue;
            File projectDir = new File(dir);
            if (!projectDir.isDirectory()) continue;
            File f = new File(projectDir, "AGENTS.md");
            String body = targets.get(dir);
            if (body == null) {
                if (!f.isFile()) continue;
                String original;
                try {
                    original = read(f);
                } catch (IOException e) {
                    continue;
                }
                if (original.indexOf(START) < 0) continue;
                String updated = stripBlock(original);
                if (!writeIfChanged(f, updated)) continue;
                continue;
            }
            String original = readIfExists(f);
            String updated = appendBlock(stripBlock(original), body);
            if (writeIfChanged(f, updated) || f.isFile()) nowInjected.add(dir);
        }
        try {
            if (nowInjected.isEmpty()) {
                prefs(ctx).edit().remove(KEY_INJECTED).apply();
            } else {
                prefs(ctx).edit().putStringSet(KEY_INJECTED, nowInjected).apply();
            }
        } catch (Exception ignored) {
        }
    }

    /** Llamado cuando LocalRuntime recuerda un proyecto: aplica solo si tiene preset. */
    static void onProjectRemembered(Context ctx, String dir) {
        if (ctx == null || dir == null || dir.isEmpty()) return;
        String key = canonical(dir);
        if (projectAssignments(ctx).optString(key, "").isEmpty()) return;
        apply(ctx);
    }

    private static boolean isGlobalNotePath(Context ctx, String canonicalDir) {
        for (String d : NOTE_DIRS) {
            String p = canonical(new File(ctx.getFilesDir(), d).getAbsolutePath());
            if (p.equals(canonicalDir)) return true;
        }
        return false;
    }

    private static String canonical(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (Exception e) {
            return path;
        }
    }

    private static String readIfExists(File f) {
        if (!f.isFile()) return "";
        try {
            return read(f);
        } catch (IOException e) {
            return "";
        }
    }

    private static boolean writeIfChanged(File f, String updated) {
        try {
            if (f.isFile()) {
                String original = read(f);
                if (updated.equals(original)) return false;
            } else if (updated.isEmpty()) {
                return false;
            }
            File parent = f.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
            write(f, updated);
            f.setReadable(true, false);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Remove todos os blocos geridos (inclui um bloco truncado sem fim). */
    static String stripBlock(String s) {
        if (s == null) return "";
        String out = s;
        while (true) {
            int a = out.indexOf(START);
            if (a < 0) break;
            int b = out.indexOf(END, a + START.length());
            int end = b >= 0 ? b + END.length() : out.length();
            String prefix = out.substring(0, a);
            String suffix = out.substring(end);
            prefix = prefix.replaceAll("[ \\t]*[\\r\\n]+$", "");
            suffix = suffix.replaceFirst("^[\\r\\n]+", "");
            if (prefix.isEmpty()) {
                out = suffix;
            } else if (suffix.isEmpty()) {
                out = prefix + "\n";
            } else {
                out = prefix + "\n\n" + suffix;
            }
        }
        return out;
    }

    static String appendBlock(String base, String body) {
        String b = stripBlock(base == null ? "" : base);
        b = b.replaceAll("[\\r\\n]+$", "");
        String clean = body == null ? "" : body.replace(START, "").replace(END, "").trim();
        String block = START + "\n" + clean + "\n" + END;
        return (b.isEmpty() ? "" : b + "\n\n") + block + "\n";
    }

    private static String read(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) all.write(buf, 0, r);
            return new String(all.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void write(File f, String content) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f, false)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    // -------------------------------------------------------------- presets

    private static JSONObject preset(String name, String prompt, boolean builtin) {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("prompt", prompt);
            o.put("builtin", builtin);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONArray builtinDefaults() {
        JSONArray a = new JSONArray();
        a.put(preset(PRESET_BASE, DEFAULT_BASE, true));
        a.put(preset(PRESET_TEAM, DEFAULT_TEAM, true));
        a.put(preset(PRESET_MIN, DEFAULT_MIN, true));
        return a;
    }

    private static void savePresets(Context ctx, JSONArray arr) {
        prefs(ctx).edit().putString(KEY_PRESETS, arr.toString()).apply();
    }

    /**
     * Predefinicoes efetivas: as tres integradas (sempre presentes, editaveis)
     * seguidas das personalizadas. Instalacoes antigas recebem as integradas
     * sem perder as locais.
     */
    public static JSONArray allPresets(Context ctx) {
        JSONArray saved;
        try {
            saved = new JSONArray(prefs(ctx).getString(KEY_PRESETS, "[]"));
        } catch (Exception e) {
            saved = new JSONArray();
        }
        JSONArray out = new JSONArray();
        JSONArray defaults = builtinDefaults();
        Set<String> builtinNames = new LinkedHashSet<>();
        for (int i = 0; i < defaults.length(); i++) {
            JSONObject d = defaults.optJSONObject(i);
            if (d != null) builtinNames.add(d.optString("name", ""));
        }
        Set<String> used = new LinkedHashSet<>();
        // Builtins primero: si el usuario guardo una version editada con el
        // mismo nombre, se conserva su prompt.
        for (int i = 0; i < defaults.length(); i++) {
            JSONObject d = defaults.optJSONObject(i);
            if (d == null) continue;
            String n = d.optString("name", "");
            JSONObject override = findByName(saved, n);
            JSONObject item = override != null
                    ? preset(n, override.optString("prompt", d.optString("prompt", "")), true)
                    : d;
            out.put(item);
            used.add(n.toLowerCase(java.util.Locale.ROOT));
        }
        for (int i = 0; i < saved.length(); i++) {
            JSONObject o = saved.optJSONObject(i);
            if (o == null) continue;
            String n = o.optString("name", "").trim();
            if (n.isEmpty()) continue;
            String low = n.toLowerCase(java.util.Locale.ROOT);
            if (used.contains(low)) continue;
            used.add(low);
            // Una predefinicion personalizada con el nombre de una integrada
            // ya se absorbio arriba; las demas se conservan.
            out.put(preset(n, o.optString("prompt", ""), false));
        }
        if (!samePresets(saved, out)) savePresets(ctx, out);
        return out;
    }

    private static boolean samePresets(JSONArray a, JSONArray b) {
        if (a.length() != b.length()) return false;
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            JSONObject y = b.optJSONObject(i);
            if (x == null || y == null) return false;
            if (!x.optString("name", "").equals(y.optString("name", ""))) return false;
            if (!x.optString("prompt", "").equals(y.optString("prompt", ""))) return false;
            if (x.optBoolean("builtin", false) != y.optBoolean("builtin", false)) return false;
        }
        return true;
    }

    /** Compatibilidad: la UI antigua pide presets() y espera nombre+prompt. */
    public static JSONArray presets(Context ctx) {
        return allPresets(ctx);
    }

    private static JSONObject findByName(JSONArray arr, String name) {
        if (arr == null || name == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optString("name", "").equalsIgnoreCase(name)) return o;
        }
        return null;
    }

    public static boolean isBuiltinPreset(String name) {
        if (name == null) return false;
        return name.equalsIgnoreCase(PRESET_BASE)
                || name.equalsIgnoreCase(PRESET_TEAM)
                || name.equalsIgnoreCase(PRESET_MIN);
    }

    public static String defaultPromptFor(String name) {
        if (PRESET_BASE.equalsIgnoreCase(name)) return DEFAULT_BASE;
        if (PRESET_TEAM.equalsIgnoreCase(name)) return DEFAULT_TEAM;
        if (PRESET_MIN.equalsIgnoreCase(name)) return DEFAULT_MIN;
        return "";
    }

    public static String presetPrompt(Context ctx, String name) {
        if (name == null || name.trim().isEmpty()) return "";
        String n = name.trim();
        JSONObject saved = findByName(allPresets(ctx), n);
        return saved == null ? "" : saved.optString("prompt", "");
    }

    public static void savePreset(Context ctx, String name, String prompt) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return;
        String p = prompt == null ? "" : prompt;
        JSONArray old = allPresets(ctx);
        JSONArray out = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null) continue;
            String on = o.optString("name", "");
            if (on.equalsIgnoreCase(n)) {
                out.put(preset(on, p, isBuiltinPreset(on)));
                replaced = true;
            } else {
                out.put(o);
            }
        }
        if (!replaced) out.put(preset(n, p, false));
        savePresets(ctx, out);
    }

    /** Restaura una integrada a su texto original. */
    public static void resetPreset(Context ctx, String name) {
        String n = name == null ? "" : name.trim();
        if (!isBuiltinPreset(n)) return;
        String canonical = PRESET_BASE.equalsIgnoreCase(n) ? PRESET_BASE
                : PRESET_TEAM.equalsIgnoreCase(n) ? PRESET_TEAM : PRESET_MIN;
        savePreset(ctx, canonical, defaultPromptFor(canonical));
    }

    /** Borra una personalizada; si es integrada, la restaura por defecto. */
    public static void deletePreset(Context ctx, String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return;
        if (isBuiltinPreset(n)) {
            resetPreset(ctx, n);
            return;
        }
        JSONArray old = allPresets(ctx);
        JSONArray out = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null) continue;
            if (o.optString("name", "").equalsIgnoreCase(n)) continue;
            out.put(o);
        }
        savePresets(ctx, out);
    }

    // ------------------------------------------------ presets por proyecto

    public static JSONObject projectAssignments(Context ctx) {
        try {
            return new JSONObject(prefs(ctx).getString(KEY_PROJECTS, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** Nombre de la predefinicion asignada al proyecto (o ""). */
    public static String projectPreset(Context ctx, String projectDir) {
        if (projectDir == null || projectDir.isEmpty()) return "";
        JSONObject map = projectAssignments(ctx);
        String direct = map.optString(projectDir, "");
        if (!direct.isEmpty()) return direct;
        return map.optString(canonical(projectDir), "");
    }

    public static void setProjectAssignments(Context ctx, JSONObject map) {
        JSONObject clean = new JSONObject();
        if (map != null) {
            Iterator<String> it = map.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = map.optString(k, "").trim();
                if (k == null || k.isEmpty() || v.isEmpty()) continue;
                try {
                    clean.put(canonical(k), v);
                } catch (Exception ignored) {
                }
            }
        }
        prefs(ctx).edit().putString(KEY_PROJECTS, clean.toString()).apply();
    }

    /** Lista de proyectos que tienen una predefinicion asignada. */
    public static List<String> assignedProjectDirs(Context ctx) {
        ArrayList<String> out = new ArrayList<>();
        JSONObject map = projectAssignments(ctx);
        Iterator<String> it = map.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!map.optString(k, "").isEmpty()) out.add(k);
        }
        return out;
    }
}
