package com.example.ps2chdtool;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;

/**
 * Foreground service ringan agar proses konversi tidak dibunuh sistem saat
 * aplikasi ditinggal. Pekerjaan sebenarnya tetap berjalan di thread Activity;
 * service ini hanya menahan proses + menampilkan notifikasi progres.
 */
public class ConversionKeepAliveService extends Service {

    private static final String CHANNEL_ID = "ps2chdtool_conversion";
    private static final int NOTIFICATION_ID = 1001;
    private static final String ACTION_START = "com.example.ps2chdtool.KEEPALIVE_START";
    private static final String ACTION_STOP = "com.example.ps2chdtool.KEEPALIVE_STOP";
    private static final String EXTRA_TEXT = "text";

    private static volatile boolean running;
    private static final Object UPDATE_LOCK = new Object();
    private static long lastUpdateAt;
    private static String lastUpdateText;

    static boolean isRunning() {
        return running;
    }

    static void start(Context context, String text) {
        if (context == null) {
            return;
        }
        Intent intent = new Intent(context, ConversionKeepAliveService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TEXT, text);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable ignored) {
            // Jika sistem menolak (mis. batas background start), konversi
            // tetap berjalan tanpa service.
        }
    }

    static void update(Context context, String text) {
        if (context == null || !running) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        synchronized (UPDATE_LOCK) {
            // Batasi update notifikasi agar tidak membanjiri NotificationManager.
            if (now - lastUpdateAt < 1000L
                    && (text == null ? lastUpdateText == null : text.equals(lastUpdateText))) {
                return;
            }
            lastUpdateAt = now;
            lastUpdateText = text;
        }
        try {
            NotificationManager nm = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification(context, text));
            }
        } catch (Throwable ignored) {
        }
    }

    static void stop(Context context) {
        if (context == null) {
            return;
        }
        try {
            context.stopService(new Intent(context, ConversionKeepAliveService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                        "Proses konversi", NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("Progres konversi dan salin file");
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String text = intent == null ? null : intent.getStringExtra(EXTRA_TEXT);
        Notification notification = buildNotification(this, text);
        try {
            startForegroundCompat(NOTIFICATION_ID, notification);
        } catch (Throwable t) {
            // Android 14+ menolak foreground service tanpa deklarasi tipe di
            // manifest. Agar aplikasi tidak crash, hentikan service saja dan
            // biarkan proses tetap berjalan di thread Activity.
            running = false;
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    /**
     * startForeground(id, notif, type) baru ada sejak API 29. Konstanta tipe
     * DATA_SYNC = 1; dipanggil lewat reflection agar tetap bisa dikompilasi
     * dengan android.jar lama.
     */
    private void startForegroundCompat(int id, Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Service.class.getMethod("startForeground",
                        int.class, Notification.class, int.class)
                        .invoke(this, id, notification, 1);
                return;
            } catch (Throwable ignored) {
                // Coba jalur lama di bawah.
            }
        }
        startForeground(id, notification);
    }

    @Override
    public void onDestroy() {
        running = false;
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static Notification buildNotification(Context context, String text) {
        String body = (text == null || text.length() == 0) ? "Proses berjalan..." : text;
        Intent open = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(context, 0, open, pendingFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL_ID)
                : new Notification.Builder(context);
        builder.setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("PS2 CHD Tool")
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentIntent);
        return builder.build();
    }
}
