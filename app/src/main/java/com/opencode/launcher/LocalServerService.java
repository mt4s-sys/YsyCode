package com.opencode.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

public class LocalServerService extends Service {
    public static final String ACTION_START = "com.opencode.launcher.LOCAL_START";
    public static final String ACTION_STOP = "com.opencode.launcher.LOCAL_STOP";
    private static final String CHANNEL = "local_runtime";
    private static final int NID = 2201;

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, LocalServerService.class).setAction(ACTION_START);
        ContextCompat.startForegroundService(ctx, i);
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, LocalServerService.class).setAction(ACTION_STOP);
        try {
            ctx.startService(i);
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            AgentEventWatcher.stop();
            MultiAgentManager.shutdown(this);
            LocalRuntime.stop();
            ToolboxServer.stop();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        // La caja de herramientas viaja dentro del APK: se instala sola la
        // primera vez, sin que el usuario tenga que hacer nada.
        if (!LocalToolbox.complete(this)) {
            ToolboxService.installBundled(this);
        } else {
            // Autodiagnostico una vez, para dejar constancia en el registro
            // de que las herramientas responden dentro del sandbox.
            SharedPreferences sp = getSharedPreferences("app", MODE_PRIVATE);
            if (!sp.getBoolean("toolbox_selftest", false)) {
                sp.edit().putBoolean("toolbox_selftest", true).apply();
                new Thread(() -> ToolboxService.selfTest(this), "toolbox-selftest").start();
            }
        }
        ToolboxServer.start(this);
        LocalToolbox.refreshShim(this);
        startForeground(NID, notification());
        // El arranque nativo hace health checks HTTP: nunca en el hilo
        // principal (NetworkOnMainThreadException). El servicio ya es
        // foreground, asi que puede esperar en segundo plano.
        final Context appCtx = getApplicationContext();
        new Thread(() -> {
            try {
                // WARP se inicializa ANTES que el runtime: si esta activado,
                // opencode.ai queda obligado a salir por el tunel desde el
                // primer request (nunca por la IP del WiFi). El arranque del
                // tunel corre en paralelo con el del servidor.
                WarpClient.init(appCtx);
                final boolean warpOn = WarpClient.enabled(appCtx);
                if (warpOn) {
                    WarpClient.startAsync(appCtx, null);
                }
                // La caja de herramientas se instala en segundo plano: no se
                // espera a que termine para arrancar el runtime. Cuando acabe,
                // ToolboxService reinicia el servidor con el PATH nuevo.
                LocalRuntime.ensureSdcardMount(appCtx);
                boolean ok = LocalRuntime.start(appCtx, BuildConfig.SERVER_PORT);
                if (ok) {
                    // Si el primer intento de WARP fallo mientras arrancaba
                    // el servidor, se reintenta ahora que el runtime responde.
                    if (WarpClient.enabled(appCtx) && !WarpClient.running()
                            && !WarpClient.busy()) {
                        WarpClient.startAsync(appCtx, null);
                    }
                    // La UI v2 corta su EventSource al ocultarse: el servicio
                    // mantiene uno propio para avisar en segundo plano.
                    if (BuildConfig.V2) {
                        MultiAgentManager.start(appCtx);
                        AgentEventWatcher.start(appCtx, BuildConfig.SERVER_PORT);
                    }
                } else {
                    WarpClient.stopAsync(null);
                    Log.w("OpenCodeLocal", "runtime nativo sin respuesta");
                }
            } catch (Exception e) {
                WarpClient.stopAsync(null);
                Log.w("OpenCodeLocal", "no se pudo arrancar el runtime: " + e, e);
                new Handler(Looper.getMainLooper()).post(() -> {
                    NotificationManager nm =
                            (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) {
                        nm.notify(NID, new NotificationCompat.Builder(this, CHANNEL)
                                .setSmallIcon(android.R.drawable.stat_notify_error)
                                .setContentTitle(ServerWatch.t(this, "O YsyCode não iniciou", "YsyCode did not start"))
                                .setContentText(String.valueOf(e.getMessage()))
                                .setAutoCancel(true)
                                .build());
                    }
                    stopForeground(true);
                    stopSelf();
                });
            }
        }, "local-runtime-start").start();

        // Arreglo periodico del prefijo: tras instalar paquetes con pkg/apt, las
        // rutas y enlaces rotos se corrigen y el resolvedor se regenera sin
        // reiniciar el servidor. La firma cubre bin/, lib/, dpkg/status y
        // etc/apt: mirar solo la raiz del prefijo no detectaba instalaciones.
        // Se salta mientras el instalador trabaja para no competir por los
        // mismos ficheros; al terminar, LocalToolbox ya refresca una vez.
        new Thread(() -> {
            // La primera firma se toma tras esperar un poco: mientras tanto
            // el runtime ya genero el resolvedor por su cuenta. Despues de
            // refrescar se vuelve a leer la firma para absorber los cambios
            // que el propio fixup/refresh hacen en bin/ (mtime por rename);
            // sin esto la firma cambiaba siempre y el bucle reescribia cada
            // 5 s aunque no se hubiera instalado ningun paquete.
            String lastSig = null;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(6000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                try {
                    if (ToolboxService.isRunning()) continue;
                    java.io.File pref = LocalToolbox.prefix(getApplicationContext());
                    String sig = LocalToolbox.prefixSignature(pref);
                    if (lastSig == null) {
                        lastSig = sig;
                        continue;
                    }
                    if (!sig.equals(lastSig)) {
                        LocalToolbox.fixupPrefix(pref);
                        CommandResolver.refresh(getApplicationContext());
                        lastSig = LocalToolbox.prefixSignature(pref);
                    }
                } catch (Exception ignored) {
                }
            }
        }, "prefix-fixup").start();

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        AgentEventWatcher.stop();
        MultiAgentManager.shutdown(this);
        LocalRuntime.stop();
        ToolboxServer.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL,
                        ServerWatch.t(this, "Servidor local", "Local server"), NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int fl = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) fl |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, fl);

        Intent stop = new Intent(this, LocalServerService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, fl);

        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_opencode)
                .setContentTitle(ServerWatch.t(this, "YsyCode local", "YsyCode local"))
                .setContentText(ServerWatch.t(this, "Servidor em 127.0.0.1:", "Server on 127.0.0.1:") + BuildConfig.SERVER_PORT)
                .setContentIntent(pi)
                .setOngoing(true)
                .addAction(0, ServerWatch.t(this, "Parar", "Stop"), stopPi)
                .build();
    }
}

