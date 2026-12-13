package com.msr.freehandbox;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground service owning the proot+freehand server's lifetime.
 *
 * An Activity-scoped server dies with the task: swipe the app away and Android
 * destroys the process tree, and the static server state dies with it -- which
 * is exactly the "white screen again after backgrounding" bug. Ownership moves
 * here: the service holds the process so a swipe-away only takes the UI, the
 * process (and ServerController's statics) survive, and relaunch reuses the
 * live server instead of re-booting.
 *
 * START_STICKY: if the system does kill us to reclaim memory, it recreates the
 * service, which re-runs ensureServer() and brings the server back.
 *
 * D8 constraint: no anonymous inner classes (javac 21 NestHost attribute
 * crashes the desugaring), so every inner class here is a named static one.
 */
public final class ServerService extends Service {

    private static final String CHANNEL_ID = "freehand_server";
    private static final int NOTIFICATION_ID = 1;
    private static final String BOOTING_TEXT = "Starting the Freehand server…";

    /** Partial wake lock: keeps the CPU awake for the server while the screen is
     *  off, so agent turns and browser automation are not suspended. Held for the
     *  service's lifetime (the same time the proot+python server is owned here). */
    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(NOTIFICATION_ID, buildNotification(BOOTING_TEXT));
        acquireWakeLock();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FreehandBox:server");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (Exception e) {
            // A missing WAKE_LOCK grant must never stop the server from starting.
            wakeLock = null;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Boot (or reuse) the server off the main thread; the notification shows
        // progress. ensureServer() is synchronized, so if the Activity also asks,
        // one caller wins and the other waits instead of double-booting.
        new Thread(new ServerStart(this)).start();
        // If the system kills the process to reclaim memory, recreate the service
        // (which re-runs ensureServer()) rather than giving up on the server.
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        // Deliberately NOT stopping the server here: the whole point is that the
        // server outlives the UI. It dies with the process, or a later
        // ServerController.ensureServer() reuses it if the process survives.
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) wakeLock.release();
            } catch (Exception ignored) {
            }
            wakeLock = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification(String text) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "Freehand server",
                NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        Intent tap = new Intent(this, MainActivity.class);
        tap.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, tap,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return b.setContentTitle("FreehandBox")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_freehand)
            .setOngoing(true)
            .setContentIntent(pi)
            .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    /** Named static boot runner: boots/reuses the server and updates the notification. */
    private static final class ServerStart implements Runnable {
        private final ServerService service;

        ServerStart(ServerService service) {
            this.service = service;
        }

        @Override
        public void run() {
            try {
                String url = ServerController.ensureServer(service);
                service.updateNotification(url);
            } catch (Exception e) {
                service.updateNotification("Server failed: " + e.getMessage());
            }
        }
    }
}
