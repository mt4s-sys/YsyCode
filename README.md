<p align="center">
  <img src="docs/ysy-logo.png" alt="YsyCode" width="96">
</p>

<h1 align="center">YsyCode</h1>

<p align="center">
  O OpenCode Android com identidade própria, em português e com WARP turbinado.
</p>

<p align="center">
  <a href="https://github.com/mt4s-sys/YsyCode/releases/latest"><img src="https://img.shields.io/github/v/release/mt4s-sys/YsyCode?style=flat&label=release&labelColor=21262d&color=5EEAD4" alt="Última release"></a>
  <img src="https://img.shields.io/badge/opencode-2.2.7%20embutido-30363d?style=flat&labelColor=21262d" alt="opencode 2.2.7 embutido">
  <img src="https://img.shields.io/badge/Android-8%2B%20(arm64)-30363d?style=flat&labelColor=21262d" alt="Android 8+ arm64">
  <img src="https://img.shields.io/badge/licen%C3%A7a-MIT-30363d?style=flat&labelColor=21262d" alt="MIT">
</p>

<p align="center">
  <a href="https://github.com/mt4s-sys/YsyCode/releases/latest"><img src="https://img.shields.io/badge/Baixar%20APK-v5.0.9-5EEAD4?style=for-the-badge&labelColor=0B0D10" alt="Baixar APK"></a>
</p>

<p align="center"><sub>Baseado em OpenCode · MIT &nbsp;·&nbsp; Fork de <a href="https://github.com/Dajeovv/opencode-android">Dajeovv/opencode-android</a> (release-5.0)</sub></p>

---

## Sobre

**YsyCode** é um fork do OpenCode Android focado em uso diário no celular:
interface mais leve, identidade visual Midnight Teal, português do Brasil como
idioma padrão e recuperação automática quando o modelo gratuito bate o limite.

Continua sendo um app Android nativo e standalone: o runtime do opencode roda
embutido no APK, sem Termux, sem PC e com root opcional.

## Destaques

- **Identidade YsyCode**: tema escuro Midnight Teal (`#0B0D10`, `#07090B`, `#12161A`) com acento Teal 300 (`#5EEAD4`), modo claro "Paper" coerente, ícone de fita em Y, fonte Inter e toasts/folhas nativas combinando.
- **Português do Brasil por padrão**: o app fala pt-BR automaticamente; inglês apenas se o sistema estiver em inglês ou pela preferência de idioma.
- **WARP + WarpGuard**:
  - O túnel só é marcado como ativo depois de confirmar a saída pela Cloudflare (`warp=on`), sem cair direto em conexão direta enquanto o WARP está ligado.
  - IPs repetidos ou já queimados são rejeitados (incluindo o mesmo `/64` IPv6).
  - O WarpGuard detecta o erro de limite free, troca a rota e retoma a conversa automaticamente.
  - Falhas de registro com limite/cota da Cloudflare são repetidas com backoff até conseguir uma rota nova.
- **Equipe e tarefas em segundo plano**: botão **Equipe** no compositor com até 3 subagentes em paralelo na conversa atual, central de tarefas em segundo plano, limite compartilhado de 3 trabalhos geridos com fila FIFO, espera por rota WARP/WarpGuard estável, retomada automática e notificação ao concluir.
- **Gerenciador nativo**: abas para criar/clonar/editar/excluir agentes em `~/.config/opencode-android/agents/<id>.md`, ligar/desligar a invocação automática de skills e adicionar/conectar/desconectar/remover servidores MCP.
- **Auto JB**: independente do WARP, começa desligado/vazio e injeta blocos bem marcados no `AGENTS.md` quando ativado. Traz as predefinições integradas editáveis **Base YsyCode**, **Equipe Multiagente** e **Minimalista**, que podem ser atribuídas por projeto em `<projeto>/AGENTS.md`.
- **Diagnóstico de 30 s**: mede FPS nativo (Choreographer) e do WebView (requestAnimationFrame), memória, estado do runtime/WARP/WarpGuard e logs recentes, com relatório salvo e compartilhável.
- **Atualizações sem ruído**: sem botão, snackbar ou notificação insistente de atualização do runtime; o seletor de versão e a ação manual de atualizar o app continuam disponíveis.
- **Chat mais leve**: modo de movimento reduzido, fundos planos, CSS sem seletores `:has()`, menos varreduras no DOM, atualizações agrupadas por quadro, foco do compositor em pseudo-elemento (menos repaint), overscroll do WebView desligado, sem animações infinitas no chat, verificação do aviso de limite free apenas quando o diálogo aparece e folha de controles sem polling quando o WARP está ocioso.
- **Abertura animada leve**: o splash traz partículas teal no fundo, anéis/arcos/pontos orbitando o logo e halo respirando (~30 fps), ativos só enquanto a abertura está visível.
- **Teclado e envio**: o campo de mensagem não perde foco ao enviar com Enter ou pelo botão; o layout acompanha a animação do teclado do sistema sem saltos (com fallback curto no Android antigo) e tocar/arrastar fora do compositor fecha o teclado suavemente.
- **Atalhos e háptica**: atalhos do launcher via `ShortcutManager` e retorno tátil nas ações principais.

