# WarpGuard — auto-recovery for OpenCode free-model usage limit

Fork of `Dajeovv/opencode-android` (branch `release-5.0`). Package stays
`com.opencode.android` (debug builds add `.debug`).

When an `opencode` free model hits its daily limit, opencode 2.x emits a
`session.execution.failed` SSE event. WarpGuard detects that error, rotates the
built-in Cloudflare WARP egress to a new IP, and sends a "continue" prompt to
the same session through the local opencode HTTP API.

## 1. Local API used to resume the session

All local requests go to `http://127.0.0.1:<BuildConfig.SERVER_PORT>` (4099 in
release/beta, 4100 in debug), with HTTP Basic auth:

```
Authorization: Basic base64("opencode:" + LocalRuntime.serverPassword(ctx))
```

The password is a per-install random string stored in SharedPreferences `app`
key `local_server_password` (`LocalRuntime.serverPassword(ctx)`,
`LocalRuntime.java:199`). `AgentEventWatcher` already builds the same header
(`AgentEventWatcher.java:102-104`, `:276-278`); `LocalRuntime.healthy` also
uses it (`LocalRuntime.java:1047-1049`).

### Current runtime (opencode 2.5.1, verified against the live server on this phone)

The runtime auto-updates independently of the APK (`BuildConfig.OPENCODE_VERSION`
is 2.2.7, the installed runtime is 2.5.1). The live server's OpenAPI document
(`GET http://127.0.0.1:4099/openapi.json`) documents:

```
POST /api/session/{sessionID}/prompt
Authorization: Basic base64("opencode:<password>")
Content-Type: application/json; charset=utf-8
Accept: application/json

{"text": "<message>"}
```

Optional body fields: `id` (idempotency key), `files`, `agents`, `skills`,
`metadata`, `delivery` (`steer` default / `queue`), `resume` (default `true` =
start the agent; `false` = only enqueue). Response `200 {"data": {...inbox item}}`.
The API description: "Send a user message and start the agent unless resume is
false. Returns once the message is queued..."  A bogus session ID returns
`404 SessionNotFoundError`, confirming route and body handling.

### Legacy fallback (2.2.x / what `MainActivity.sendSharePrompt` used)

`MainActivity.java:2149-2161` sends:

```
POST /session/{id}/prompt_async
{"parts": [{"type": "text", "text": "<message>"}]}
```

and on HTTP 404 retries `POST /session/{id}/message` with the same body.
(Note: `MainActivity.httpJson` at `:2163` does not add the Basic auth header
itself; WarpGuard adds it explicitly on every call.)

WarpGuard's `sendResumePrompt()` tries, in order:
1. `POST /api/session/{id}/prompt` with `{"text": RESUME_TEXT}` (current API).
   Falls through on HTTP 404/405 or exception.
2. `POST /session/{id}/prompt_async` with `{"parts":[{"type":"text","text":...}]}`.
3. `POST /session/{id}/message` with the same legacy body (on 404).

Resume text (exact):

> The free usage limit was hit. The IP has been changed and the limit is gone. Continue the previous request from where it stopped, without repeating completed work.

## 2. SSE event and error shape

`AgentEventWatcher` reads `GET /api/event` (Basic auth, `text/event-stream`) and
parses each `data:` line as JSON `{type, data, ...}`.

For failures the event is:

```json
{
  "type": "session.execution.failed",
  "data": {
    "sessionID": "ses_...",
    "error": {
      "type": "provider.free-limit",
      "message": "Free usage limit reached. Connect a provider or subscribe to OpenCode Go to keep going, or switch models.",
      "status": 429,
      "response": { "body": "{\"type\":\"error\",\"error\":{\"type\":\"FreeUsageLimitError\",\"message\":\"Free usage limit reached. Free models work in OpenCode (https://opencode.ai); subscribe to OpenCode Go to keep going: https://opencode.ai/go?utm_source=gateway&utm_medium=refusal&utm_campaign=free-limit\"}}" },
      "retryAfterMs": 4382000
    }
  }
}
```

