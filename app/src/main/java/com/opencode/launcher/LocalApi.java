package com.opencode.launcher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Cliente minimo de la API local de OpenCode 2.x (con caida a las rutas
 * clasicas /session y /agent cuando el runtime empaquetado aun no expone
 * /api/...). Solo habla con 127.0.0.1 y usa la contrasena local del launcher.
 */
final class LocalApi {
    static final int DEFAULT_TIMEOUT = 8000;

    static final class ApiException extends IOException {
        final int status;
        final String responseBody;

        ApiException(int status, String body) {
            super("HTTP " + status + (body == null || body.isEmpty() ? "" : ": " + trim(body, 240)));
            this.status = status;
            this.responseBody = body == null ? "" : body;
        }
    }

    private final String base;
    private final String auth;

    LocalApi(Context ctx) {
        this(BuildConfig.SERVER_PORT, LocalRuntime.serverPassword(ctx));
    }

    LocalApi(int port, String password) {
        this.base = "http://127.0.0.1:" + port;
        String raw = "opencode:" + (password == null ? "" : password);
        this.auth = "Basic " + Base64.getEncoder().encodeToString(
                raw.getBytes(StandardCharsets.UTF_8));
    }

    static String enc(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return value == null ? "" : value;
        }
    }

    private static String trim(String s, int max) {
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max - 1) + "…";
    }

    /** Resultado crudo de una peticion. */
    static final class Raw {
        final int status;
        final String body;

        Raw(int status, String body) {
            this.status = status;
            this.body = body == null ? "" : body;
        }

        JSONObject json() throws IOException {
            if (body.trim().isEmpty()) return new JSONObject();
            try {
                return new JSONObject(body);
            } catch (Exception e) {
                throw new IOException("respuesta no JSON: " + trim(body, 180));
            }
        }
    }

    Raw raw(String method, String path, JSONObject body, int timeoutMs, boolean allowError)
            throws IOException {
        HttpURLConnection c = null;
        try {
            URL url = new URL(base + path);
            c = (HttpURLConnection) url.openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(timeoutMs <= 0 ? DEFAULT_TIMEOUT : timeoutMs);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(method);
            c.setRequestProperty("Authorization", auth);
            c.setRequestProperty("Accept", "application/json");
            if (body != null) {
                byte[] out = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                c.setFixedLengthStreamingMode(out.length);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(out);
                }
            } else if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                // Algunos endpoints exigen Content-Length: 0 en POST sin cuerpo.
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                c.setFixedLengthStreamingMode(0);
                try (OutputStream os = c.getOutputStream()) {
                    os.flush();
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = readAll(in);
            if (code >= 400 && !allowError) throw new ApiException(code, text);
            return new Raw(code, text);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("API local: " + e.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (sb.length() < 2_000_000) sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    JSONObject get(String path) throws IOException {
        return raw("GET", path, null, DEFAULT_TIMEOUT, false).json();
    }

    JSONObject post(String path, JSONObject body) throws IOException {
        return raw("POST", path, body == null ? new JSONObject() : body, 15000, false).json();
    }

    JSONObject put(String path, JSONObject body) throws IOException {
        return raw("PUT", path, body == null ? new JSONObject() : body, 15000, false).json();
    }

    JSONObject patch(String path, JSONObject body) throws IOException {
        return raw("PATCH", path, body == null ? new JSONObject() : body, 15000, false).json();
    }

    JSONObject delete(String path) throws IOException {
        Raw r = raw("DELETE", path, null, DEFAULT_TIMEOUT, false);
        return r.json();
    }

    // ---------------------------------------------------------------- datos

    static JSONArray dataArray(JSONObject o) {
        if (o == null) return new JSONArray();
        JSONArray a = o.optJSONArray("data");
        if (a != null) return a;
        a = o.optJSONArray("items");
        if (a != null) return a;
        return new JSONArray();
    }

    static JSONObject dataObject(JSONObject o) {
        if (o == null) return null;
        JSONObject d = o.optJSONObject("data");
        return d != null ? d : o;
    }

    private static boolean oldApi(int status) {
        return status == 404 || status == 405 || status == 410;
    }

    // ------------------------------------------------------------- agentes

    JSONArray agents() throws IOException {
        Raw r = raw("GET", "/api/agent", null, DEFAULT_TIMEOUT, true);
        if (r.status >= 400 && oldApi(r.status)) {
            r = raw("GET", "/agent", null, DEFAULT_TIMEOUT, false);
        } else if (r.status >= 400) {
            throw new ApiException(r.status, r.body);
        }
        JSONObject o = r.json();
        JSONArray d = o.optJSONArray("data");
        if (d != null) return d;
        // Respuesta clasica: lista directa.
        try {
            return new JSONArray(r.body);
        } catch (Exception e) {
            return dataArray(o);
        }
    }

    JSONObject agent(String id) throws IOException {
        Raw r = raw("GET", "/api/agent/" + enc(id), null, DEFAULT_TIMEOUT, true);
        if (r.status >= 400 && oldApi(r.status)) {
            r = raw("GET", "/agent/" + enc(id), null, DEFAULT_TIMEOUT, false);
        } else if (r.status >= 400) {
            throw new ApiException(r.status, r.body);
        }
        JSONObject o = r.json();
        JSONObject d = o.optJSONObject("data");
        return d != null ? d : o;
    }

    // ------------------------------------------------------------- modelos

    JSONArray models() throws IOException {
        Raw r = raw("GET", "/api/model", null, 12000, true);
        if (r.status >= 400) return new JSONArray();
        JSONObject o = r.json();
        return dataArray(o);
    }

    // ------------------------------------------------------------ sesiones

    /** Crea una sesion. modelRef es {id, providerID, variant?} o null. */
    String createSession(String parentId, String title, String agent, JSONObject modelRef,
                         String locationDir) throws IOException {
        JSONObject body = new JSONObject();
        try {
            if (parentId != null && !parentId.isEmpty()) body.put("parentID", parentId);
            if (title != null && !title.isEmpty()) body.put("title", title);
            if (agent != null && !agent.isEmpty()) body.put("agent", agent);
            if (modelRef != null) body.put("model", modelRef);
            if ((parentId == null || parentId.isEmpty())
                    && locationDir != null && !locationDir.isEmpty()) {
                JSONObject loc = new JSONObject();
                loc.put("directory", locationDir);
                body.put("location", loc);
            }
        } catch (Exception e) {
            throw new IOException("cuerpo de sesion invalido: " + e.getMessage());
        }
        Raw r = raw("POST", "/api/session", body, 15000, true);
        if (r.status >= 400 && oldApi(r.status)) {
            // API clasica: el modelo usa modelID en vez de id.
            JSONObject legacy = new JSONObject();
            try {
                if (parentId != null && !parentId.isEmpty()) legacy.put("parentID", parentId);
                if (title != null && !title.isEmpty()) legacy.put("title", title);
                if (agent != null && !agent.isEmpty()) legacy.put("agent", agent);
                if (modelRef != null) {
                    JSONObject lm = new JSONObject();
                    lm.put("providerID", modelRef.optString("providerID", ""));
                    lm.put("modelID", modelRef.optString("id", ""));
                    legacy.put("model", lm);
                }
            } catch (Exception ignored) {
            }
            r = raw("POST", "/session", legacy, 15000, false);
        } else if (r.status >= 400) {
            throw new ApiException(r.status, r.body);
        }
        JSONObject o = r.json();
        JSONObject d = o.optJSONObject("data");
        JSONObject s = d != null ? d : o;
        JSONObject info = s.optJSONObject("info");
        if (info != null) s = info;
        String id = s.optString("id", "");
        if (id.isEmpty()) throw new IOException("la sesion creada no trae id");
        return id;
    }

    JSONObject session(String id) throws IOException {
        Raw r = raw("GET", "/api/session/" + enc(id), null, DEFAULT_TIMEOUT, true);
        if (r.status >= 400 && oldApi(r.status)) {
            r = raw("GET", "/session/" + enc(id), null, DEFAULT_TIMEOUT, false);
        } else if (r.status >= 400) {
            throw new ApiException(r.status, r.body);
        }
        JSONObject o = r.json();
        JSONObject d = o.optJSONObject("data");
        return d != null ? d : o;
    }

    void deleteSession(String id) throws IOException {
        Raw r = raw("DELETE", "/api/session/" + enc(id), null, DEFAULT_TIMEOUT, true);
        if (r.status >= 400 && oldApi(r.status)) {
            raw("DELETE", "/session/" + enc(id), null, DEFAULT_TIMEOUT, false);
        } else if (r.status >= 400) {
            throw new ApiException(r.status, r.body);
        }
    }

    void prompt(String sessionId, String text) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("text", text == null ? "" : text);
        } catch (Exception ignored) {
        }
        Raw r = raw("POST", "/api/session/" + enc(sessionId) + "/prompt", body, 20000, true);
        if (r.status >= 400 && oldApi(r.status)) {
            JSONObject legacy = new JSONObject();
            try {
                JSONArray parts = new JSONArray();
                JSONObject part = new JSONObject();
                part.put("type", "text");
                part.put("text", text == null ? "" : text);
                parts.put(part);
                legacy.put("parts", parts);
            } catch (Exception ignored) {
            }
            raw("POST", "/session/" + enc(sessionId) + "/message", legacy, 20000, false);
        } else if (r.status >= 400) {
            throw new ApiException(r.status, r.body);
        }
    }

    void interrupt(String sessionId) throws IOException {
        Raw r = raw("POST", "/api/session/" + enc(sessionId) + "/interrupt",
                new JSONObject(), 8000, true);
        if (r.status >= 400 && oldApi(r.status)) {
            raw("POST", "/session/" + enc(sessionId) + "/abort", new JSONObject(), 8000, false);
        } else if (r.status >= 400) {
            throw new ApiException(r.status, r.body);
        }
    }

    // ---------------------------------------------------------------- MCP

    JSONArray mcpServers() throws IOException {
        return dataArray(get("/api/mcp"));
    }

    void putMcp(String name, JSONObject config) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("config", config);
        } catch (Exception ignored) {
        }
        put("/api/experimental/mcp/" + enc(name), body);
    }

    void deleteMcp(String name) throws IOException {
        delete("/api/experimental/mcp/" + enc(name));
    }

    void mcpConnect(String name) throws IOException {
        post("/api/experimental/mcp/" + enc(name) + "/connect", new JSONObject());
    }

    void mcpDisconnect(String name) throws IOException {
        post("/api/experimental/mcp/" + enc(name) + "/disconnect", new JSONObject());
    }

    // -------------------------------------------------------------- skills

    JSONArray skills() throws IOException {
        return dataArray(get("/api/skill"));
    }
}