## Instalação

1. Baixe o APK mais recente em [Releases](https://github.com/mt4s-sys/YsyCode/releases/latest).
2. Instale no celular (Android 8.0+ arm64). Permita "instalar apps desconhecidos" se o Android pedir.
3. Abra o **YsyCode**. Na primeira execução ele descompacta o runtime e as ferramentas; pode levar alguns minutos, depois o chat abre.

> **Sobre o APK de release atual:** a build `5.0.9` é assinada com a chave de debug estável do projeto e usa o pacote `com.opencode.android.debug`, então pode ser instalada lado a lado com o OpenCode Android original (`com.opencode.android`). Builds futuras do mesmo canal instalam por cima sem perder dados. O label do app continua **YsyCode**.

### Requisitos

- Android 8.0+ (API 26), **arm64**.
- Internet na primeira execução para concluir a instalação do ambiente.
- Acesso a arquivos (Android 11+) para o agente ler `/sdcard`.
- Root é opcional.

## O que vem embutido

- Runtime **opencode 2.2.7** nativo ARM64.
- Toolbox com `git`, `python3`/`pip3`, `node`, `ssh`, `make`, `bash`, `curl`, `wget`, `pkg`/`apt` e mais.
- Terminal integrado, compartilhamento de arquivos/texto e WARP nativo.
- Interface web do opencode 2.x com os ajustes visuais e de desempenho do YsyCode.

## Build e CI

O repositório compila via **GitHub Actions** (`.github/workflows/ci.yml`) a cada push em `main`:

1. O CI baixa o runtime/toolbox oficial do OpenCode Android e verifica o SHA-256.
2. Compila o APK debug com `./gradlew :app:assembleDebug`.
3. Publica o artifact `opencode-warpguard-debug`.

Para gerar localmente:

```bash
./gradlew :app:assembleDebug
```

## Estrutura do projeto

- `app/src/main/java/com/opencode/launcher/` — shell nativo, runtime local, proxy WARP, WarpGuard, Auto JB e atualização.
- `app/src/main/assets/oc-v2.js` — CSS e melhorias incrementais da UI do opencode (tema YsyCode, atalhos, guarda de teclado, supressão do aviso de limite free).
- `app/src/main/res/` — layouts, drawables, fontes Inter e textos pt-BR/EN.
- `.github/workflows/ci.yml` — build e artifact do APK.
- `WARPGUARD_NOTES.md` — notas técnicas do WarpGuard e do túnel WARP.

## Créditos e licença

- Baseado em [Dajeovv/opencode-android](https://github.com/Dajeovv/opencode-android) (`release-5.0`), licenciado sob **MIT**.
- Runtime e interface base: [anomalyco/opencode](https://github.com/anomalyco/opencode).
- YsyCode: fork mantido por [mt4s-sys](https://github.com/mt4s-sys).

Este projeto **não** é afiliado, endossado ou patrocinado pelo projeto opencode upstream. O texto da licença original está em [LICENSE](LICENSE), e os créditos de autoria da base estão em [AUTHORSHIP.md](AUTHORSHIP.md).
