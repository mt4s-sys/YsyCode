package com.opencode.launcher;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Buffer circular de eventos del launcher y de la consola del WebView.
 * Lo usa el diagnostico de 30 s para incluir lo ocurrido sin depender de
 * logcat (Android no permite leer los logs de otras apps sin root).
 */
final class YsyLog {
    private static final int MAX = 260;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat FMT =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private YsyLog() {
    }

    static void add(String tag, String msg) {
        if (msg == null) return;
        String line;
        synchronized (FMT) {
            line = FMT.format(new Date()) + " [" + (tag == null ? "Ysy" : tag) + "] "
                    + msg.replace('\n', ' ');
        }
        if (line.length() > 420) line = line.substring(0, 419) + "…";
        synchronized (LINES) {
            LINES.addLast(line);
            while (LINES.size() > MAX) LINES.removeFirst();
        }
    }

    static List<String> recent(int max) {
        ArrayList<String> out = new ArrayList<>();
        synchronized (LINES) {
            int skip = Math.max(0, LINES.size() - Math.max(0, max));
            int i = 0;
            for (String l : LINES) {
                if (i++ >= skip) out.add(l);
            }
        }
        return out;
    }

    static void clear() {
        synchronized (LINES) {
            LINES.clear();
        }
    }
}
