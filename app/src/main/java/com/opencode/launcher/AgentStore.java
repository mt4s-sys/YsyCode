package com.opencode.launcher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Agentes do OpenCode V2 em ficheiros Markdown:
 *   ~/.config/opencode-android/agents/<id>.md
 * Esse e o diretorio que o launcher entrega como OPENCODE_CONFIG_DIR ao
 * runtime nativo (o mesmo de NativeRuntimeConfig/AutoJb). O frontmatter usa
 * os campos oficiais (description, mode, model, steps, hidden, color,
 * permissions); o corpo e o prompt de sistema. O runtime recarrega a
 * configuracao sozinho ao gravar/apagar o ficheiro.
 */
final class AgentStore {
    static final String[] ACTIONS = {
            "*", "shell", "edit", "read", "glob", "grep", "webfetch", "websearch",
            "subagent", "skill"
    };

    private AgentStore() {
    }

    static File agentsDir(Context ctx) {
        return new File(LocalRuntime.homeDir(ctx), ".config/opencode-android/agents");
    }

    static File fileFor(Context ctx, String id) throws IOException {
        String clean = id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        if (!clean.matches("[a-z0-9][a-z0-9/_-]{0,63}") || clean.contains("..")
                || clean.startsWith("/") || clean.endsWith("/") || clean.contains("//")) {
            throw new IOException("ID inválido: use letras minúsculas, números, - ou _");
        }
        File dir = agentsDir(ctx);
        File f = new File(dir, clean + ".md");
        try {
            String base = dir.getCanonicalPath() + File.separator;
            if (!f.getCanonicalPath().startsWith(base)) {
                throw new IOException("ID inválido");
            }
        } catch (IOException e) {
            throw e;
        }
        return f;
    }

    static boolean isFileAgent(Context ctx, String id) {
        try {
            File f = fileFor(ctx, id);
            return f.isFile();
        } catch (Exception e) {
            return false;
        }
    }

    static JSONArray list(Context ctx) throws IOException {
        return new LocalApi(ctx).agents();
    }

