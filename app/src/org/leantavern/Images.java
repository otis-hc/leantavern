package org.leantavern;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/** Image generation, the gallery and avatars: {@link App}'s calls into the core for them. */
final class Images {
    /** The longest side a thumbnail is shown at; the core's are 256 px squares. */
    static final int THUMB = 256;
    /** The longest side an image is shown at (the core's limit). */
    static final int VIEW = 2048;
    private static final long POLL_MS = 1000;

    private final App app;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** A generation is in flight, started at {@link #since} (elapsed realtime). */
    boolean running;
    long since;
    /** The ids the last generation made, newest first. */
    List<Long> made = new ArrayList<>();
    /** A generation started or ended, or the gallery changed. */
    Runnable onChange = () -> {};

    Images(App app) {
        this.app = app;
    }

    // --- Generation ---

    void start(JSONObject request) {
        if (running) return;
        running = true;
        since = SystemClock.elapsedRealtime();
        onChange.run();
        app.flushSettings();
        app.run(() -> app.core.call("images.start", request.toString()), r -> poll(), this::ended);
    }

    void stop() {
        if (!running) return;
        app.run(() -> app.core.call("images.stop", ""), r -> ended(), this::ended);
    }

    private void poll() {
        app.run(() -> new JSONObject(app.core.call("images.poll", "")), state -> {
            if (state.optBoolean("running")) {
                main.postDelayed(this::poll, POLL_MS);
                return;
            }
            List<Long> ids = new ArrayList<>();
            JSONArray list = state.optJSONArray("ids");
            for (int i = 0; list != null && i < list.length(); i++) ids.add(0, list.optLong(i));
            made = ids;
            if (!state.isNull("error")) app.onError.accept(state.optString("error"));
            ended();
        }, this::ended);
    }

    private void ended() {
        main.removeCallbacksAndMessages(null);
        running = false;
        onChange.run();
        app.onIdle.run();
    }

    /** The open chat's model writes a prompt about {@code subject} (character, persona, last, scene). */
    void describe(String subject, Consumer<String> done) {
        long chat = app.chatId;
        app.flushSettings();
        String request = App.args("chat_id", chat, "subject", subject).toString();
        Async.network(() -> (String) new JSONTokener(app.core.call("images.describe", request)).nextValue(), done,
                e -> app.onError.accept(e.getMessage()));
    }

    /** The image models of connection {@code profile} (empty: the selected one). */
    void models(String profile, Consumer<List<String>> done) {
        String request = App.args("profile", profile, "images", true).toString();
        Async.network(() -> Model.strings(new JSONArray(app.core.call("api.models", request))), done,
                e -> app.onError.accept(e.getMessage()));
    }

    /** The default instruction for each subject of {@link #describe}. */
    void instructions(Consumer<JSONObject> done) {
        app.run(() -> new JSONObject(app.core.call("images.instructions", "")), done);
    }

    // --- Gallery ---

    void list(long before, String query, boolean favOnly, Consumer<List<Model.Image>> done) {
        String request = App.args("before", before, "query", query, "fav", favOnly).toString();
        app.run(() -> Model.list(app.core.call("images.list", request), Model.Image::of), done);
    }

    /** {@code count} and {@code bytes} of the whole gallery. */
    void usage(Consumer<JSONObject> done) {
        app.run(() -> new JSONObject(app.core.call("images.usage", "")), done);
    }

    void fav(long id, boolean on) {
        app.run(() -> app.core.call("images.fav", App.args("id", id, "fav", on).toString()), r -> {});
    }

    void delete(List<Long> ids, Runnable done) {
        String request = App.args("ids", new JSONArray(ids)).toString();
        app.run(() -> app.core.call("images.delete", request), r -> {
            for (long id : ids) Pixels.forget(thumbKey(id));
            made.removeAll(ids);
            done.run();
        });
    }

    /** The stored PNG, as it's downloaded: re-encoded by the core, with no metadata. */
    void png(long id, Consumer<byte[]> done) {
        app.run(() -> app.core.exportData("images.png", App.args("id", id).toString()), done);
    }

    void thumb(long id, Consumer<Bitmap> done) {
        load(thumbKey(id), "images.pixels", App.args("id", id, "thumb", true, "side", THUMB), done);
    }

    /**
     * Loads the thumbnails of {@code images} that aren't cached yet, then {@code done}, whether each
     * one loaded or not: tiles built after it show their picture at once instead of filling in.
     */
    void prefetchThumbs(List<Model.Image> images, Runnable done) {
        List<Long> missing = new ArrayList<>();
        for (Model.Image image : images) if (Pixels.cached(thumbKey(image.id())) == null) missing.add(image.id());
        if (missing.isEmpty() || app.core == null) {
            done.run();
            return;
        }
        Async.run(() -> {
            List<Bitmap> out = new ArrayList<>();
            for (long id : missing) {
                String request = App.args("id", id, "thumb", true, "side", THUMB).toString();
                try {
                    byte[] data = app.core.exportData("images.pixels", request);
                    out.add(data.length == 0 ? null : Pixels.bitmap(data));
                } catch (RuntimeException e) {
                    // Its tile asks again, and shows the error then.
                    out.add(null);
                }
            }
            return out;
        }, loaded -> {
            for (int i = 0; i < loaded.size(); i++) {
                if (loaded.get(i) != null) Pixels.cache(thumbKey(missing.get(i)), loaded.get(i));
            }
            done.run();
        }, e -> done.run());
    }

    /** The whole image, not cached: the viewer wipes it when it's done with it. */
    void full(long id, Consumer<Bitmap> done) {
        String request = App.args("id", id, "side", VIEW).toString();
        app.run(() -> Pixels.bitmap(app.core.exportData("images.pixels", request)), done);
    }

    private static String thumbKey(long id) {
        return "image:" + id;
    }

    // --- Avatars ---

    /** An avatar by its key ({@code db:character:<id>}, {@code db:persona:<id>}). */
    void avatar(String key, Consumer<Bitmap> done) {
        String[] parts = key.split(":");
        if (parts.length != 3) return;
        load(key, "avatar.pixels", App.args("owner", parts[1], "id", Long.parseLong(parts[2])), done);
    }

    /** Reads the avatar into the cache now. Blocks: for what the first screen shows. */
    void cacheAvatar(String key) {
        String[] parts = key.split(":");
        if (parts.length != 3 || Pixels.cached(key) != null) return;
        JSONObject request = App.args("owner", parts[1], "id", Long.parseLong(parts[2]));
        byte[] data = app.core.exportData("avatar.pixels", request.toString());
        if (data.length > 0) Pixels.cache(key, Pixels.bitmap(data));
    }

    /** Takes in an image to crop; {@code done} gets its size. {@code data} is zeroed. */
    void upload(byte[] data, Consumer<int[]> done) {
        app.run(() -> {
            try {
                JSONObject size = new JSONObject(app.core.importData("upload.open", "{}", data));
                return new int[] {size.getInt("width"), size.getInt("height")};
            } finally {
                Arrays.fill(data, (byte) 0);
            }
        }, done);
    }

    void uploadPreview(Consumer<Bitmap> done) {
        String request = App.args("side", VIEW).toString();
        app.run(() -> Pixels.bitmap(app.core.exportData("upload.pixels", request)), done);
    }

    void clearUpload() {
        app.run(() -> app.core.call("upload.clear", ""), r -> {});
    }

    /** Cuts {@code crop} (x, y, width, height in its pixels) of image {@code image} (0: the upload). */
    void setAvatar(String owner, long id, long image, int[] crop, Runnable done) {
        JSONObject request = App.args("owner", owner, "id", id, "image", image, "crop",
                App.args("x", crop[0], "y", crop[1], "width", crop[2], "height", crop[3]));
        app.run(() -> app.core.call("avatar.set", request.toString()), r -> {
            app.avatarChanged(owner, id, true);
            done.run();
        });
    }

    void removeAvatar(String owner, long id, Runnable done) {
        app.run(() -> app.core.call("avatar.remove", App.args("owner", owner, "id", id).toString()), r -> {
            app.avatarChanged(owner, id, false);
            done.run();
        });
    }

    private void load(String key, String method, JSONObject request, Consumer<Bitmap> done) {
        Bitmap cached = Pixels.cached(key);
        if (cached != null) {
            done.accept(cached);
            return;
        }
        app.run(() -> {
            byte[] data = app.core.exportData(method, request.toString());
            return data.length == 0 ? null : Pixels.bitmap(data);
        }, b -> {
            if (b == null) return;
            Pixels.cache(key, b);
            done.accept(b);
        });
    }
}
