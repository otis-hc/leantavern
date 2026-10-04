package org.leantavern;

import android.os.Handler;
import android.os.Looper;
import android.os.Process;

/**
 * Crashes end the process without a report: Android's own (logcat, the system's crash box) would
 * keep the exception message and stack, which can hold chat text.
 */
final class Quiet {
    private Quiet() {}

    static void install() {
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> exit());
        // The platform logs an uncaught exception before any handler runs, so the main thread's
        // never get that far: its loop runs inside this one.
        new Handler(Looper.getMainLooper()).post(() -> {
            while (true) {
                try {
                    Looper.loop();
                } catch (Throwable e) {
                    exit();
                }
            }
        });
    }

    static void exit() {
        Process.killProcess(Process.myPid());
    }
}
