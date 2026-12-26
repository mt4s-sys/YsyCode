package com.opencode.launcher;

/**
 * Novedades que se muestran una sola vez, en el primer arranque despues de
 * actualizar. La clave es el versionName sin sufijos ("5.0.3").
 *
 * Para una version nueva: anade su caso y sus textos. Si no hay entrada, se
 * muestra un aviso generico de correcciones y mejoras.
 */
final class Changelog {

    private Changelog() {
    }

    static String[] forVersion(String version, boolean en) {
        if ("5.0.9".equals(version)) return en ? EN_509 : ES_509;
        if ("5.0.8".equals(version)) return en ? EN_508 : ES_508;
        if ("5.0.7".equals(version)) return en ? EN_507 : ES_507;
        if ("5.0.6".equals(version)) return en ? EN_506 : ES_506;
        if ("5.0.5".equals(version)) return en ? EN_505 : ES_505;
        if ("5.0.4".equals(version)) return en ? EN_504 : ES_504;
        if ("5.0.3".equals(version)) return en ? EN_503 : ES_503;
        return en ? EN_GENERIC : ES_GENERIC;
    }

    private static final String[] ES_509 = new String[]{
            "Abertura com movimento de verdade em volta do YsyCode: anéis, "
                    + "arcos e pontos orbitando (~30 fps) e halo respirando suave, "
                    + "além do fundo de partículas teal mais visível.",
            "Folha Equipe corrigida: dá para rolar até o fim e voltar ao topo "
                    + "normalmente, sem o gesto ficar preso na folha.",
            "Teclado mais rápido e fecho limpo: o layout segue a animação do "
                    + "sistema sem pular para o alvo antigo nem refazer o DOM a "
                    + "cada quadro; ao sair, tudo volta ao lugar sem bug."
    };

    private static final String[] EN_509 = new String[]{
            "Opening with real motion around YsyCode: rings, arcs and orbiting "
                    + "dots (~30 fps) plus a softly breathing halo, with a more "
                    + "visible teal particle backdrop.",
            "Team sheet fixed: you can scroll to the end and back to the top "
                    + "normally, without the gesture getting stuck on the sheet.",
            "Faster keyboard and clean dismissal: the layout follows the system "
                    + "animation without snapping back to a stale target or "
                    + "re-running DOM work every frame; closing returns cleanly."
    };

    private static final String[] ES_508 = new String[]{
            "Animação leve de volta ao fundo da abertura: partículas teal e "
                    + "brilho suave a ~30 fps, só enquanto o splash está visível, "
                    + "sem animações infinitas no chat.",
            "Teclado sem pulos: o conteúdo acompanha a animação do sistema "
                    + "(WindowInsetsAnimationCompat no Android 11+ e fallback curto "
                    + "de 180 ms), atualizando o visualViewport a cada quadro.",
            "Tocar ou arrastar fora do compositor tira o foco do editor e fecha "
                    + "o teclado com suavidade; os botões do compositor continuam "
                    + "mantendo o teclado e botões, links e seleção funcionam normal.",
            "Foco do compositor animado por opacidade em pseudo-elemento (menos "
                    + "repaint), halo de overscroll do WebView desligado e "
                    + "atualizações de DOM agrupadas por quadro."
    };

    private static final String[] EN_508 = new String[]{
            "Light animation back in the opening backdrop: teal particles and a "
                    + "soft glow at ~30 fps, only while the splash is visible, with "
                    + "no infinite animations in the chat.",
            "No more keyboard jumps: content follows the system animation "
                    + "(WindowInsetsAnimationCompat on Android 11+ and a short 180 ms "
                    + "fallback), updating the visualViewport every frame.",
            "Tapping or dragging outside the composer blurs the editor and closes "
                    + "the keyboard smoothly; composer buttons keep the keyboard open "
                    + "and buttons, links and selection keep working normally.",
            "Composer focus animated through pseudo-element opacity (less repaint), "
                    + "WebView overscroll glow disabled and DOM updates batched "
                    + "per frame."
    };

