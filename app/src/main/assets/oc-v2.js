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

  try {
    var shellStyle = document.createElement("style");
    shellStyle.textContent =
      '[data-component="settings-row"]:has([data-action="settings-shell"])' +
      "{display:none!important}";
    (document.head || document.documentElement).appendChild(shellStyle);

    var hasSelector = false;
    try {
      hasSelector = !!(window.CSS && CSS.supports && CSS.supports("selector(:has(*))"));
    } catch (e) {}
    if (!hasSelector) {
      /* WebView antiguo sin :has(): se oculta la fila en cuanto aparece. */
      var hideShellRow = function () {
        var el = document.querySelector('[data-action="settings-shell"]');
        if (!el) return false;
        var row = el.closest ? el.closest('[data-component="settings-row"]') : null;
        if (row) row.style.setProperty("display", "none", "important");
        return true;
      };
      if (!hideShellRow()) {
        var shellObs = new MutationObserver(function () {
          if (hideShellRow()) shellObs.disconnect();
        });
        shellObs.observe(document.documentElement, { childList: true, subtree: true });
      }
    }
  } catch (e) { /* sin ocultar la fila */ }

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
}

/* ---------- forma + detalhes ---------- */
[data-component="button-v2"]{border-radius:8px !important}
[data-component="button-v2"][data-size="small"]{border-radius:6px !important}
[data-titlebar-tab],[data-slot="titlebar-tab-item"]{border-radius:8px !important}
::selection{background:rgba(94,234,212,.30)}
*{accent-color:var(--v2-background-bg-accent,#14b8a6)}

/* ---------- ajustes fixos: esconder linhas de tema/fonte/shell ---------- */
[data-component="settings-row"]:has([data-action="settings-shell"]),
[data-component="settings-row"]:has([data-action="settings-theme"]),
[data-component="settings-row"]:has([data-action="settings-color-scheme"]),
[data-component="settings-row"]:has([data-action="settings-font"]),
[data-component="settings-row"]:has([data-action="settings-ui-font"]),
[data-component="settings-row"]:has([data-action="settings-terminal-font"]),
[data-component="settings-row"]:has([data-action="settings-code-font"]),
[data-component="settings-row"]:has([data-action^="settings-theme"]),
[data-component="settings-row"]:has([data-action^="settings-color-scheme"]),
[data-component="settings-row"]:has([data-action^="settings-font"]){display:none !important}

/* ---------- pill Ysy no header ---------- */
#ysy-pill{display:inline-flex;align-items:center;gap:6px;height:26px;padding:0 9px 0 6px;margin:0 6px 0 2px;border-radius:999px;border:1px solid var(--v2-border-border-base,#2a343d);background:var(--v2-background-bg-layer-02,#171d22);color:var(--v2-text-text-base,#e6edf3);font-family:"Inter Ysy",Inter,system-ui,sans-serif;font-size:12px;font-weight:650;letter-spacing:.1px;line-height:1;flex:0 0 auto;position:relative;z-index:21;cursor:pointer;user-select:none;-webkit-user-select:none;-webkit-tap-highlight-color:transparent;outline:none;box-shadow:0 1px 2px rgba(0,0,0,.22);transition:transform .12s ease,background .12s ease,border-color .12s ease;-webkit-app-region:no-drag;app-region:no-drag}
#ysy-pill:hover{background:var(--v2-background-bg-layer-03,#1f262d);border-color:var(--v2-border-border-strong,#3a4650)}
#ysy-pill:active{transform:scale(.95)}
#ysy-pill:focus-visible{outline:2px solid var(--v2-border-border-focus,#5eead4);outline-offset:2px}
#ysy-pill svg{width:16px;height:16px;display:block;flex:0 0 auto}
#ysy-pill .ysy-dot{width:7px;height:7px;border-radius:50%;background:#4ade80;box-shadow:0 0 0 2px rgba(74,222,128,.16);flex:0 0 auto}
#ysy-pill[data-server="0"] .ysy-dot{background:#f87171;box-shadow:0 0 0 2px rgba(248,113,113,.16)}
#ysy-pill[data-auto-jb="1"]::after{content:"";position:absolute;top:-3px;right:-1px;width:6px;height:6px;border-radius:50%;background:var(--v2-text-text-accent,#5eead4);box-shadow:0 0 0 2px var(--v2-background-bg-deep,#07090b)}
#ysy-pill.ysy-abs{position:absolute;right:8px;top:50%;transform:translateY(-50%);z-index:60}
`;

    var styleEl = document.createElement("style");
    styleEl.id = "ysy-theme";
    styleEl.textContent = YSY_CSS;
    (document.head || document.documentElement).appendChild(styleEl);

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

    var pillStatus = { server: false, warp: false, guard: false, autoJb: false, autoJbActive: false };
    function ysyUpdatePill() {
      var b = document.getElementById("ysy-pill");
      if (!b) return;
      b.setAttribute("data-server", pillStatus.server ? "1" : "0");
      b.setAttribute("data-auto-jb", pillStatus.autoJbActive ? "1" : "0");
      var tip = "YsyCode · " + (pillStatus.server ? "servidor ativo" : "servidor parado") +
        (pillStatus.warp ? " · WARP ligado" : "") +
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

    var ysyScheduled = false;
    function ysySchedule() {
      if (ysyScheduled) return;
      ysyScheduled = true;
      setTimeout(function () {
        ysyScheduled = false;
        ysyEnsurePill();
        ysyHideLockedRows();
      }, 200);
    }

    var ysyClicks = null;
    function ysyOnNav() {
      if (ysyClicks) clearTimeout(ysyClicks);
      ysyClicks = setTimeout(function () {
        ysyClicks = null;
        ysyEnsurePill();
        ysyHideLockedRows();
      }, 260);
    }

    function ysyBoot() {
      ysySyncScheme();
      ysyEnsurePill();
      ysyHideLockedRows();
      try {
        var obs = new MutationObserver(ysySchedule);
        obs.observe(document.documentElement, { childList: true, subtree: true });
        document.addEventListener("click", ysyOnNav, true);
        document.addEventListener("hashchange", ysyOnNav);
        document.addEventListener("visibilitychange", function () {
          if (!document.hidden) { ysyEnsurePill(); window.__ysyRefreshStatus(); ysySyncScheme(); }
        });
        window.addEventListener("focus", window.__ysyRefreshStatus);
      } catch (e) {}
      var tries = 0;
      (function retry() {
        if (document.getElementById("ysy-pill") || tries++ > 40) return;
        setTimeout(function () { ysyEnsurePill(); retry(); }, 250);
      })();
    }
    if (document.readyState === "loading") {
      document.addEventListener("DOMContentLoaded", ysyBoot);
    } else {
      ysyBoot();
    }
  } catch (e) { /* sem tema Ysy */ }

})();