    /** Borrador para crear un agente nuevo. */
    static JSONObject newDraft() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", "");
            o.put("description", "");
            o.put("mode", "subagent");
            o.put("model", "");
            o.put("prompt", "");
            o.put("steps", 0);
            o.put("hidden", false);
            o.put("color", "");
            o.put("permissions", new JSONArray());
            o.put("custom", false);
        } catch (Exception ignored) {
        }
        return o;
    }

    /** Borrador editable: ficheiro se existe; si no, el agente vivo (clon). */
    static JSONObject draftFor(Context ctx, String id, boolean clone) throws Exception {
        JSONObject draft;
        File f = fileFor(ctx, id);
        if (f.isFile()) {
            draft = readFile(f, id);
        } else {
            JSONObject live = new LocalApi(ctx).agent(id);
            draft = fromLive(live, id);
        }
        if (clone) {
            String base = (id + "-custom").replaceAll("[^a-z0-9_-]", "-");
            if (base.length() > 48) base = base.substring(0, 48);
            String candidate = base;
            int n = 2;
            while (fileFor(ctx, candidate).exists() && n < 50) {
                candidate = base + "-" + n++;
            }
            draft.put("id", candidate);
            draft.put("custom", false);
        }
        return draft;
    }

    private static JSONObject fromLive(JSONObject live, String id) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("description", live.optString("description", ""));
            o.put("mode", live.optString("mode", "subagent"));
            o.put("model", modelString(live.opt("model")));
            String sys = live.optString("system", "");
            if (sys.isEmpty() && live.opt("instructions") instanceof String) {
                sys = live.optString("instructions", "");
            }
            o.put("prompt", sys);
            o.put("steps", live.optInt("steps", 0));
            o.put("hidden", live.optBoolean("hidden", false));
            o.put("color", live.optString("color", ""));
            JSONArray perms = live.optJSONArray("permissions");
            o.put("permissions", perms == null ? new JSONArray() : perms);
            o.put("custom", false);
        } catch (Exception ignored) {
        }
        return o;
    }

    static String modelString(Object model) {
        if (model == null || model == JSONObject.NULL) return "";
        if (model instanceof String) return ((String) model).trim();
        if (model instanceof JSONObject) {
            JSONObject m = (JSONObject) model;
            String provider = m.optString("providerID", "");
            String id = m.optString("id", m.optString("modelID", m.optString("model", "")));
            String variant = m.optString("variant", "");
            if (provider.isEmpty() || id.isEmpty()) return "";
            return provider + "/" + id + (variant.isEmpty() ? "" : "#" + variant);
        }
        return "";
    }

    static JSONObject readFile(File f, String id) throws IOException {
        String text = read(f);
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("description", "");
            o.put("mode", "subagent");
            o.put("model", "");
            o.put("prompt", "");
            o.put("steps", 0);
            o.put("hidden", false);
            o.put("color", "");
            o.put("permissions", new JSONArray());
            o.put("custom", true);
        } catch (Exception ignored) {
        }
        String body = text;
        String[] lines = text.split("\\r?\\n", -1);
        if (lines.length > 1 && "---".equals(lines[0].trim())) {
            int close = -1;
            for (int i = 1; i < lines.length; i++) {
                if ("---".equals(lines[i].trim())) {
                    close = i;
                    break;
                }
            }
            if (close > 0) {
                JSONArray perms = parsePermissions(lines, 1, close);
                try {
                    o.put("permissions", perms);
                } catch (Exception ignored) {
                }
                for (int i = 1; i < close; i++) {
                    String line = lines[i];
                    if (line.trim().isEmpty() || line.startsWith(" ") || line.startsWith("\t")
                            || line.trim().startsWith("-") || line.trim().startsWith("#")) continue;
                    int colon = line.indexOf(':');
                    if (colon <= 0) continue;
                    String key = line.substring(0, colon).trim();
                    String val = unquote(line.substring(colon + 1).trim());
                    try {
                        switch (key) {
                            case "description":
                                o.put("description", val);
                                break;
                            case "mode":
                                o.put("mode", val);
                                break;
                            case "model":
                                o.put("model", val);
                                break;
                            case "color":
                                o.put("color", val);
                                break;
                            case "steps":
                                o.put("steps", parseInt(val, 0));
                                break;
                            case "hidden":
                                o.put("hidden", "true".equalsIgnoreCase(val));
                                break;
                            default:
                                break;
                        }
                    } catch (Exception ignored) {
                    }
                }
                StringBuilder pb = new StringBuilder();
                for (int i = close + 1; i < lines.length; i++) {
                    if (pb.length() > 0 || i > close + 1) pb.append('\n');
                    pb.append(lines[i]);
                }
                body = pb.toString().trim();
            }
        }
        try {
            o.put("prompt", body);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONArray parsePermissions(String[] lines, int from, int to) {
        JSONArray arr = new JSONArray();
        JSONObject cur = null;
        for (int i = from; i < to; i++) {
            String raw = lines[i];
            String t = raw.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.startsWith("-")) {
                if (cur != null) arr.put(cur);
                cur = new JSONObject();
                String rest = t.substring(1).trim();
                int colon = rest.indexOf(':');
                if (colon > 0) {
                    putPerm(cur, rest.substring(0, colon).trim(),
                            unquote(rest.substring(colon + 1).trim()));
                }
            } else if (cur != null && (raw.startsWith(" ") || raw.startsWith("\t"))) {
                int colon = t.indexOf(':');
                if (colon > 0) {
                    putPerm(cur, t.substring(0, colon).trim(),
                            unquote(t.substring(colon + 1).trim()));
                }
            } else if (t.equals("permissions:")) {
                // inicio de la lista; cur se crea en el siguiente guion
            } else if (cur != null) {
                arr.put(cur);
                cur = null;
            }
        }
        if (cur != null) arr.put(cur);
        return arr;
    }

    private static void putPerm(JSONObject o, String key, String val) {
        try {
            if ("action".equals(key) || "resource".equals(key) || "effect".equals(key)) {
                o.put(key, val);
            }
        } catch (Exception ignored) {
        }
    }

    /** Guarda el formulario como Markdown oficial de agente. */
    static File save(Context ctx, JSONObject form) throws Exception {
        String id = form.optString("id", "").trim().toLowerCase(Locale.ROOT);
        File f = fileFor(ctx, id);
        String description = form.optString("description", "").trim();
        String mode = form.optString("mode", "subagent").trim();
        if (!"primary".equals(mode) && !"subagent".equals(mode) && !"all".equals(mode)) {
            mode = "subagent";
        }
        String model = form.optString("model", "").trim();
        if (!model.isEmpty() && !model.matches("[^/#\\s]+/[^#\\s]+(#[^#\\s]+)?")) {
            throw new IOException("Modelo inválido: use provedor/modelo (ex.: opencode/big-pickle)");
        }
        String color = form.optString("color", "").trim();
        if (!color.isEmpty() && !color.matches("#[0-9a-fA-F]{6}")) {
            throw new IOException("Cor inválida: use #RRGGBB");
        }
        int steps = form.optInt("steps", 0);
        boolean hidden = form.optBoolean("hidden", false);
        String prompt = form.optString("prompt", "").trim();
        JSONArray perms = form.optJSONArray("permissions");
        StringBuilder sb = new StringBuilder();
        sb.append("---\n");
        if (!description.isEmpty()) sb.append("description: ").append(yaml(description)).append('\n');
        sb.append("mode: ").append(mode).append('\n');
        if (!model.isEmpty()) sb.append("model: ").append(yaml(model)).append('\n');
        if (steps > 0) sb.append("steps: ").append(steps).append('\n');
        if (hidden) sb.append("hidden: true\n");
        if (!color.isEmpty()) sb.append("color: ").append(yaml(color)).append('\n');
        List<JSONObject> rules = new ArrayList<>();
        if (perms != null) {
            for (int i = 0; i < perms.length(); i++) {
                JSONObject r = perms.optJSONObject(i);
                if (r == null) continue;
                String action = r.optString("action", "").trim();
                String res = r.optString("resource", "*").trim();
                String effect = r.optString("effect", "").trim();
                if (action.isEmpty() || effect.isEmpty()) continue;
                if (!"allow".equals(effect) && !"ask".equals(effect) && !"deny".equals(effect)) continue;
                JSONObject c = new JSONObject();
                c.put("action", action);
                c.put("resource", res.isEmpty() ? "*" : res);
                c.put("effect", effect);
                rules.add(c);
            }
        }
        if (!rules.isEmpty()) {
            sb.append("permissions:\n");
            for (JSONObject r : rules) {
                sb.append("  - action: ").append(yaml(r.optString("action", "*"))).append('\n');
                sb.append("    resource: ").append(yaml(r.optString("resource", "*"))).append('\n');
                sb.append("    effect: ").append(r.optString("effect", "ask")).append('\n');
            }
        }
        sb.append("---\n");
        if (!prompt.isEmpty()) sb.append('\n').append(prompt).append('\n');
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Não foi possível criar a pasta de agentes");
        }
        try (FileOutputStream out = new FileOutputStream(f, false)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        try {
            f.setReadable(true, false);
        } catch (Exception ignored) {
        }
        return f;
    }

    static void delete(Context ctx, String id) throws Exception {
        File f = fileFor(ctx, id);
        if (!f.isFile()) {
            throw new IOException("Só agentes personalizados (ficheiro em agents/) podem ser excluídos");
        }
        if (!f.delete()) throw new IOException("Não foi possível excluir o ficheiro");
    }

    /** Reglas para el formulario: efecto por accion estandar ("" = heredar). */
    static JSONObject standardEffects(JSONArray permissions) {
        JSONObject out = new JSONObject();
        if (permissions == null) return out;
        for (String action : ACTIONS) {
            String effect = "";
            for (int i = 0; i < permissions.length(); i++) {
                JSONObject r = permissions.optJSONObject(i);
                if (r == null) continue;
                if (action.equals(r.optString("action", ""))
                        && "*".equals(r.optString("resource", "*"))) {
                    effect = r.optString("effect", "");
                }
            }
            try {
                out.put(action, effect);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** Reglas extra (recursos especificos) que el formulario no edita. */
    static JSONArray extraRules(JSONArray permissions) {
        JSONArray out = new JSONArray();
        if (permissions == null) return out;
        for (int i = 0; i < permissions.length(); i++) {
            JSONObject r = permissions.optJSONObject(i);
            if (r == null) continue;
            String action = r.optString("action", "");
            String res = r.optString("resource", "*");
            boolean standard = false;
            if ("*".equals(res)) {
                for (String a : ACTIONS) {
                    if (a.equals(action)) {
                        standard = true;
                        break;
                    }
                }
            }
            if (!standard) out.put(r);
        }
        return out;
    }

    /** Construye la lista ordenada: regla global primero, luego acciones. */
    static JSONArray buildPermissions(JSONObject effects, JSONArray extraRules) {
        JSONArray out = new JSONArray();
        String root = effects == null ? "" : effects.optString("*", "");
        if (!root.isEmpty()) addRule(out, "*", "*", root);
        for (String action : ACTIONS) {
            if ("*".equals(action)) continue;
            String eff = effects == null ? "" : effects.optString(action, "");
            if (!eff.isEmpty()) addRule(out, action, "*", eff);
        }
        if (extraRules != null) {
            for (int i = 0; i < extraRules.length(); i++) {
                JSONObject r = extraRules.optJSONObject(i);
                if (r == null) continue;
                addRule(out, r.optString("action", ""), r.optString("resource", "*"),
                        r.optString("effect", ""));
            }
        }
        return out;
    }

    private static void addRule(JSONArray out, String action, String resource, String effect) {
        if (action == null || action.isEmpty() || effect == null || effect.isEmpty()) return;
        JSONObject r = new JSONObject();
        try {
            r.put("action", action);
            r.put("resource", resource == null || resource.isEmpty() ? "*" : resource);
            r.put("effect", effect);
            out.put(r);
        } catch (Exception ignored) {
        }
    }

    private static String yaml(String s) {
        return JSONObject.quote(s == null ? "" : s);
    }

    private static String unquote(String v) {
        if (v == null) return "";
        String s = v.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            try {
                return new JSONArray("[" + s + "]").optString(0, s);
            } catch (Exception e) {
                return s.substring(1, s.length() - 1);
            }
        }
        if (s.length() >= 2 && s.startsWith("'") && s.endsWith("'")) {
            return s.substring(1, s.length() - 1).replace("''", "'");
        }
        return s;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static String read(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) all.write(buf, 0, r);
            return new String(all.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