Confirmed from:
- live OpenAPI spec (`/openapi.json`): `session.execution.failed.data = {sessionID, error: Session.StructuredError}`
  with `Session.StructuredError = {type, message, status?, response?{body}, retryAfterMs?}`;
  `session.step.failed` carries the same error object.
- real data on this phone: `~/.local/share/opencode/log/opencode.log` lines like
  `message="Failed to drain Session" cause="AI.Error: Free usage limit reached. Free models work in OpenCode (https://opencode.ai); subscribe to OpenCode Go to keep going: https://opencode.ai/go?utm_source=gateway&utm_medium=refusal&utm_campaign=free-limit ..."`
  and the stored assistant/idle message in `opencode.db` with the structured
  error shown above (`type: provider.free-limit`, `status: 429`,
  `response.body` containing `FreeUsageLimitError`).

### Matching logic (`WarpGuard.isLimitErrorText` / `isStrongLimitText`)

Case-insensitive substring match over `String.valueOf(error)` (includes type,
message, status, nested response body) plus `status == 429`:

- **Strong (free-limit specific)** — triggers regardless of model:
  `provider.free-limit`, `free-limit`, `free_limit`, `free limit`, `free usage`,
  `freeusagelimit`, `free models work in opencode`, `subscribe to opencode go`,
  `opencode.ai/go`.
- **Generic limit/quota** — triggers only if the session uses a free opencode
  model (see gate below):
  `usage limit`, `usage_limit`, `usagelimit`, `daily limit`, `quota`,
  `rate limit`, `rate_limit`, `rate-limit`, `ratelimit`, `too many requests`,
  `insufficient_quota`, `status == 429`, plus optional comma-separated patterns
  from SharedPreferences `app` key `warp_guard_extra_patterns`.
- Deliberately excluded: bare `limit reached` / `limit exceeded` (false
  positives on "context limit reached", "token limit exceeded").

**Free-model gate** for generic matches: `GET /api/session/{id}` (Basic auth)
and check `data.model`: `providerID == "opencode"` (case-insensitive) or model
`id` contains `free`. If the lookup fails or the model is not free, the event
is not acted on (normal failure notification still happens).

Every `session.execution.failed` error text is logged with tag
`OpenCodeWarpGuard`, and `session.step.failed` errors are logged too
(`AgentEventWatcher`), so patterns can be tuned from `logcat`.

## 3. Behavior and safety

Trigger conditions: limit-looking error + `warp_guard_enabled` (default true) +
`WarpClient.enabled(ctx)` + `WarpClient.running()` + `!WarpClient.busy()`.
WARP must already be enabled and running; WarpGuard never starts WARP itself.

1. `handleLimit()` checks state under a static lock:
   - one rotation at a time (`handling`);
   - cooldown between rotations (default **30 s**): an event inside the
     cooldown schedules one delayed retry thread instead of rotating now;
   - max attempts per session (default **8**) — when reached, logs, posts a
     notification ("WarpGuard stopped"), and stops rotating for that session;
   - attempts reset when that session emits `session.execution.succeeded`
     (and all counters reset after `warp_guard_reset_sec` without attempts,
     default 6 h, so the next day starts fresh).
2. Calls `WarpClient.rotateAsync(ctx, avoid, callback)` (new overload with a
   set of burned egress IPs). `WarpClient`'s candidate loop now rejects an IP
   that equals the previous one **or** is in `avoid` (still up to 2 candidates).
3. On success: the previous egress IP (`before`) is persisted in the burned
   list (`warp_guard` prefs, key `burned_ips`, capped at 64, oldest dropped).
   If the new IP is in the burned list a warning is logged
   (`[AVISO: la IP nueva ya estaba en la lista de quemadas]`). The old
   wireproxy process is destroyed by `WarpClient`, so pooled connections to
   `opencode.ai` through the old tunnel break and new ones use the new upstream.
