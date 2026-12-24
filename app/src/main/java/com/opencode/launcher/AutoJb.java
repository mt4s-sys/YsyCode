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

/**
 * Auto JB: injeta um prompt global do proprio utilizador em todos os
 * AGENTS.md geridos pelo launcher, dentro de um bloco marcado.
 *
 * - Desligado por omissao; o prompt comeca vazio (nada vem embutido no APK).
 * - Ligado com o prompt vazio nao injeta nada.
 * - O bloco e reaplicado sempre que o LocalToolbox reescreve os AGENTS.md e
 *   removido por completo quando o Auto JB e desligado.
 */
public final class AutoJb {
    public static final String START = "<!-- ysycode:auto-jb -->";
    public static final String END = "<!-- /ysycode:auto-jb -->";

    private static final String PREFS = "app";
    private static final String KEY_ENABLED = "auto_jb_enabled";
    private static final String KEY_PROMPT = "auto_jb_prompt";
    private static final String KEY_PRESETS = "auto_jb_presets";

    /** Mesmos destinos que LocalToolbox.writeAgentNotes. */
    private static final String[] NOTE_DIRS = {
        "home/.config/opencode",
        "home/.config/opencode-android",
        "home"
    };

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

    /** Bloco ativo = ligado e com prompt nao vazio. */
    public static boolean active(Context ctx) {
        return enabled(ctx) && !prompt(ctx).trim().isEmpty();
    }

    /** Reaplica (ou remove) o bloco nos tres AGENTS.md do launcher. */
    public static synchronized void apply(Context ctx) {
        if (ctx == null) return;
        boolean inject = active(ctx);
        String body = prompt(ctx).trim();
        for (String dir : NOTE_DIRS) {
            File d = new File(ctx.getFilesDir(), dir);
            File f = new File(d, "AGENTS.md");
            if (!inject && !f.isFile()) continue;
            if (!d.isDirectory() && !d.mkdirs()) continue;
            String original = "";
            if (f.isFile()) {
                try {
                    original = read(f);
                } catch (IOException e) {
                    continue;
                }
            }
            String updated = stripBlock(original);
            if (inject) updated = appendBlock(updated, body);
            if (updated.equals(original) && f.isFile()) continue;
            try {
                if (updated.isEmpty()) {
                    // Nada para guardar: se deja o ficheiro vazio (sem bloco).
                    if (f.isFile()) write(f, "");
                } else {
                    write(f, updated);
                }
                f.setReadable(true, false);
            } catch (IOException ignored) {
            }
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

    // ---- presets locais (nome + prompt) ----

    public static JSONArray presets(Context ctx) {
        try {
            return new JSONArray(prefs(ctx).getString(KEY_PRESETS, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void savePresets(Context ctx, JSONArray arr) {
        prefs(ctx).edit().putString(KEY_PRESETS, arr.toString()).apply();
    }

    public static void savePreset(Context ctx, String name, String prompt) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return;
        String p = prompt == null ? "" : prompt;
        JSONArray old = presets(ctx);
        JSONArray out = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null) continue;
            String on = o.optString("name", "");
            if (on.equalsIgnoreCase(n)) {
                try {
                    JSONObject item = new JSONObject();
                    item.put("name", n);
                    item.put("prompt", p);
                    out.put(item);
                } catch (Exception ignored) {
                }
                replaced = true;
            } else {
                out.put(o);
            }
        }
        if (!replaced) {
            try {
                JSONObject item = new JSONObject();
                item.put("name", n);
                item.put("prompt", p);
                out.put(item);
            } catch (Exception ignored) {
            }
        }
        savePresets(ctx, out);
    }

    public static void deletePreset(Context ctx, String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return;
        JSONArray old = presets(ctx);
        JSONArray out = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null) continue;
            if (o.optString("name", "").equalsIgnoreCase(n)) continue;
            out.put(o);
        }
        savePresets(ctx, out);
    }
}