    private static final String[] ES_507 = new String[]{
            "Equipe multiagente no compositor: o botão Equipe lança até 3 "
                    + "subagentes em paralelo na conversa atual e o painel flutuante "
                    + "mostra os trabalhos ativos e a fila.",
            "Central de tarefas em segundo plano: até 3 trabalhos geridos ao "
                    + "mesmo tempo (subagentes + tarefas), fila FIFO, espera por rota "
                    + "WARP/WarpGuard estável, retomada automática e aviso ao concluir.",
            "Gerenciador nativo de agentes (criar, clonar, editar e excluir), "
                    + "skills (ligar/desligar a invocação automática) e servidores MCP "
                    + "(adicionar, conectar, desconectar e remover).",
            "Auto JB com três predefinições integradas editáveis (Base YsyCode, "
                    + "Equipe Multiagente e Minimalista) e atribuição por projeto em "
                    + "<projeto>/AGENTS.md.",
            "Diagnóstico de 30 s com FPS nativo e do WebView, memória, estado do "
                    + "runtime/WARP e logs recentes, com relatório compartilhável.",
            "Mais desempenho: CSS sem seletores :has(), splash estático, menos "
                    + "varreduras no DOM e a folha de controles só atualiza enquanto "
                    + "o WARP está ocupado."
    };

    private static final String[] EN_507 = new String[]{
            "Multi-agent team in the composer: the Team button launches up to 3 "
                    + "subagents in parallel in the current chat and the floating panel "
                    + "shows active jobs and the queue.",
            "Background task center: up to 3 managed jobs at once (subagents + "
                    + "tasks), FIFO queue, waiting for a stable WARP/WarpGuard route, "
                    + "automatic resume and a notification on completion.",
            "Native manager for agents (create, clone, edit, delete), skills "
                    + "(toggle auto-invocation) and MCP servers (add, connect, "
                    + "disconnect, remove).",
            "Auto JB with three editable built-in presets (Base YsyCode, "
                    + "Multi-agent Team and Minimalist) and per-project assignment in "
                    + "<project>/AGENTS.md.",
            "30 s diagnostics with native and WebView FPS, memory, runtime/WARP "
                    + "state and recent logs, with a shareable report.",
            "More performance: CSS without :has() selectors, static splash, fewer "
                    + "DOM scans and the controls sheet only refreshes while WARP is "
                    + "busy."
    };

    private static final String[] ES_506 = new String[]{
            "O app parou de regenerar o ambiente a cada poucos segundos: "
                    + "agora só faz isso quando você instala ou remove uma "
                    + "ferramenta, então o celular não gasta mais CPU e "
                    + "disco à toa.",
            "O chat ficou mais leve: fundos e brilhos pesados viraram cores "
                    + "planas e as animações contínuas do splash e do agente "
                    + "foram desligadas.",
            "O aviso de limite free não é mais conferido a cada quadro do "
                    + "streaming; só é analisado quando aparece.",
            "A abertura termina mais rápido e a folha de controles só se "
                    + "redesenha quando algo muda de verdade."
    };

    private static final String[] EN_506 = new String[]{
            "The app no longer regenerates its environment every few "
                    + "seconds: it only does that when you install or remove "
                    + "a tool, so the phone stops wasting CPU and disk.",
            "The chat feels lighter: heavy backgrounds and glows became flat "
                    + "colors and the continuous splash and agent animations "
                    + "were turned off.",
            "The free-limit dialog is no longer checked on every streaming "
                    + "frame; it is only inspected when it appears.",
            "Startup finishes sooner and the controls sheet only redraws "
                    + "when something actually changes."
    };

    private static final String[] ES_505 = new String[]{
            "WARP mais firme: o túnel só é ativado depois de confirmar a "
                    + "saída pela Cloudflare, e nunca sai direto enquanto o "
                    + "WARP estiver ligado.",
            "Quando o registro da Cloudflare limita ou falha, o WARP tenta "
                    + "de novo sozinho e mantém o túnel anterior até a rota "
                    + "nova estar pronta.",
            "O WarpGuard evita repetir a mesma rota e retoma a conversa "
                    + "assim que a cota free volta; várias sessões podem "
                    + "esperar na fila sem perder o pedido.",
            "O aviso de limite free não interrompe mais a sessão: o app "
                    + "troca a rota, retoma o pedido e continua de onde parou.",
            "Os controles mostram o IP de saída verificado e o estado real "
                    + "do WARP (ativando, trocando IP ou erro)."
    };