4. A worker thread sends the resume prompt using the port/password from
   `AgentEventWatcher` (port = `BuildConfig.SERVER_PORT`, password =
   `LocalRuntime.serverPassword(app)`).
5. On rotation failure: fail streak increments; after **3** consecutive
   rotation failures it logs, posts a notification and resets the streak.
   The old WARP tunnel stays active (existing `WarpClient` behavior).
6. When WarpGuard takes ownership of a failure event (returns true), the
   generic "Agent failed" notification in `AgentEventWatcher` is skipped;
   otherwise existing behavior is unchanged.

WARP rotation itself still rotated through the WARP egress IP shown by
`https://connectivity.cloudflareclient.com/cdn-cgi/trace` (the `ip=` field,
IPv4 in this setup); the IPv6 `/64` is not exposed by that endpoint, so the
burn list tracks the verified egress IP string only.

### Configuration (SharedPreferences `app`)

| key | default | meaning |
| --- | --- | --- |
| `warp_guard_enabled` | `true` | master switch (also menu item in controls popup) |
| `warp_guard_cooldown_sec` | `30` | min seconds between rotations (0..3600) |
| `warp_guard_max_attempts` | `8` | max rotations per session (1..100) |
| `warp_guard_reset_sec` | `21600` | idle seconds before attempt counters reset |
| `warp_guard_extra_patterns` | `""` | extra comma-separated generic patterns |

State (not user config) lives in SharedPreferences `warp_guard`:
`burned_ips` (JSON array), `attempts` (JSON object session→count),
`last_rotate_at`, `rotate_fail_streak`.

Logs use tag `OpenCodeWarpGuard`. Stop/failure notifications use the existing
`oc-agent` channel ("Agente"/"Agent"), notification id 5201, and open
`MainActivity` with `session_id` extra.

## 4. Files changed

- **new** `app/src/main/java/com/opencode/launcher/WarpGuard.java` — detector,
  state, rotation orchestration, resume API call, burned-IP list, notification.
- `app/src/main/java/com/opencode/launcher/AgentEventWatcher.java` — calls
  `WarpGuard.onExecutionFailed(...)` on `session.execution.failed` (before the
  UI-visible early return), `WarpGuard.onExecutionSucceeded(...)` on success;
  logs `session.step.failed` error text.
- `app/src/main/java/com/opencode/launcher/WarpClient.java` — added
  `rotateAsync(Context, Set<String> avoid, Callback)` overload; existing
  `rotateAsync(Context, Callback)` delegates with an empty set. Candidate loop
  rejects avoided IPs. Failure message slightly reworded when no fresh IP is
  obtained.
- `app/src/main/java/com/opencode/launcher/MainActivity.java` — added optional
  menu toggle "WarpGuard automático / Automatic WarpGuard" (id 18) in the
  controls popup; calls `WarpGuard.enabled/setEnabled`.

No manifest changes, no new permissions/channels, no new Gradle dependencies.
`AndroidManifest.xml` already has INTERNET, FOREGROUND_SERVICE_SPECIAL_USE,
POST_NOTIFICATIONS and the `LocalServerService`; `oc-v2.js` needs no change.
`.github/workflows/ci.yml` builds `:app:assembleDebug` with Java 17 and the
Android SDK; no extra deps needed.

## 5. Verification done

- `javac --release 17 -Xlint:all` (JDK 21, Termux) against
  `$PREFIX/share/android.jar` plus small stubs for `androidx.core`
  (`NotificationCompat`, `ContextCompat`) and app classes `R`, `MainActivity`,
  `ServerWatch`, `LocalRuntime`: compiled `WarpGuard.java`, `WarpClient.java`,
  `LocalNetworkProxy.java`, `AgentEventWatcher.java` with **0 errors, 0
  warnings**. (`MainActivity.java` was not compiled as a whole — it needs
  AndroidX/Material; its 13 added lines were reviewed manually.)
