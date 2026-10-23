package org.leantavern;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Runs core calls on one background thread, in order, and delivers results on the UI thread. */
final class Async {
    private Async() {}

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "core");
        t.setDaemon(true);
        return t;
    });
    /** Slow server checks must never hold up local database and vault work. */
    private static final ExecutorService NETWORK = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "network-check");
        t.setDaemon(true);
        return t;
    });
    /** A reply's polls wait in the core for news: they must never hold up the other two. */
    private static final ExecutorService STREAM = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "stream");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static <T> void run(Callable<T> work, Consumer<T> done, Consumer<Exception> failed) {
        execute(WORKER, work, done, failed);
    }

    static <T> void network(Callable<T> work, Consumer<T> done, Consumer<Exception> failed) {
        execute(NETWORK, work, done, failed);
    }

    static <T> void stream(Callable<T> work, Consumer<T> done, Consumer<Exception> failed) {
        execute(STREAM, work, done, failed);
    }

    private static <T> void execute(ExecutorService executor, Callable<T> work, Consumer<T> done,
            Consumer<Exception> failed) {
        executor.execute(() -> {
            try {
                T result = work.call();
                if (done != null) MAIN.post(() -> done.accept(result));
            } catch (Exception e) {
                if (failed != null) MAIN.post(() -> failed.accept(e));
            } catch (Throwable e) {
                Quiet.exit();
            }
        });
    }
}
