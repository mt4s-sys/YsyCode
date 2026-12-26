package com.opencode.launcher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Servidores MCP del runtime local (OpenCode V2):
 *   GET    /api/mcp
 *   PUT    /api/experimental/mcp/{server}   {config}
 *   DELETE /api/experimental/mcp/{server}
 *   POST   /api/experimental/mcp/{server}/connect|disconnect
 * El formulario nativo construye la configuracion simple (local: comando;
 * remoto: URL + cabeceras opcionales) sin editor YAML/JSONC completo.
 */
final class McpStore {
    private McpStore() {
    }

    static JSONArray list(Context ctx) throws IOException {
        return new LocalApi(ctx).mcpServers();
    }

    static String statusType(JSONObject server) {
        if (server == null) return "unknown";
        JSONObject st = server.optJSONObject("status");
        if (st == null) return "unknown";
        return st.optString("type", "unknown");
    }

    static String statusDetail(JSONObject server) {
        if (server == null) return "";
        JSONObject st = server.optJSONObject("status");
        if (st == null) return "";
        // Los estados failed/needs_auth suelen traer message/error/url.
        String d = st.optString("message", "");
        if (d.isEmpty()) d = st.optString("error", "");
        if (d.isEmpty()) d = st.optString("reason", "");
        if (d.isEmpty()) d = st.optString("url", "");
        return d;
    }

    static void validateName(String name) throws IOException {
        if (name == null || !name.trim().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IOException("Nome inválido: use letras, números, ponto, - ou _");
        }
    }

    /** Divide un comando respetando comillas simples/dobles. */
    static List<String> splitCommand(String command) throws IOException {
        List<String> out = new ArrayList<>();
        if (command == null) return out;
        StringBuilder cur = new StringBuilder();
        boolean inS = false, inD = false, has = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (inS) {
                if (c == '\'') inS = false;
                else cur.append(c);
            } else if (inD) {
                if (c == '"') inD = false;
                else if (c == '\\' && i + 1 < command.length()) cur.append(command.charAt(++i));
                else cur.append(c);
            } else if (c == '\'') {
                inS = true;
                has = true;
            } else if (c == '"') {
                inD = true;
                has = true;
            } else if (Character.isWhitespace(c)) {
                if (cur.length() > 0 || has) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    has = false;
                }
            } else {
                cur.append(c);
            }
        }
        if (inS || inD) throw new IOException("Comando com aspas por fechar");
        if (cur.length() > 0 || has) out.add(cur.toString());
        return out;
    }

    /** Lineas KEY=VALUE (una por linea). */
    static JSONObject parsePairs(String text) throws IOException {
        JSONObject out = new JSONObject();
        if (text == null) return out;
        String[] lines = text.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) throw new IOException("Linha inválida (use CHAVE=VALOR): " + line);
            String k = line.substring(0, eq).trim();
            String v = line.substring(eq + 1).trim();
            if (!k.matches("[A-Za-z_][A-Za-z0-9_.-]*")) {
                throw new IOException("Chave inválida: " + k);
            }
            try {
                out.put(k, v);
            } catch (Exception e) {
                throw new IOException("Não foi possível guardar " + k);
            }
        }
        return out;
    }

    static JSONObject buildLocalConfig(String command, String envPairs, String cwd,
                                       boolean disabled) throws IOException {
        List<String> parts = splitCommand(command);
        if (parts.isEmpty()) throw new IOException("Escreva o comando do servidor local");
        JSONObject cfg = new JSONObject();
        try {
            cfg.put("type", "local");
            JSONArray arr = new JSONArray();
            for (String p : parts) arr.put(p);
            cfg.put("command", arr);
            JSONObject env = parsePairs(envPairs);
            if (env.length() > 0) cfg.put("environment", env);
            String c = cwd == null ? "" : cwd.trim();
            if (!c.isEmpty()) cfg.put("cwd", c);
            if (disabled) cfg.put("disabled", true);
        } catch (Exception e) {
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Configuração inválida: " + e.getMessage());
        }
        return cfg;
    }

    static JSONObject buildRemoteConfig(String url, String headerPairs, boolean oauth,
                                        boolean disabled) throws IOException {
        String u = url == null ? "" : url.trim();
        if (!u.matches("https?://[^\\s]+")) {
            throw new IOException("URL inválida: use http:// ou https://");
        }
        JSONObject cfg = new JSONObject();
        try {
            cfg.put("type", "remote");
            cfg.put("url", u);
            JSONObject headers = parsePairs(headerPairs);
            if (headers.length() > 0) cfg.put("headers", headers);
            if (!oauth) cfg.put("oauth", false);
            if (disabled) cfg.put("disabled", true);
        } catch (Exception e) {
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Configuração inválida: " + e.getMessage());
        }
        return cfg;
    }

    static void put(Context ctx, String name, JSONObject config) throws IOException {
        validateName(name);
        new LocalApi(ctx).putMcp(name.trim(), config);
    }

    static void remove(Context ctx, String name) throws IOException {
        validateName(name);
        new LocalApi(ctx).deleteMcp(name.trim());
    }

    static void connect(Context ctx, String name) throws IOException {
        validateName(name);
        new LocalApi(ctx).mcpConnect(name.trim());
    }

    static void disconnect(Context ctx, String name) throws IOException {
        validateName(name);
        new LocalApi(ctx).mcpDisconnect(name.trim());
    }

    static String statusLabel(JSONObject server, boolean en) {
        String t = statusType(server);
        switch (t) {
            case "connected":
                return en ? "Connected" : "Conectado";
            case "pending":
                return en ? "Connecting…" : "Conectando…";
            case "disabled":
                return en ? "Disabled" : "Desativado";
            case "failed":
                return en ? "Failed" : "Falhou";
            case "needs_auth":
            case "needs_auth...":
                return en ? "Needs authentication" : "Precisa de autenticação";
            default:
                return t;
        }
    }

    static String configSummary(JSONObject config) {
        if (config == null) return "";
        String type = config.optString("type", "");
        if ("local".equals(type)) {
            JSONArray cmd = config.optJSONArray("command");
            StringBuilder sb = new StringBuilder();
            if (cmd != null) {
                for (int i = 0; i < cmd.length(); i++) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(cmd.optString(i, ""));
                }
            }
            return "local: " + sb;
        }
        if ("remote".equals(type)) return "remote: " + config.optString("url", "");
        return "";
    }

    static int countByStatus(JSONArray servers, String type) {
        if (servers == null) return 0;
        int n = 0;
        for (int i = 0; i < servers.length(); i++) {
            JSONObject s = servers.optJSONObject(i);
            if (s != null && type.equals(statusType(s))) n++;
        }
        return n;
    }
}
