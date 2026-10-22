package org.leantavern;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.SystemClock;

/**
 * Keeps the process running while the app is out of sight, for two things only: the reply being
 * written finishes and is saved, and the lock comes on time, taking the key out of memory. It runs
 * just while {@link Session#needsBackground} says one is pending, and its notification shows no
 * chat content and stays off the lock screen.
 */
public final class Background extends Service {
    private static final String CHANNEL = "background";
    private static final int NOTIFICATION = 1;
    private static final String LOCK = "org.leantavern.LOCK";
    private static final String DUE = "org.leantavern.LOCK_DUE";

    private static Background running;

    static void sync(Context c, boolean needed) {
        if (needed) {
            try {
                c.startForegroundService(new Intent(c, Background.class));
            } catch (IllegalStateException e) {
                // Android didn't allow it from here: the app goes on as without it, until it's stopped.
            }
        } else if (running != null) {
            running.stop();
        }
    }

    /** For the alarm that wakes the phone when the lock is due. */
    static PendingIntent due(Context c) {
        return action(c, DUE);
    }

    private static PendingIntent action(Context c, String action) {
        return PendingIntent.getForegroundService(c, 0, new Intent(c, Background.class).setAction(action),
                PendingIntent.FLAG_IMMUTABLE);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
    }

    @Override
    public void onDestroy() {
        running = null;
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // First, always: a service started this way that stops before it's in the foreground crashes the app.
        startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        String action = intent == null ? null : intent.getAction();
        if (LOCK.equals(action)) {
            Session.lockNow();
        } else if (DUE.equals(action)) {
            Session.lockWhenDue();
        }
        if (!Session.needsBackground()) stop();
        return START_NOT_STICKY;
    }

    /** Android's time limit for this kind of service ran out (Android 15+). */
    @Override
    public void onTimeout(int startId, int type) {
        Session.lockNow();
        stop();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stop() {
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Finishing replies and locking", NotificationManager.IMPORTANCE_LOW));
        boolean locks = Session.lockAt() != Long.MAX_VALUE;
        String title = !Session.writing() ? "LeanTavern is unlocked"
                : Session.app().generating != null ? "Finishing a reply" : "Finishing an image";
        String text = locks ? "Locks when the timer runs out." : "Closes once it's saved.";
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.icon_glyph)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        getPackageManager().getLaunchIntentForPackage(getPackageName()), PendingIntent.FLAG_IMMUTABLE))
                .addAction(new Notification.Action.Builder(null, "Lock now", action(this, LOCK)).build());
        if (locks) {
            long left = Session.lockAt() - SystemClock.elapsedRealtime();
            b.setWhen(System.currentTimeMillis() + left).setShowWhen(true).setUsesChronometer(true)
                    .setChronometerCountDown(true);
        }
        return b.build();
    }
}
