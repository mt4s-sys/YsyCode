/*
 * Shim de la UI v2 dentro del WebView del launcher (OpenCode v2 / opencode 2.x).
 *
 * 1) La UI registra un service worker (/sw.js) que cachea la app. En el
 *    launcher ese worker no debe existir: cuando controla la pagina, el
 *    WebView de Android deja de pasar las peticiones por
 *    shouldInterceptRequest, asi que el launcher dejaria de servir su HTML
 *    (con el viewport bloqueado y este mismo shim) y la pagina se quedaria
 *    a medias. Ademas la peticion del script del worker salta la
 *    interceptacion del launcher (limitation de Android WebView), asi que
 *    devolver un 404 en /sw.js no basta: el worker real se instalaba igual.
 *    Aqui se bloquea el registro, se borra el que hubiera y sus caches.
 *
 * 2) La app lee ?auth_token= al arrancar y acto seguido lo borra de la URL
 *    (clearAuthToken en packages/app/src/entry.tsx). Si despues navega o
 *    recarga, la peticion llega al servidor sin token; el launcher entonces
 *    tiene que matar la carga y repetirla, y eso se ve como un parpadeo (la
 *    pagina se queda en blanco y vuelve a pintar desde cero).
 *    Aqui el token se conserva en cada cambio del historial, de forma que
 *    ninguna navegacion puede perderlo y no hace falta ninguna recarga.
 *
 * 3) Descargas. Cuando el agente crea un fichero, la web lo ofrece con un
 *    <a download> apuntando a un "blob:" generado en memoria. El WebView de
 *    Android no sabe guardar un blob: (no tiene donde escribirlo y el
 *    gestor de descargas del sistema tampoco lo entiende), asi que el
 *    fichero se pierde en silencio y el usuario no puede guardarlo nunca.
 *    Aqui se intercepta el clic, se lee el blob y se pasa al launcher por el
 *    puente ocDownload, que lo escribe en Descargas/opencode.
 */