    private static final String[] EN_505 = new String[]{
            "Steadier WARP: the tunnel only comes up after confirming the "
                    + "Cloudflare egress, and traffic never goes direct while "
                    + "WARP is enabled.",
            "When Cloudflare registration is rate-limited or fails, WARP "
                    + "retries on its own and keeps the previous tunnel until "
                    + "the new route is ready.",
            "WarpGuard avoids reusing the same route and resumes the chat as "
                    + "soon as the free quota is back; several sessions can "
                    + "wait in the queue without losing their request.",
            "The free-limit notice no longer stops the session: the app "
                    + "changes the route, resumes the request and continues "
                    + "where it left off.",
            "Controls show the verified exit IP and the real WARP state "
                    + "(starting, changing IP or error)."
    };

    private static final String[] ES_503 = new String[]{
            "O terminal integrado do OpenCode já funciona: abra More... > "
                    + "Terminal e toque em +.",
            "Execute comandos no celular; a aba fecha sozinha ao sair "
                    + "do shell.",
            "O terminal usa o ambiente da caixa de ferramentas: pkg, apt, "
                    + "git e python funcionam como no Termux.",
            "Abra apps, links e arquivos pelo chat, também pelo nome "
                    + "(por exemplo, «abrir WhatsApp»).",
            "Instale APKs pelo agente: com o instalador do sistema ou em "
                    + "silêncio se o celular tiver root.",
            "Instale e abra um app em um só passo, e indique como será "
                    + "feita a instalação.",
            "Ferramentas de shell nativas, mais rápidas e sem depender do "
                    + "sandbox proot; o pip também responde antes.",
            "A barra de status fica sempre visível e a página se ajusta "
                    + "logo abaixo.",
            "O agente conhece a versão do OpenCode e não perde mais turnos "
                    + "com pm, am ou comandos sem saída.",
            "A senha do servidor não fica mais exposta no shell do "
                    + "agente.",
            "WARP integrado: o tráfego de opencode.ai pode sair pela "
                    + "Cloudflare, ativável pelo menu de controles."
    };

    private static final String[] EN_503 = new String[]{
            "The built-in opencode terminal now works: open More... > "
                    + "Terminal and press +.",
            "Run commands on the phone; the tab closes by itself when you "
                    + "exit the shell.",
            "The terminal runs inside the toolbox environment: pkg, apt, git "
                    + "and python work as they do in Termux.",
            "Open apps, links and files from the chat, including by name "
                    + "(for example, \"open WhatsApp\").",
            "Install APKs from the agent: with the system installer or "
                    + "silently if the phone has root.",
            "Install and open an app in one step, and report how the install "
                    + "will be done.",
            "Native shell tools: faster and no longer tied to the proot "
                    + "sandbox; pip responds faster too.",
            "The status bar stays visible and the page fits right below it.",
            "The agent knows the opencode version and no longer wastes turns "
                    + "on pm, am or dead ends.",
            "The server password is no longer exposed in the agent's shell.",
            "Built-in WARP: opencode.ai traffic can go out over "
                    + "Cloudflare, toggle it from the controls menu."
    };

    private static final String[] ES_504 = new String[]{
            "O app inicia em segundos: o chat aparece antes e as "
                    + "ferramentas terminam de instalar em segundo plano.",
            "Instale ferramentas pelo chat com pkg install e use-as assim que "
                    + "terminar, sem passos extras.",
            "Compilar, assinar e instalar apps Android pelo celular ficou "
                    + "mais fácil: o app já está pronto e o agente sabe como "
                    + "fazer.",
            "A versão do OpenCode que você escolher é mantida ao atualizar o app.",
            "Se uma instalação for interrompida, ao repetir ela continua de onde parou.",
            "O seletor de versões responde na hora e permite voltar a "
                    + "versões anteriores.",
            "A barra de início não recua mais e o terminal sempre usa o "
                    + "shell do app."
    };

    private static final String[] EN_504 = new String[]{
            "The app starts in seconds: the chat appears first and tools "
                    + "finish installing in the background.",
            "Install tools from the chat with pkg install and use them as soon "
                    + "as it finishes, with no extra steps.",
            "Building, signing and installing Android apps from the phone is "
                    + "now easier: the app is ready for it and the agent knows "
                    + "how to do it.",
            "The opencode version you choose is kept when the app updates.",
            "If an install is interrupted, running it again continues where it "
                    + "left off.",
            "The version picker responds immediately and lets you go back to "
                    + "older versions.",
            "The start screen progress no longer moves backwards, and the "
                    + "terminal always uses the app's shell."
    };

    private static final String[] ES_GENERIC = new String[]{
            "Correções de bugs e melhorias de desempenho."
    };

    private static final String[] EN_GENERIC = new String[]{
            "Bug fixes and performance improvements."
    };
}