- Detector JVM test (`DetectorTest`): real error JSON, message-only, old log
  string, generic quota/rate strings and 429 all matched; context/token limit
  strings, worktree failure, empty and 401 errors did not match.
- Live API shape verified against `openapi.json` and a harmless 404 request to
  `/api/session/ses_nope/prompt` (returned `SessionNotFoundError`).
- Not done: full Gradle build/APK install (no Android SDK/Gradle offline here),
  and no end-to-end rotation + resume test (would consume the user's real
  session/quota).

## 6. Risks / unknowns

- **Event shape confirmed for opencode 2.5.1** on this phone; opencode 2.2.7
  (the bundled fallback version in `build.gradle`) might use the older
  `/session/...` API. WarpGuard has a fallback chain, but only the 2.5.1 route
  was verified live. If runtime updates change the API again, the log line
  `HTTP <code> en /api/session/.../prompt` will show it.
- The fallback `/session/{id}/prompt_async` request in MainActivity has no Basic
  auth header in the original code; WarpGuard adds it. If an old runtime
  expects unauthenticated localhost calls only, the header should be harmless
  (server either ignores it or it matches the configured password).
- **Parallel failures**: while a rotation/resume is in progress, additional
  failure events are logged and ignored (only one retry thread is scheduled).
  For simultaneous subagent/session failures, the later session may need a
  manual retry. Child (subagent) sessions are resumed directly by their own ID.
- `WarpClient.destroy(oldProcess)` should break pooled connections through the
  old tunnel, but if the runtime reuses a dead connection the resume prompt
  may fail transiently; the guard reports that via notification. There is no
  automatic re-rotate if the *resume prompt request itself* fails (only if the
  resumed run later emits another limit error).
- Burn list/avoidance uses the egress `ip=` from Cloudflare trace (IPv4 in
  practice); if the free limit is enforced per IPv6 `/64` and gateway traffic
  uses IPv6, the tracked key may not match the /64 identity. The list still
  avoids reusing previously seen egress IPs and caps growth at 64 entries.
- Rapid rotations may hit Cloudflare registration 429 ("Cloudflare limitó los
  cambios"); after 3 consecutive rotation failures WarpGuard stops and
  notifies. Raise `warp_guard_cooldown_sec` if that happens.
- Attempt counters are per session and reset on success / after 6 h idle. A
  new session starts with a fresh budget of 8 attempts (bounded by cooldown).
- `WarpGuard.onExecutionFailed` returns true only when it takes ownership
  (limit detected, enabled, WARP enabled + running, free-model gate passed);
  generic failures still notify exactly as before.

## 7. Build / signing / install notes

- GitHub Actions `ci.yml` runs on `push` to `main` and on `pull_request` only.
  The fork branch is `release-5.0`, so either push the commit to `main`, open a
  PR, or add `release-5.0` to `on.push.branches` (one-line workflow change).
  The workflow builds `./gradlew :app:assembleDebug --no-daemon`; the APK is at
  `app/build/outputs/apk/debug/app-debug.apk` (add an `upload-artifact` step if
  you want to download it from the Actions run).
- Debug build id is `com.opencode.android.debug` (coexists with the official
  app) and is signed with the CI runner's debug keystore.
- Release/beta build keeps `applicationId com.opencode.android`, signed only
  if `keystore.properties` exists at repo root (see `app/build.gradle`). To
  install a fork build *over* the existing official app, it must be signed with
  the same release key (not available); otherwise uninstall the official app
  first or use the debug build alongside. Data loss on uninstall includes
  `shared_prefs`, `warp/` identity, and `home/` (runtime, config, DB) unless
  backed up.
- `UpdateCheck.java` still points `LAUNCHER_REPO` to `Dajeovv/opencode-android`
  and `OPENCODE_REPO` to `sst/opencode`; update checks in the fork may offer
  the upstream APK/runtime. Change `LAUNCHER_REPO` (or disable checks) if the
  fork should not be replaced by upstream builds.