(function () {
  /*
   * 0) El shell del agente y del terminal es fijo: el trampolin nativo del
   *    APK (libocshell.so). Si se cambia a "sh", el agente pierde el
   *    resolvedor de comandos y todo va mucho mas lento; ademas opencode
   *    --version deja de funcionar. La UI v2 ofrece ese ajuste en
   *    Ajustes > Servidor > Preferencias y lo guarda con un PATCH a
   *    /api/experimental/config. Aqui se oculta la fila y se reescribe
   *    cualquier intento para que el valor no pueda cambiar.
   */
  try {
    if (!window.__ocShellLock && window.fetch) {
      window.__ocShellLock = 1;
      var nativeFetch = window.fetch.bind(window);

      var shellPath = function () {
        try {
          if (window.ocConfig && ocConfig.shellPath) {
            return String(ocConfig.shellPath() || "");
          }
        } catch (e) {}
        return "";
      };

      window.fetch = function (input, init) {
        try {
          var u = new URL(
            typeof input === "string" ? input : (input && input.url) || "",
            location.href
          );
          var method = String(
            (init && init.method) || (input && input.method) || "GET"
          ).toUpperCase();
          if (u.origin === location.origin &&
              u.pathname === "/api/experimental/config" &&
              method === "PATCH") {
            var shell = shellPath();
            if (shell) {
              var opts = {};
              if (init) {
                for (var k in init) {
                  if (Object.prototype.hasOwnProperty.call(init, k)) opts[k] = init[k];
                }
              }
              opts.method = "PATCH";
              opts.body = JSON.stringify({ shell: shell });
              return nativeFetch(input, opts);
            }
            /* Sin puente: se responde como si se hubiera guardado, pero no
               se reenvia nada al servidor. */
            return Promise.resolve(new Response(null, { status: 204 }));
          }
        } catch (e) { /* se deja pasar la peticion original */ }
        return nativeFetch(input, init);
      };
    }
  } catch (e) { /* sin bloqueo de fetch */ }

  /* La fila de shell (y tema/fuente) se oculta por JS con ysyHideLockedRows():
     sin :has() en CSS, que obligaba a recalcular estilos en cada cambio. */

  try {
    /* 3) descargas: el <a download> con blob: se resuelve aqui */
    if (!window.__ocDownloadShim && window.ocDownload) {
      window.__ocDownloadShim = 1;

      var toBase64 = function (blob) {
        return new Promise(function (resolve, reject) {
          var fr = new FileReader();
          fr.onload = function () {
            var s = String(fr.result || "");
            var i = s.indexOf(",");
            resolve(i >= 0 ? s.substring(i + 1) : s);
          };
          fr.onerror = function () { reject(fr.error); };
          fr.readAsDataURL(blob);
        });
      };

      var handle = function (anchor) {
        try {
          var href = anchor.getAttribute("href") || "";
          var name = anchor.getAttribute("download") || "opencode-download";
          /* Tope de tamano: el contenido cruza del navegador a Java como
             texto, y un fichero enorme puede atascar el puente. A partir de
             ahi se deja como estaba (que tampoco funcionaba) en vez de
             dejar la app colgada. */
          var MAX = 12 * 1024 * 1024;
          if (href.indexOf("data:") === 0) {
            /* La UI incrusta el contenido en el propio enlace (data:). Se
               pasa tal cual al launcher. */
            var comma = href.indexOf(",");
            if (comma < 0) return;
            if (href.length > MAX) return;
            try {
              window.ocDownload.save(name, href.substring(comma + 1), "");
            } catch (e) { /* puente no disponible */ }
            return;
          }
          if (href.indexOf("blob:") !== 0) return;   /* solo blob: y data: */
          fetch(href)
            .then(function (r) { return r.blob(); })
            .then(function (blob) {
              if (blob && blob.size > MAX) return;
              return toBase64(blob).then(function (b64) {
                try {
                  window.ocDownload.save(name, b64, blob.type || "");
                } catch (e) { /* puente no disponible */ }
              });
            })
            .catch(function () { /* no se pudo leer el blob */ });
        } catch (e) { /* sin shim de descargas */ }
      };

      /* El clic se captura en la fase de captura, antes de que la pagina
         llegue a pulsar el <a>. */
      document.addEventListener("click", function (ev) {
        var el = ev.target;
        if (!el || !el.closest) return;
        var a = el.closest("a[download]");
        if (!a) return;
        var href = a.getAttribute("href") || "";
        if (href.indexOf("blob:") !== 0 && href.indexOf("data:") !== 0) return;
        /* Se anula el clic: el blob no se puede descargar desde aqui y se
           pasa al launcher. */
        ev.preventDefault();
        ev.stopPropagation();
        handle(a);
      }, true);
    }
  } catch (e) { /* sin shim de descargas */ }

  try {
    /* 1) service workers: ni registro, ni restos, ni caches */
    if (navigator.serviceWorker) {
      var blocked = function () {
        return Promise.reject(new Error("service worker deshabilitado por el launcher"));
      };
      try {
        Object.defineProperty(navigator.serviceWorker, "register", {
          value: blocked,
          configurable: true,
          writable: true,
        });
      } catch (e) {
        navigator.serviceWorker.register = blocked;
      }
    }

    if (navigator.serviceWorker && navigator.serviceWorker.getRegistrations) {
      navigator.serviceWorker.getRegistrations().then(function (regs) {
        regs.forEach(function (r) {
          try {
            r.unregister();
          } catch (e) {}
        });
      }).catch(function () {});
    }

    if (window.caches && window.caches.keys) {
      window.caches.keys().then(function (keys) {
        keys.forEach(function (k) {
          try {
            window.caches.delete(k);
          } catch (e) {}
        });
      }).catch(function () {});
    }

    /* 2) el token se conserva en cada cambio del historial */
    var m = /[?&]auth_token=([^&#]*)/.exec(window.location.search || "");
    if (!m || !m[1]) return;
    if (window.__ocTokShim) return;
    window.__ocTokShim = 1;

    var token = m[1];

    function withToken(url) {
      if (typeof url !== "string" || url === "") return url;
      if (url.indexOf("auth_token=") >= 0) return url;
      if (url.charAt(0) === "#") return url;
      return url + (url.indexOf("?") >= 0 ? "&" : "?") + "auth_token=" + token;
    }

    var push = history.pushState;
    var replace = history.replaceState;

    history.pushState = function (state, title, url) {
      return push.call(this, state, title, withToken(url));
    };

    history.replaceState = function (state, title, url) {
      return replace.call(this, state, title, withToken(url));
    };
  } catch (e) {
    /* sin shim: el launcher tiene el respaldo de onPageStarted */
  }

})();

(function () {
  /* =====================================================================
   * YsyCode: tema fixo Midnight Teal (escuro/claro seguindo o sistema),
   * fontes empacotadas no APK, ajustes de forma e botao "Ysy" no header.
   * ===================================================================== */
  try {
    /* 0) Tema fixo: oc-2 sempre, esquema sempre "system". Roda antes do
     *    script de preload do HTML (que le estas chaves do localStorage). */
    try {
      var realSet = Storage.prototype.setItem;
      Storage.prototype.setItem = function (k, v) {
        if (k === "opencode-color-scheme") v = "system";
        if (k === "opencode-theme-id") v = "oc-2";
        return realSet.call(this, k, v);
      };
      window.__ysyRealSetItem = realSet;
      realSet.call(localStorage, "opencode-theme-id", "oc-2");
      realSet.call(localStorage, "opencode-color-scheme", "system");
    } catch (e) {}

    var ysySysDark = function () {
      try { return !!(window.matchMedia && matchMedia("(prefers-color-scheme: dark)").matches); }
      catch (e) { return true; }
    };
    try {
      document.documentElement.dataset.theme = "oc-2";
      document.documentElement.dataset.colorScheme = ysySysDark() ? "dark" : "light";
      document.documentElement.dataset.motion = "reduce";
    } catch (e) {}

    var YSY_CSS = `
@font-face{font-family:"Inter Ysy";src:url("/ysy-fonts/InterVariable.woff2") format("woff2");font-weight:100 900;font-style:normal;font-display:swap}
@font-face{font-family:"JetBrains Mono Ysy";src:url("/ysy-fonts/JetBrainsMono-Regular.woff2") format("woff2");font-weight:400;font-style:normal;font-display:swap}
@font-face{font-family:"JetBrains Mono Ysy";src:url("/ysy-fonts/JetBrainsMono-Bold.woff2") format("woff2");font-weight:700;font-style:normal;font-display:swap}
:root{
  --font-family-sans:"Inter Ysy","Inter",ui-sans-serif,system-ui,-apple-system,"Segoe UI",Roboto,sans-serif !important;
  --font-family-text:var(--font-family-sans) !important;
  --font-family-mono:"JetBrains Mono Ysy","JetBrains Mono",ui-monospace,SFMono-Regular,Menlo,Consolas,monospace !important;
  --font-sans:var(--font-family-sans) !important;
  --font-mono:var(--font-family-mono) !important;
}

/* ---------- Midnight Teal (escuro) ---------- */
html[data-color-scheme="dark"]{
  color-scheme:dark !important;
  background-color:#0b0d10 !important;
  --v2-grey-50:#f4fbf9 !important;
  --v2-grey-100:#e6edf3 !important;
  --v2-grey-200:#cfdae1 !important;
  --v2-grey-300:#b6c4cd !important;
  --v2-grey-400:#93a3af !important;
  --v2-grey-500:#8fa0ad !important;
  --v2-grey-600:#64737f !important;
  --v2-grey-700:#2b353e !important;
  --v2-grey-800:#1f262d !important;
  --v2-grey-900:#171d22 !important;
  --v2-grey-1000:#12161a !important;
  --v2-grey-1100:#0b0d10 !important;
  --v2-grey-1200:#07090b !important;
  --v2-blue-100:#f0fdfa !important;
  --v2-blue-200:#ccfbf1 !important;
  --v2-blue-300:#99f6e4 !important;
  --v2-blue-400:#5eead4 !important;
  --v2-blue-500:#2dd4bf !important;
  --v2-blue-600:#14b8a6 !important;
  --v2-blue-700:#0d9488 !important;
  --v2-blue-800:#0f766e !important;
  --v2-blue-900:#115e59 !important;
  --v2-blue-1000:#134e4a !important;
  --v2-blue-1100:#123f3c !important;
  --v2-blue-1200:#0a2a27 !important;
  --v2-cyan-1200:#082524 !important;
  --v2-cyan-1100:#0c3432 !important;
  --v2-cyan-1000:#10403d !important;
  --v2-background-bg-base:#0b0d10 !important;
  --v2-background-bg-deep:#07090b !important;
  --v2-background-bg-layer-01:#12161a !important;
  --v2-background-bg-layer-02:#171d22 !important;
  --v2-background-bg-layer-03:#1f262d !important;
  --v2-background-bg-layer-04:#2b353e !important;
  --v2-background-bg-inverse:#e6edf3 !important;
  --v2-background-bg-contrast:#2b353e !important;
  --v2-background-bg-icon-button-contrast:#5eead4 !important;
  --v2-background-bg-button-neutral:rgba(255,255,255,.06) !important;
  --v2-background-bg-accent:#14b8a6 !important;
  --v2-background-bg-code-path:#0a2a27 !important;
  --v2-text-text-base:#e6edf3 !important;
  --v2-text-text-muted:#8fa0ad !important;
  --v2-text-text-faint:#64737f !important;
  --v2-text-text-inverse:#0b0d10 !important;
  --v2-text-text-contrast:#f0fdfa !important;
  --v2-text-text-accent:#5eead4 !important;
  --v2-text-text-accent-hover:#99f6e4 !important;
  --v2-text-text-code-accent:#5eead4 !important;
  --v2-text-text-code-path:#99f6e4 !important;
  --v2-icon-icon-base:#9fb0bc !important;
  --v2-icon-icon-muted:#64737f !important;
  --v2-icon-icon-faint:#46535d !important;
  --v2-icon-icon-inverse:#0b0d10 !important;
  --v2-icon-icon-contrast:#e6edf3 !important;
  --v2-icon-icon-accent:#5eead4 !important;
  --v2-icon-icon-accent-hover:#99f6e4 !important;
  --v2-border-border-muted:rgba(148,163,184,.14) !important;
  --v2-border-border-base:rgba(148,163,184,.22) !important;
  --v2-border-border-strong:rgba(148,163,184,.36) !important;
  --v2-border-border-inverse:#e6edf3 !important;
  --v2-border-border-focus:#5eead4 !important;
  --v2-overlay-simple-overlay-hover:rgba(255,255,255,.06) !important;
  --v2-overlay-simple-overlay-pressed:rgba(255,255,255,.10) !important;
  --v2-overlay-simple-overlay-scrim:rgba(0,0,0,.60) !important;
  --v2-state-bg-info:#0a2a27 !important;
  --v2-state-fg-info:#5eead4 !important;
  --v2-state-border-info:#115e59 !important;
  --v2-agent-build-solid:#5eead4 !important;
  --v2-agent-build-border:rgba(94,234,212,.25) !important;
  --v2-agent-build-background:rgba(13,148,136,.08) !important;
  --v2-elevation-raised:0 -.5px 0 0 rgba(255,255,255,.04),0 0 0 .5px rgba(255,255,255,.08),0 1px 2px 0 rgba(0,0,0,.35),0 2px 4px 0 rgba(0,0,0,.30) !important;
  --v2-elevation-floating:0 -.5px 0 0 rgba(255,255,255,.04),0 0 0 .5px rgba(255,255,255,.09),0 4px 10px 0 rgba(0,0,0,.40),0 8px 20px 0 rgba(0,0,0,.34) !important;
  --v2-elevation-overlay:0 -.5px 0 0 rgba(255,255,255,.05),0 0 0 .5px rgba(255,255,255,.10),0 8px 18px 0 rgba(0,0,0,.45),0 16px 36px 0 rgba(0,0,0,.40) !important;
  --v2-illustration-illustration-layer-01:#171d22 !important;
  --v2-illustration-illustration-layer-02:#1f262d !important;
  --v2-illustration-illustration-layer-03:#2b353e !important;
  /* tokens antigos (viewers, markdown, terminal) */
  --background-base:#0b0d10 !important;
  --background-weak:#12161a !important;
  --background-strong:#12161a !important;
  --background-stronger:#171d22 !important;
  --surface-base:#12161a !important;
  --base:#12161a !important;
  --base2:#171d22 !important;
  --base3:#1f262d !important;
  --surface-base-hover:#1a2127 !important;
  --surface-base-active:#1f282f !important;
  --surface-raised-base:#171d22 !important;
  --surface-raised-base-hover:#1f262d !important;
  --surface-float-base:#12161a !important;
  --surface-float-base-hover:#171d22 !important;
  --surface-inset-base:#0e1215 !important;
  --surface-brand-base:#14b8a6 !important;
  --surface-brand-hover:#2dd4bf !important;
  --surface-interactive-base:#0f766e !important;
  --surface-interactive-hover:#0d9488 !important;
  --surface-interactive-weak:#0a2a27 !important;
  --input-base:#0e1215 !important;
  --input-hover:#12161a !important;
  --input-active:#0f766e !important;
  --input-selected:#14b8a6 !important;
  --input-focus:#14b8a6 !important;
  --text-base:#e6edf3 !important;
  --text-weak:#8fa0ad !important;
  --text-weaker:#64737f !important;
  --text-strong:#f4fbf9 !important;
  --text-interactive-base:#5eead4 !important;
  --text-on-brand-base:#04201d !important;
  --text-on-interactive-base:#04201d !important;
  --button-primary-base:#5eead4 !important;
  --button-secondary-base:#171d22 !important;
  --button-secondary-hover:#1f262d !important;
  --button-ghost-hover:#1a2127 !important;
  --button-ghost-hover2:#1f282f !important;
  --border-base:#2b353e !important;
  --border-hover:#39444d !important;
  --border-active:#5eead4 !important;
  --border-selected:#14b8a6 !important;
  --border-focus:#5eead4 !important;
  --border-weak-base:#222a31 !important;
  --border-strong-base:#39444d !important;
  --icon-base:#9fb0bc !important;
  --icon-weak-base:#64737f !important;
  --icon-strong-base:#e6edf3 !important;
  --icon-info-base:#5eead4 !important;
  --syntax-comment:#64737f !important;
  --syntax-constant:#5eead4 !important;
  --syntax-diff-add:#4ade80 !important;
  --syntax-diff-delete:#f87171 !important;
  --syntax-diff-unknown:#fbbf24 !important;
  --surface-diff-add-base:#0f2a25 !important;
  --surface-diff-add-strong:#17423a !important;
  --surface-diff-add-stronger:#2a7a6c !important;
  --surface-diff-add-weak:#12332d !important;
  --surface-diff-add-weaker:#0d211e !important;
  --surface-diff-delete-base:#3a1815 !important;
  --surface-diff-delete-strong:#5b211b !important;
  --surface-diff-delete-stronger:#8a3027 !important;
  --surface-diff-delete-weak:#45201b !important;
  --surface-diff-delete-weaker:#331613 !important;
  --surface-diff-hidden-base:#1a2026 !important;
  --surface-diff-hidden-strong:#2b353e !important;
  --surface-diff-hidden-stronger:#64737f !important;
  --surface-diff-hidden-weak:#141a1f !important;
  --surface-diff-hidden-weaker:#0f1418 !important;
  /* YsyCode: chat rico (escuro) */
  --ysy-chat-glow:rgba(20,184,166,.22);
  --ysy-user-bg:linear-gradient(135deg,rgba(94,234,212,.18),rgba(20,184,166,.08) 58%,rgba(23,29,34,.94));
  --ysy-user-border:rgba(94,234,212,.28);
  --ysy-user-fg:#effbf8;
  --ysy-user-shadow:0 1px 0 rgba(255,255,255,.05) inset,0 8px 22px rgba(0,0,0,.20);
  --ysy-inline-bg:rgba(94,234,212,.10);
  --ysy-inline-border:rgba(94,234,212,.18);
  --ysy-inline-fg:#99f6e4;
  --ysy-code-bg:#0a0e12;
  --ysy-code-border:rgba(148,163,184,.16);
  --ysy-code-shadow:0 1px 0 rgba(255,255,255,.03) inset,0 10px 24px rgba(0,0,0,.22);
  --ysy-code-toolbar-bg:rgba(10,14,18,.92);
  --ysy-quote-bg:rgba(94,234,212,.065);
  --ysy-table-bg:rgba(18,22,26,.72);
  --ysy-table-head:rgba(23,29,34,.95);
  --ysy-table-row:rgba(255,255,255,.018);
  --ysy-table-shadow:0 10px 26px rgba(0,0,0,.18);
  --ysy-tool-bg:rgba(18,22,26,.62);
  --ysy-tool-bg-hover:rgba(23,29,34,.88);
  --ysy-composer-bg:#12161a;
  --ysy-composer-shadow:0 1px 0 rgba(255,255,255,.04) inset,0 12px 34px rgba(0,0,0,.36);
  --ysy-composer-focus-border:rgba(94,234,212,.52);
  --ysy-composer-focus-ring:inset 0 0 0 2px rgba(94,234,212,.34);
  --ysy-submit-bg:linear-gradient(135deg,#5eead4,#14b8a6 70%,#0d9488);
  --ysy-submit-fg:#04201d;
  --ysy-submit-shadow:0 4px 14px rgba(20,184,166,.34),inset 0 1px 0 rgba(255,255,255,.40);
  /* YsyCode: polimento v2 (escuro) */
  --ysy-glass-bg:linear-gradient(180deg,#1a2127,#12161a);
  --ysy-glass-border:rgba(148,163,184,.20);
  --ysy-chip-bg:rgba(94,234,212,.12);
  --ysy-chip-border:rgba(94,234,212,.20);
  --ysy-chip-fg:#5eead4;
  --ysy-avatar-bg:linear-gradient(145deg,#134e4a,#0a2a27);
  --ysy-avatar-border:rgba(94,234,212,.40);
  --ysy-avatar-fg:#ccfbf1;
  --ysy-scroll-thumb:rgba(143,160,173,.28);
  --ysy-scroll-thumb-hover:rgba(94,234,212,.45);
  --ysy-select-bg:rgba(94,234,212,.32);
  --ysy-ok-bg:rgba(74,222,128,.12);
  --ysy-ok-fg:#4ade80;
  --ysy-ok-border:rgba(74,222,128,.24);
  --ysy-err-bg:rgba(248,113,113,.12);
  --ysy-err-fg:#f87171;
  --ysy-err-border:rgba(248,113,113,.26);
  --ysy-warn-bg:rgba(251,191,36,.12);
  --ysy-warn-fg:#fbbf24;
  --ysy-warn-border:rgba(251,191,36,.24);
  --ysy-diff-add-bg:rgba(74,222,128,.12);
  --ysy-diff-add-fg:#4ade80;
  --ysy-diff-del-bg:rgba(248,113,113,.12);
  --ysy-diff-del-fg:#f87171;
  --ysy-suggestion-bg:rgba(23,29,34,.72);
  --ysy-suggestion-hover:rgba(31,38,45,.96);
  --ysy-shadow-soft:0 10px 28px rgba(0,0,0,.26);
  --ysy-hero-glow:radial-gradient(circle at 50% 42%,rgba(94,234,212,.28),rgba(20,184,166,.10) 46%,transparent 70%);
  --ysy-shimmer-peak:#5eead4;
  --ysy-chat-bottom-glow:rgba(20,184,166,.09);
  /* YsyCode: identidade global (header, home, drawer, sessao) */
  --ysy-titlebar-bg:#0e1216;
  --ysy-brand-bg:linear-gradient(135deg,rgba(20,184,166,.20),rgba(23,29,34,.78) 58%,rgba(12,16,19,.86));
  --ysy-brand-border:rgba(94,234,212,.32);
  --ysy-brand-shadow:0 0 18px rgba(20,184,166,.20),inset 0 1px 0 rgba(255,255,255,.06);
  --ysy-session-header-bg:linear-gradient(180deg,#12161a,#0b0d10);
  --ysy-home-card-bg:linear-gradient(155deg,rgba(20,184,166,.18),rgba(18,22,26,.78) 46%,rgba(10,14,17,.94));
  --ysy-drawer-bg:linear-gradient(180deg,#151b20,#0b0e11 72%);
}

/* ---------- Paper (claro) ---------- */
html[data-color-scheme="light"]{
  color-scheme:light !important;
  background-color:#fbfdfc !important;
  --v2-grey-50:#fbfdfc !important;
  --v2-grey-100:#f3f8f6 !important;
  --v2-grey-200:#eaf1ef !important;
  --v2-grey-300:#dfe8e6 !important;
  --v2-grey-400:#cfdbd8 !important;
  --v2-grey-500:#a4b3af !important;
  --v2-grey-600:#798984 !important;
  --v2-grey-700:#52615d !important;
  --v2-grey-800:#34423e !important;
  --v2-grey-900:#25302d !important;
  --v2-grey-1000:#18211f !important;
  --v2-grey-1100:#0d1412 !important;
  --v2-grey-1200:#070b0a !important;
  --v2-blue-100:#f0fdfa !important;
  --v2-blue-200:#ccfbf1 !important;
  --v2-blue-300:#99f6e4 !important;
  --v2-blue-400:#5eead4 !important;
  --v2-blue-500:#2dd4bf !important;
  --v2-blue-600:#0d9488 !important;
  --v2-blue-700:#0f766e !important;
  --v2-blue-800:#115e59 !important;
  --v2-blue-900:#134e4a !important;
  --v2-blue-1000:#123f3c !important;
  --v2-blue-1100:#0e302e !important;
  --v2-blue-1200:#08201f !important;
  --v2-background-bg-base:#fbfdfc !important;
  --v2-background-bg-deep:#f2f7f5 !important;
  --v2-background-bg-layer-01:#f2f7f5 !important;
  --v2-background-bg-layer-02:#e9f0ee !important;
  --v2-background-bg-layer-03:#dee7e5 !important;
  --v2-background-bg-layer-04:#cdd9d6 !important;
  --v2-background-bg-inverse:#0d1412 !important;
  --v2-background-bg-contrast:#123f3c !important;
  --v2-background-bg-icon-button-contrast:#0f766e !important;
  --v2-background-bg-button-neutral:#ffffff !important;
  --v2-background-bg-accent:#0d9488 !important;
  --v2-background-bg-code-path:#ccfbf1 !important;
  --v2-text-text-base:#0d1412 !important;
  --v2-text-text-muted:#52615d !important;
  --v2-text-text-faint:#798984 !important;
  --v2-text-text-inverse:#fbfdfc !important;
  --v2-text-text-contrast:#f0fdfa !important;
  --v2-text-text-accent:#0f766e !important;
  --v2-text-text-accent-hover:#115e59 !important;
  --v2-text-text-code-accent:#134e4a !important;
  --v2-text-text-code-path:#0f766e !important;
  --v2-icon-icon-base:#34423e !important;
  --v2-icon-icon-muted:#647571 !important;
  --v2-icon-icon-faint:#8fa09c !important;
  --v2-icon-icon-inverse:#fbfdfc !important;
  --v2-icon-icon-contrast:#f3f8f6 !important;
  --v2-icon-icon-accent:#0f766e !important;
  --v2-icon-icon-accent-hover:#115e59 !important;
  --v2-border-border-muted:rgba(13,20,18,.08) !important;
  --v2-border-border-base:rgba(13,20,18,.13) !important;
  --v2-border-border-strong:rgba(13,20,18,.24) !important;
  --v2-border-border-inverse:#0d1412 !important;
  --v2-border-border-focus:#14b8a6 !important;
  --v2-overlay-simple-overlay-hover:rgba(13,20,18,.04) !important;
  --v2-overlay-simple-overlay-pressed:rgba(13,20,18,.08) !important;
  --v2-overlay-simple-overlay-scrim:rgba(13,20,18,.40) !important;
  --v2-state-bg-info:#ccfbf1 !important;
  --v2-state-fg-info:#0f766e !important;
  --v2-state-border-info:#99f6e4 !important;
  --v2-agent-build-solid:#0f766e !important;
  --v2-agent-build-border:rgba(13,148,136,.22) !important;
  --v2-agent-build-background:rgba(13,148,136,.07) !important;
  --v2-illustration-illustration-layer-01:#dfe8e6 !important;
  --v2-illustration-illustration-layer-02:#cfdbd8 !important;
  --v2-illustration-illustration-layer-03:#a4b3af !important;
  --background-base:#fbfdfc !important;
  --background-weak:#f3f8f6 !important;
  --background-strong:#eef5f3 !important;
  --background-stronger:#e9f1ef !important;
  --surface-base:#f2f7f5 !important;
  --base:#f2f7f5 !important;
  --base2:#e9f0ee !important;
  --base3:#dee7e5 !important;
  --surface-base-hover:#e9f0ee !important;
  --surface-base-active:#dfe8e6 !important;
  --surface-raised-base:#f2f7f5 !important;
  --surface-raised-base-hover:#e9f0ee !important;
  --surface-float-base:#ffffff !important;
  --surface-float-base-hover:#f3f8f6 !important;
  --surface-inset-base:#eef5f3 !important;
  --surface-brand-base:#0d9488 !important;
  --surface-brand-hover:#0f766e !important;
  --surface-interactive-base:#0f766e !important;
  --surface-interactive-hover:#115e59 !important;
  --surface-interactive-weak:#ccfbf1 !important;
  --input-base:#ffffff !important;
  --input-hover:#f3f8f6 !important;
  --input-active:#14b8a6 !important;
  --input-selected:#0d9488 !important;
  --input-focus:#14b8a6 !important;
  --input-disabled:#e9f0ee !important;
  --text-base:#0d1412 !important;
  --text-weak:#52615d !important;
  --text-weaker:#798984 !important;
  --text-strong:#07100d !important;
  --text-interactive-base:#0f766e !important;
  --text-on-brand-base:#f0fdfa !important;
  --text-on-interactive-base:#f0fdfa !important;
  --button-primary-base:#0f766e !important;
  --button-secondary-base:#ffffff !important;
  --button-secondary-hover:#f2f7f5 !important;
  --button-ghost-hover:#eef5f3 !important;
  --button-ghost-hover2:#e9f0ee !important;
  --border-base:#cfdbd8 !important;
  --border-hover:#b9c7c3 !important;
  --border-active:#0d9488 !important;
  --border-selected:#0d9488 !important;
  --border-focus:#14b8a6 !important;
  --border-weak-base:#dfe8e6 !important;
  --border-strong-base:#b9c7c3 !important;
  --icon-base:#52615d !important;
  --icon-weak-base:#798984 !important;
  --icon-strong-base:#0d1412 !important;
  --icon-info-base:#0f766e !important;
  --syntax-comment:#798984 !important;
  --syntax-constant:#0f766e !important;
  --syntax-diff-add:#15803d !important;
  --syntax-diff-delete:#b91c1c !important;
  --syntax-diff-unknown:#a16207 !important;
  --surface-diff-add-base:#e3f7f2 !important;
  --surface-diff-add-strong:#c2ece3 !important;
  --surface-diff-add-stronger:#8fd9c9 !important;
  --surface-diff-add-weak:#eefbf7 !important;
  --surface-diff-add-weaker:#f7fefc !important;
  --surface-diff-delete-base:#fcefeb !important;
  --surface-diff-delete-strong:#f7cdc4 !important;
  --surface-diff-delete-stronger:#eb9c8d !important;
  --surface-diff-delete-weak:#fdf6f3 !important;
  --surface-diff-delete-weaker:#fffbfa !important;
  --surface-diff-hidden-base:#eef4f8 !important;
  --surface-diff-hidden-strong:#d3e2ef !important;
  --surface-diff-hidden-stronger:#8aa8c2 !important;
  --surface-diff-hidden-weak:#f4f8fb !important;
  --surface-diff-hidden-weaker:#fafcfe !important;
  /* YsyCode: chat rico (claro) */
  --ysy-chat-glow:rgba(13,148,136,.15);
  --ysy-user-bg:linear-gradient(135deg,#e2f9f3,#eefbf7 60%,#ffffff);
  --ysy-user-border:rgba(13,148,136,.24);
  --ysy-user-fg:#0b2a26;
  --ysy-user-shadow:0 1px 0 #ffffff inset,0 6px 18px rgba(13,20,18,.06);
  --ysy-inline-bg:rgba(13,148,136,.08);
  --ysy-inline-border:rgba(13,148,136,.18);
  --ysy-inline-fg:#0f766e;
  --ysy-code-bg:#f2f7f5;
  --ysy-code-border:rgba(13,20,18,.10);
  --ysy-code-shadow:0 1px 0 #ffffff inset,0 8px 20px rgba(13,20,18,.05);
  --ysy-code-toolbar-bg:rgba(242,247,245,.94);
  --ysy-quote-bg:rgba(13,148,136,.06);
  --ysy-table-bg:rgba(255,255,255,.92);
  --ysy-table-head:#eef5f3;
  --ysy-table-row:rgba(13,20,18,.018);
  --ysy-table-shadow:0 6px 18px rgba(13,20,18,.05);
  --ysy-tool-bg:rgba(242,247,245,.72);
  --ysy-tool-bg-hover:rgba(233,240,238,.92);
  --ysy-composer-bg:#ffffff;
  --ysy-composer-shadow:0 1px 0 #ffffff inset,0 10px 28px rgba(13,20,18,.08);
  --ysy-composer-focus-border:rgba(13,148,136,.45);
  --ysy-composer-focus-ring:inset 0 0 0 2px rgba(13,148,136,.30);
  --ysy-submit-bg:linear-gradient(135deg,#14b8a6,#0f766e 72%,#115e59);
  --ysy-submit-fg:#f0fdfa;
  --ysy-submit-shadow:0 4px 14px rgba(15,118,110,.24),inset 0 1px 0 rgba(255,255,255,.28);
  /* YsyCode: polimento v2 (Paper claro) */
  --ysy-glass-bg:linear-gradient(180deg,#ffffff,#f7fbf9);
  --ysy-glass-border:rgba(13,20,18,.12);
  --ysy-chip-bg:rgba(13,148,136,.10);
  --ysy-chip-border:rgba(13,148,136,.18);
  --ysy-chip-fg:#0f766e;
  --ysy-avatar-bg:linear-gradient(145deg,#ccfbf1,#e6faf5);
  --ysy-avatar-border:rgba(13,148,136,.32);
  --ysy-avatar-fg:#0f766e;
  --ysy-scroll-thumb:rgba(13,148,136,.24);
  --ysy-scroll-thumb-hover:rgba(13,148,136,.42);
  --ysy-select-bg:rgba(13,148,136,.20);
  --ysy-ok-bg:rgba(21,128,61,.10);
  --ysy-ok-fg:#15803d;
  --ysy-ok-border:rgba(21,128,61,.22);
  --ysy-err-bg:rgba(185,28,28,.09);
  --ysy-err-fg:#b91c1c;
  --ysy-err-border:rgba(185,28,28,.20);
  --ysy-warn-bg:rgba(161,98,7,.10);
  --ysy-warn-fg:#a16207;
  --ysy-warn-border:rgba(161,98,7,.22);
  --ysy-diff-add-bg:rgba(21,128,61,.10);
  --ysy-diff-add-fg:#15803d;
  --ysy-diff-del-bg:rgba(185,28,28,.09);
  --ysy-diff-del-fg:#b91c1c;
  --ysy-suggestion-bg:rgba(255,255,255,.82);
  --ysy-suggestion-hover:#ffffff;
  --ysy-shadow-soft:0 10px 26px rgba(13,20,18,.07);
  --ysy-hero-glow:radial-gradient(circle at 50% 42%,rgba(20,184,166,.22),rgba(13,148,136,.07) 46%,transparent 70%);
  --ysy-shimmer-peak:#0f766e;
  --ysy-chat-bottom-glow:rgba(13,148,136,.08);
  /* YsyCode: identidade global (Paper claro) */
  --ysy-titlebar-bg:#ffffff;
  --ysy-brand-bg:linear-gradient(135deg,rgba(20,184,166,.14),rgba(255,255,255,.92) 58%,rgba(243,250,248,.92));
  --ysy-brand-border:rgba(13,148,136,.26);
  --ysy-brand-shadow:0 4px 14px rgba(13,148,136,.12),inset 0 1px 0 #ffffff;
  --ysy-session-header-bg:linear-gradient(180deg,#ffffff,#f4faf8);
  --ysy-home-card-bg:linear-gradient(155deg,rgba(204,251,241,.78),rgba(255,255,255,.92) 48%,rgba(246,251,250,.96));
  --ysy-drawer-bg:linear-gradient(180deg,#ffffff,#f1f8f6 78%);
}

/* ---------- forma + detalhes ---------- */
[data-component="button-v2"]{border-radius:8px !important}
[data-component="button-v2"][data-size="small"]{border-radius:6px !important}
[data-titlebar-tab],[data-slot="titlebar-tab-item"]{border-radius:8px !important}
::selection{background:rgba(94,234,212,.30)}
*{accent-color:var(--v2-background-bg-accent,#14b8a6)}

/* ---------- ajustes fixos: esconder linhas de tema/fonte/shell ----------
   As linhas sao ocultadas por JS (ysyHideLockedRows), sem seletores :has()
   que pesam na recalculo de estilo a cada atualizacao do chat. */

/* ---------- YsyCode: sem ruido de atualizacao ---------- */
[data-slot="titlebar-update"]{display:none !important}

/* ---------- YsyCode: chat rico (fundos planos, sem gradientes pesados) ---------- */
html[data-color-scheme] [data-slot="session-chat-panel"],
html[data-color-scheme] [data-component="new-session"]{
  background-color:var(--v2-background-bg-base) !important;
  background-image:none !important;
}

/* bolhas do usuario */
html[data-color-scheme] [data-component="user-message"] [data-slot="user-message-body"]{
  max-width:min(86%,66ch) !important;
}
html[data-color-scheme] [data-component="user-message"] [data-slot="user-message-text"]{
  background:var(--ysy-user-bg) !important;
  color:var(--ysy-user-fg) !important;
  border:1px solid var(--ysy-user-border) !important;
  border-radius:16px !important;
  border-start-end-radius:calc(16px - 10px * var(--user-run-top,0)) !important;
  border-end-end-radius:calc(16px - 10px * var(--user-run-bottom,0)) !important;
  padding:10px 14px !important;
  box-shadow:var(--ysy-user-shadow) !important;
  font-size:14.5px !important;
  line-height:1.56 !important;
  letter-spacing:.002em;
}
html[data-color-scheme] [data-component="user-message"] [data-slot="user-message-meta"]{
  color:var(--v2-text-text-faint) !important;
  font-size:11px !important;
}

/* resposta do assistente / markdown */
html[data-color-scheme] [data-slot="session-turn-assistant-content"]{
  gap:14px !important;
}
html[data-color-scheme] [data-component="markdown"]{
  --markdown-shell-code-background:var(--ysy-code-bg) !important;
  --markdown-shell-code-border:var(--ysy-code-border) !important;
  --markdown-shell-code-color:var(--v2-text-text-base) !important;
  --markdown-code-background:var(--ysy-code-toolbar-bg) !important;
  color:var(--v2-text-text-base);
  font-size:14.5px;
  line-height:1.68;
  letter-spacing:.002em;
}
html[data-color-scheme] [data-component="markdown"] p{
  margin-bottom:12px;
}
html[data-color-scheme] [data-component="markdown"] :is(h1,h2,h3,h4,h5,h6){
  color:var(--v2-text-text-base) !important;
  font-weight:650 !important;
  letter-spacing:-.012em;
  line-height:1.35;
}
html[data-color-scheme] [data-component="markdown"] h1{
  font-size:21px !important;
  margin-top:22px !important;
  margin-bottom:10px !important;
  padding-bottom:8px;
  border-bottom:1px solid var(--v2-border-border-muted);
}
html[data-color-scheme] [data-component="markdown"] h2{
  font-size:18px !important;
  margin-top:20px !important;
  margin-bottom:8px !important;
}
html[data-color-scheme] [data-component="markdown"] h3{
  font-size:15.5px !important;
  margin-top:16px !important;
  margin-bottom:6px !important;
}
html[data-color-scheme] [data-component="markdown"] :is(h4,h5,h6){
  font-size:14px !important;
  margin-top:14px !important;
  margin-bottom:4px !important;
}
html[data-color-scheme] [data-component="markdown"] strong,
html[data-color-scheme] [data-component="markdown"] b{
  color:var(--v2-text-text-base) !important;
  font-weight:650 !important;
}
html[data-color-scheme] [data-component="markdown"] a{
  color:var(--v2-text-text-accent) !important;
  text-decoration:underline;
  text-decoration-thickness:1px;
  text-decoration-color:var(--ysy-inline-border);
  text-underline-offset:2.5px;
}
html[data-color-scheme] [data-component="markdown"] a:hover{
  text-decoration-color:currentColor;
  color:var(--v2-text-text-accent-hover) !important;
}
html[data-color-scheme] [data-component="markdown"] :is(ul,ol){
  padding-inline-start:1.35em;
}
html[data-color-scheme] [data-component="markdown"] li{
  margin:.24em 0;
}
html[data-color-scheme] [data-component="markdown"] li::marker{
  color:var(--v2-text-text-accent);
  font-weight:600;
}
html[data-color-scheme] [data-component="markdown"] hr{
  border:none !important;
  height:1px !important;
  margin:22px 0 !important;
  background:linear-gradient(90deg,transparent,var(--v2-border-border-base),transparent) !important;
}

/* codigo inline */
html[data-color-scheme] [data-component="markdown"] :not(pre)>code{
  background:var(--ysy-inline-bg) !important;
  color:var(--ysy-inline-fg) !important;
  border:1px solid var(--ysy-inline-border);
  border-radius:5px !important;
  padding:1px 5px !important;
  font-family:var(--font-family-mono) !important;
  font-size:.88em !important;
  font-weight:500 !important;
}
html[data-color-scheme] [data-component="markdown"] a code{
  background:transparent !important;
  border-color:transparent !important;
  color:inherit !important;
  padding:0 !important;
}

/* blocos de codigo */
html[data-color-scheme] [data-component="markdown"] [data-component="markdown-code"]{
  margin:12px 0 18px;
}
html[data-color-scheme] [data-component="markdown"] pre{
  margin:0 0 18px !important;
  padding:12px 14px !important;
  background:var(--ysy-code-bg) !important;
  border:1px solid var(--ysy-code-border) !important;
  border-radius:10px !important;
  box-shadow:var(--ysy-code-shadow) !important;
  color:var(--v2-text-text-base);
  font-family:var(--font-family-mono) !important;
  font-size:12.5px !important;
  line-height:1.6 !important;
  tab-size:2;
}
html[data-color-scheme] [data-component="markdown"] [data-component="markdown-code"]>pre{
  margin:0 !important;
}
html[data-color-scheme] [data-component="markdown"] .highlights,
html[data-color-scheme] [data-component="markdown"] [data-component="markdown-code"] .highlights{
  background:var(--ysy-code-bg) !important;
  border:1px solid var(--ysy-code-border) !important;
  border-radius:10px !important;
  box-shadow:var(--ysy-code-shadow) !important;
  padding:12px 14px !important;
  color:var(--v2-text-text-base) !important;
  font-family:var(--font-family-mono) !important;
  font-size:12.5px !important;
  line-height:1.6 !important;
}
html[data-color-scheme] [data-component="markdown"] [data-component="markdown-code"][data-code-kind="shell"] .highlights{
  background:var(--ysy-code-bg) !important;
  border-color:var(--ysy-code-border) !important;
  color:var(--v2-text-text-base) !important;
}
html[data-color-scheme] [data-component="markdown"] [data-slot="markdown-code-toolbar"]{
  --markdown-code-background:var(--ysy-code-toolbar-bg) !important;
  top:6px !important;
  inset-inline-end:6px !important;
}
html[data-color-scheme] [data-component="markdown"] [data-slot="markdown-code-toolbar"] button{
  color:var(--v2-text-text-muted) !important;
  border-radius:6px !important;
}
html[data-color-scheme] [data-component="markdown"] [data-slot="markdown-code-toolbar"] button:hover{
  color:var(--v2-text-text-base) !important;
  background:var(--v2-overlay-simple-overlay-hover) !important;
}

/* citacao */
html[data-color-scheme] [data-component="markdown"] blockquote{
  border-inline-start:3px solid var(--v2-text-text-accent) !important;
  background:var(--ysy-quote-bg) !important;
  color:var(--v2-text-text-muted) !important;
  margin:14px 0 !important;
  padding:10px 14px !important;
  border-start-end-radius:10px;
  border-end-end-radius:10px;
  font-style:normal !important;
}
html[data-color-scheme] [data-component="markdown"] blockquote p:last-child{
  margin-bottom:0 !important;
}

/* tabelas */
html[data-color-scheme] [data-component="markdown"] [data-component="markdown-table"]{
  background:var(--ysy-table-bg) !important;
  box-shadow:inset 0 0 0 1px var(--v2-border-border-base),var(--ysy-table-shadow) !important;
  border-radius:12px !important;
  margin:14px 0 18px !important;
  padding:0 !important;
  overflow-x:auto;
}
html[data-color-scheme] [data-component="markdown"] table{
  font-size:12.5px !important;
  border-collapse:separate !important;
  border-spacing:0 !important;
  width:100%;
}
html[data-color-scheme] [data-component="markdown"] thead{
  background:var(--ysy-table-head) !important;
}
html[data-color-scheme] [data-component="markdown"] tbody{
  background:transparent !important;
  box-shadow:none !important;
  border-radius:0 !important;
}
html[data-color-scheme] [data-component="markdown"] th{
  text-align:start;
  padding:9px 12px !important;
  font-weight:650 !important;
  color:var(--v2-text-text-base) !important;
  border-bottom:1px solid var(--v2-border-border-base) !important;
  white-space:nowrap;
}
html[data-color-scheme] [data-component="markdown"] td{
  padding:8px 12px !important;
  color:var(--v2-text-text-base) !important;
  border-bottom:1px solid var(--v2-border-border-muted) !important;
  vertical-align:top;
}
html[data-color-scheme] [data-component="markdown"] tbody tr:last-child td{
  border-bottom:none !important;
}
html[data-color-scheme] [data-component="markdown"] tbody tr:nth-child(even) td{
  background:var(--ysy-table-row);
}

/* ferramentas (cards de tool no chat) */
html[data-color-scheme] [data-slot="session-turn-assistant-content"]>[data-component="tool-part-wrapper"]>[data-component="collapsible"]{
  background:var(--ysy-tool-bg) !important;
  border:1px solid var(--v2-border-border-muted) !important;
  border-radius:10px !important;
  padding:1px 8px !important;
  transition:background-color .15s ease,border-color .15s ease;
}
html[data-color-scheme] [data-slot="session-turn-assistant-content"]>[data-component="tool-part-wrapper"]>[data-component="collapsible"]:hover{
  background:var(--ysy-tool-bg-hover) !important;
  border-color:var(--v2-border-border-base) !important;
}
html[data-color-scheme] [data-component="tool-trigger"] [data-slot="basic-tool-tool-title"]{
  font-weight:560;
  letter-spacing:-.005em;
}
/* saida de ferramenta: sem card de codigo por dentro */
html[data-color-scheme] [data-component="tool-output"] [data-component="markdown"] pre,
html[data-color-scheme] [data-component="tool-output"] pre{
  margin:0 !important;
  padding:0 !important;
  background:transparent !important;
  border:none !important;
  border-radius:0 !important;
  box-shadow:none !important;
}

/* composer / prompt */
html[data-color-scheme] [data-component="session-composer-dock"]{
  background:var(--v2-background-bg-base) !important;
}
html[data-color-scheme] [data-component="composer"]{
  position:relative !important;
  background:var(--ysy-composer-bg) !important;
  border:1px solid var(--v2-border-border-base) !important;
  border-radius:16px !important;
  box-shadow:var(--ysy-composer-shadow) !important;
  transition:border-color .16s ease,background .16s ease;
}
/* Foco em camada propria: anima so a opacidade do pseudo-elemento, sem
   repintar o box-shadow inteiro a cada quadro. */
html[data-color-scheme] [data-component="composer"]::after{
  content:"";
  position:absolute;
  inset:0;
  border-radius:inherit;
  box-shadow:var(--ysy-composer-focus-ring);
  opacity:0;
  pointer-events:none;
  transition:opacity .16s ease;
}
html[data-color-scheme] [data-component="composer"]:focus-within{
  border-color:var(--ysy-composer-focus-border) !important;
}
html[data-color-scheme] [data-component="composer"]:focus-within::after{
  opacity:1;
}
html[data-motion="reduce"][data-color-scheme] [data-component="composer"],
html[data-motion="reduce"][data-color-scheme] [data-component="composer"]::after{
  transition:none !important;
}
html[data-color-scheme] [data-component="composer-editor"]{
  font-size:14px !important;
  line-height:1.55 !important;
  caret-color:var(--v2-text-text-accent) !important;
}
html[data-color-scheme] [data-action="composer-submit"][data-variant="submit"]{
  background:var(--ysy-submit-bg) !important;
  color:var(--ysy-submit-fg) !important;
  border:1px solid transparent !important;
  box-shadow:var(--ysy-submit-shadow) !important;
  transition:transform .12s ease,filter .12s ease,opacity .12s ease;
}
html[data-color-scheme] [data-action="composer-submit"][data-variant="submit"]:hover{
  filter:brightness(1.06);
}
html[data-color-scheme] [data-action="composer-submit"][data-variant="submit"]:active{
  transform:scale(.96);
}
html[data-color-scheme] [data-action="composer-submit"][data-variant="submit"]:disabled{
  opacity:.45 !important;
  filter:saturate(.5);
  box-shadow:none !important;
}

/* ---------- pill Ysy no header ---------- */
#ysy-pill{display:inline-flex;align-items:center;gap:6px;height:26px;padding:0 9px 0 6px;margin:0 2px 0 2px;border-radius:999px;border:1px solid var(--ysy-brand-border);background:var(--ysy-brand-bg);color:var(--v2-text-text-base,#e6edf3);font-family:"Inter Ysy",Inter,system-ui,sans-serif;font-size:12px;font-weight:650;letter-spacing:.1px;line-height:1;flex:0 0 auto;position:relative;z-index:21;cursor:pointer;user-select:none;-webkit-user-select:none;-webkit-tap-highlight-color:transparent;outline:none;box-shadow:var(--ysy-brand-shadow);transition:transform .12s ease,background .12s ease,border-color .12s ease;-webkit-app-region:no-drag;app-region:no-drag}
#ysy-pill:hover{background:var(--v2-background-bg-layer-03,#1f262d);border-color:var(--v2-border-border-strong,#3a4650)}
#ysy-pill:active{transform:scale(.95)}
#ysy-pill:focus-visible{outline:2px solid var(--v2-border-border-focus,#5eead4);outline-offset:2px}
#ysy-pill svg{width:16px;height:16px;display:block;flex:0 0 auto}
#ysy-pill .ysy-dot{width:7px;height:7px;border-radius:50%;background:#4ade80;box-shadow:0 0 0 2px rgba(74,222,128,.16);flex:0 0 auto}
#ysy-pill[data-server="0"] .ysy-dot{background:#f87171;box-shadow:0 0 0 2px rgba(248,113,113,.16)}
#ysy-pill[data-auto-jb="1"]::after{content:"";position:absolute;top:-3px;right:-1px;width:6px;height:6px;border-radius:50%;background:var(--v2-text-text-accent,#5eead4);box-shadow:0 0 0 2px var(--v2-background-bg-deep,#07090b)}
#ysy-pill.ysy-abs{position:absolute;right:8px;top:50%;transform:translateY(-50%);z-index:60}

/* ================= YsyCode: polimento v2 ================= */

/* ---------- selecao + scrollbars ---------- */
html[data-color-scheme] ::selection,
html[data-color-scheme]::selection{background:var(--ysy-select-bg);color:inherit}
html[data-color-scheme] ::-webkit-scrollbar{width:6px;height:6px}
html[data-color-scheme] ::-webkit-scrollbar-track{background:transparent}
html[data-color-scheme] ::-webkit-scrollbar-thumb{
  background:var(--ysy-scroll-thumb);border-radius:999px;
  border:1px solid transparent;background-clip:padding-box;
}
html[data-color-scheme] ::-webkit-scrollbar-thumb:hover,
html[data-color-scheme] ::-webkit-scrollbar-thumb:active{
  background:var(--ysy-scroll-thumb-hover);background-clip:padding-box;
}
html[data-color-scheme] ::-webkit-scrollbar-corner{background:transparent}
html[data-color-scheme]{scrollbar-width:thin;scrollbar-color:var(--ysy-scroll-thumb) transparent}
html[data-color-scheme] .no-scrollbar::-webkit-scrollbar{display:none!important}
html[data-color-scheme] .no-scrollbar{scrollbar-width:none}
/* chat: o upstream esconde a barra; aqui volta fina e teal */
html[data-color-scheme] [data-component="session-turn"] [data-slot="session-turn-content"]{
  scrollbar-width:thin !important;
  scrollbar-color:var(--ysy-scroll-thumb) transparent !important;
}
html[data-color-scheme] [data-component="session-turn"] [data-slot="session-turn-content"]::-webkit-scrollbar{
  display:block !important;width:6px !important;height:6px !important;
}
html[data-color-scheme] [data-component="session-turn"] [data-slot="session-turn-content"]::-webkit-scrollbar-thumb{
  background:var(--ysy-scroll-thumb) !important;border-radius:999px !important;
  border:1px solid transparent !important;background-clip:padding-box !important;
}
html[data-color-scheme] [data-component="session-turn"] [data-slot="session-turn-content"]::-webkit-scrollbar-thumb:hover{
  background:var(--ysy-scroll-thumb-hover) !important;background-clip:padding-box !important;
}
html[data-color-scheme] [data-component="markdown"] pre,
html[data-color-scheme] [data-component="markdown"] [data-component="markdown-code"] .highlights,
html[data-color-scheme] [data-component="tool-output"][data-scrollable],
html[data-color-scheme] [data-component="apply-patch-file-diff"]{
  scrollbar-width:thin !important;
  scrollbar-color:var(--ysy-scroll-thumb) transparent !important;
}
html[data-color-scheme] [data-component="markdown"] pre::-webkit-scrollbar,
html[data-color-scheme] [data-component="markdown"] [data-component="markdown-code"] .highlights::-webkit-scrollbar,
html[data-color-scheme] [data-component="tool-output"][data-scrollable]::-webkit-scrollbar,
html[data-color-scheme] [data-component="apply-patch-file-diff"]::-webkit-scrollbar{
  display:block !important;width:5px !important;height:5px !important;
}
html[data-color-scheme] [data-component="markdown"] pre::-webkit-scrollbar-thumb,
html[data-color-scheme] [data-component="markdown"] [data-component="markdown-code"] .highlights::-webkit-scrollbar-thumb,
html[data-color-scheme] [data-component="tool-output"][data-scrollable]::-webkit-scrollbar-thumb,
html[data-color-scheme] [data-component="apply-patch-file-diff"]::-webkit-scrollbar-thumb{
  background:var(--ysy-scroll-thumb) !important;border-radius:999px !important;
  border:1px solid transparent !important;background-clip:padding-box !important;
}
/* sidebar (ScrollView proprio do app): polegar custom fino teal */
html[data-color-scheme] .scroll-view__viewport::-webkit-scrollbar{display:none !important}
html[data-color-scheme] .scroll-view__thumb[data-orientation="vertical"]{width:12px}
html[data-color-scheme] .scroll-view__thumb[data-orientation="vertical"]::after{
  background:var(--ysy-scroll-thumb) !important;width:3px !important;border-radius:999px !important;
  transition:background-color .15s ease,width .15s ease !important;
}
html[data-color-scheme] .scroll-view__thumb[data-orientation="vertical"]:hover::after,
html[data-color-scheme] .scroll-view__thumb[data-orientation="vertical"][data-dragging="true"]::after{
  background:var(--ysy-scroll-thumb-hover) !important;width:4px !important;
}

/* ---------- Paper claro: fundo e cartoes ---------- */
html[data-color-scheme="light"] [data-component="new-session"],
html[data-color-scheme="light"] [data-slot="session-chat-panel"]{
  background-color:var(--v2-background-bg-base) !important;
  background-image:none !important;
}
html[data-color-scheme="light"] .ysy-hero-mark img{
  box-shadow:0 14px 32px rgba(13,20,18,.16),0 0 0 1px rgba(13,148,136,.18),0 0 28px rgba(20,184,166,.18) !important;
}
html[data-color-scheme="light"] .ysy-suggestion,
html[data-color-scheme="light"] [data-component="attachment-card"]{
  box-shadow:0 4px 14px rgba(13,20,18,.06) !important;
}
html[data-color-scheme="light"] .ysy-suggestion:hover{
  box-shadow:0 8px 20px rgba(13,148,136,.12) !important;
}

/* ---------- empty state com identidade Ysy ---------- */
@keyframes ysyHeroIn{from{opacity:0;transform:translateY(8px)}to{opacity:1;transform:none}}
[data-component="new-session"]{position:relative}
[data-component="new-session-wordmark"]{display:none!important}
[data-component="new-session"]>div.absolute.inset-x-0{transition:top .28s cubic-bezier(.2,.7,.2,1)}
[data-component="new-session"].ysy-has-hero>div.absolute.inset-x-0{top:11% !important}
@media (max-height:640px){
  [data-component="new-session"].ysy-has-hero>div.absolute.inset-x-0{top:5% !important}
}
@media (max-height:520px){
  .ysy-empty-sub{display:none!important}
  .ysy-hero-mark{width:56px!important;height:56px!important}
  .ysy-hero-mark img{width:48px!important;height:48px!important;border-radius:14px!important}
  .ysy-empty-title{font-size:19px!important}
}
#ysy-empty-hero{
  display:flex;flex-direction:column;align-items:center;text-align:center;
  gap:7px;margin:0 auto 14px;padding:0 6px;max-width:560px;width:100%;
  pointer-events:auto;
}
.ysy-hero-mark{position:relative;width:78px;height:78px;display:flex;align-items:center;justify-content:center;margin-bottom:2px}
.ysy-hero-mark::before{display:none!important}
.ysy-hero-mark img{
  position:relative;width:66px;height:66px;border-radius:19px;display:block;
  box-shadow:0 12px 32px rgba(0,0,0,.34),0 0 0 1px rgba(94,234,212,.18),0 0 24px rgba(94,234,212,.18);
}
.ysy-empty-eyebrow{
  font-size:10.5px;font-weight:650;letter-spacing:.16em;text-transform:uppercase;
  color:var(--v2-text-text-accent);line-height:1.2;
}
.ysy-empty-title{
  margin:0;font-size:23px;line-height:1.2;font-weight:680;letter-spacing:-.02em;
  color:var(--v2-text-text-base);
}
.ysy-empty-title em{font-style:normal;color:var(--v2-text-text-accent)}
.ysy-empty-sub{margin:0;font-size:12.5px;line-height:1.5;color:var(--v2-text-text-muted)}
.ysy-suggestions{display:flex;flex-wrap:wrap;justify-content:center;gap:8px;margin-top:6px;max-width:520px}
.ysy-suggestion{
  display:inline-flex;align-items:center;gap:6px;height:34px;padding:0 13px 0 10px;
  border-radius:999px;border:1px solid var(--v2-border-border-base);
  background:var(--ysy-suggestion-bg);color:var(--v2-text-text-base);
  font-family:var(--font-family-sans);font-size:12.5px;font-weight:560;letter-spacing:-.005em;
  cursor:pointer;-webkit-tap-highlight-color:transparent;box-shadow:0 4px 14px rgba(0,0,0,.14);
  transition:transform .15s ease,border-color .15s ease,background .15s ease,color .15s ease,box-shadow .15s ease;
}
.ysy-suggestion svg{width:14px;height:14px;color:var(--v2-text-text-accent);flex:0 0 auto;display:block}
.ysy-suggestion:hover{
  background:var(--ysy-suggestion-hover);border-color:var(--v2-border-border-focus);
  color:var(--v2-text-text-accent);transform:translateY(-1px);
  box-shadow:0 8px 20px rgba(20,184,166,.16);
}
.ysy-suggestion:active{transform:scale(.96)}

/* ---------- mensagens com vida ---------- */
[data-slot="session-turn-message-container"][data-ysy-assistant="1"]{position:relative;padding-left:38px}
.ysy-avatar{
  position:absolute;left:0;top:1px;width:28px;height:28px;border-radius:9px;
  background:#0b0d10;border:1px solid var(--ysy-avatar-border);
  color:var(--ysy-avatar-fg);display:inline-flex;align-items:center;justify-content:center;
  box-shadow:0 0 0 1px rgba(94,234,212,.10),0 0 16px rgba(20,184,166,.24),0 1px 0 rgba(255,255,255,.08) inset,0 4px 12px rgba(0,0,0,.20);
  overflow:hidden;z-index:1;pointer-events:none;user-select:none;-webkit-user-select:none;
}
.ysy-avatar img{width:100%;height:100%;display:block;object-fit:cover;border-radius:8px}
.ysy-avatar svg{width:16px;height:16px;display:block}
[data-slot="session-turn-thinking"],
[data-slot="session-turn-thinking"] [role="status"]{
  color:var(--v2-text-text-muted) !important;
  background:none !important;
  -webkit-text-fill-color:currentColor !important;
  font-weight:560;
}
[data-slot="session-turn-thinking"] [data-component="spinner"]{
  color:var(--v2-text-text-accent)!important;-webkit-text-fill-color:initial!important;
  background:none!important;
}
[data-component="session-working"],
[data-slot="session-turn-thinking-row"] [data-component="text-shimmer"]{color:var(--v2-text-text-accent)!important;font-weight:600}
[data-component="session-working"] [data-component="text-shimmer"],
[data-slot="session-turn-thinking-row"] [data-component="text-shimmer"]{
  --text-shimmer-base-color:var(--v2-text-text-muted);
  --text-shimmer-peak-color:var(--ysy-shimmer-peak);
  font-weight:600;
}
[data-slot="session-turn-thinking-row"] [data-slot="session-turn-thinking-row-icon"],
[data-slot="session-turn-thinking-row"] svg{color:var(--v2-text-text-accent)!important}

/* copiar codigo */
html[data-color-scheme] [data-component="markdown"] [data-slot="markdown-copy-button"]{
  opacity:.88 !important;top:8px !important;inset-inline-end:8px !important;
  display:inline-flex;align-items:center;justify-content:center;gap:4px;
  height:26px;min-width:26px;padding:0 8px;border-radius:8px !important;
  border:1px solid var(--ysy-code-border) !important;
  background:var(--ysy-code-toolbar-bg) !important;color:var(--v2-text-text-muted) !important;
  box-shadow:0 2px 8px rgba(0,0,0,.14);
  transition:transform .12s ease,color .15s ease,border-color .15s ease,background .15s ease,opacity .15s ease;
}
html[data-color-scheme] [data-component="markdown"] [data-slot="markdown-copy-button"]:hover{
  color:var(--v2-text-text-accent) !important;border-color:var(--ysy-chip-border) !important;
  background:var(--ysy-chip-bg) !important;transform:translateY(-1px);opacity:1 !important;
}
html[data-color-scheme] [data-component="markdown"] [data-slot="markdown-copy-button"]:active{transform:scale(.94)}
html[data-color-scheme] [data-component="markdown"] [data-slot="markdown-copy-button"][data-copied="true"]{
  color:var(--ysy-ok-fg) !important;border-color:var(--ysy-ok-border) !important;
  background:var(--ysy-ok-bg) !important;opacity:1 !important;
}
html[data-color-scheme] [data-component="markdown"] [data-slot="markdown-code-actions"]{inset-inline-end:42px !important;top:8px !important}

/* ---------- tool cards, status e diffs ---------- */
[data-component="tool-part-wrapper"]{position:relative}
.ysy-tool-chip{
  flex:0 0 auto;display:inline-flex;align-items:center;justify-content:center;
  width:24px;height:24px;border-radius:8px;
  background:var(--ysy-chip-bg);border:1px solid var(--ysy-chip-border);
  color:var(--ysy-chip-fg);box-shadow:0 1px 0 rgba(255,255,255,.05) inset;
  transition:background .15s ease,border-color .15s ease,color .15s ease;
}
.ysy-tool-chip svg{
  width:14px;height:14px;display:block;fill:none;stroke:currentColor;
  stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round;
}
[data-ysy-tool="edit"] .ysy-tool-chip,[data-ysy-tool="write"] .ysy-tool-chip{background:rgba(56,189,248,.12);border-color:rgba(56,189,248,.22);color:#38bdf8}
[data-ysy-tool="bash"] .ysy-tool-chip{background:rgba(251,191,36,.12);border-color:rgba(251,191,36,.22);color:#fbbf24}
[data-ysy-tool="web"] .ysy-tool-chip{background:rgba(167,139,250,.12);border-color:rgba(167,139,250,.22);color:#a78bfa}
[data-ysy-tool="search"] .ysy-tool-chip{background:rgba(94,234,212,.12);border-color:rgba(94,234,212,.22);color:#2dd4bf}
[data-ysy-tool="patch"] .ysy-tool-chip{background:rgba(74,222,128,.12);border-color:rgba(74,222,128,.22);color:#4ade80}
[data-ysy-tool="agent"] .ysy-tool-chip{background:rgba(244,114,182,.12);border-color:rgba(244,114,182,.22);color:#f472b6}
[data-ysy-tool] [data-slot="basic-tool-tool-indicator"]{display:none!important}
.ysy-tool-status{
  margin-left:6px;flex:0 0 auto;display:inline-flex;align-items:center;gap:4px;
  height:20px;padding:0 7px;border-radius:999px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;
  font-family:var(--font-family-sans);font-size:10.5px;font-weight:650;letter-spacing:.01em;
  line-height:1;border:1px solid transparent;text-transform:lowercase;
}
.ysy-tool-status[data-state="done"]{background:var(--ysy-ok-bg);color:var(--ysy-ok-fg);border-color:var(--ysy-ok-border)}
.ysy-tool-status[data-state="running"]{background:var(--ysy-warn-bg);color:var(--ysy-warn-fg);border-color:var(--ysy-warn-border)}
.ysy-tool-status[data-state="error"]{background:var(--ysy-err-bg);color:var(--ysy-err-fg);border-color:var(--ysy-err-border)}
.ysy-tool-status[data-state="running"]::before{
  content:"";width:5px;height:5px;border-radius:50%;background:currentColor;opacity:.85;
}
[data-slot="tool-error-card-summary"]{color:var(--ysy-err-fg)!important;font-weight:600}
[data-slot="tool-error-card-content"]{
  background:var(--ysy-err-bg)!important;border:1px solid var(--ysy-err-border)!important;
  border-radius:10px!important;color:var(--ysy-err-fg)!important;
}
[data-component="diff-changes"]{display:inline-flex;align-items:center;gap:4px;flex:0 0 auto}
[data-slot="diff-changes-additions"],[data-slot="diff-changes-deletions"]{
  display:inline-flex;align-items:center;justify-content:center;height:20px;padding:0 6px;
  border-radius:6px;font-family:var(--font-family-mono);font-size:11px;font-weight:650;
  line-height:1;letter-spacing:-.01em;
}
[data-slot="diff-changes-additions"]{background:var(--ysy-diff-add-bg);color:var(--ysy-diff-add-fg)}
[data-slot="diff-changes-deletions"]{background:var(--ysy-diff-del-bg);color:var(--ysy-diff-del-fg)}
[data-component="accordion"][data-scope="apply-patch"]{
  border:1px solid var(--v2-border-border-muted)!important;border-radius:12px!important;
  overflow:hidden;background:var(--ysy-tool-bg)!important;
}
[data-component="accordion"][data-scope="apply-patch"] [data-slot="accordion-header"]{background:transparent!important}
[data-component="accordion"][data-scope="apply-patch"] [data-slot="accordion-trigger"]{
  padding:8px 10px!important;border-radius:10px!important;transition:background .15s ease;
}
[data-component="accordion"][data-scope="apply-patch"] [data-slot="accordion-trigger"]:hover{
  background:var(--v2-overlay-simple-overlay-hover)!important;
}
[data-slot="apply-patch-filename"]{
  font-family:var(--font-family-mono)!important;font-size:12px!important;
  font-weight:560!important;color:var(--v2-text-text-base)!important;
}
[data-slot="apply-patch-change"]{
  display:inline-flex;align-items:center;height:20px;padding:0 7px;border-radius:6px;
  font-size:10.5px!important;font-weight:650!important;letter-spacing:.01em;
  background:var(--v2-overlay-simple-overlay-hover);line-height:1;
}
[data-slot="apply-patch-change"][data-type="added"]{background:var(--ysy-diff-add-bg)!important;color:var(--ysy-diff-add-fg)!important}
[data-slot="apply-patch-change"][data-type="removed"]{background:var(--ysy-diff-del-bg)!important;color:var(--ysy-diff-del-fg)!important}
[data-slot="apply-patch-change"][data-type="modified"]{background:var(--ysy-warn-bg)!important;color:var(--ysy-warn-fg)!important}
[data-component="apply-patch-file-diff"],[data-component="diff"]{border-top:1px solid var(--v2-border-border-muted)}
[data-component="apply-patch-file-diff"] [data-line-type="addition"],
[data-component="apply-patch-file-diff"] [data-line-type="added"],
[data-component="diff"] [data-line-type="addition"],
[data-component="diff"] [data-line-type="added"]{background:var(--surface-diff-add-weak)!important}
[data-component="apply-patch-file-diff"] [data-line-type="deletion"],
[data-component="apply-patch-file-diff"] [data-line-type="deleted"],
[data-component="apply-patch-file-diff"] [data-line-type="removal"],
[data-component="diff"] [data-line-type="deletion"],
[data-component="diff"] [data-line-type="deleted"],
[data-component="diff"] [data-line-type="removal"]{background:var(--surface-diff-delete-weak)!important}
[data-slot="session-turn-diffs"]>[data-component="collapsible"],
[data-slot="session-turn-diffs"]>div{
  border-radius:12px!important;
}

/* ---------- sidebar de sessoes ---------- */
[data-component="home-session-row-container"]{
  position:relative;border-radius:10px!important;
  transition:transform .14s ease,background .16s ease;
}
[data-component="home-session-row-container"] [data-component="home-session-row"]{
  border-radius:10px!important;
  transition:background-color .16s ease,color .16s ease,box-shadow .16s ease,transform .12s ease;
}
[data-component="home-session-row-container"]:hover [data-component="home-session-row"]{
  background:var(--v2-overlay-simple-overlay-hover)!important;color:var(--v2-text-text-base)!important;
}
[data-component="home-session-row-container"] [data-component="home-session-row"]:active{transform:scale(.985)}
[data-component="home-session-row-container"][data-ysy-active="1"] [data-component="home-session-row"]{
  background:linear-gradient(90deg,rgba(20,184,166,.20),rgba(20,184,166,.06) 70%,transparent)!important;
  color:var(--v2-text-text-base)!important;box-shadow:inset 0 0 0 1px rgba(94,234,212,.16);
}
[data-component="home-session-row-container"][data-ysy-active="1"]::before{
  content:"";position:absolute;left:2px;top:7px;bottom:7px;width:3px;border-radius:999px;
  background:linear-gradient(180deg,#5eead4,#14b8a6);
  box-shadow:0 0 10px rgba(94,234,212,.45);z-index:2;pointer-events:none;
}
[data-component="home-session-row-container"][data-ysy-active="1"] [data-component="home-session-title"]{
  font-weight:620;color:var(--v2-text-text-base);
}
[data-component="home-project-row"][data-selected]{
  background:linear-gradient(90deg,rgba(20,184,166,.16),rgba(20,184,166,.04))!important;
  color:var(--v2-text-text-base)!important;border-radius:10px;
}
[data-titlebar-tab]{
  position:relative;border-radius:8px!important;
  transition:background .16s ease,color .16s ease,box-shadow .16s ease;
}
[data-titlebar-tab]:hover{background:var(--v2-overlay-simple-overlay-hover)!important}
[data-titlebar-tab][data-active]:not([data-active="false"]),
[data-titlebar-tab][data-state="pressed"]{
  background:linear-gradient(90deg,rgba(20,184,166,.20),rgba(20,184,166,.05))!important;
  box-shadow:inset 0 0 0 1px rgba(94,234,212,.14);
}
[data-titlebar-tab][data-active]:not([data-active="false"])::before,
[data-titlebar-tab][data-state="pressed"]::before{
  content:"";position:absolute;left:0;top:5px;bottom:5px;width:3px;border-radius:999px;
  background:linear-gradient(180deg,#5eead4,#14b8a6);box-shadow:0 0 8px rgba(94,234,212,.4);
  z-index:2;pointer-events:none;
}

/* ---------- composer flutuante em vidro ---------- */
html[data-color-scheme] [data-component="composer"]{
  background:var(--ysy-glass-bg)!important;
  border:1px solid var(--ysy-glass-border)!important;
  border-radius:18px!important;
  box-shadow:var(--ysy-composer-shadow),0 0 0 1px rgba(94,234,212,.04),0 18px 40px -18px rgba(20,184,166,.25)!important;
}
html[data-color-scheme] [data-component="session-composer-dock"]{
  background:linear-gradient(to top,var(--v2-background-bg-base) 58%,transparent)!important;
}
html[data-color-scheme] [data-action="composer-model"]{
  height:28px!important;padding:0 10px!important;border-radius:999px!important;
  background:var(--ysy-chip-bg)!important;border:1px solid var(--ysy-chip-border)!important;
  color:var(--v2-text-text-base)!important;font-weight:560!important;font-size:12px!important;
  gap:5px;box-shadow:0 1px 0 rgba(255,255,255,.05) inset;
  transition:transform .12s ease,background .15s ease,border-color .15s ease;
}
html[data-color-scheme] [data-action="composer-model"]:hover,
html[data-color-scheme] [data-action="composer-agent"]:hover{
  border-color:var(--v2-border-border-focus)!important;transform:translateY(-1px);
}
html[data-color-scheme] [data-action="composer-model"]:active,
html[data-color-scheme] [data-action="composer-agent"]:active{transform:scale(.96)}
html[data-color-scheme] [data-action="composer-model"] svg,
html[data-color-scheme] [data-action="composer-agent"] svg{color:var(--v2-text-text-accent)}
html[data-color-scheme] [data-action="composer-agent"]{
  height:28px!important;padding:0 10px!important;border-radius:999px!important;
  background:var(--ysy-chip-bg)!important;border:1px solid var(--ysy-chip-border)!important;
  color:var(--v2-text-text-base)!important;font-weight:560!important;font-size:12px!important;
  gap:5px;box-shadow:0 1px 0 rgba(255,255,255,.05) inset;
  transition:transform .12s ease,background .15s ease,border-color .15s ease;
}
html[data-color-scheme] [data-action="composer-attach"]{
  border-radius:999px!important;transition:transform .12s ease,background .15s ease,color .15s ease;
}
html[data-color-scheme] [data-action="composer-attach"]:hover{
  color:var(--v2-text-text-accent)!important;background:var(--ysy-chip-bg)!important;transform:scale(1.06);
}
html[data-color-scheme] [data-action="composer-attach"]:active{transform:scale(.92)}
html[data-color-scheme] [data-slot="composer-controls"] button{
  transition:transform .12s ease,background .15s ease,color .15s ease;
}
html[data-color-scheme] [data-component="composer-attachments"]{padding-top:2px}
html[data-color-scheme] [data-component="attachment-card"]{
  display:inline-flex;align-items:center;gap:8px;max-width:220px;min-height:36px;
  padding:7px 11px 7px 10px!important;border-radius:12px!important;
  background:var(--ysy-suggestion-bg)!important;border:1px solid var(--v2-border-border-base)!important;
  color:var(--v2-text-text-base)!important;box-shadow:0 4px 14px rgba(0,0,0,.14);
  transition:transform .14s ease,border-color .15s ease,background .15s ease;
}
html[data-color-scheme] [data-component="attachment-card"]:hover{
  background:var(--ysy-suggestion-hover)!important;border-color:var(--ysy-chip-border)!important;
  transform:translateY(-1px);
}
html[data-color-scheme] [data-slot="attachment-card-title"]{
  font-size:12px!important;font-weight:580!important;color:var(--v2-text-text-base)!important;
  overflow:hidden;text-overflow:ellipsis;white-space:nowrap;
}
html[data-color-scheme] [data-slot="attachment-card-subtitle"]{
  font-size:10.5px!important;color:var(--v2-text-text-muted)!important;
}
html[data-color-scheme] [data-slot="composer-attachments-fade-left"],
html[data-color-scheme] [data-slot="composer-attachments-fade-right"]{display:none!important}
html[data-color-scheme] [data-component="composer-suggestions"]{
  border-radius:14px!important;border:1px solid var(--v2-border-border-base)!important;
  background:var(--ysy-glass-bg)!important;box-shadow:var(--ysy-shadow-soft)!important;
}
html[data-color-scheme] [data-action="composer-submit"][data-variant="submit"]:hover{
  transform:translateY(-1px) scale(1.04);filter:brightness(1.07);
}
html[data-color-scheme] [data-action="composer-submit"][data-variant="submit"]:active{
  transform:scale(.92);
}
html[data-color-scheme] [data-action="composer-submit"][data-variant="submit"][aria-busy="true"]{
  filter:saturate(.92);
}

/* ========== YsyCode: identidade no app inteiro ========== */

/* ---------- titlebar com marca ---------- */
html[data-color-scheme] header[data-slot="titlebar-v2"]{
  position:relative;
  background:var(--ysy-titlebar-bg)!important;
  box-shadow:0 6px 20px rgba(0,0,0,.16),inset 0 -1px 0 var(--v2-border-border-muted)!important;
}
html[data-color-scheme] header[data-slot="titlebar-v2"]::after{
  content:"";position:absolute;left:0;right:0;bottom:0;height:1px;pointer-events:none;
  background:linear-gradient(90deg,transparent,rgba(94,234,212,.55) 18%,rgba(20,184,166,.75) 50%,rgba(94,234,212,.55) 82%,transparent);
  opacity:.75;
}
html[data-color-scheme="light"] header[data-slot="titlebar-v2"]{
  box-shadow:0 4px 16px rgba(13,20,18,.06),inset 0 -1px 0 rgba(13,20,18,.07)!important;
}
html[data-color-scheme="light"] header[data-slot="titlebar-v2"]::after{
  background:linear-gradient(90deg,transparent,rgba(13,148,136,.45) 18%,rgba(15,118,110,.65) 50%,rgba(13,148,136,.45) 82%,transparent);
}
html[data-color-scheme] [data-slot="mobile-tabs-trigger"]{
  color:var(--v2-text-text-base)!important;font-weight:600!important;letter-spacing:-.01em;
}
#ysy-brand{
  display:inline-flex;align-items:center;gap:5px;height:26px;padding:0 8px 0 4px;margin:0 2px;
  border-radius:999px;border:1px solid var(--ysy-brand-border);background:var(--ysy-brand-bg);
  box-shadow:var(--ysy-brand-shadow);flex:0 0 auto;position:relative;z-index:21;
  pointer-events:none;user-select:none;-webkit-user-select:none;
}
#ysy-brand img{
  width:18px;height:18px;border-radius:5px;display:block;flex:0 0 auto;
  box-shadow:0 0 10px rgba(20,184,166,.35);
}
#ysy-brand .ysy-brand-word{
  font-family:"Inter Ysy",Inter,system-ui,sans-serif;font-size:12px;font-weight:720;
  letter-spacing:-.015em;line-height:1;color:var(--v2-text-text-base);white-space:nowrap;
}
#ysy-brand .ysy-brand-word em{font-style:normal;color:var(--v2-text-text-accent)}
#ysy-brand.ysy-brand-abs{position:absolute;right:74px;top:50%;transform:translateY(-50%);z-index:60}
@media (max-width:369px){
  #ysy-brand{padding:0 4px}
  #ysy-brand .ysy-brand-word{display:none}
}

/* ---------- home / lista de sessoes com marca ---------- */
html[data-color-scheme] [data-slot="home-panel"]{
  background-color:var(--v2-background-bg-base)!important;
  background-image:none!important;
  box-shadow:inset 0 0 0 1px var(--v2-border-border-muted),var(--v2-elevation-raised)!important;
}
#ysy-home-brand{
  position:relative;display:flex;align-items:center;gap:12px;
  flex:0 0 auto;align-self:center;width:calc(100% - 20px);max-width:1080px;
  margin:10px 10px 2px;padding:12px 14px;border-radius:16px;overflow:hidden;
  border:1px solid var(--ysy-brand-border);background:var(--ysy-home-card-bg);
  box-shadow:var(--ysy-brand-shadow),0 6px 18px rgba(0,0,0,.18);
}
@media (min-width:600px){
  #ysy-home-brand{gap:14px;width:calc(100% - 32px);margin:14px 16px 4px;padding:15px 18px}
}
#ysy-home-brand::before{display:none!important}
#ysy-home-brand img{
  width:44px;height:44px;border-radius:13px;display:block;flex:0 0 auto;position:relative;
  box-shadow:0 10px 24px rgba(0,0,0,.28),0 0 0 1px rgba(94,234,212,.22),0 0 22px rgba(20,184,166,.25);
}
@media (min-width:600px){
  #ysy-home-brand img{width:54px;height:54px;border-radius:16px}
}
#ysy-home-brand .ysy-hb-copy{min-width:0;flex:1;position:relative}
#ysy-home-brand .ysy-hb-eyebrow{
  font-size:9.5px;font-weight:680;letter-spacing:.16em;text-transform:uppercase;
  color:var(--v2-text-text-accent);line-height:1.2;
}
#ysy-home-brand .ysy-hb-title{
  margin:2px 0 0;font-size:18px;line-height:1.18;font-weight:720;letter-spacing:-.02em;
  color:var(--v2-text-text-base);
}
@media (min-width:600px){
  #ysy-home-brand .ysy-hb-eyebrow{font-size:10px}
  #ysy-home-brand .ysy-hb-title{font-size:21px}
  #ysy-home-brand .ysy-hb-sub{font-size:12.5px}
}
#ysy-home-brand .ysy-hb-title em{font-style:normal;color:var(--v2-text-text-accent)}
#ysy-home-brand .ysy-hb-sub{margin:2px 0 0;font-size:11.5px;line-height:1.42;color:var(--v2-text-text-muted)}
html[data-color-scheme] [data-action="home-new-session"]{
  background:var(--ysy-submit-bg)!important;border:1px solid transparent!important;
  color:var(--ysy-submit-fg)!important;border-radius:999px!important;
  font-weight:660!important;box-shadow:var(--ysy-submit-shadow)!important;
  transition:transform .12s ease,filter .15s ease;
}
html[data-color-scheme] [data-action="home-new-session"]:hover{
  filter:brightness(1.08);transform:translateY(-1px);
}
html[data-color-scheme] [data-action="home-new-session"]:active{transform:scale(.96)}
html[data-color-scheme] [data-component="home-session-row-container"] [data-component="home-session-row"]{
  color:var(--v2-text-text-muted);
}
html[data-color-scheme] [data-component="home-session-row-container"]:hover [data-component="home-session-row"]{
  background:linear-gradient(90deg,rgba(20,184,166,.12),rgba(20,184,166,.03) 75%,transparent)!important;
}
html[data-color-scheme="light"] [data-component="home-session-row-container"]:hover [data-component="home-session-row"]{
  background:linear-gradient(90deg,rgba(13,148,136,.09),rgba(13,148,136,.02) 75%,transparent)!important;
}

/* ---------- drawer mobile com marca ---------- */
html[data-color-scheme] [data-slot="mobile-tabs-drawer"]{
  background:var(--ysy-drawer-bg)!important;
  border-top:1px solid rgba(94,234,212,.22);
  border-radius:18px 18px 0 0;
}
#ysy-drawer-brand{
  display:flex;align-items:center;gap:10px;padding:2px 2px 10px;margin-bottom:10px;
  border-bottom:1px solid var(--v2-border-border-muted);
}
#ysy-drawer-brand img{
  width:30px;height:30px;border-radius:9px;display:block;flex:0 0 auto;
  box-shadow:0 0 0 1px rgba(94,234,212,.20),0 0 16px rgba(20,184,166,.24);
}
#ysy-drawer-brand .ysy-db-copy{min-width:0;flex:1}
#ysy-drawer-brand .ysy-db-title{
  font-family:"Inter Ysy",Inter,system-ui,sans-serif;font-size:14px;font-weight:720;
  letter-spacing:-.015em;line-height:1.2;color:var(--v2-text-text-base);
}
#ysy-drawer-brand .ysy-db-title em{font-style:normal;color:var(--v2-text-text-accent)}
#ysy-drawer-brand .ysy-db-sub{font-size:11px;line-height:1.3;color:var(--v2-text-text-muted);margin-top:1px}
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] button{
  border-radius:10px!important;
}
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-action="mobile-tabs-new-session"]{
  background:var(--ysy-submit-bg)!important;color:var(--ysy-submit-fg)!important;
  font-weight:650!important;box-shadow:var(--ysy-submit-shadow);
}
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-action="mobile-tabs-home"],
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-action="mobile-tabs-settings"],
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-action="mobile-tabs-help"]{
  color:var(--v2-text-text-muted)!important;transition:background .15s ease,color .15s ease;
}
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-action="mobile-tabs-home"]:hover,
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-action="mobile-tabs-settings"]:hover,
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-action="mobile-tabs-help"]:hover,
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-action="mobile-tabs-home"][data-state="pressed"],
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-action="mobile-tabs-home"][aria-current="page"]{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-titlebar-tab-action]{
  border-radius:10px!important;
}
html[data-color-scheme] [data-slot="mobile-tabs-drawer"] [data-titlebar-tab-action]:hover{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-base)!important;
}

/* ---------- sessao / chat com marca ---------- */
html[data-color-scheme] [data-slot="session-chat-panel"]{
  background-color:var(--v2-background-bg-base)!important;
  box-shadow:inset 0 0 0 1px var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-session-title] > div{
  background:var(--ysy-session-header-bg)!important;
  box-shadow:inset 0 -1px 0 var(--ysy-chip-border),0 1px 0 rgba(94,234,212,.06);
}
html[data-color-scheme] [data-session-title] [data-slot="session-location-trigger"]{
  color:var(--v2-text-text-muted);border-radius:8px!important;
}
html[data-color-scheme] [data-session-title] [data-slot="session-location-trigger"]:hover{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme="light"] [data-session-title] > div{
  box-shadow:inset 0 -1px 0 rgba(13,148,136,.16),0 1px 0 rgba(13,148,136,.04);
}

/* ---------- marca na sessao + composer ---------- */
.ysy-session-brand{
  display:inline-flex;align-items:center;gap:5px;height:26px;padding:0 7px 0 4px;
  margin:0 4px 0 2px;border-radius:999px;flex:0 0 auto;pointer-events:none;
  border:1px solid var(--ysy-brand-border);background:var(--ysy-brand-bg);
  box-shadow:var(--ysy-brand-shadow);user-select:none;-webkit-user-select:none;
}
.ysy-session-brand img{
  width:18px;height:18px;border-radius:5px;display:block;flex:0 0 auto;
  box-shadow:0 0 10px rgba(20,184,166,.34);
}
.ysy-session-brand .ysy-sb-word{
  font-family:"Inter Ysy",Inter,system-ui,sans-serif;font-size:11.5px;font-weight:720;
  letter-spacing:-.01em;line-height:1;color:var(--v2-text-text-base);white-space:nowrap;
}
.ysy-session-brand .ysy-sb-word em{font-style:normal;color:var(--v2-text-text-accent)}
@media (max-width:560px){
  .ysy-session-brand{width:26px;padding:0;justify-content:center;margin:0 3px 0 0}
  .ysy-session-brand .ysy-sb-word{display:none}
}
html[data-color-scheme] [data-component="composer"]{position:relative}
html[data-color-scheme] [data-component="composer"]::before{
  content:"";position:absolute;left:16px;right:16px;top:0;height:1.5px;border-radius:999px;
  background:linear-gradient(90deg,transparent,rgba(94,234,212,.62) 18%,rgba(20,184,166,.86) 50%,rgba(94,234,212,.62) 82%,transparent);
  opacity:.62;pointer-events:none;z-index:2;
}
html[data-color-scheme] [data-component="composer"]:focus-within::before{opacity:1}
html[data-color-scheme="light"] [data-component="composer"]::before{
  background:linear-gradient(90deg,transparent,rgba(13,148,136,.42) 18%,rgba(15,118,110,.72) 50%,rgba(13,148,136,.42) 82%,transparent);
  opacity:.58;
}
html[data-color-scheme="light"] [data-component="composer"]:focus-within::before{opacity:.95}

/* ---------- light paper: identidade ---------- */
html[data-color-scheme="light"] .ysy-avatar{
  box-shadow:0 0 0 1px rgba(13,148,136,.16),0 0 14px rgba(20,184,166,.20),0 4px 12px rgba(13,20,18,.14)!important;
}
html[data-color-scheme="light"] #ysy-home-brand{
  box-shadow:0 6px 18px rgba(13,148,136,.12),inset 0 1px 0 #ffffff!important;
}
html[data-color-scheme="light"] #ysy-home-brand::before{
  background:radial-gradient(circle,rgba(20,184,166,.16),transparent 68%);
}
html[data-color-scheme="light"] [data-slot="mobile-tabs-drawer"]{
  border-top-color:rgba(13,148,136,.22)!important;
}

/* ---------- light paper: ajustes finos ---------- */
html[data-color-scheme="light"] [data-component="composer"]{
  box-shadow:0 1px 0 #fff inset,0 14px 34px -18px rgba(15,118,110,.28),0 10px 28px rgba(13,20,18,.09)!important;
}
html[data-color-scheme="light"] [data-component="markdown"] [data-component="markdown-code"],
html[data-color-scheme="light"] [data-component="markdown"] pre{
  box-shadow:0 1px 0 #fff inset,0 8px 22px rgba(13,20,18,.05)!important;
}
html[data-color-scheme="light"] [data-component="tool-trigger"] [data-slot="basic-tool-tool-title"]{
  color:var(--v2-text-text-base);
}
html[data-color-scheme="light"] [data-ysy-tool="edit"] .ysy-tool-chip,
html[data-color-scheme="light"] [data-ysy-tool="write"] .ysy-tool-chip{background:rgba(2,132,199,.10);border-color:rgba(2,132,199,.20);color:#0284c7}
html[data-color-scheme="light"] [data-ysy-tool="bash"] .ysy-tool-chip{background:rgba(180,83,9,.10);border-color:rgba(180,83,9,.20);color:#b45309}
html[data-color-scheme="light"] [data-ysy-tool="web"] .ysy-tool-chip{background:rgba(124,58,237,.10);border-color:rgba(124,58,237,.20);color:#7c3aed}
html[data-color-scheme="light"] [data-ysy-tool="search"] .ysy-tool-chip{background:rgba(15,118,110,.10);border-color:rgba(15,118,110,.20);color:#0f766e}
html[data-color-scheme="light"] [data-ysy-tool="patch"] .ysy-tool-chip{background:rgba(21,128,61,.10);border-color:rgba(21,128,61,.20);color:#15803d}
html[data-color-scheme="light"] [data-ysy-tool="agent"] .ysy-tool-chip{background:rgba(190,24,93,.10);border-color:rgba(190,24,93,.20);color:#be185d}
html[data-color-scheme="light"] [data-component="accordion"][data-scope="apply-patch"]{
  background:rgba(255,255,255,.72)!important;
  box-shadow:0 6px 18px rgba(13,20,18,.05)!important;
}
html[data-color-scheme="light"] [data-component="session-working"]{
  color:var(--v2-text-text-accent);
}
html[data-color-scheme="light"] [data-component="home-session-row-container"][data-ysy-active="1"] [data-component="home-session-row"]{
  background:linear-gradient(90deg,rgba(13,148,136,.14),rgba(13,148,136,.04) 70%,transparent)!important;
  box-shadow:inset 0 0 0 1px rgba(13,148,136,.16);
}
html[data-color-scheme="light"] [data-titlebar-tab][data-active]:not([data-active="false"]),
html[data-color-scheme="light"] [data-titlebar-tab][data-state="pressed"]{
  background:linear-gradient(90deg,rgba(13,148,136,.14),rgba(13,148,136,.04))!important;
  box-shadow:inset 0 0 0 1px rgba(13,148,136,.14);
}

/* ========== YsyCode: abas, review/diff, modelos, touch bar e paineis ========== */

/* ---------- abas (sessao mobile, pills, settings, titlebar, legado) ---------- */
html[data-color-scheme] [data-component="tabs-v2"][data-variant="normal"] [data-slot="tabs-v2-list"]{
  background:linear-gradient(180deg,transparent,rgba(20,184,166,.06))!important;
  border-bottom:1px solid var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="normal"] [data-slot="tabs-v2-list"]::before{
  background:linear-gradient(90deg,transparent,rgba(94,234,212,.35) 25%,rgba(20,184,166,.55) 50%,rgba(94,234,212,.35) 75%,transparent)!important;
  opacity:.6;
}
html[data-color-scheme] [data-component="tabs-v2"] [data-slot="tabs-v2-trigger-wrapper"]{
  border-radius:9px 9px 0 0;
  transition:color .15s ease,background-color .15s ease;
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="normal"] [data-slot="tabs-v2-trigger-wrapper"][data-ysy-sel="1"]{
  color:var(--v2-text-text-accent)!important;
  border-bottom-color:transparent!important;
  background:linear-gradient(180deg,transparent,rgba(20,184,166,.09))!important;
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="normal"] [data-slot="tabs-v2-trigger-wrapper"][data-ysy-sel="1"]::after{
  content:"";position:absolute;left:8px;right:8px;bottom:0;height:2px;border-radius:2px 2px 0 0;
  background:linear-gradient(90deg,var(--v2-text-text-accent),var(--v2-background-bg-accent));
  box-shadow:0 0 10px rgba(20,184,166,.45);
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="normal"] [data-slot="tabs-v2-trigger-wrapper"]:hover:not(:disabled):not([data-ysy-sel="1"]){
  background:rgba(20,184,166,.05);
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="pill"] [data-slot="tabs-v2-trigger-wrapper"]{
  border-radius:999px!important;
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="pill"] [data-slot="tabs-v2-trigger-wrapper"]:hover:not(:disabled):not([data-ysy-sel="1"]){
  background:var(--ysy-chip-bg)!important;
  border-color:var(--ysy-chip-border)!important;
  color:var(--v2-text-text-base)!important;
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="pill"] [data-slot="tabs-v2-trigger-wrapper"][data-ysy-sel="1"]{
  background:linear-gradient(135deg,var(--ysy-chip-bg),rgba(20,184,166,.06))!important;
  border-color:var(--ysy-chip-border)!important;
  color:var(--v2-text-text-accent)!important;
  box-shadow:inset 0 1px 0 rgba(255,255,255,.05),0 2px 8px rgba(20,184,166,.16);
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="settings"] [data-slot="tabs-v2-list"]{
  background:linear-gradient(180deg,var(--v2-background-bg-layer-01),var(--v2-background-bg-base))!important;
  border-inline-end:1px solid var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="settings"] [data-slot="tabs-v2-trigger-wrapper"]{
  border-radius:9px!important;
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="settings"] [data-slot="tabs-v2-trigger-wrapper"]:hover:not(:disabled):not([data-ysy-sel="1"]){
  background:rgba(20,184,166,.06)!important;
}
html[data-color-scheme] [data-component="tabs-v2"][data-variant="settings"] [data-slot="tabs-v2-trigger-wrapper"][data-ysy-sel="1"]{
  background:linear-gradient(90deg,var(--ysy-chip-bg),transparent)!important;
  color:var(--v2-text-text-accent)!important;
  box-shadow:inset 2px 0 0 var(--v2-text-text-accent);
}
html[data-color-scheme] [data-component="tabs-v2"] [data-slot="tabs-v2-section-title"]{
  color:var(--v2-text-text-accent)!important;font-weight:680!important;letter-spacing:.08em!important;
  text-transform:uppercase!important;font-size:10px!important;
}
html[data-color-scheme] [data-component="tabs-v2"] [data-slot="tabs-close-button"]:hover,
html[data-color-scheme] [data-component="tabs"] [data-slot="tabs-close-button"]:hover{
  color:var(--v2-text-text-accent)!important;background:var(--ysy-chip-bg)!important;border-radius:999px;
}

/* abas da sessao mobile (segmented pill com marca) */
html[data-color-scheme] [data-slot="session-mobile-view-tabs"]{
  background:linear-gradient(180deg,transparent,rgba(20,184,166,.05))!important;
  padding:4px 6px 6px!important;
}
html[data-color-scheme] [data-slot="session-mobile-view-tabs"] [data-slot="tabs-v2-list"]{
  height:36px!important;gap:4px!important;padding:3px!important;
  border-radius:12px!important;border:1px solid var(--v2-border-border-muted)!important;
  background:var(--v2-background-bg-layer-01)!important;
  box-shadow:inset 0 1px 0 rgba(255,255,255,.04),0 2px 8px rgba(0,0,0,.14)!important;
}
html[data-color-scheme] [data-slot="session-mobile-view-tabs"] [data-slot="tabs-v2-list"]::before{display:none!important}
html[data-color-scheme] [data-slot="session-mobile-view-tabs"] [data-slot="tabs-v2-trigger-wrapper"]{
  height:28px!important;min-width:0;border-radius:9px!important;border:0!important;
  color:var(--v2-text-text-muted)!important;
}
html[data-color-scheme] [data-slot="session-mobile-view-tabs"] [data-slot="tabs-v2-trigger-wrapper"]:hover:not(:disabled):not([data-ysy-sel="1"]){
  background:rgba(20,184,166,.06)!important;
  color:var(--v2-text-text-base)!important;
}
html[data-color-scheme] [data-slot="session-mobile-view-tabs"] [data-slot="tabs-v2-trigger-wrapper"][data-ysy-sel="1"]{
  background:linear-gradient(135deg,var(--ysy-chip-bg),rgba(20,184,166,.07))!important;
  color:var(--v2-text-text-accent)!important;
  box-shadow:inset 0 0 0 1px var(--ysy-chip-border),0 2px 8px rgba(20,184,166,.18)!important;
}
html[data-color-scheme] [data-slot="session-mobile-view-tabs"] [data-slot="tabs-v2-trigger-wrapper"][data-ysy-sel="1"]::after{display:none!important}
html[data-color-scheme] [data-slot="session-mobile-view-tabs"] [data-slot="tabs-v2-trigger"]{
  height:100%!important;padding:0 8px!important;font-weight:620!important;letter-spacing:-.01em;
}

/* abas legadas (tabs) */
html[data-color-scheme] [data-component="tabs"] [data-slot="tabs-list"]{
  background:linear-gradient(180deg,transparent,rgba(20,184,166,.05))!important;
}
html[data-color-scheme] [data-component="tabs"] [data-slot="tabs-list"]::after{
  background:var(--v2-background-bg-base)!important;border-bottom-color:var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-component="tabs"] [data-slot="tabs-trigger-wrapper"][data-ysy-sel="1"],
html[data-color-scheme] [data-component="tabs"] [data-slot="tabs-trigger-wrapper"][data-selected]{
  color:var(--v2-text-text-accent)!important;border-bottom-color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-component="tabs"] [data-slot="tabs-trigger"][data-selected]{
  color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-component="tabs"] [data-slot="tabs-trigger-wrapper"]:hover:not(:disabled):not([data-ysy-sel="1"]){
  color:var(--v2-text-text-base)!important;background:rgba(20,184,166,.05);
}

/* abas da titlebar (desktop/tablet) */
html[data-color-scheme] [data-titlebar-tab][data-active]:not([data-active="false"]),
html[data-color-scheme] [data-titlebar-tab][data-state="pressed"]{
  background:linear-gradient(90deg,var(--ysy-chip-bg),rgba(20,184,166,.03) 75%,transparent)!important;
  box-shadow:inset 0 0 0 1px var(--ysy-chip-border)!important;
}
html[data-color-scheme] [data-titlebar-tab][data-active]:not([data-active="false"]) [data-slot="tab-title"]{
  color:var(--v2-text-text-base)!important;font-weight:620!important;
}

/* ---------- review / diff v2 + legado ---------- */
html[data-color-scheme] #review-panel,
html[data-color-scheme] #bottom-panel,
html[data-color-scheme] [data-slot="session-side-pane"]{
  background-color:var(--v2-background-bg-base)!important;
  background-image:radial-gradient(460px 200px at 50% -90px,var(--ysy-chat-glow),transparent 72%)!important;
  background-repeat:no-repeat!important;
  box-shadow:inset 0 0 0 1px var(--ysy-brand-border),var(--v2-elevation-raised)!important;
}
html[data-color-scheme] [data-slot="session-side-panel-content"],
html[data-color-scheme] [data-slot="session-side-region"],
html[data-color-scheme] [data-slot="session-side-region-presence"]{
  background-color:transparent!important;
}
html[data-color-scheme] .session-review-v2-tabs-bar{
  background:var(--ysy-session-header-bg)!important;
  border-bottom:1px solid var(--v2-border-border-muted)!important;
  padding-inline-start:8px!important;gap:6px!important;
  box-shadow:inset 0 -1px 0 rgba(94,234,212,.10)!important;
}
html[data-color-scheme] .session-review-v2-tabs-bar::before{
  content:"";width:18px;height:18px;flex:0 0 auto;border-radius:5px;
  background:url("/ysy-assets/ysy-logo.png") center/cover no-repeat;
  box-shadow:0 0 0 1px var(--ysy-brand-border),0 0 12px rgba(20,184,166,.28);
  margin-inline-end:2px;
}
html[data-color-scheme] .session-review-v2-tabs-bar [data-slot="tabs-v2-trigger-wrapper"][data-ysy-sel="1"],
html[data-color-scheme] .session-review-v2-tabs-bar [data-slot="tabs-trigger-wrapper"][data-ysy-sel="1"]{
  color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-slot="session-side-panel-actions"] [data-component="button-v2"]{
  border-radius:9px!important;
}
html[data-color-scheme] [data-slot="session-side-panel-actions"] [data-component="button-v2"]:hover{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-slot="session-review-toggle"] button,
html[data-color-scheme] [data-component="session-review-v2"] .session-review-v2-sidebar-toggle{
  background:var(--ysy-brand-bg)!important;
  border:1px solid var(--ysy-brand-border)!important;
  color:var(--v2-text-text-accent)!important;
  border-radius:10px!important;
  box-shadow:var(--ysy-brand-shadow)!important;
}
html[data-color-scheme] [data-slot="session-review-toggle"] button:hover,
html[data-color-scheme] [data-component="session-review-v2"] .session-review-v2-sidebar-toggle:hover,
html[data-color-scheme] [data-component="session-review-v2"] .session-review-v2-sidebar-toggle[aria-expanded="true"]{
  background:var(--ysy-chip-bg)!important;
  color:var(--v2-text-text-accent)!important;
  border-color:var(--ysy-chip-border)!important;
}

/* review v2: toolbar, sidebar, arquivo */
html[data-color-scheme] [data-component="session-review-v2"]{
  background:transparent!important;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-toolbar"]{
  background:linear-gradient(180deg,var(--v2-background-bg-layer-01),var(--v2-background-bg-base))!important;
  border-bottom:1px solid var(--v2-border-border-muted)!important;
  box-shadow:inset 0 -1px 0 rgba(94,234,212,.08)!important;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-toolbar-title"]{
  color:var(--v2-text-text-base)!important;font-weight:650!important;letter-spacing:-.01em;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-file-position"]{
  color:var(--v2-text-text-accent)!important;font-weight:680!important;
}
html[data-color-scheme] [data-component="session-review-v2-sidebar-root"] [data-slot="session-review-v2-sidebar"]{
  background:linear-gradient(180deg,var(--v2-background-bg-layer-01),var(--v2-background-bg-base))!important;
  border-inline-end:1px solid var(--v2-border-border-muted)!important;
  box-shadow:inset -1px 0 0 rgba(94,234,212,.07)!important;
}
html[data-color-scheme] [data-component="session-review-v2-sidebar-root"] [data-slot="session-review-v2-sidebar-header"]{
  background:linear-gradient(180deg,rgba(20,184,166,.12),transparent)!important;
  border-bottom:1px solid var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-component="session-review-v2-sidebar-root"] [data-slot="session-review-v2-sidebar-title"]{
  color:var(--v2-text-text-accent)!important;font-weight:680!important;letter-spacing:-.01em;
}
html[data-color-scheme] [data-component="session-review-v2-sidebar-root"] [data-slot="session-review-v2-sidebar-filter"] [data-component="text-input-v2"]{
  border-radius:9px!important;background:var(--v2-background-bg-layer-01)!important;
  box-shadow:inset 0 0 0 1px var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-component="session-review-v2-sidebar-root"] [data-slot="session-review-v2-sidebar-filter"] [data-component="text-input-v2"]:focus-within{
  background:var(--v2-background-bg-base)!important;
  box-shadow:inset 0 0 0 1px var(--v2-text-text-accent),0 0 0 3px rgba(20,184,166,.12)!important;
}
html[data-color-scheme] [data-slot="session-review-v2-sidebar-viewport"] :is([data-selected],[aria-selected="true"],[data-active="true"],button[data-selected]){
  background:linear-gradient(90deg,var(--ysy-chip-bg),rgba(20,184,166,.03))!important;
  color:var(--v2-text-text-accent)!important;
  box-shadow:inset 2px 0 0 var(--v2-text-text-accent)!important;
  border-radius:7px!important;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-file-header"]{
  background:linear-gradient(180deg,var(--v2-background-bg-layer-01),var(--v2-background-bg-base))!important;
  border-bottom:1px solid var(--v2-border-border-muted)!important;
  box-shadow:inset 0 -1px 0 rgba(94,234,212,.08)!important;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-file-name"]{
  color:var(--v2-text-text-base)!important;font-weight:680!important;letter-spacing:-.01em;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-file-path"]{
  color:var(--v2-text-text-muted)!important;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-file-status"]{
  width:18px!important;height:18px!important;border-radius:5px!important;
  font-size:10px!important;font-weight:760!important;line-height:1!important;
  border:1px solid transparent!important;box-sizing:border-box!important;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-file-status"][data-type="added"]{
  background:var(--ysy-ok-bg)!important;color:var(--ysy-ok-fg)!important;border-color:var(--ysy-ok-border)!important;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-file-status"][data-type="deleted"]{
  background:var(--ysy-err-bg)!important;color:var(--ysy-err-fg)!important;border-color:var(--ysy-err-border)!important;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-file-status"][data-type="modified"]{
  background:var(--ysy-chip-bg)!important;color:var(--ysy-chip-fg)!important;border-color:var(--ysy-chip-border)!important;
}
html[data-color-scheme] [data-slot="segmented-control-v2"]{
  background:var(--v2-background-bg-layer-01)!important;
  box-shadow:inset 0 0 0 1px var(--v2-border-border-muted)!important;
  border-radius:9px!important;
}
html[data-color-scheme] [data-slot="segmented-control-v2-indicator"]{
  background:var(--ysy-chip-bg)!important;
  box-shadow:inset 0 0 0 1px var(--ysy-chip-border),0 1px 4px rgba(0,0,0,.14)!important;
  border-radius:8px!important;
}
html[data-color-scheme] [data-slot="segmented-control-v2-item"][data-pressed]{
  color:var(--v2-text-text-accent)!important;font-weight:650!important;
}
html[data-color-scheme] [data-component="session-review-v2"] [data-slot="session-review-v2-diff-scroll"]{
  background-color:var(--v2-background-bg-base)!important;
}

/* estados vazios do review com marca */
html[data-color-scheme] [data-slot="session-review-v2-empty"]{
  background-image:radial-gradient(360px 200px at 50% 38%,var(--ysy-chat-glow),transparent 72%)!important;
  background-repeat:no-repeat!important;
}
html[data-color-scheme] [data-slot="session-review-v2-empty"] > span{
  color:var(--v2-text-text-muted)!important;font-size:12.5px!important;
}
html[data-color-scheme] [data-slot="session-review-v2-empty-changes"],
html[data-color-scheme] [data-slot="session-review-v2-empty-no-git"]{
  gap:8px!important;
  background-image:radial-gradient(360px 200px at 50% 38%,var(--ysy-chat-glow),transparent 72%)!important;
  background-repeat:no-repeat!important;
}
html[data-color-scheme] [data-slot="session-review-v2-empty-changes"] > :is(svg,[data-slot="icon-svg"]),
html[data-color-scheme] [data-slot="session-review-v2-empty-no-git"] > [data-component="file-icon"]{
  display:none!important;
}
html[data-color-scheme] [data-slot="session-review-v2-empty-changes"]::before,
html[data-color-scheme] [data-slot="session-review-v2-empty-no-git"]::before{
  content:"";order:-2;width:56px;height:56px;border-radius:17px;margin-bottom:4px;flex:none;
  background:url("/ysy-assets/ysy-logo.png") center/cover no-repeat,var(--ysy-avatar-bg);
  box-shadow:0 0 0 1px var(--ysy-avatar-border),0 12px 28px rgba(0,0,0,.28),0 0 30px rgba(20,184,166,.24);
}
html[data-color-scheme] [data-slot="session-review-v2-empty-changes"]::after,
html[data-color-scheme] [data-slot="session-review-v2-empty-no-git"]::after{
  content:"YsyCode";order:-1;
  font-family:"Inter Ysy",Inter,system-ui,sans-serif;
  font-size:10px;font-weight:720;letter-spacing:.18em;text-transform:uppercase;
  color:var(--v2-text-text-accent);line-height:1.2;
}
html[data-color-scheme] [data-slot="session-review-v2-empty-changes-title"],
html[data-color-scheme] [data-slot="session-review-v2-empty-no-git-title"]{
  color:var(--v2-text-text-base)!important;font-weight:700!important;
  font-size:15px!important;line-height:1.25!important;letter-spacing:-.01em!important;
}
html[data-color-scheme] [data-slot="session-review-v2-empty-changes-description"],
html[data-color-scheme] [data-slot="session-review-v2-empty-no-git-description"]{
  color:var(--v2-text-text-muted)!important;font-size:12.5px!important;line-height:1.5!important;max-width:300px!important;
}
html[data-color-scheme] [data-slot="session-review-v2-empty-no-git"] [data-component="button-v2"]{
  background:var(--ysy-submit-bg)!important;color:var(--ysy-submit-fg)!important;
  border-color:transparent!important;border-radius:10px!important;font-weight:680!important;
  box-shadow:var(--ysy-submit-shadow)!important;padding-inline:14px!important;
}
html[data-color-scheme] [data-slot="session-review-v2-empty-no-git"] [data-component="button-v2"]:disabled{
  opacity:.55!important;
}

/* review legado (lista/diff) */
html[data-color-scheme] [data-component="session-review"]{
  background:transparent!important;
}
html[data-color-scheme] [data-component="session-review"] [data-slot="session-review-header"]{
  background:linear-gradient(180deg,var(--v2-background-bg-layer-01),var(--v2-background-bg-base))!important;
  border-bottom:1px solid var(--v2-border-border-muted)!important;
  box-shadow:inset 0 -1px 0 rgba(94,234,212,.08)!important;
  padding-inline:12px!important;
}
html[data-color-scheme] [data-component="session-review"] [data-slot="session-review-title"]{
  color:var(--v2-text-text-accent)!important;font-weight:700!important;letter-spacing:-.01em!important;
  display:inline-flex!important;align-items:center!important;gap:7px!important;
}
html[data-color-scheme] [data-component="session-review"] [data-slot="session-review-title"]::before{
  content:"";width:18px;height:18px;border-radius:5px;flex:none;
  background:url("/ysy-assets/ysy-logo.png") center/cover no-repeat;
  box-shadow:0 0 0 1px var(--ysy-brand-border),0 0 10px rgba(20,184,166,.24);
}
html[data-color-scheme] [data-component="session-review"] [data-slot="session-review-directory"]{
  color:var(--v2-text-text-muted)!important;
}
html[data-color-scheme] [data-component="session-review"] [data-slot="session-review-filename"]{
  color:var(--v2-text-text-base)!important;font-weight:620!important;
}
html[data-color-scheme] [data-component="session-review"] [data-slot="session-review-change"][data-type="added"]{
  color:var(--ysy-ok-fg)!important;font-weight:680!important;
}
html[data-color-scheme] [data-component="session-review"] [data-slot="session-review-change"][data-type="removed"]{
  color:var(--ysy-err-fg)!important;font-weight:680!important;
}
html[data-color-scheme] [data-component="session-review"] [data-slot="session-review-change"][data-type="modified"]{
  color:var(--ysy-chip-fg)!important;font-weight:680!important;
}
html[data-color-scheme] [data-component="session-review"] [data-slot="session-review-accordion-item"][data-selected] [data-slot="accordion-header"] [data-slot="accordion-trigger"],
html[data-color-scheme] [data-component="session-review"] [data-slot="accordion-item"][data-selected] [data-slot="accordion-header"] [data-slot="accordion-trigger"]{
  background:linear-gradient(90deg,var(--ysy-chip-bg),transparent)!important;
  box-shadow:inset 2px 0 0 var(--v2-text-text-accent)!important;
}

/* barra de localizacao da sessao + file header legado */
html[data-color-scheme] [data-slot="session-location-bar"]{
  background:var(--ysy-session-header-bg)!important;
  border-bottom-color:var(--v2-border-border-muted)!important;
  box-shadow:inset 0 -1px 0 rgba(94,234,212,.08)!important;
}

/* ---------- seletor de modelos: dialogo, busca, menu/flyout, drawer ---------- */
html[data-color-scheme] [data-component="dialog-v2"][data-ysy-model-dialog="1"] [data-slot="dialog-container"]{
  background:var(--ysy-glass-bg)!important;
  border:1px solid var(--ysy-brand-border)!important;
  border-radius:18px!important;
  box-shadow:inset 0 0 0 1px rgba(94,234,212,.06),0 18px 48px rgba(0,0,0,.42),var(--v2-elevation-overlay)!important;
}
html[data-color-scheme="light"] [data-component="dialog-v2"][data-ysy-model-dialog="1"] [data-slot="dialog-container"]{
  box-shadow:inset 0 0 0 1px rgba(13,148,136,.05),0 16px 42px rgba(13,20,18,.14),var(--v2-elevation-overlay)!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="dialog-header"]{
  background:linear-gradient(180deg,rgba(20,184,166,.15),transparent)!important;
  border-bottom:1px solid var(--v2-border-border-muted)!important;
  box-shadow:inset 0 -1px 0 rgba(94,234,212,.08)!important;
  padding:13px 14px 11px!important;align-items:center!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="dialog-header-title"]{
  display:inline-flex!important;align-items:center!important;gap:8px!important;
  color:var(--v2-text-text-base)!important;font-weight:700!important;
  font-size:14px!important;letter-spacing:-.01em!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="dialog-header-title"]::before{
  content:"";width:20px;height:20px;border-radius:6px;flex:none;
  background:url("/ysy-assets/ysy-logo.png") center/cover no-repeat;
  box-shadow:0 0 0 1px var(--ysy-brand-border),0 0 12px rgba(20,184,166,.28);
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="dialog-close-button"]{
  color:var(--v2-text-text-muted)!important;border-radius:8px!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="dialog-close-button"]:hover{
  color:var(--v2-text-text-accent)!important;background:var(--ysy-chip-bg)!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-search"]{
  padding:10px 12px 8px!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-search"] [data-component="text-input-v2"]{
  background:var(--v2-background-bg-layer-01)!important;
  border-radius:11px!important;height:38px!important;
  box-shadow:inset 0 0 0 1px var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-search"] [data-component="text-input-v2"]:focus-within{
  background:var(--v2-background-bg-base)!important;
  box-shadow:inset 0 0 0 1px var(--v2-text-text-accent),0 0 0 3px rgba(20,184,166,.12)!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-search"] [data-component="text-input-v2"] [data-slot="text-input-v2-leading-icon"]{
  color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-header"]{
  background:var(--ysy-glass-bg)!important;
  color:var(--v2-text-text-accent)!important;
  font-size:10.5px!important;font-weight:720!important;letter-spacing:.08em!important;text-transform:uppercase!important;
  padding-block:14px 4px!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="model-dialog-header-label"]{
  gap:6px!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-results"]{
  gap:4px!important;padding:0 8px 8px!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-row"]{
  height:34px!important;border-radius:9px!important;
  border:1px solid transparent!important;padding-inline:8px!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-row"]:hover,
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-row"][data-active]{
  background:linear-gradient(90deg,var(--ysy-chip-bg),rgba(20,184,166,.03))!important;
  border-color:var(--ysy-chip-border)!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-component="search-list"] [data-slot="search-list-row"][aria-current="true"]{
  background:linear-gradient(90deg,var(--ysy-chip-bg),transparent)!important;
  box-shadow:inset 2px 0 0 var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="model-dialog-check"]{
  color:var(--v2-text-text-accent)!important;width:18px!important;
  filter:drop-shadow(0 0 6px rgba(20,184,166,.45));
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="model-dialog-name"]{
  font-weight:580!important;color:var(--v2-text-text-base)!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="search-list-row"] [class~="text-v2-text-text-faint"]{
  color:var(--v2-text-text-muted)!important;font-size:11.5px!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="model-dialog-variant"]{
  background:var(--ysy-chip-bg)!important;border:1px solid var(--ysy-chip-border)!important;
  color:var(--ysy-chip-fg)!important;border-radius:999px!important;
  height:19px!important;padding:1px 7px!important;font-size:10.5px!important;line-height:15px!important;
  max-width:118px!important;
}
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog .search-list-empty,
html[data-color-scheme] [data-component="dialog-v2"] .model-dialog [data-slot="search-list-empty"]{
  color:var(--v2-text-text-muted)!important;font-size:12.5px!important;
}

/* menus, flyout de variantes e acoes do seletor */
html[data-color-scheme] [data-component="menu-v2-content"]{
  background:var(--ysy-glass-bg)!important;
  border:1px solid var(--ysy-glass-border)!important;
  border-radius:12px!important;
  box-shadow:var(--ysy-shadow-soft),var(--v2-elevation-floating)!important;
  padding:4px!important;
}
html[data-color-scheme] [data-component="menu-v2-content"] [data-component="menu-v2-item"]{
  border-radius:8px!important;color:var(--v2-text-text-base)!important;
}
html[data-color-scheme] [data-component="menu-v2-content"] [data-component="menu-v2-item"][data-highlighted],
html[data-color-scheme] [data-component="menu-v2-content"] [data-component="menu-v2-item"]:hover{
  background:var(--ysy-chip-bg)!important;
}
html[data-color-scheme] [data-component="menu-v2-content"] [data-component="menu-v2-item"][data-checked] [data-slot="menu-v2-item-content"],
html[data-color-scheme] [data-component="menu-v2-content"] [data-component="menu-v2-item"][data-checked] [data-slot="menu-v2-item-indicator"],
html[data-color-scheme] [data-component="menu-v2-content"] [data-component="menu-v2-item"]:hover [data-slot="menu-v2-item-indicator"]{
  color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-component="menu-v2-content"] [data-slot="menu-v2-separator"],
html[data-color-scheme] [data-component="menu-v2-content"] [data-slot="menu-v2-separator"][role="separator"]{
  background:var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-component="menu-v2-content"] [data-slot="menu-v2-group-label"]{
  color:var(--v2-text-text-accent)!important;font-weight:700!important;
  font-size:10px!important;letter-spacing:.08em!important;text-transform:uppercase!important;
}
html[data-color-scheme] [data-component="menu-v2-content"][data-slot="model-dialog-flyout"]{
  padding:4px!important;border-radius:13px!important;
}
html[data-color-scheme] [data-component="menu-v2-content"][data-slot="model-dialog-flyout"] > [data-component="menu-scroll"] > [data-scrollable]{
  padding:2px!important;
}

/* drawer mobile do seletor de modelos */
html[data-color-scheme] [data-slot="model-selector-drawer"]{
  background:transparent!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] [data-slot="model-selector-search"]{
  padding-top:4px!important;padding-bottom:10px!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] [data-slot="model-selector-search"] [data-component="text-input-v2"]{
  background:var(--v2-background-bg-layer-01)!important;
  border-radius:11px!important;height:38px!important;
  box-shadow:inset 0 0 0 1px var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] [data-slot="model-selector-search"] [data-component="text-input-v2"]:focus-within{
  background:var(--v2-background-bg-base)!important;
  box-shadow:inset 0 0 0 1px var(--v2-text-text-accent),0 0 0 3px rgba(20,184,166,.12)!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] .settings-models{
  border-top:1px solid var(--v2-border-border-muted)!important;
  padding-top:8px!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] .settings-models [data-component="settings-row"]{
  border-radius:10px!important;
  margin-inline:-6px!important;width:calc(100% + 12px)!important;padding-inline:10px!important;
  transition:background-color .12s ease;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] .settings-models [data-component="settings-row"]:hover{
  background:var(--ysy-chip-bg)!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] .settings-models [data-component="settings-row"]:is([data-selected],[aria-checked="true"],[data-state="checked"]),
html[data-color-scheme] [data-slot="model-selector-drawer"] .settings-models [data-component="settings-row"][data-ysy-checked="1"]{
  background:linear-gradient(90deg,var(--ysy-chip-bg),transparent)!important;
  box-shadow:inset 2px 0 0 var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] .provider-model-group-trigger{
  border-radius:9px!important;color:var(--v2-text-text-base)!important;font-weight:620!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] .provider-model-group-trigger:hover{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] .settings-models-status{
  color:var(--v2-text-text-muted)!important;font-size:12px!important;padding:6px 2px!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] [data-slot="model-selector-actions"]{
  margin-top:2px!important;padding-top:10px!important;
  border-top:1px solid var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] [data-slot="model-selector-actions"] :is(button,[data-component="button-v2"],[data-component="select-v2-root"]){
  border-radius:10px!important;
}
html[data-color-scheme] [data-slot="model-selector-drawer"] [data-slot="model-selector-actions"] :is(button,[data-component="button-v2"]):hover{
  background:var(--ysy-chip-bg)!important;border-color:var(--ysy-chip-border)!important;
  color:var(--v2-text-text-accent)!important;
}

/* ---------- drawer mobile e mobile panel com marca ---------- */
html[data-color-scheme] [data-slot="mobile-drawer-content"]{
  background:var(--ysy-drawer-bg)!important;
  border-top:1px solid var(--ysy-brand-border)!important;
  border-radius:20px 20px 0 0!important;
  box-shadow:0 -16px 40px rgba(0,0,0,.38),inset 0 1px 0 rgba(94,234,212,.18)!important;
}
html[data-color-scheme="light"] [data-slot="mobile-drawer-content"]{
  box-shadow:0 -14px 36px rgba(13,20,18,.14),inset 0 1px 0 rgba(255,255,255,.8)!important;
}
html[data-color-scheme] [data-slot="mobile-drawer-handle"] span{
  width:40px!important;height:4px!important;
  background:linear-gradient(90deg,rgba(94,234,212,.25),var(--v2-text-text-accent) 50%,rgba(20,184,166,.5))!important;
  box-shadow:0 0 12px rgba(20,184,166,.35)!important;
}
html[data-color-scheme] [data-slot="mobile-panel"]{
  gap:2px!important;
}
html[data-color-scheme] [data-slot="mobile-panel-header"]{
  background:linear-gradient(90deg,var(--ysy-chip-bg),transparent 78%)!important;
  border:1px solid var(--v2-border-border-muted)!important;
  border-radius:13px!important;
  padding:7px 8px 7px 10px!important;margin-bottom:6px!important;gap:10px!important;
}
html[data-color-scheme] [data-slot="mobile-panel-header"]::before{
  content:"";width:24px;height:24px;border-radius:7px;flex:none;
  background:url("/ysy-assets/ysy-logo.png") center/cover no-repeat;
  box-shadow:0 0 0 1px var(--ysy-brand-border),0 0 14px rgba(20,184,166,.26);
}
html[data-color-scheme] [data-slot="mobile-panel-header"] h2{
  flex:1!important;min-width:0!important;
  color:var(--v2-text-text-base)!important;font-weight:700!important;
  font-size:14px!important;letter-spacing:-.01em!important;
}
html[data-color-scheme] [data-slot="mobile-panel-close"]{
  border-radius:9px!important;color:var(--v2-text-text-muted)!important;
  background:var(--v2-background-bg-layer-01)!important;
  border:1px solid var(--v2-border-border-muted)!important;
}
html[data-color-scheme] [data-slot="mobile-panel-close"]:hover{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
  border-color:var(--ysy-chip-border)!important;
}

/* ---------- touch bar do composer + controles de modelo/agente ---------- */
html[data-color-scheme] [data-slot="composer-touch-bar"]{
  background:var(--ysy-composer-bg)!important;
  border-top:1px solid var(--v2-border-border-muted)!important;
  box-shadow:0 -8px 22px rgba(0,0,0,.16),inset 0 1px 0 rgba(94,234,212,.08)!important;
  gap:6px!important;
}
html[data-color-scheme="light"] [data-slot="composer-touch-bar"]{
  box-shadow:0 -8px 20px rgba(13,20,18,.06),inset 0 1px 0 rgba(13,148,136,.08)!important;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action^="composer-"]{
  border-radius:11px!important;color:var(--v2-text-text-muted)!important;
  transition:background-color .14s ease,color .14s ease,transform .12s ease,border-color .14s ease;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action^="composer-"]:not([data-variant="submit"]):not([data-action="composer-alternate-delivery"]):hover{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action^="composer-"]:active{
  transform:scale(.94);
}
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-attach-file"],
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-commands"] span,
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-context"] span,
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-shell"] span{
  color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-commands"] span,
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-context"] span,
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-shell"] span{
  font-weight:700!important;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-submit"][data-variant="submit"]{
  background:var(--ysy-submit-bg)!important;color:var(--ysy-submit-fg)!important;
  border:1px solid transparent!important;font-weight:680!important;
  box-shadow:var(--ysy-submit-shadow)!important;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-submit"][data-variant="submit"]:disabled{
  opacity:.5!important;box-shadow:none!important;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-alternate-delivery"]{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
  border:1px solid var(--ysy-chip-border)!important;font-weight:650!important;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] [data-action="composer-exit-shell"]{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
  border:1px solid var(--ysy-chip-border)!important;font-weight:650!important;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] .flex-1 :is([data-action],[data-component="button-v2"]):hover{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
}
html[data-color-scheme] [data-slot="composer-controls"] :is([data-action="composer-model"],[data-action="composer-agent"],[data-action="composer-model-variant"]){
  border-radius:9px!important;color:var(--v2-text-text-muted)!important;
}
html[data-color-scheme] [data-slot="composer-controls"] :is([data-action="composer-model"],[data-action="composer-agent"],[data-action="composer-model-variant"]):hover{
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
}

@media (prefers-reduced-motion:reduce){
  #ysy-empty-hero,#ysy-home-brand,.ysy-tool-status[data-state="running"]::before,
  [data-slot="session-turn-thinking"] [data-component="spinner"]{
    animation:none!important;
  }
}
html[data-motion="reduce"] #ysy-empty-hero,
html[data-motion="reduce"] #ysy-home-brand,
html[data-motion="reduce"] .ysy-tool-status[data-state="running"]::before,
html[data-motion="reduce"] [data-slot="session-turn-thinking"] [data-component="spinner"]{
  animation:none!important;
}
/* Animações infinitas/contínuas do runtime (spinner, shimmer, progresso) e
   backdrop-filter pesado ficam desligados no modo de movimento reduzido. */
html[data-motion="reduce"] [class*="animate-"],
html[data-motion="reduce"] [class*="animate-"]::before,
html[data-motion="reduce"] [class*="animate-"]::after,
html[data-motion="reduce"] [data-component="text-shimmer"],
html[data-motion="reduce"] [data-component="text-shimmer"]::before,
html[data-motion="reduce"] [data-component="text-shimmer"]::after,
html[data-motion="reduce"] [data-component="progress-indeterminate"],
html[data-motion="reduce"] [data-component="progress-indeterminate"] *,
html[data-motion="reduce"] [data-component="progress-indeterminate"]::before,
html[data-motion="reduce"] [data-component="progress-indeterminate"]::after{
  animation:none!important;
  animation-duration:0s!important;
}
html[data-motion="reduce"] .scroll-view__thumb::after,
html[data-motion="reduce"] [class*="backdrop-blur"],
html[data-motion="reduce"] [style*="backdrop-filter"]{
  backdrop-filter:none!important;
  -webkit-backdrop-filter:none!important;
}

/* ---------- Equipe no compositor + painel de trabalhos geridos ---------- */
html[data-color-scheme] [data-slot="composer-touch-bar"] #ysy-team-btn{
  display:inline-flex;align-items:center;justify-content:center;gap:5px;
  flex:0 0 auto;height:30px;padding:0 10px;margin:0 2px;border-radius:11px;
  border:1px solid var(--ysy-brand-border)!important;
  background:var(--ysy-chip-bg)!important;color:var(--v2-text-text-accent)!important;
  font-family:inherit;font-size:12px;font-weight:700;letter-spacing:.01em;line-height:1;
  white-space:nowrap;cursor:pointer;user-select:none;-webkit-user-select:none;
  -webkit-tap-highlight-color:transparent;outline:none;
}
html[data-color-scheme] [data-slot="composer-touch-bar"] #ysy-team-btn:active{transform:scale(.95)}
html[data-color-scheme] [data-slot="composer-touch-bar"] #ysy-team-btn svg{
  width:14px;height:14px;display:block;flex:0 0 auto;
}
#ysy-jobs-fab{
  position:fixed;right:12px;z-index:46;
  bottom:calc(env(safe-area-inset-bottom, 0px) + 150px);
  display:none;align-items:center;gap:7px;height:36px;padding:0 12px 0 9px;
  border-radius:999px;border:1px solid var(--ysy-brand-border);
  background:var(--ysy-glass-bg);color:var(--v2-text-text-base,#e6edf3);
  font-family:"Inter Ysy",Inter,system-ui,sans-serif;font-size:12px;font-weight:680;line-height:1;
  box-shadow:0 8px 24px rgba(0,0,0,.28),inset 0 1px 0 rgba(94,234,212,.10);
  cursor:pointer;-webkit-tap-highlight-color:transparent;outline:none;
}
#ysy-jobs-fab[data-visible="1"]{display:inline-flex}
#ysy-jobs-fab .ysy-jobs-spark{
  width:8px;height:8px;border-radius:999px;background:var(--v2-text-text-accent);
  box-shadow:0 0 8px rgba(94,234,212,.5);flex:0 0 auto;
}
#ysy-jobs-fab[data-busy="1"] .ysy-jobs-spark{background:var(--ysy-warn-fg);box-shadow:0 0 8px rgba(251,191,36,.35)}
#ysy-jobs-panel{
  position:fixed;left:12px;right:12px;z-index:47;
  bottom:calc(env(safe-area-inset-bottom, 0px) + 194px);
  max-height:46vh;overflow:auto;padding:10px;
  border-radius:18px;border:1px solid var(--ysy-brand-border);
  background:var(--ysy-glass-bg);color:var(--v2-text-text-base,#e6edf3);
  box-shadow:0 18px 46px rgba(0,0,0,.36),inset 0 1px 0 rgba(94,234,212,.10);
  font-family:"Inter Ysy",Inter,system-ui,sans-serif;
  -webkit-overflow-scrolling:touch;
}
#ysy-jobs-panel[hidden]{display:none!important}
.ysy-jobs-head{display:flex;align-items:center;gap:8px;padding:2px 2px 8px}
.ysy-jobs-title{flex:1;min-width:0;font-size:13px;font-weight:720;color:var(--v2-text-text-base,#e6edf3)}
.ysy-jobs-sub{font-size:11px;color:var(--v2-text-text-muted,#8b9aa3)}
.ysy-jobs-open{
  flex:0 0 auto;height:30px;padding:0 10px;border-radius:10px;border:1px solid var(--ysy-chip-border);
  background:var(--ysy-chip-bg);color:var(--v2-text-text-accent);font:inherit;font-size:11px;font-weight:700;cursor:pointer;
}
.ysy-job-row{
  display:flex;align-items:flex-start;gap:8px;width:100%;text-align:left;
  padding:8px;margin-top:6px;border-radius:12px;border:1px solid var(--v2-border-border-muted,rgba(148,163,184,.18));
  background:rgba(255,255,255,.025);color:inherit;font:inherit;cursor:pointer;
}
.ysy-job-row:active{background:var(--ysy-chip-bg)}
.ysy-job-dot{width:8px;height:8px;border-radius:999px;margin-top:4px;flex:0 0 auto;background:#64748B}
.ysy-job-row[data-status="running"] .ysy-job-dot,
.ysy-job-row[data-status="starting"] .ysy-job-dot{background:var(--ysy-chip-fg)}
.ysy-job-row[data-status="done"] .ysy-job-dot{background:var(--ysy-ok-fg)}
.ysy-job-row[data-status="failed"] .ysy-job-dot{background:var(--ysy-err-fg)}
.ysy-job-row[data-status="waiting_route"] .ysy-job-dot{background:var(--ysy-warn-fg)}
.ysy-job-main{flex:1;min-width:0}
.ysy-job-name{font-size:12.5px;font-weight:660;line-height:1.25;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ysy-job-meta{font-size:10.5px;margin-top:2px;color:var(--v2-text-text-muted,#8b9aa3);overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ysy-job-state{flex:0 0 auto;font-size:10px;font-weight:700;letter-spacing:.02em;padding:3px 7px;border-radius:999px;background:var(--ysy-chip-bg);color:var(--v2-text-text-accent)}
.ysy-job-err{font-size:10.5px;margin-top:3px;color:var(--ysy-err-fg);white-space:normal;word-break:break-word}
`;

    var styleEl = document.createElement("style");
    styleEl.id = "ysy-theme";
    styleEl.textContent = YSY_CSS;
    (document.head || document.documentElement).appendChild(styleEl);

    /* ---------- polimento v2: empty state, mensagens, tools, sidebar ---------- */
    var YSY_AVATAR_SVG =
      '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" ' +
      'stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
      '<path d="M7 7.4 12 13l5-5.6"/><path d="M12 13v4.2"/>' +
      '<rect x="15.4" y="4.8" width="2.8" height="2.8" rx=".7" fill="currentColor" stroke="none"/></svg>';

    var YSY_TOOL_SVG = {
      read: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8z"/><path d="M14 3v5h5"/><path d="M9 13h6M9 17h4"/></svg>',
      write: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8z"/><path d="M14 3v5h5"/><path d="M12 11v6M9 14h6"/></svg>',
      edit: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 20h9"/><path d="M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4z"/></svg>',
      bash: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 17l6-5-6-5"/><path d="M12 19h8"/></svg>',
      search: '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="11" cy="11" r="7"/><path d="M20 20l-3.5-3.5"/></svg>',
      web: '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M3 12h18M12 3c2.5 2.6 3.8 5.6 3.8 9s-1.3 6.4-3.8 9c-2.5-2.6-3.8-5.6-3.8-9S9.5 5.6 12 3z"/></svg>',
      patch: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 3v12"/><circle cx="18" cy="6" r="3"/><circle cx="6" cy="18" r="3"/><path d="M18 9a9 9 0 0 1-9 9"/></svg>',
      agent: '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="4" y="8" width="16" height="12" rx="3"/><path d="M12 8V4M9 13h.01M15 13h.01"/></svg>',
      question: '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M9.5 9.5a2.5 2.5 0 1 1 4 2c-.9.7-1.5 1.2-1.5 2.3"/><path d="M12 17h.01"/></svg>',
      other: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M14.7 6.3a4 4 0 0 0 5 5l-8.4 8.4a2.1 2.1 0 0 1-3-3z"/></svg>'
    };

    var YSY_CHIP_ICONS = {
      code: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M8.5 8 5 12l3.5 4"/><path d="M15.5 8 19 12l-3.5 4"/><path d="M13.5 6l-3 12"/></svg>',
      spark: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3l1.8 4.7L18.5 9.5l-4.7 1.8L12 16l-1.8-4.7L5.5 9.5l4.7-1.8z"/><path d="M18 16l.8 2 2 .8-2 .8-.8 2-.8-2-2-.8 2-.8z"/></svg>',
      review: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9 11l2 2 4.5-4.5"/><path d="M20 12a8 8 0 1 1-3.2-6.4"/><path d="M20 4v5h-5"/></svg>'
    };

    var YSY_HERO_CHIPS = [
      { label: "explicar código", prompt: "Explique este código:\n", icon: "code" },
      { label: "criar app", prompt: "Crie um app Android que ", icon: "spark" },
      { label: "revisar projeto", prompt: "Revise este projeto e aponte os principais problemas e melhorias.", icon: "review" }
    ];

    function ysyBuildHero() {
      var hero = document.createElement("div");
      hero.id = "ysy-empty-hero";
      var mark = document.createElement("div");
      mark.className = "ysy-hero-mark";
      var img = document.createElement("img");
      img.src = "/ysy-assets/ysy-logo.png";
      img.alt = "";
      img.setAttribute("aria-hidden", "true");
      img.addEventListener("error", function () {
        try {
          if (!img.parentNode) return;
          var fb = document.createElement("span");
          fb.innerHTML = YSY_AVATAR_SVG;
          fb.style.cssText = "width:60px;height:60px;border-radius:17px;display:inline-flex;align-items:center;justify-content:center;background:var(--ysy-avatar-bg);border:1px solid var(--ysy-avatar-border);color:var(--ysy-avatar-fg);position:relative";
          img.parentNode.replaceChild(fb, img);
        } catch (e) {}
      });
      mark.appendChild(img);
      hero.appendChild(mark);
      var eyebrow = document.createElement("div");
      eyebrow.className = "ysy-empty-eyebrow";
      eyebrow.textContent = "YsyCode";
      hero.appendChild(eyebrow);
      var title = document.createElement("h2");
      title.className = "ysy-empty-title";
      title.innerHTML = 'O que vamos <em>construir</em> hoje?';
      hero.appendChild(title);
      var sub = document.createElement("p");
      sub.className = "ysy-empty-sub";
      sub.textContent = "Agente local, WarpGuard e Auto JB — tudo no seu aparelho.";
      hero.appendChild(sub);
      var chips = document.createElement("div");
      chips.className = "ysy-suggestions";
      for (var i = 0; i < YSY_HERO_CHIPS.length; i++) {
        var c = YSY_HERO_CHIPS[i];
        var b = document.createElement("button");
        b.type = "button";
        b.className = "ysy-suggestion";
        b.setAttribute("data-prompt", c.prompt);
        b.innerHTML = (YSY_CHIP_ICONS[c.icon] || "") + "<span></span>";
        b.lastChild.textContent = c.label;
        chips.appendChild(b);
      }
      hero.appendChild(chips);
      return hero;
    }

    function ysyEnsureEmptyHero() {
      var ns = document.querySelector('[data-component="new-session"]');
      if (!ns) {
        var old = document.getElementById("ysy-empty-hero");
        if (old && old.parentNode) old.parentNode.removeChild(old);
        return;
      }
      var slot = ns.querySelector('[data-slot="new-session-composer"]');
      if (!slot || !slot.parentNode) return;
      var existing = document.getElementById("ysy-empty-hero");
      if (existing && existing.parentNode !== slot.parentNode) {
        existing.parentNode.removeChild(existing);
        existing = null;
      }
      if (!existing) {
        existing = ysyBuildHero();
        slot.parentNode.insertBefore(existing, slot);
      }
      if (!ns.classList.contains("ysy-has-hero")) ns.classList.add("ysy-has-hero");
    }

    function ysyInsertComposer(text) {
      try {
        var root = document.querySelector('[data-component="new-session"]') || document;
        var ed = root.querySelector('[data-component="composer-editor"]');
        if (!ed) ed = document.querySelector('[data-component="composer-editor"]');
        if (!ed) return;
        try { ed.focus(); } catch (e) {}
        try {
          var sel = window.getSelection();
          var range = document.createRange();
          range.selectNodeContents(ed);
          range.collapse(false);
          sel.removeAllRanges();
          sel.addRange(range);
        } catch (e) {}
        var ok = false;
        try { ok = document.execCommand("insertText", false, text); } catch (e) {}
        if (!ok) {
          try {
            ed.textContent = (ed.textContent || "") + text;
            ed.dispatchEvent(new InputEvent("input", { bubbles: true, inputType: "insertText", data: text }));
          } catch (e) {
            try {
              var ev = document.createEvent("Event");
              ev.initEvent("input", true, true);
              ed.dispatchEvent(ev);
            } catch (x) {}
          }
        }
      } catch (e) {}
    }

    function ysyAvatarNode() {
      var av = document.createElement("span");
      av.className = "ysy-avatar";
      av.setAttribute("aria-hidden", "true");
      var img = document.createElement("img");
      img.src = "/ysy-assets/ysy-logo.png";
      img.alt = "";
      img.addEventListener("error", function () {
        try {
          if (!img.parentNode) return;
          av.innerHTML = YSY_AVATAR_SVG;
        } catch (e) {}
      });
      av.appendChild(img);
      return av;
    }

    function ysyEnhanceMessageContainer(c) {
      if (!c || !c.isConnected) return;
      var asst = c.querySelector('[data-slot="session-turn-assistant-content"]');
      if (!asst) return;
      if (c.getAttribute("data-ysy-assistant") !== "1") {
        c.setAttribute("data-ysy-assistant", "1");
        if (!c.querySelector(":scope > .ysy-avatar")) c.insertBefore(ysyAvatarNode(), c.firstChild);
      }
    }

    function ysyEnhanceMessages() {
      var containers = document.querySelectorAll('[data-slot="session-turn-message-container"]');
      for (var i = 0; i < containers.length; i++) ysyEnhanceMessageContainer(containers[i]);
    }

    function ysyToolKind(t) {
      t = String(t || "").toLowerCase();
      if (/patch|apply|parche|aplicar/.test(t)) return "patch";
      if (/write|escribir|escrever|create|crear|criar/.test(t)) return "write";
      if (/edit|editar/.test(t)) return "edit";
      if (/bash|shell|exec|command|comando|terminal|ejecutar|executar/.test(t)) return "bash";
      if (/web|fetch|http|url|browser|navegador/.test(t)) return "web";
      if (/grep|glob|search|buscar|busca|find|list|listar|todowrite|todo/.test(t)) return "search";
      if (/read|ler|leer|view|ver|cat/.test(t)) return "read";
      if (/task|agent|agente|subagent/.test(t)) return "agent";
      if (/question|pregunta|pergunta/.test(t)) return "question";
      return "other";
    }

    function ysyEnhanceTool(w) {
      if (!w || !w.isConnected) return;
      try {
        var titleEl = w.querySelector('[data-slot="basic-tool-tool-title"], [data-component="task-tool-title"]');
        var title = titleEl ? (titleEl.textContent || "") : "";
        var kind = title ? ysyToolKind(title) : "other";
        if (!title) {
          var txt = (w.textContent || "").trim();
          if (txt) kind = ysyToolKind(txt.slice(0, 80));
        }
        if (w.getAttribute("data-ysy-tool") !== kind) w.setAttribute("data-ysy-tool", kind);

        var content = w.querySelector('[data-slot="basic-tool-tool-trigger-content"]');
        if (!content) return;
        var chip = content.querySelector(".ysy-tool-chip");
        if (!chip) {
          chip = document.createElement("span");
          chip.className = "ysy-tool-chip";
          chip.setAttribute("aria-hidden", "true");
          chip.setAttribute("data-kind", "");
          content.insertBefore(chip, content.firstChild);
        }
        if (chip.getAttribute("data-kind") !== kind) {
          chip.setAttribute("data-kind", kind);
          chip.innerHTML = YSY_TOOL_SVG[kind] || YSY_TOOL_SVG.other;
        }

        var ind = w.querySelector('[data-slot="basic-tool-tool-indicator"]');
        var err = w.querySelector('[data-slot="tool-error-card-icon"], [data-slot="tool-error-card-summary"], [data-component="tool-error-card"]');
        var running = false;
        if (w.querySelector('[data-component="text-shimmer"][data-active="true"]')) running = true;
        if (!running && w.querySelector('[aria-busy="true"]')) running = true;
        if (!running && /(^|\s)(running|streaming)(\s|$)/i.test(w.getAttribute("data-status") || "")) running = true;
        if (!running && ind) {
          var ih = ind.innerHTML || "";
          if (ind.querySelector('[data-component="spinner"], [data-slot="basic-tool-tool-spinner"], [class*="animate-spin"]') ||
              ih.indexOf("animate-spin") >= 0) running = true;
        }
        var st = err ? "error" : (running ? "running" : "done");
        var badge = content.querySelector(".ysy-tool-status");
        if (!badge) {
          badge = document.createElement("span");
          badge.className = "ysy-tool-status";
          content.appendChild(badge);
        }
        if (badge.getAttribute("data-state") !== st) badge.setAttribute("data-state", st);
        var label = st === "error" ? "erro" : st === "running" ? "rodando" : "ok";
        if (badge.textContent !== label) badge.textContent = label;
      } catch (e) {}
    }

    function ysyCurrentSessionId() {
      try {
        var p = location.pathname || "";
        var m = p.match(/\/session\/([^\/?#]+)/);
        if (m) return decodeURIComponent(m[1]);
        var h = location.hash || "";
        var m2 = h.match(/\/session\/([^\/?#]+)/);
        if (m2) return decodeURIComponent(m2[1]);
        var q = new URLSearchParams(location.search || "");
        return q.get("session") || q.get("sessionID") || q.get("session_id") || null;
      } catch (e) { return null; }
    }
    window.ysyCurrentSessionId = function () {
      try { return ysyCurrentSessionId() || ""; } catch (e) { return ""; }
    };

    /* ---------- botao Equipe no compositor ---------- */
    var YSY_TEAM_SVG =
      '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" ' +
      'stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
      '<path d="M16 19v-1.5a3.5 3.5 0 0 0-3.5-3.5h-5A3.5 3.5 0 0 0 4 17.5V19"/>' +
      '<circle cx="10" cy="7.5" r="3"/>' +
      '<path d="M19.5 19v-1a3 3 0 0 0-2.2-2.9"/>' +
      '<path d="M15.2 4.8a3 3 0 0 1 0 5.4"/></svg>';

    function ysyEnsureTeamButton() {
      try {
        var bar = document.querySelector('[data-slot="composer-touch-bar"]');
        if (!bar) return false;
        var btn = document.getElementById("ysy-team-btn");
        if (btn && btn.parentNode !== bar && btn.parentNode) {
          btn.parentNode.removeChild(btn);
          btn = null;
        }
        if (!btn) {
          btn = document.createElement("button");
          btn.id = "ysy-team-btn";
          btn.type = "button";
          btn.title = "Equipe: lançar subagentes";
          btn.setAttribute("aria-label", "Equipe: lançar subagentes");
          btn.innerHTML = YSY_TEAM_SVG + "<span>Equipe</span>";
          btn.addEventListener("click", function (ev) {
            try { ev.preventDefault(); ev.stopPropagation(); } catch (e) {}
            try { if (window.YsyBridge && window.YsyBridge.tap) window.YsyBridge.tap(); } catch (e) {}
            var sid = "";
            try { sid = ysyCurrentSessionId() || ""; } catch (e) {}
            try {
              if (window.YsyBridge && window.YsyBridge.openTeam) {
                window.YsyBridge.openTeam(String(sid));
              } else if (window.YsyBridge && window.YsyBridge.openControls) {
                window.YsyBridge.openControls();
              }
            } catch (e) {}
          });
        }
        if (btn.parentNode !== bar) {
          var submit = null;
          try { submit = bar.querySelector('[data-action="composer-submit"]'); } catch (e) {}
          if (submit && submit.parentNode === bar) bar.insertBefore(btn, submit);
          else bar.appendChild(btn);
        }
        return true;
      } catch (e) { return false; }
    }

    /* ---------- painel flutuante de trabalhos geridos ---------- */
    var ysyJobsState = { snap: null, open: false };
    var YSY_JOB_STATUS = {
      queued: "Na fila", starting: "Iniciando", running: "Em execução",
      waiting_route: "Aguardando rota", done: "Concluído", failed: "Falhou",
      cancelled: "Cancelado"
    };
    function ysyJobTerminal(st) {
      return st === "done" || st === "failed" || st === "cancelled";
    }
    function ysyJobsSetOpen(open) {
      ysyJobsState.open = !!open;
      var panel = document.getElementById("ysy-jobs-panel");
      if (panel) panel.hidden = !ysyJobsState.open;
      if (ysyJobsState.open) ysyRenderJobs();
    }
    function ysyJobsToggle() {
      try { if (window.YsyBridge && window.YsyBridge.tap) window.YsyBridge.tap(); } catch (e) {}
      ysyJobsSetOpen(!ysyJobsState.open);
    }
    function ysyEnsureJobsUi() {
      try {
        if (!document.body) return;
        if (!document.getElementById("ysy-jobs-fab")) {
          var fab = document.createElement("button");
          fab.id = "ysy-jobs-fab";
          fab.type = "button";
          fab.setAttribute("data-visible", "0");
          fab.setAttribute("aria-label", "Trabalhos em segundo plano e equipe");
          fab.innerHTML = '<span class="ysy-jobs-spark"></span><span class="ysy-jobs-count">Trabalhos</span>';
          fab.addEventListener("click", function (ev) {
            try { ev.preventDefault(); ev.stopPropagation(); } catch (e) {}
            ysyJobsToggle();
          });
          document.body.appendChild(fab);
        }
        if (!document.getElementById("ysy-jobs-panel")) {
          var panel = document.createElement("div");
          panel.id = "ysy-jobs-panel";
          panel.hidden = true;
          panel.setAttribute("role", "dialog");
          panel.setAttribute("aria-label", "Trabalhos geridos");
          document.body.appendChild(panel);
          document.addEventListener("click", function (ev) {
            if (!ysyJobsState.open) return;
            var t = ev.target;
            if (t && t.closest && (t.closest("#ysy-jobs-panel") || t.closest("#ysy-jobs-fab"))) return;
            ysyJobsSetOpen(false);
          }, true);
        }
      } catch (e) {}
    }
    function ysyRenderJobs() {
      ysyEnsureJobsUi();
      var fab = document.getElementById("ysy-jobs-fab");
      var panel = document.getElementById("ysy-jobs-panel");
      if (!fab || !panel) return;
      var snap = ysyJobsState.snap;
      var jobs = snap && snap.jobs && snap.jobs.length ? snap.jobs : [];
      var active = snap ? (Number(snap.active) || 0) : 0;
      var queued = snap ? (Number(snap.queued) || 0) : 0;
      var routeBusy = !!(snap && snap.routeBusy);
      var nonTerminal = 0;
      for (var i = 0; i < jobs.length; i++) {
        if (!ysyJobTerminal(jobs[i] && jobs[i].status)) nonTerminal++;
      }
      var show = nonTerminal > 0;
      fab.setAttribute("data-visible", show ? "1" : "0");
      fab.setAttribute("data-busy", (routeBusy || queued > 0) ? "1" : "0");
      var label = active > 0 ? (active + (active > 1 ? " ativos" : " ativo")) : "Trabalhos";
      if (queued > 0) label += " · " + queued + " na fila";
      var countEl = fab.querySelector(".ysy-jobs-count");
      if (countEl && countEl.textContent !== label) countEl.textContent = label;
      fab.title = routeBusy
        ? "WARP/WarpGuard ocupado — a fila espera a rota estabilizar"
        : "Trabalhos geridos (subagentes e segundo plano)";
      if (!show) {
        if (ysyJobsState.open) ysyJobsSetOpen(false);
        return;
      }
      if (!ysyJobsState.open) return;
      // Reconstroi o painel apenas quando aberto.
      panel.textContent = "";
      var head = document.createElement("div");
      head.className = "ysy-jobs-head";
      var title = document.createElement("div");
      title.className = "ysy-jobs-title";
      title.textContent = "Trabalhos";
      var sub = document.createElement("div");
      sub.className = "ysy-jobs-sub";
      sub.textContent = active + "/" + (Number(snap.max) || 3) + " ativos" +
        (queued > 0 ? " · " + queued + " na fila" : "") +
        (routeBusy ? " · rota ocupada" : "");
      var stack = document.createElement("div");
      stack.style.cssText = "flex:1;min-width:0;display:flex;flex-direction:column";
      stack.appendChild(title);
      stack.appendChild(sub);
      head.appendChild(stack);
      var openBtn = document.createElement("button");
      openBtn.type = "button";
      openBtn.className = "ysy-jobs-open";
      openBtn.textContent = "Central";
      openBtn.addEventListener("click", function (ev) {
        try { ev.preventDefault(); ev.stopPropagation(); } catch (e) {}
        ysyJobsSetOpen(false);
        try { if (window.YsyBridge && window.YsyBridge.openTaskCenter) window.YsyBridge.openTaskCenter(); } catch (e) {}
      });
      head.appendChild(openBtn);
      panel.appendChild(head);

      var list = jobs.slice();
      list.sort(function (a, b) {
        var ta = ysyJobTerminal(a.status), tb = ysyJobTerminal(b.status);
        if (ta !== tb) return ta ? 1 : -1;
        var ca = Number(a.createdAt) || 0, cb = Number(b.createdAt) || 0;
        return ta ? cb - ca : ca - cb;
      });
      for (var j = 0; j < list.length; j++) {
        var job = list[j] || {};
        var st = job.status || "queued";
        var row = document.createElement("button");
        row.type = "button";
        row.className = "ysy-job-row";
        row.setAttribute("data-status", st);
        var dot = document.createElement("span");
        dot.className = "ysy-job-dot";
        row.appendChild(dot);
        var main = document.createElement("div");
        main.className = "ysy-job-main";
        var name = document.createElement("div");
        name.className = "ysy-job-name";
        name.textContent = job.title || (job.kind === "subagent" ? "Subagente" : "Tarefa");
        main.appendChild(name);
        var meta = document.createElement("div");
        meta.className = "ysy-job-meta";
        var bits = [];
        bits.push(job.kind === "task" ? "Segundo plano" : "Equipe");
        if (job.preset) bits.push(job.preset);
        if (job.agent) bits.push(job.agent);
        if (job.model) bits.push(job.model);
        meta.textContent = bits.join(" · ");
        main.appendChild(meta);
        if (job.error && st !== "cancelled") {
          var err = document.createElement("div");
          err.className = "ysy-job-err";
          err.textContent = String(job.error);
          main.appendChild(err);
        }
        row.appendChild(main);
        var state = document.createElement("span");
        state.className = "ysy-job-state";
        state.textContent = YSY_JOB_STATUS[st] || st;
        row.appendChild(state);
        (function (jid, jsid, jst) {
          row.addEventListener("click", function (ev) {
            try { ev.preventDefault(); ev.stopPropagation(); } catch (e) {}
            ysyJobsSetOpen(false);
            if (jsid) {
              try { if (window.YsyBridge && window.YsyBridge.openSession) window.YsyBridge.openSession(String(jsid)); } catch (e) {}
            } else {
              try { if (window.YsyBridge && window.YsyBridge.openTaskCenter) window.YsyBridge.openTaskCenter(); } catch (e) {}
            }
          });
        })(job.id || "", job.sessionId || "", st);
        panel.appendChild(row);
      }
      if (routeBusy) {
        var warn = document.createElement("div");
        warn.className = "ysy-jobs-sub";
        warn.style.cssText = "padding:8px 2px 2px";
        warn.textContent = "WARP/WarpGuard ocupado: a fila espera a rota estabilizar.";
        panel.appendChild(warn);
      }
    }
    window.__ysyUpdateJobs = function (snap) {
      try {
        if (typeof snap === "string") snap = JSON.parse(snap);
        if (!snap || typeof snap !== "object") return;
        ysyJobsState.snap = snap;
        ysyRenderJobs();
      } catch (e) {}
    };
    window.__ysyRefreshJobs = function () {
      try {
        if (window.YsyBridge && window.YsyBridge.jobs) {
          window.__ysyUpdateJobs(JSON.parse(window.YsyBridge.jobs()));
        }
      } catch (e) {}
    };

    function ysyMarkActiveRow(el) {
      var all = document.querySelectorAll('[data-component="home-session-row-container"][data-ysy-active="1"]');
      for (var i = 0; i < all.length; i++) {
        if (all[i] !== el) all[i].removeAttribute("data-ysy-active");
      }
      if (el && el.getAttribute("data-ysy-active") !== "1") el.setAttribute("data-ysy-active", "1");
    }

    function ysyEnhanceSidebar() {
      var rows = document.querySelectorAll('[data-component="home-session-row-container"]');
      if (!rows.length) return;
      var cur = ysyCurrentSessionId();
      for (var i = 0; i < rows.length; i++) {
        var row = rows[i];
        var id = row.getAttribute("data-session-id") || "";
        var active = false;
        if (cur && id && id === cur) active = true;
        if (row.querySelector('[data-component="home-session-row"][aria-current="page"]') ||
            row.querySelector('[data-component="home-session-row"][data-selected]')) active = true;
        if (active && row.getAttribute("data-ysy-active") !== "1") {
          row.setAttribute("data-ysy-active", "1");
        } else if (!active && cur && row.getAttribute("data-ysy-active") === "1") {
          row.removeAttribute("data-ysy-active");
        }
      }
    }

    function ysyEnhanceTools() {
      var wraps = document.querySelectorAll('[data-component="tool-part-wrapper"]');
      for (var i = 0; i < wraps.length; i++) ysyEnhanceTool(wraps[i]);
    }

    function ysyEnhanceAll() {
      try { ysyEnsureEmptyHero(); } catch (e) {}
      try { ysyEnhanceMessages(); } catch (e) {}
      try { ysyEnhanceTools(); } catch (e) {}
      try { ysyEnhanceSidebar(); } catch (e) {}
      try { ysyEnsureTeamButton(); } catch (e) {}
      try { ysySyncHasAttrs(); } catch (e) {}
    }

    /* ---------- aprimoramento incremental (sem varredura da pagina inteira) ---------- */
    var ysyDirtyMessages = new Set();
    var ysyDirtyTools = new Set();
    var ysyDirty = {
      hero: false, chrome: false, sessionBrands: false,
      sidebar: false, hideRows: false, route: false, dialog: false, has: false
    };
    var ysyFlushQueued = false;
    var ysyObs = null;
    var ysyLastRoute = "";
    var YSY_OWN_SEL = "#ysy-pill,#ysy-brand,#ysy-home-brand,#ysy-drawer-brand,#ysy-empty-hero," +
      ".ysy-avatar,.ysy-tool-chip,.ysy-tool-status,.ysy-session-brand,#ysy-theme";

    function ysyIsOwnedNode(node) {
      try {
        if (!node) return true;
        var el = node.nodeType === 1 ? node : node.parentElement;
        if (!el) return true;
        if (el.id && el.id.indexOf("ysy-") === 0) return true;
        return !!(el.closest && el.closest(YSY_OWN_SEL));
      } catch (e) { return false; }
    }

    function ysyQueueNode(node) {
      var el = node && node.nodeType === 3 ? node.parentNode : node;
      if (!el || el.nodeType !== 1) return;
      if (ysyIsOwnedNode(el)) return;
      var inToolOutput = false;
      try { inToolOutput = !!el.closest('[data-component="tool-output"]'); } catch (e) {}
      var msg = null, tool = null;
      try {
        msg = el.closest('[data-slot="session-turn-message-container"]');
        tool = el.closest('[data-component="tool-part-wrapper"]');
      } catch (e) {}
      if (msg) ysyDirtyMessages.add(msg);
      if (tool && !inToolOutput) ysyDirtyTools.add(tool);
      if (inToolOutput) return;
      try {
        if (el.closest('[data-component="dialog-v2"]') || el.matches('[data-component="dialog-v2"]')) ysyDirty.dialog = true;
        if (el.closest('[data-component="tabs-v2"], [data-component="tabs"], [data-slot="session-mobile-view-tabs"], .session-review-v2-tabs-bar, [data-component="dialog-v2"], [data-component="settings-row"], [data-slot="model-selector-drawer"]') ||
            el.matches('[data-component="tabs-v2"], [data-component="tabs"], [data-slot="session-mobile-view-tabs"], .session-review-v2-tabs-bar, [data-component="dialog-v2"], [data-component="settings-row"], [data-slot="model-selector-drawer"]')) {
          ysyDirty.has = true;
        }
        if (el.closest('[data-slot="composer-touch-bar"], [data-slot="composer-touch-bar-mount"]') ||
            el.matches('[data-slot="composer-touch-bar"], [data-slot="composer-touch-bar-mount"]')) {
          ysyDirty.chrome = true;
        }
        if (el.closest('[data-component="new-session"]') || el.matches('[data-component="new-session"]')) ysyDirty.hero = true;
        if (el.closest('[data-session-title]') || el.matches('[data-session-title]')) ysyDirty.sessionBrands = true;
        if (el.closest('[data-slot="home-session-row-container"]') || el.matches('[data-slot="home-sessions-list"]')) ysyDirty.sidebar = true;
        if (el.closest('[data-component="settings-row"]') || el.matches('[data-component="settings-row"]')) ysyDirty.hideRows = true;
        if (el.closest('header[data-slot="titlebar-v2"]') || el.matches('header[data-slot="titlebar-v2"]') ||
            el.closest('[data-slot="home-panel"]') || el.matches('[data-slot="home-panel"]') ||
            el.closest('[data-slot="mobile-tabs-drawer"]') || el.matches('[data-slot="mobile-tabs-drawer"]')) {
          ysyDirty.chrome = true;
        }
      } catch (e) {}
    }

    function ysyQueueSubtree(node) {
      if (!node || node.nodeType !== 1) return;
      if (ysyIsOwnedNode(node)) return;
      ysyQueueNode(node);
      try {
        var msgs = node.querySelectorAll('[data-slot="session-turn-message-container"]');
        for (var i = 0; i < msgs.length; i++) if (!ysyIsOwnedNode(msgs[i])) ysyDirtyMessages.add(msgs[i]);
        var tools = node.querySelectorAll('[data-component="tool-part-wrapper"]');
        for (var j = 0; j < tools.length; j++) ysyDirtyTools.add(tools[j]);
        if (node.querySelector('[data-slot="home-sessions-list"], [data-component="home-session-row-container"]')) ysyDirty.sidebar = true;
        if (node.querySelector('[data-component="settings-row"]')) ysyDirty.hideRows = true;
        if (node.matches('[data-component="dialog-v2"]') || node.querySelector('[data-component="dialog-v2"]')) ysyDirty.dialog = true;
        if (node.matches('[data-component="tabs-v2"], [data-component="tabs"], [data-slot="session-mobile-view-tabs"], .session-review-v2-tabs-bar, [data-component="dialog-v2"], [data-component="settings-row"], [data-slot="model-selector-drawer"]') ||
            node.querySelector('[data-component="tabs-v2"], [data-component="tabs"], [data-slot="session-mobile-view-tabs"], .session-review-v2-tabs-bar, [data-component="dialog-v2"], [data-component="settings-row"], [data-slot="model-selector-drawer"]')) {
          ysyDirty.has = true;
        }
        if (node.matches('[data-slot="composer-touch-bar"], [data-slot="composer-touch-bar-mount"]') ||
            node.querySelector('[data-slot="composer-touch-bar"], [data-slot="composer-touch-bar-mount"]')) {
          ysyDirty.chrome = true;
        }
        if (node.querySelector('[data-session-title]')) ysyDirty.sessionBrands = true;
        if (node.querySelector('header[data-slot="titlebar-v2"], [data-slot="home-panel"], [data-slot="mobile-tabs-drawer"]')) ysyDirty.chrome = true;
        if (node.querySelector('[data-component="new-session"]')) ysyDirty.hero = true;
      } catch (e) {}
    }

    function ysyQueueFlush() {
      if (ysyFlushQueued) return;
      ysyFlushQueued = true;
      var raf = window.requestAnimationFrame || function (fn) { return setTimeout(fn, 16); };
      raf(ysyFlushDirty);
    }

    function ysyFlushDirty() {
      ysyFlushQueued = false;
      try {
        var msgs = ysyDirtyMessages;
        ysyDirtyMessages = new Set();
        msgs.forEach(function (c) { try { ysyEnhanceMessageContainer(c); } catch (e) {} });
        var tools = ysyDirtyTools;
        ysyDirtyTools = new Set();
        tools.forEach(function (w) { try { ysyEnhanceTool(w); } catch (e) {} });
        if (ysyDirty.hero) { ysyDirty.hero = false; try { ysyEnsureEmptyHero(); } catch (e) {} }
        if (ysyDirty.hideRows) { ysyDirty.hideRows = false; try { ysyHideLockedRows(); } catch (e) {} }
        if (ysyDirty.has) { ysyDirty.has = false; try { ysySyncHasAttrs(); } catch (e) {} }
        if (ysyDirty.sidebar) { ysyDirty.sidebar = false; try { ysyEnhanceSidebar(); } catch (e) {} }
        if (ysyDirty.sessionBrands) { ysyDirty.sessionBrands = false; try { ysyEnsureSessionBrands(); } catch (e) {} }
        if (ysyDirty.chrome) {
          ysyDirty.chrome = false;
          try { ysyEnsurePill(); ysyEnsureBrand(); } catch (e) {}
          try { ysyEnsureHomeBrand(); } catch (e) {}
          try { ysyEnsureDrawerBrand(); } catch (e) {}
          try { ysyEnsureTeamButton(); } catch (e) {}
        }
        if (ysyDirty.route) {
          ysyDirty.route = false;
          ysyDirty.dialog = true;
          ysyDirty.has = true;
          try { ysyEnsureEmptyHero(); } catch (e) {}
          try { ysyEnsureChrome(); } catch (e) {}
          try { ysyEnsureTeamButton(); } catch (e) {}
          try { ysyHideLockedRows(); } catch (e) {}
          try { ysyEnhanceSidebar(); } catch (e) {}
        }
        if (ysyDirty.dialog) {
          ysyDirty.dialog = false;
          try { ysyDismissUpsell(); } catch (e) {}
        }
        if (ysyObs) { try { ysyObs.takeRecords(); } catch (e) {} }
      } catch (e) {}
    }

    function ysyOnMutations(records) {
      if (!records || !records.length) return;
      for (var i = 0; i < records.length; i++) {
        var r = records[i];
        if (r.type === "attributes") {
          var at = r.target;
          if (at && at.nodeType === 1 && !ysyIsOwnedNode(at)) {
            try {
              if (at.matches('[data-component="tabs-v2"], [data-component="tabs"], [data-slot="session-mobile-view-tabs"], .session-review-v2-tabs-bar, [data-component="dialog-v2"], [data-component="settings-row"], [data-slot="model-selector-drawer"]') ||
                  at.closest('[data-component="tabs-v2"], [data-component="tabs"], [data-slot="session-mobile-view-tabs"], .session-review-v2-tabs-bar, [data-component="dialog-v2"], [data-component="settings-row"], [data-slot="model-selector-drawer"]')) {
                ysyDirty.has = true;
              }
            } catch (e) {}
          }
          continue;
        }
        if (r.type !== "childList") continue;
        var target = r.target;
        if (ysyIsOwnedNode(target)) continue;
        ysyQueueNode(target);
        var added = r.addedNodes;
        if (added && added.length) {
          for (var j = 0; j < added.length; j++) ysyQueueSubtree(added[j]);
        }
        var removed = r.removedNodes;
        if (removed && removed.length) {
          for (var k = 0; k < removed.length; k++) {
            var n = removed[k];
            if (!n || n.nodeType !== 1 || ysyIsOwnedNode(n)) continue;
            try {
              if (n.matches('[data-component="new-session"]')) ysyDirty.hero = true;
              if (n.matches('[data-slot="home-panel"], [data-slot="mobile-tabs-drawer"]')) ysyDirty.chrome = true;
              if (n.matches('[data-session-title]')) ysyDirty.sessionBrands = true;
              if (n.matches('[data-component="home-session-row-container"], [data-slot="home-sessions-list"]')) ysyDirty.sidebar = true;
              if (n.matches('[data-component="settings-row"]')) ysyDirty.hideRows = true;
            } catch (e) {}
          }
        }
        if (target && target.nodeType === 1) {
          try {
            if (target.matches('[data-component="new-session"]')) ysyDirty.hero = true;
            if (target.matches('[data-component="settings-row"]')) ysyDirty.hideRows = true;
            if (target.matches('[data-session-title]')) ysyDirty.sessionBrands = true;
            if (target.matches('[data-slot="home-sessions-list"], [data-slot="home-panel"]')) ysyDirty.sidebar = ysyDirty.chrome = true;
            if (target.matches('[data-slot="mobile-tabs-drawer"]')) ysyDirty.chrome = true;
          } catch (e) {}
        }
      }
      ysyQueueFlush();
    }

    function ysyOnRouteChange() {
      try {
        var href = location.href;
        if (href === ysyLastRoute) return;
        ysyLastRoute = href;
        ysyDirty.route = true;
        ysyDirty.sessionBrands = true;
        ysyDirty.sidebar = true;
        ysyDirty.hero = true;
        ysyDirty.chrome = true;
        ysyDirty.dialog = true;
        ysyQueueFlush();
      } catch (e) {}
    }

    /* ---------- teclado: manter o foco no editor ao enviar ---------- */
    var ysyOrigBlur = null;
    var ysyOrigFocus = null;
    var ysySubmitUntil = 0;
    var ysyKeyboardGuardOn = false;

    function ysyIsComposerEditor(el) {
      try {
        if (!el || el.nodeType !== 1) return false;
        if (el.matches && el.matches('[data-component="composer-editor"]')) return true;
        return !!(el.closest && el.closest('[data-component="composer-editor"]'));
      } catch (e) { return false; }
    }

    function ysyEditorActive(ed) {
      try {
        var ae = document.activeElement;
        if (!ae) return false;
        if (ae === ed) return true;
        return ed.contains && ed.contains(ae);
      } catch (e) { return false; }
    }

    function ysyKeepEditorFocus() {
      try {
        if (Date.now() >= ysySubmitUntil) return;
        if (document.visibilityState && document.visibilityState !== "visible") return;
        var ae = document.activeElement;
        if (ae && ae !== document.body && ae !== document.documentElement) {
          var editable = false;
          try {
            editable = !!(ae.matches && ae.matches('input,textarea,select,[contenteditable="true"]')) ||
              !!(ae.isContentEditable) || !!(ae.closest && ae.closest('[contenteditable="true"]'));
          } catch (e) {}
          if (editable) return;
        }
        var ed = document.querySelector('[data-component="composer"] [data-component="composer-editor"]') ||
          document.querySelector('[data-component="composer-editor"]');
        if (!ed || !ed.isConnected) return;
        if (ysyOrigFocus) ysyOrigFocus.call(ed, { preventScroll: true });
        else ed.focus();
      } catch (e) {}
    }

    function ysyArmSubmitWindow() {
      ysySubmitUntil = Date.now() + 1000;
      try {
        setTimeout(ysyKeepEditorFocus, 0);
        setTimeout(ysyKeepEditorFocus, 90);
        setTimeout(ysyKeepEditorFocus, 260);
      } catch (e) {}
    }

    function ysyInComposerArea(el) {
      try {
        return !!(el && el.closest && el.closest(
          '[data-component="composer"],[data-component="session-composer-dock"],' +
          '[data-slot="composer-touch-bar"],[data-slot="composer-touch-bar-mount"],' +
          '[data-slot="composer-controls"]'));
      } catch (e) { return false; }
    }

    function ysyIsInteractiveControl(el) {
      try {
        return !!(el && el.closest && el.closest(
          'a[href],button,input,textarea,select,label,summary,' +
          '[role="button"],[role="link"],[role="menuitem"],[role="option"],' +
          '[role="tab"],[role="checkbox"],[role="switch"],[contenteditable="true"],' +
          '[data-action],[data-component="button-v2"]'));
      } catch (e) { return false; }
    }

    /** Tocar/arrastar fora do compositor tira o foco do editor e fecha o
     *  teclado (o sistema anima o fechamento e o MainActivity acompanha).
     *  Botoes, links e o proprio compositor continuam com o comportamento normal. */
    function ysyDismissComposerOutside(target, ev) {
      try {
        if (ev && ev.type === "mousedown" && ev.button !== 0) return;
        var ae = document.activeElement;
        if (!ae || !ysyIsComposerEditor(ae)) return;
        if (!target || target.nodeType !== 1) target = target && target.parentElement;
        if (!target) return;
        if (ysyInComposerArea(target)) return;
        if (ysyIsInteractiveControl(target)) return;
        // Cancelar a janela de protecao do envio: o utilizador pediu para sair.
        ysySubmitUntil = 0;
        var blur = ysyOrigBlur || HTMLElement.prototype.blur;
        try { blur.call(ae); } catch (e) { try { ae.blur(); } catch (e2) {} }
      } catch (e) {}
    }

    function ysyInstallKeyboardGuard() {
      if (ysyKeyboardGuardOn) return;
      ysyKeyboardGuardOn = true;
      try {
        ysyOrigBlur = HTMLElement.prototype.blur;
        ysyOrigFocus = HTMLElement.prototype.focus;
        HTMLElement.prototype.blur = function () {
          try {
            if (Date.now() < ysySubmitUntil && ysyIsComposerEditor(this) && ysyEditorActive(this)) {
              return;
            }
          } catch (e) {}
          return ysyOrigBlur.apply(this, arguments);
        };
      } catch (e) {}
      try {
        document.addEventListener("click", function (ev) {
          var t = ev.target;
          if (!t || !t.closest) return;
          var btn = t.closest('[data-action="composer-submit"][data-variant="submit"], [data-action="composer-alternate-delivery"]');
          if (btn && !btn.disabled) ysyArmSubmitWindow();
        }, true);
        document.addEventListener("submit", function (ev) {
          var f = ev.target;
          if (f && f.matches && f.matches('form[data-component="composer"]')) ysyArmSubmitWindow();
        }, true);
        document.addEventListener("keydown", function (ev) {
          if (!ev || ev.key !== "Enter" || ev.shiftKey || ev.isComposing || ev.keyCode === 229) return;
          if (ev.repeat) return;
          var t = ev.target;
          if (!t || !t.closest) return;
          if (t.closest('[data-component="composer-editor"]')) ysyArmSubmitWindow();
        }, true);
        var outsideHandler = function (ev) {
          ysyDismissComposerOutside(ev.target, ev);
        };
        if (window.PointerEvent) {
          document.addEventListener("pointerdown", outsideHandler, { capture: true, passive: true });
        } else {
          document.addEventListener("touchstart", outsideHandler, { capture: true, passive: true });
          document.addEventListener("mousedown", outsideHandler, { capture: true, passive: true });
        }
      } catch (e) {}
    }

    var ysyEnhanceListenersOn = false;
    function ysyBindEnhanceListeners() {
      if (ysyEnhanceListenersOn) return;
      ysyEnhanceListenersOn = true;
      try {
        document.addEventListener("mousedown", function (ev) {
          var t = ev.target;
          var chip = t && t.closest ? t.closest(".ysy-suggestion") : null;
          if (chip) ev.preventDefault();
        }, true);
        document.addEventListener("click", function (ev) {
          var t = ev.target;
          if (!t || !t.closest) return;
          var chip = t.closest(".ysy-suggestion");
          if (chip) {
            ev.preventDefault();
            ev.stopPropagation();
            try { if (window.YsyBridge && window.YsyBridge.tap) window.YsyBridge.tap(); } catch (e) {}
            ysyInsertComposer(chip.getAttribute("data-prompt") || "");
            return;
          }
          var row = t.closest('[data-component="home-session-row-container"]');
          if (row) ysyMarkActiveRow(row);
        }, true);
      } catch (e) {}
    }

    /* esquema sempre a seguir o sistema */
    function ysySyncScheme() {
      try {
        var html = document.documentElement;
        if (!html) return;
        if (html.dataset.theme !== "oc-2") html.dataset.theme = "oc-2";
        var want = ysySysDark() ? "dark" : "light";
        if (html.dataset.colorScheme !== want) html.dataset.colorScheme = want;
        var meta = document.querySelector('meta[name="theme-color"]');
        if (meta) meta.setAttribute("content", want === "dark" ? "#0B0D10" : "#FBFDFC");
      } catch (e) {}
    }
    ysySyncScheme();
    try {
      var mq = window.matchMedia ? matchMedia("(prefers-color-scheme: dark)") : null;
      if (mq) {
        if (mq.addEventListener) mq.addEventListener("change", ysySyncScheme);
        else if (mq.addListener) mq.addListener(ysySyncScheme);
      }
      window.addEventListener("storage", function (e) {
        try {
          if (e && (e.key === "opencode-color-scheme" || e.key === "opencode-theme-id")) {
            window.__ysyRealSetItem && window.__ysyRealSetItem.call(localStorage,
              "opencode-color-scheme", "system");
            window.__ysyRealSetItem && window.__ysyRealSetItem.call(localStorage,
              "opencode-theme-id", "oc-2");
            ysySyncScheme();
          }
        } catch (x) {}
      });
      new MutationObserver(ysySyncScheme).observe(document.documentElement, {
        attributes: true,
        attributeFilter: ["data-color-scheme", "data-theme"]
      });
    } catch (e) {}

    /* Substitui os :has() do CSS por atributos geridos aqui (abarate o custo
       de recálculo de estilo no WebView). */
    function ysySyncHasAttrs() {
      try {
        var wraps = document.querySelectorAll(
          '[data-slot="tabs-v2-trigger-wrapper"],[data-slot="tabs-trigger-wrapper"]');
        for (var i = 0; i < wraps.length; i++) {
          var w = wraps[i];
          var on = false;
          try { on = !!(w.hasAttribute("data-selected") || w.querySelector("[data-selected]")); } catch (e) {}
          if (on) {
            if (w.getAttribute("data-ysy-sel") !== "1") w.setAttribute("data-ysy-sel", "1");
          } else if (w.hasAttribute("data-ysy-sel")) {
            w.removeAttribute("data-ysy-sel");
          }
        }
        var dialogs = document.querySelectorAll('[data-component="dialog-v2"]');
        for (var j = 0; j < dialogs.length; j++) {
          var d = dialogs[j];
          var dm = false;
          try { dm = !!d.querySelector(".model-dialog"); } catch (e) {}
          if (dm) {
            if (d.getAttribute("data-ysy-model-dialog") !== "1") d.setAttribute("data-ysy-model-dialog", "1");
          } else if (d.hasAttribute("data-ysy-model-dialog")) {
            d.removeAttribute("data-ysy-model-dialog");
          }
        }
        var rows = document.querySelectorAll('[data-component="settings-row"]');
        for (var k = 0; k < rows.length; k++) {
          var r = rows[k];
          var ctl = null;
          try { ctl = r.querySelector('[data-slot="settings-row-control"]'); } catch (e) {}
          var chk = false;
          if (ctl) {
            try { chk = !!ctl.querySelector('[data-checked],[aria-checked="true"],[data-state="checked"]'); } catch (e) {}
          }
          if (chk) {
            if (r.getAttribute("data-ysy-checked") !== "1") r.setAttribute("data-ysy-checked", "1");
          } else if (r.hasAttribute("data-ysy-checked")) {
            r.removeAttribute("data-ysy-checked");
          }
        }
      } catch (e) {}
    }

    /* linhas de tema/fonte/shell: reforco por JS (WebView sem :has) */
    function ysyHideLockedRows() {
      try {
        var rows = document.querySelectorAll('[data-component="settings-row"]');
        for (var i = 0; i < rows.length; i++) {
          var row = rows[i];
          if (row.getAttribute("data-ysy-hidden") === "1") {
            if (row.style.getPropertyValue("display") !== "none") {
              row.style.setProperty("display", "none", "important");
            }
            continue;
          }
          var hide = false;
          var act = row.querySelector("[data-action]");
          if (act) {
            var a = (act.getAttribute("data-action") || "").toLowerCase();
            if (a === "settings-shell" || a === "settings-theme" || a === "settings-color-scheme" ||
                a === "settings-font" || a === "settings-ui-font" || a === "settings-terminal-font" ||
                a === "settings-code-font" || a.indexOf("settings-theme") === 0 ||
                a.indexOf("settings-color-scheme") === 0 || a.indexOf("settings-font") === 0 ||
                a.indexOf("settings-code-font") === 0) hide = true;
          }
          if (!hide) {
            var title = row.querySelector('[data-slot="settings-row-title"]') ||
                        row.querySelector('[data-slot="settings-row-copy"]');
            var txt = title ? (title.textContent || "").replace(/\s+/g, " ").trim().toLowerCase() : "";
            if (/(^|\s)(theme|color scheme|colour scheme|code font|terminal font|ui font|font|tema|esquema de colores?|esquema de cores|fuente|fonte|tipograf\w*|shell)(\s|$)/.test(txt) ||
                /配色|主题|代码字体|终端字体|界面字体/.test(txt)) hide = true;
          }
          if (hide) {
            row.setAttribute("data-ysy-hidden", "1");
            row.style.setProperty("display", "none", "important");
          }
        }
      } catch (e) {}
    }

    var pillStatus = {
      server: false, warp: false, warpRunning: false, warpRotating: false,
      warpReady: false, guard: false, autoJb: false, autoJbActive: false
    };
    function ysyUpdatePill() {
      var b = document.getElementById("ysy-pill");
      if (!b) return;
      b.setAttribute("data-server", pillStatus.server ? "1" : "0");
      b.setAttribute("data-auto-jb", pillStatus.autoJbActive ? "1" : "0");
      var tip = "YsyCode · " + (pillStatus.server ? "servidor ativo" : "servidor parado") +
        (pillStatus.warpRunning ? " · WARP ativo" :
          (pillStatus.warp ? " · WARP ligado" : "")) +
        (pillStatus.guard ? " · WarpGuard ligado" : "") +
        (pillStatus.autoJbActive ? " · Auto JB ativo" : "");
      b.title = tip;
      b.setAttribute("aria-label", tip);
    }
    window.__ysySetStatus = function (s) {
      try {
        if (!s || typeof s !== "object") return;
        for (var k in s) {
          if (Object.prototype.hasOwnProperty.call(pillStatus, k)) pillStatus[k] = !!s[k];
        }
        ysyUpdatePill();
      } catch (e) {}
    };
    window.__ysyRefreshStatus = function () {
      try {
        if (window.YsyBridge && window.YsyBridge.status) {
          window.__ysySetStatus(JSON.parse(window.YsyBridge.status()));
        }
      } catch (e) {}
    };
    /* Com WARP verificado + WarpGuard, o WarpGuard troca a rota e retoma a
       sessao sozinho. O aviso de limite free do runtime so interrompe a
       conversa: fecha pelo X (que apenas fecha, sem abrir "conectar provedor"
       nem marcar "nao mostrar novamente"). */
    var ysyUpsellTimer = null;
    function ysyDismissUpsell() {
      try {
        var dialogs = document.querySelectorAll('[data-component="dialog-v2"]');
        var candidates = [];
        for (var i = 0; i < dialogs.length; i++) {
          var d = dialogs[i];
          if (d.getAttribute("data-ysy-upsell") === "1") continue;
          if (!d.querySelector('canvas[data-slot="go-upsell-hero"]')) continue;
          if (!d.querySelector('[data-slot="dialog-close-button"]')) continue;
          candidates.push(d);
        }
        if (!candidates.length) return;
        if (typeof window.__ysyRefreshStatus === "function") window.__ysyRefreshStatus();
        if (!pillStatus.warpReady) {
          // WARP ainda verificando: tenta de novo so este dialogo, sem
          // varrer o DOM em cada quadro do streaming.
          if (!ysyUpsellTimer) {
            ysyUpsellTimer = setTimeout(function () {
              ysyUpsellTimer = null;
              ysyDismissUpsell();
            }, 1000);
          }
          return;
        }
        for (var j = 0; j < candidates.length; j++) {
          var dlg = candidates[j];
          if (dlg.getAttribute("data-ysy-upsell") === "1") continue;
          dlg.setAttribute("data-ysy-upsell", "1");
          var btn = dlg.querySelector('[data-slot="dialog-close-button"]');
          if (btn) {
            try { if (window.YsyBridge && window.YsyBridge.tap) window.YsyBridge.tap(); } catch (e) {}
            btn.click();
          }
        }
      } catch (e) {}
    }

    var YSY_LOGO = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="1" y="1" width="22" height="22" rx="6.5" fill="#0B0D10" stroke="#1F3A3C" stroke-width="1"/><path d="M7 7.2 12 13.1 17 7.2" fill="none" stroke="#E6EDF3" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/><path d="M12 13.1v4.6" fill="none" stroke="#E6EDF3" stroke-width="2.2" stroke-linecap="round"/><rect x="15.4" y="4.6" width="3.2" height="3.2" rx=".6" fill="#5EEAD4"/></svg>';

    function ysyFindRightGroup(header) {
      var exact = header.querySelector("div.relative.z-20.flex.shrink-0.items-center.justify-end");
      if (exact) return exact;
      var divs = header.querySelectorAll("div");
      for (var i = 0; i < divs.length; i++) {
        var c = divs[i].className;
        if (typeof c === "string" && c.indexOf("z-20") >= 0 &&
            c.indexOf("shrink-0") >= 0 && c.indexOf("items-center") >= 0) return divs[i];
      }
      return null;
    }

    function ysyEnsurePill() {
      try {
        if (document.getElementById("ysy-pill")) return true;
        if (!document.body) return false;
        var header = document.querySelector('header[data-slot="titlebar-v2"]');
        if (!header) return false;
        var right = ysyFindRightGroup(header);
        var btn = document.createElement("button");
        btn.id = "ysy-pill";
        btn.type = "button";
        btn.title = "YsyCode";
        btn.setAttribute("aria-label", "YsyCode");
        btn.innerHTML = YSY_LOGO + "<span>Ysy</span><span class=\"ysy-dot\"></span>";
        btn.addEventListener("click", function (ev) {
          try { ev.preventDefault(); ev.stopPropagation(); } catch (e) {}
          try { if (window.YsyBridge && window.YsyBridge.openControls) window.YsyBridge.openControls(); } catch (e) {}
        });
        if (right) right.insertBefore(btn, right.firstChild);
        else { btn.className = "ysy-abs"; header.appendChild(btn); }
        ysyUpdatePill();
        setTimeout(window.__ysyRefreshStatus, 60);
        return true;
      } catch (e) { return false; }
    }

    /* ---------- identidade YsyCode no header, home e drawer ---------- */
    var YSY_IMG_SRC = "/ysy-assets/ysy-logo.png";

    function ysyLogoImg(className) {
      var img = document.createElement("img");
      img.src = YSY_IMG_SRC;
      img.alt = "";
      img.setAttribute("aria-hidden", "true");
      if (className) img.className = className;
      return img;
    }

    function ysyBuildBrand() {
      var el = document.createElement("span");
      el.id = "ysy-brand";
      el.setAttribute("aria-hidden", "true");
      el.appendChild(ysyLogoImg(""));
      var w = document.createElement("span");
      w.className = "ysy-brand-word";
      w.innerHTML = "Ysy<em>Code</em>";
      el.appendChild(w);
      return el;
    }

    function ysyEnsureBrand() {
      try {
        var header = document.querySelector('header[data-slot="titlebar-v2"]');
        if (!header) return false;
        var right = ysyFindRightGroup(header);
        var pill = document.getElementById("ysy-pill");
        var brand = document.getElementById("ysy-brand");
        if (!brand) brand = ysyBuildBrand();
        if (right) {
          if (brand.classList.contains("ysy-brand-abs")) brand.classList.remove("ysy-brand-abs");
          if (pill && pill.parentNode === right) {
            if (brand.parentNode !== right || brand.nextSibling !== pill) {
              right.insertBefore(brand, pill);
            }
          } else if (brand.parentNode !== right || brand !== right.firstChild) {
            right.insertBefore(brand, right.firstChild);
          }
        } else {
          if (!brand.classList.contains("ysy-brand-abs")) brand.classList.add("ysy-brand-abs");
          if (brand.parentNode !== header) header.appendChild(brand);
        }
        return true;
      } catch (e) { return false; }
    }

    function ysyBuildHomeBrand() {
      var el = document.createElement("div");
      el.id = "ysy-home-brand";
      el.appendChild(ysyLogoImg(""));
      var copy = document.createElement("div");
      copy.className = "ysy-hb-copy";
      var eyebrow = document.createElement("div");
      eyebrow.className = "ysy-hb-eyebrow";
      eyebrow.textContent = "YsyCode";
      copy.appendChild(eyebrow);
      var title = document.createElement("h2");
      title.className = "ysy-hb-title";
      title.innerHTML = "Suas <em>sessões</em>";
      copy.appendChild(title);
      var sub = document.createElement("p");
      sub.className = "ysy-hb-sub";
      sub.textContent = "Continue de onde parou ou comece algo novo com o agente local.";
      copy.appendChild(sub);
      el.appendChild(copy);
      return el;
    }

    function ysyEnsureHomeBrand() {
      try {
        var panel = document.querySelector('[data-slot="home-panel"]');
        var brand = document.getElementById("ysy-home-brand");
        if (!panel) {
          if (brand && brand.parentNode) brand.parentNode.removeChild(brand);
          return;
        }
        if (!brand) brand = ysyBuildHomeBrand();
        if (brand.parentNode !== panel || panel.firstChild !== brand) {
          panel.insertBefore(brand, panel.firstChild);
        }
      } catch (e) {}
    }

    function ysyBuildSessionBrand() {
      var el = document.createElement("span");
      el.className = "ysy-session-brand";
      el.setAttribute("aria-hidden", "true");
      el.appendChild(ysyLogoImg(""));
      var w = document.createElement("span");
      w.className = "ysy-sb-word";
      w.innerHTML = "Ysy<em>Code</em>";
      el.appendChild(w);
      return el;
    }

    function ysyEnsureSessionBrands() {
      try {
        var titles = document.querySelectorAll('[data-session-title]');
        for (var i = 0; i < titles.length; i++) {
          var inner = titles[i].firstElementChild;
          if (!inner) continue;
          var has = false;
          for (var j = 0; j < inner.children.length; j++) {
            if (inner.children[j].classList && inner.children[j].classList.contains("ysy-session-brand")) {
              has = true;
              break;
            }
          }
          if (has) continue;
          inner.insertBefore(ysyBuildSessionBrand(), inner.firstChild);
        }
      } catch (e) {}
    }

    function ysyBuildDrawerBrand() {
      var el = document.createElement("div");
      el.id = "ysy-drawer-brand";
      el.appendChild(ysyLogoImg(""));
      var copy = document.createElement("div");
      copy.className = "ysy-db-copy";
      var title = document.createElement("div");
      title.className = "ysy-db-title";
      title.innerHTML = "Ysy<em>Code</em>";
      copy.appendChild(title);
      var sub = document.createElement("div");
      sub.className = "ysy-db-sub";
      sub.textContent = "Sessões, projetos e controles";
      copy.appendChild(sub);
      el.appendChild(copy);
      return el;
    }

    function ysyEnsureDrawerBrand() {
      try {
        var drawer = document.querySelector('[data-slot="mobile-tabs-drawer"]');
        var brand = document.getElementById("ysy-drawer-brand");
        if (!drawer) {
          if (brand && brand.parentNode) brand.parentNode.removeChild(brand);
          return;
        }
        if (!brand) brand = ysyBuildDrawerBrand();
        if (brand.parentNode !== drawer || drawer.firstChild !== brand) {
          drawer.insertBefore(brand, drawer.firstChild);
        }
      } catch (e) {}
    }

    function ysyEnsureChrome() {
      ysyEnsurePill();
      ysyEnsureBrand();
      ysyEnsureHomeBrand();
      ysyEnsureDrawerBrand();
      ysyEnsureSessionBrands();
    }

    function ysyBoot() {
      ysySyncScheme();
      ysyBindEnhanceListeners();
      ysyInstallKeyboardGuard();
      try { ysyLastRoute = location.href || ""; } catch (e) {}
      ysyEnsureChrome();
      ysyHideLockedRows();
      ysyEnhanceAll();
      ysyEnsureJobsUi();
      ysyRenderJobs();
      try {
        ysyObs = new MutationObserver(ysyOnMutations);
        ysyObs.observe(document.documentElement, {
          childList: true, subtree: true, attributes: true,
          attributeFilter: ["data-selected", "data-checked", "aria-checked", "data-state"]
        });
        try { ysyObs.takeRecords(); } catch (e) {}
      } catch (e) {}
      try {
        var ysyPush = history.pushState;
        var ysyReplace = history.replaceState;
        if (typeof ysyPush === "function") {
          history.pushState = function () {
            var r = ysyPush.apply(this, arguments);
            ysyOnRouteChange();
            return r;
          };
        }
        if (typeof ysyReplace === "function") {
          history.replaceState = function () {
            var r = ysyReplace.apply(this, arguments);
            ysyOnRouteChange();
            return r;
          };
        }
        window.addEventListener("popstate", ysyOnRouteChange);
        window.addEventListener("hashchange", ysyOnRouteChange);
      } catch (e) {}
      try {
        document.addEventListener("visibilitychange", function () {
          if (!document.hidden) {
            ysyLastRoute = "";
            ysyOnRouteChange();
            ysyQueueFlush();
            window.__ysyRefreshStatus();
            window.__ysyRefreshJobs();
            ysySyncScheme();
          }
        });
        window.addEventListener("focus", function () {
          window.__ysyRefreshStatus();
          window.__ysyRefreshJobs();
        });
        setTimeout(window.__ysyRefreshJobs, 300);
      } catch (e) {}
      var ysyTries = 0;
      (function ysyRetryPill() {
        var ok = false;
        try { ok = ysyEnsurePill() && ysyEnsureBrand(); } catch (e) {}
        if (ok || ysyTries++ > 40) return;
        setTimeout(ysyRetryPill, 250);
      })();
    }
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", ysyBoot);
    } else {
      ysyBoot();
    }
  } catch (e) { /* sem tema Ysy */ }

})();
