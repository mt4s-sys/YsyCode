package com.opencode.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Predefinicoes de equipa multiagente (ate 3 papeis por equipa). As tres
 * integradas podem ser editadas e repostas; as personalizadas podem apagar-se.
 * Todo o texto fica apenas neste aparelho.
 */
final class TeamPresets {
    private static final String PREFS = "app";
    private static final String KEY = "team_presets";

    static final String PRESET_REVIEW = "Revisão paralela";
    static final String PRESET_RESEARCH = "Pesquisa e plano";
    static final String PRESET_BUILD = "Implementar e verificar";

    private TeamPresets() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static JSONObject role(String title, String agent, String prompt) {
        JSONObject o = new JSONObject();
        try {
            o.put("title", title);
            o.put("agent", agent);
            o.put("prompt", prompt);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject preset(String name, String description, boolean builtin,
                                     JSONArray roles) {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("description", description);
            o.put("builtin", builtin);
            o.put("roles", roles);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject builtinReview() {
        JSONArray roles = new JSONArray();
        roles.put(role("Caça-bugs", "general",
                "Procure bugs, regressões e casos limite relacionados com o pedido abaixo. "
                + "Leia os ficheiros relevantes e devolva achados por severidade, com "
                + "ficheiro:linha e uma sugestão mínima de correção. Não edite ficheiros."));
        roles.put(role("Revisor de código", "general",
                "Revise as alterações ou o código envolvido no pedido abaixo para verificar "
                + "correção, clareza e consistência com o estilo existente. Aponte apenas "
                + "problemas concretos e melhorias pequenas. Não edite ficheiros."));
        roles.put(role("Testes e riscos", "general",
                "Identifique o que deve ser testado para o pedido abaixo, execute verificações "
                + "focadas quando forem seguras e liste riscos, comandos executados e o que "
                + "ficou por cobrir."));
        return preset(PRESET_REVIEW,
                "Três olhares em paralelo sobre o mesmo pedido: bugs, revisão e testes.",
                true, roles);
    }

    private static JSONObject builtinResearch() {
        JSONArray roles = new JSONArray();
        roles.put(role("Explorar código", "explore",
                "Mapeie os ficheiros, símbolos e fluxos relevantes para o pedido abaixo. "
                + "Devolva um resumo conciso com caminhos e números de linha; não edite."));
        roles.put(role("Arquiteto", "plan",
                "Com base no pedido abaixo e no contexto do projeto, proponha um plano de "
                + "implementação em passos pequenos, com riscos e alternativas. Não edite."));
        roles.put(role("Verificador", "general",
                "Verifique as premissas do pedido/plano abaixo: procure contraexemplos, "
                + "dependências escondidas e impactos em testes ou UI. Devolva riscos e "
                + "recomendações objetivas."));
        return preset(PRESET_RESEARCH,
                "Exploração, plano e verificação de premissas antes de mexer no código.",
                true, roles);
    }

    private static JSONObject builtinBuild() {
        JSONArray roles = new JSONArray();
        roles.put(role("Implementador", "general",
                "Implemente a parte independente do pedido abaixo com mudanças mínimas e "
                + "coerentes com o código existente. Leia antes de editar, evite ficheiros "
                + "partilhados com outros agentes e resuma o que mudou e como testou."));
        roles.put(role("Revisor", "general",
                "Revise a implementação pedida abaixo à procura de bugs, regressões e "
                + "inconsistências. Não edite; devolva achados ordenados por severidade."));
        roles.put(role("Testador", "general",
                "Prepare e execute verificações focadas para o pedido abaixo quando for "
                + "possível. Reporte comandos, resultados e lacunas de teste."));
        return preset(PRESET_BUILD,
                "Um agente implementa e dois verificam em paralelo (revisão e testes).",
                true, roles);
    }

    private static JSONArray builtinDefaults() {
        JSONArray a = new JSONArray();
        a.put(builtinReview());
        a.put(builtinResearch());
        a.put(builtinBuild());
        return a;
    }

    static boolean isBuiltin(String name) {
        if (name == null) return false;
        return name.equalsIgnoreCase(PRESET_REVIEW)
                || name.equalsIgnoreCase(PRESET_RESEARCH)
                || name.equalsIgnoreCase(PRESET_BUILD);
    }

    private static JSONObject defaultFor(String name) {
        if (PRESET_REVIEW.equalsIgnoreCase(name)) return builtinReview();
        if (PRESET_RESEARCH.equalsIgnoreCase(name)) return builtinResearch();
        if (PRESET_BUILD.equalsIgnoreCase(name)) return builtinBuild();
        return null;
    }

    private static JSONObject find(JSONArray arr, String name) {
        if (arr == null || name == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optString("name", "").equalsIgnoreCase(name)) return o;
        }
        return null;
    }

    private static JSONObject copy(JSONObject src, boolean builtin) {
        JSONObject out = new JSONObject();
        try {
            out.put("name", src.optString("name", ""));
            out.put("description", src.optString("description", ""));
            out.put("builtin", builtin);
            JSONArray roles = src.optJSONArray("roles");
            out.put("roles", roles == null ? new JSONArray() : roles);
        } catch (Exception ignored) {
        }
        return out;
    }

    private static boolean same(JSONArray a, JSONArray b) {
        if (a.length() != b.length()) return false;
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            JSONObject y = b.optJSONObject(i);
            if (x == null || y == null) return false;
            if (!x.optString("name", "").equals(y.optString("name", ""))) return false;
            if (!x.optString("description", "").equals(y.optString("description", ""))) return false;
            JSONArray rx = x.optJSONArray("roles");
            JSONArray ry = y.optJSONArray("roles");
            int nx = rx == null ? 0 : rx.length();
            int ny = ry == null ? 0 : ry.length();
            if (nx != ny) return false;
            for (int j = 0; j < nx; j++) {
                JSONObject ax = rx.optJSONObject(j);
                JSONObject ay = ry.optJSONObject(j);
                if (ax == null || ay == null) return false;
                if (!ax.optString("title", "").equals(ay.optString("title", ""))) return false;
                if (!ax.optString("agent", "").equals(ay.optString("agent", ""))) return false;
                if (!ax.optString("model", "").equals(ay.optString("model", ""))) return false;
                if (!ax.optString("prompt", "").equals(ay.optString("prompt", ""))) return false;
            }
        }
        return true;
    }

    private static void saveArray(Context ctx, JSONArray arr) {
        prefs(ctx).edit().putString(KEY, arr.toString()).apply();
    }

    static JSONArray all(Context ctx) {
        JSONArray saved;
        try {
            saved = new JSONArray(prefs(ctx).getString(KEY, "[]"));
        } catch (Exception e) {
            saved = new JSONArray();
        }
        JSONArray out = new JSONArray();
        JSONArray defaults = builtinDefaults();
        for (int i = 0; i < defaults.length(); i++) {
            JSONObject d = defaults.optJSONObject(i);
            if (d == null) continue;
            String n = d.optString("name", "");
            JSONObject savedOverride = find(saved, n);
            out.put(savedOverride == null ? d : copy(savedOverride, true));
        }
        for (int i = 0; i < saved.length(); i++) {
            JSONObject o = saved.optJSONObject(i);
            if (o == null) continue;
            String n = o.optString("name", "").trim();
            if (n.isEmpty() || isBuiltin(n)) continue;
            out.put(copy(o, false));
        }
        if (!same(saved, out)) saveArray(ctx, out);
        return out;
    }

    static JSONObject get(Context ctx, String name) {
        JSONObject o = find(all(ctx), name);
        return o == null ? null : copy(o, isBuiltin(o.optString("name", "")));
    }

    static void save(Context ctx, String name, String description, JSONArray roles) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return;
        JSONArray old = all(ctx);
        JSONArray out = new JSONArray();
        boolean replaced = false;
        JSONObject existing = find(old, n);
        // Si se edita una integrada se conserva su nombre canonico.
        if (isBuiltin(n)) n = existing == null ? n : existing.optString("name", n);
        JSONObject item = new JSONObject();
        try {
            item.put("name", n);
            item.put("description", description == null ? "" : description);
            item.put("builtin", isBuiltin(n));
            item.put("roles", roles == null ? new JSONArray() : roles);
        } catch (Exception ignored) {
        }
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null) continue;
            if (o.optString("name", "").equalsIgnoreCase(n)) {
                out.put(item);
                replaced = true;
            } else {
                out.put(o);
            }
        }
        if (!replaced) out.put(item);
        saveArray(ctx, out);
    }

    static void reset(Context ctx, String name) {
        JSONObject d = defaultFor(name);
        if (d == null) return;
        save(ctx, d.optString("name", name), d.optString("description", ""),
                d.optJSONArray("roles"));
    }

    /** Borra una personalizada o restaura una integrada. */
    static void removeOrReset(Context ctx, String name) {
        if (name == null) return;
        if (isBuiltin(name)) {
            reset(ctx, name);
            return;
        }
        JSONArray old = all(ctx);
        JSONArray out = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null) continue;
            if (o.optString("name", "").equalsIgnoreCase(name)) continue;
            out.put(o);
        }
        saveArray(ctx, out);
    }

    static List<String> roleAgents(JSONObject preset) {
        ArrayList<String> out = new ArrayList<>();
        JSONArray roles = preset == null ? null : preset.optJSONArray("roles");
        if (roles == null) return out;
        for (int i = 0; i < roles.length(); i++) {
            JSONObject r = roles.optJSONObject(i);
            if (r == null) continue;
            String a = r.optString("agent", "").trim();
            if (!a.isEmpty() && !out.contains(a)) out.add(a);
        }
        return out;
    }

    static String key(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
