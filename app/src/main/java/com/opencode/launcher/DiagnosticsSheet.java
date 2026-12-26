package com.opencode.launcher;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.io.File;

/**
 * Fluxo nativo do diagnóstico de 30 s:
 *  - folha de progresso com barra e botão Cancelar;
 *  - ao terminar, salva o relatório em files/diagnostics e mostra uma folha
 *    com o texto, botão Compartilhar (FileProvider) e Copiar.
 */
final class DiagnosticsSheet {
    private DiagnosticsSheet() {
    }

    static void start(final Activity act, final WebView web, final YsySheet.Strings s,
                      final String extraInfo) {
        final YsySheet.Layout progress = YsySheet.sheet(act,
                s.t("Diagnóstico de 30 s", "30 s diagnostics"),
                s.t("Mede FPS nativo e do WebView, memória e junta os logs recentes. "
                                + "Deixe a tela aberta durante a coleta.",
                        "Measures native and WebView FPS, memory and collects recent logs. "
                                + "Keep the screen open while sampling."));
        progress.dialog.setCanceledOnTouchOutside(false);

        final TextView status = YsySheet.text(act,
                s.t("Preparando medição…", "Preparing measurement…"), 15, YsySheet.textColor(act));
        progress.body.addView(status, YsySheet.matchParams(14, act));
        final LinearProgressIndicator bar = new LinearProgressIndicator(act);
        bar.setIndeterminate(false);
        bar.setMax(30);
        bar.setProgress(0);
        progress.body.addView(bar, YsySheet.matchParams(12, act));
        progress.body.addView(YsySheet.hint(act, s.t(
                "Inclui: FPS/frames perdidos (Choreographer + requestAnimationFrame), "
                        + "PSS/heap, memória do sistema, versão do app, runtime, WebView, "
                        + "estado do servidor/WARP/WarpGuard e últimas linhas de log do app "
                        + "e da consola WebView.",
                "Includes: FPS/dropped frames (Choreographer + requestAnimationFrame), "
                        + "PSS/heap, system memory, app version, runtime, WebView, "
                        + "server/WARP/WarpGuard state and recent app + WebView console logs.")));

        final MaterialButton cancel = YsySheet.button(act, s.t("Cancelar", "Cancel"), false);
        progress.body.addView(cancel, YsySheet.matchParams(10, act));

        final DiagnosticsRecorder[] holder = new DiagnosticsRecorder[1];
        final boolean[] finished = {false};

        final DiagnosticsRecorder.Listener listener = new DiagnosticsRecorder.Listener() {
            @Override
            public void onProgress(final int secondsLeft) {
                act.runOnUiThread(() -> {
                    if (act.isFinishing()) return;
                    int done = Math.max(0, Math.min(30, 30 - secondsLeft));
                    bar.setProgress(done);
                    status.setText(s.t("Coletando… ", "Collecting… ") + secondsLeft + " s");
                });
            }

            @Override
            public void onFinished(final String report, final File file) {
                act.runOnUiThread(() -> {
                    finished[0] = true;
                    try {
                        progress.dialog.dismiss();
                    } catch (Exception ignored) {
                    }
                    if (!act.isFinishing()) showReport(act, s, report, file);
                });
            }

            @Override
            public void onCancelled() {
                act.runOnUiThread(() -> {
                    try {
                        progress.dialog.dismiss();
                    } catch (Exception ignored) {
                    }
                });
            }
        };

        cancel.setOnClickListener(v -> {
            finished[0] = true;
            DiagnosticsRecorder rec = holder[0];
            if (rec != null) rec.cancel();
            else {
                try {
                    progress.dialog.dismiss();
                } catch (Exception ignored) {
                }
            }
        });
        progress.dialog.setOnDismissListener(d -> {
            if (!finished[0]) {
                DiagnosticsRecorder rec = holder[0];
                if (rec != null) rec.cancel();
            }
        });

        progress.dialog.show();
        DiagnosticsRecorder rec = new DiagnosticsRecorder(act, web, extraInfo, listener);
        holder[0] = rec;
        rec.start();
    }

    private static void showReport(final Activity act, final YsySheet.Strings s,
                                   final String report, final File file) {
        final YsySheet.Layout lay = YsySheet.sheet(act,
                s.t("Relatório de diagnóstico", "Diagnostics report"),
                file != null
                        ? s.t("Salvo em ", "Saved to ") + file.getAbsolutePath()
                        : s.t("Não foi possível salvar o arquivo; copie o texto abaixo.",
                                "Could not save the file; copy the text below."));

        // Prévia do relatório em um ScrollView próprio (com limite de altura).
        ScrollView scroll = new ScrollView(act);
        scroll.setBackgroundResource(R.drawable.bg_share_field);
        int pad = YsySheet.dp(act, 10);
        scroll.setPadding(pad, pad, pad, pad);
        TextView tv = YsySheet.text(act, report == null ? "" : report, 11, YsySheet.textColor(act));
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        scroll.addView(tv, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int maxH = Math.round(act.getResources().getDisplayMetrics().heightPixels * 0.46f);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, maxH);
        sl.topMargin = YsySheet.dp(act, 12);
        lay.body.addView(scroll, sl);

        LinearLayout row = YsySheet.row(act);
        MaterialButton btnCopy = YsySheet.button(act, s.t("Copiar", "Copy"), false);
        MaterialButton btnShare = YsySheet.button(act, s.t("Compartilhar", "Share"), true);
        row.addView(btnCopy, YsySheet.rowBtnParams(act, false));
        row.addView(btnShare, YsySheet.rowBtnParams(act, true));
        lay.body.addView(row, YsySheet.matchParams(12, act));

        MaterialButton close = YsySheet.button(act, s.t("Fechar", "Close"), false);
        lay.body.addView(close, YsySheet.matchParams(4, act));

        btnCopy.setOnClickListener(v -> {
            try {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("YsyCode diagnostics",
                            report == null ? "" : report));
                    YsySheet.toast(act, s.t("Relatório copiado", "Report copied"));
                }
            } catch (Exception e) {
                YsySheet.toast(act, s.t("Falha ao copiar: ", "Copy failed: ") + e);
            }
        });

        btnShare.setOnClickListener(v -> {
            try {
                File f = file;
                if (f == null || !f.isFile()) {
                    f = DiagnosticsRecorder.writeReport(act, report == null ? "" : report);
                }
                Uri uri = androidx.core.content.FileProvider.getUriForFile(
                        act, act.getPackageName() + ".fileprovider", f);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_SUBJECT, "YsyCode — Diagnóstico de desempenho");
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.putExtra(Intent.EXTRA_TEXT, s.t(
                        "Relatório de desempenho do YsyCode em anexo.",
                        "YsyCode performance report attached."));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                act.startActivity(Intent.createChooser(send,
                        s.t("Compartilhar diagnóstico", "Share diagnostics")));
            } catch (Exception e) {
                YsySheet.toast(act, s.t("Falha ao compartilhar: ", "Share failed: ") + e);
            }
        });

        close.setOnClickListener(v -> lay.dialog.dismiss());
        lay.dialog.show();
    }
}
