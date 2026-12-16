package org.leantavern;

import android.app.AlarmManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.function.Consumer;

/**
 * The open data, held by the process rather than by a screen: a reply can finish and the lock comes
 * on time while the app is in the background ({@link Background} keeps the process running for just
 * that), or after its screen is gone. Main thread only.
 */
final class Session {
    private Session() {}

    static final String LOCK_TIMEOUT = "security.lock_timeout";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable LOCK_WHEN_DUE = Session::lockWhenDue;

    private static Context context;
    private static App app;
    /** When to lock (elapsed realtime, which counts deep sleep); MAX_VALUE when no lock is due. */
    private static long lockAt = Long.MAX_VALUE;
    private static boolean visible;
    /** Whether an activity shows the data; without one, it locks once no reply needs it. */
    private static boolean screen;
    /** The screen's: told when the data locks (null), or why it couldn't be. */
    private static Consumer<String> onLocked = why -> {};

    static App app() {
        return app;
    }

    static void opened(Context c, App opened) {
        context = c.getApplicationContext();
        app = opened;
        opened.onIdle = () -> idle(opened);
    }

    /** A screen shows the data, or will once it's open: a lock that came due while away comes now. */
    static void shown(Consumer<String> locked) {
        visible = true;
        screen = true;
        onLocked = locked;
        if (SystemClock.elapsedRealtime() >= lockAt) lockNow();
        unschedule();
        update();
    }

    static void hidden() {
        visible = false;
        if (app == null) return;
        long delay = lockDelay(app.settings.string(LOCK_TIMEOUT, "5 minutes"));
        if (delay == 0) {
            lockNow();
            return;
        }
        if (delay != Long.MAX_VALUE) schedule(SystemClock.elapsedRealtime() + delay);
        update();
    }

    /**
     * The activity that gave {@code locked} is gone. Unless another takes its place (a configuration
     * change), the data stays open only for the reply being written.
     */
    static void screenGone(Consumer<String> locked, boolean replaced) {
        if (onLocked != locked) return;
        onLocked = why -> {};
        if (app != null) app.detach();
        if (replaced) return;
        screen = false;
        if (app != null && !writing()) lockNow();
        update();
    }

    /** A reply or an image is on its way. */
    static boolean writing() {
        return app != null && (app.replying() || app.images.running);
    }

    static long lockAt() {
        return lockAt;
    }

    /** Whether the process has work to do with no screen: a reply to finish, or a lock to come on time. */
    static boolean needsBackground() {
        return app != null && !visible && (writing() || lockAt != Long.MAX_VALUE);
    }

    /**
     * The data leaves the screen at once; the core closes after the calls queued before it, which
     * can take a while (a slow server). Opening again queues behind the close.
     */
    static void lockNow() {
        App closing = app;
        if (closing == null) return;
        app = null;
        unschedule();
        closing.detach();
        update();
        onLocked.accept(null);
        // Queued ahead of the close: nothing typed or changed in the last moment is lost.
        closing.flushSettings();
        closing.flushDraft();
        Async.run(() -> {
            closing.close();
            return true;
        }, null, e -> onLocked.accept("Couldn't lock your data: " + e.getMessage()));
    }

    static void lockWhenDue() {
        if (!visible && SystemClock.elapsedRealtime() >= lockAt) lockNow();
    }

    private static void idle(App which) {
        if (which != app) return;
        // Another reply or an image can still be on its way.
        if (!screen && !writing()) {
            lockNow();
        } else {
            update();
        }
    }

    /**
     * The handler locks on time while the phone is awake; the alarm wakes it from deep sleep, where
     * the handler's clock stops.
     */
    private static void schedule(long at) {
        lockAt = at;
        MAIN.removeCallbacks(LOCK_WHEN_DUE);
        MAIN.postDelayed(LOCK_WHEN_DUE, at - SystemClock.elapsedRealtime());
        context.getSystemService(AlarmManager.class).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at,
                Background.due(context));
    }

    private static void unschedule() {
        if (lockAt == Long.MAX_VALUE) return;
        lockAt = Long.MAX_VALUE;
        MAIN.removeCallbacks(LOCK_WHEN_DUE);
        context.getSystemService(AlarmManager.class).cancel(Background.due(context));
    }

    private static void update() {
        if (context == null) return;
        if (app != null) app.setBackground(!visible);
        Background.sync(context, needsBackground());
    }

    private static long lockDelay(String value) {
        return switch (value) {
            case "Immediately" -> 0;
            case "1 minute" -> 60_000;
            case "15 minutes" -> 15 * 60_000;
            case "30 minutes" -> 30 * 60_000;
            case "1 hour" -> 60 * 60_000;
            case "Until restart" -> Long.MAX_VALUE;
            default -> 5 * 60_000;
        };
    }
}
