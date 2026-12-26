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

/**
 * Skills locales de OpenCode V2. "Activar/desactivar" aqui significa quitar
 * o poner la invitacion automatica del modelo (opencode/autoinvoke o
 * disable-model-invocation), sin borrar la skill: sigue cargandose a mano
 * con @id o el permiso skill.
 *
 * En skills integradas (sin fichero de usuario) se crea una copia de
 * usuario en ~/.config/opencode-android/skills/<id>/SKILL.md con
 * autoinvoke=false, que tiene mas precedencia que la integrada. Ese es el
 * OPENCODE_CONFIG_DIR del runtime nativo; ~/.config/opencode no lo lee el.
 */
final class SkillStore {
    private SkillStore() {
    }

    static JSONArray list(Context ctx) throws IOException {
        return new LocalApi(ctx).skills();
    }

    static boolean isEnabled(JSONObject skill) {
        if (skill == null) return true;
        if (!skill.has("autoinvoke") || skill.isNull("autoinvoke")) return true;
        return skill.optBoolean("autoinvoke", true);
    }

    static String idOf(JSONObject skill) {
        if (skill == null) return "";
        String id = skill.optString("id", "").trim();
        if (id.isEmpty()) id = skill.optString("name", "").trim();
        return id;
    }

    private static void checkId(String id) throws IOException {
        if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IOException("Esta skill não tem ficheiro local editável (ID: " + id + ")");
        }
    }

    private static File[] searchDirs(Context ctx) {
        File home = LocalRuntime.homeDir(ctx);
        return new File[]{
                new File(home, ".config/opencode-android/skills"),
                new File(home, ".config/opencode-android/skill"),
                new File(home, ".config/opencode/skills"),
                new File(home, ".claude/skills"),
                new File(home, ".agents/skills")
        };
    }

    /** Fichero global que define la skill, o null si es integrada. */
    static File findFile(Context ctx, String id) {
        try {
            checkId(id);
        } catch (Exception e) {
            return null;
        }
        for (File dir : searchDirs(ctx)) {
            File nested = new File(new File(dir, id), "SKILL.md");
            if (nested.isFile()) return nested;
            File flat = new File(dir, id + ".md");
            if (flat.isFile()) return flat;
        }
        return null;
    }

    /** Usa la ruta exacta que devuelve /api/skill cuando es un fichero. */
    private static File fileFromSkill(Context ctx, JSONObject skill, String id) {
        String path = skill == null ? "" : skill.optString("path", "").trim();
        if (!path.isEmpty() && !path.startsWith("skill://")) {
            File f = new File(path);
            if (f.isFile()) return f;
        }
        return findFile(ctx, id);
    }

    private static File createTarget(Context ctx, String id) {
        return new File(new File(new File(LocalRuntime.homeDir(ctx),
                ".config/opencode-android/skills"), id), "SKILL.md");
    }

    /** Activa o desactiva la invitacion automatica. */
    static void setEnabled(Context ctx, JSONObject skill, boolean enable) throws Exception {
        String id = idOf(skill);
        checkId(id);
        File f = fileFromSkill(ctx, skill, id);
        if (f == null) {
            if (enable) return;
            // Integrada: se crea una copia de usuario desactivada.
            String content = stripFrontmatter(skill.optString("content", ""));
            if (content.trim().isEmpty()) {
                try {
                    JSONObject live = new LocalApi(ctx).get("/api/skill/" + LocalApi.enc(id));
                    JSONObject d = LocalApi.dataObject(live);
                    content = stripFrontmatter(d.optString("content", ""));
                } catch (Exception ignored) {
                }
            }
            if (content.trim().isEmpty()) {
                throw new IOException("A skill integrada não expôs o conteúdo para copiar");
            }
            f = createTarget(ctx, id);
            // O nome do frontmatter segue o id (minúsculas); o "name" que a
            // API mostra para integradas é só o título de exibição.
            String fm = "---\n"
                    + "name: " + JSONObject.quote(id) + "\n"
                    + "description: " + JSONObject.quote(skill.optString("description", "")) + "\n"
                    + "metadata:\n"
                    + "  opencode/autoinvoke: false\n"
                    + "---\n\n" + content.trim() + "\n";
            writeFile(f, fm);
            return;
        }
        String original = read(f);
        String updated = withAutoInvoke(original, enable, skill);
        if (!updated.equals(original)) writeFile(f, updated);
    }

    private static String stripFrontmatter(String content) {
        if (content == null) return "";
        String s = content;
        if (s.startsWith("\uFEFF")) s = s.substring(1);
        if (s.startsWith("---")) {
            String[] lines = s.split("\\r?\\n", -1);
            if (lines.length > 1 && "---".equals(lines[0].trim())) {
                for (int i = 1; i < lines.length; i++) {
                    if ("---".equals(lines[i].trim())) {
                        StringBuilder sb = new StringBuilder();
                        for (int j = i + 1; j < lines.length; j++) {
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(lines[j]);
                        }
                        return sb.toString().trim();
                    }
                }
            }
        }
        return s;
    }

    /** Pone o quita la invitacion automatica en el frontmatter de SKILL.md. */
    static String withAutoInvoke(String text, boolean enable, JSONObject skill) throws IOException {
        String src = text == null ? "" : text;
        if (src.startsWith("\uFEFF")) src = src.substring(1);
        String nl = src.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = src.split("\\r?\\n", -1);
        int close = -1;
        boolean hasOpen = lines.length > 1 && "---".equals(lines[0].trim());
        if (hasOpen) {
            for (int i = 1; i < lines.length; i++) {
                if ("---".equals(lines[i].trim())) {
                    close = i;
                    break;
                }
            }
        }
        List<String> fm = new ArrayList<>();
        List<String> body = new ArrayList<>();
        if (hasOpen && close > 0) {
            for (int i = 1; i < close; i++) fm.add(lines[i]);
            for (int i = close + 1; i < lines.length; i++) body.add(lines[i]);
        } else {
            // Sin frontmatter: se crea uno minimo para poder desactivar.
            if (!enable) {
                fm.add("name: " + JSONObject.quote(skill == null ? "" : skill.optString("name", "")));
                fm.add("description: " + JSONObject.quote(skill == null ? "" : skill.optString("description", "")));
                fm.add("disable-model-invocation: true");
            } else {
                return src;
            }
            for (String l : lines) body.add(l);
        }

        boolean sawAuto = false;
        boolean sawDisable = false;
        for (int i = 0; i < fm.size(); i++) {
            String line = fm.get(i);
            String t = line.trim();
            if (t.startsWith("opencode/autoinvoke:")) {
                sawAuto = true;
                String indent = line.substring(0, line.indexOf(t));
                fm.set(i, indent + "opencode/autoinvoke: " + (enable ? "true" : "false"));
            } else if (t.startsWith("disable-model-invocation:")) {
                sawDisable = true;
                if (enable) {
                    fm.remove(i);
                    i--;
                } else {
                    fm.set(i, "disable-model-invocation: true");
                }
            }
        }
        if (!enable) {
            if (!sawAuto && !sawDisable) {
                fm.add("disable-model-invocation: true");
            }
        }
        // Al activar, si existia opencode/autoinvoke ya quedo en true; si
        // solo existia disable-model-invocation se quito arriba.
        StringBuilder out = new StringBuilder();
        out.append("---").append(nl);
        for (String l : fm) out.append(l).append(nl);
        out.append("---").append(nl);
        for (String l : body) out.append(l).append(nl);
        String result = out.toString();
        if (!src.endsWith("\n") && result.endsWith(nl)) {
            result = result.substring(0, result.length() - nl.length());
        }
        return result;
    }

    private static void writeFile(File f, String content) throws IOException {
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Não foi possível criar a pasta da skill");
        }
        try (FileOutputStream out = new FileOutputStream(f, false)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        try {
            f.setReadable(true, false);
        } catch (Exception ignored) {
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
