package org.leantavern;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.content.Intent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewStructure;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    static final String SCREENSHOTS = "security.screenshots";
    static final String KEEP_AWAKE = "keep_awake";

    private FrameLayout host;
    private Vault vault;
    private File data;
    private Shell shell;
    private boolean visible;
    private boolean unlocking;
    private boolean destroyed;
    /** Given to the session, which calls it when the data locks. */
    private final Consumer<String> locked = this::locked;
    final Documents documents = new Documents(this);
    /** A backup to restore over the data before it opens again. */
    private File restoring;
    private float downX, downY;
    /** When Back last asked to be pressed again to leave; 0 once something else used it. */
    private long leaveAskedAt;

    /** How an unlock went; {@code restoreError} is null when a restore asked for worked. */
    private record Opened(App app, boolean restored, String restoreError) {}

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Quiet.install();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        Fluff.loadFonts(this);
        host = new FrameLayout(this) {
            // Nothing on screen goes to the assistant (long-press home) or an autofill service.
            @Override
            public void dispatchProvideStructure(ViewStructure structure) {}

            @Override
            public void dispatchProvideAutofillStructure(ViewStructure structure, int flags) {}
        };
        host.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        host.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        // Somewhere for the focus to go when a field lets go of it.
        host.setFocusableInTouchMode(true);
        host.setBackgroundColor(Fluff.BLUR_TINT);
        // Edge-to-edge (enforced from Android 15): keep content clear of bars, cutouts and keyboard.
        host.setOnApplyWindowInsetsListener((v, insets) -> {
            int types = WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout();
            android.graphics.Insets i = insets.getInsets(types);
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(host);
        vault = new Vault(this);
        data = new File(getNoBackupFilesDir(), "data");
        if (state == null) Backups.tidy(this);
        // Still open from before this activity was recreated, or while a reply finished without one.
        App open = Session.app();
        if (open != null) attach(open);
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        Session.shown(locked);
        unlock();
    }

    /** Opens the data, asking for a fingerprint, face or the screen lock first when it's protected. */
    private void unlock() {
        if (unlocking || destroyed || Session.app() != null) return;
        unlocking = true;
        show(LockScreen.opening(this));
        vault.unlock(key -> {
            File backup = restoring;
            restoring = null;
            Async.run(() -> open(key, backup), this::opened,
                    e -> unlockFailed("Couldn't open your data: " + e.getMessage()));
        }, this::unlockFailed);
    }

    /** Runs on the worker: the old core, if any, has closed by now. */
    private Opened open(byte[] key, File backup) throws Exception {
        String restoreError = null;
        if (backup != null) {
            try {
                Core.restore(data, key, backup);
            } catch (RuntimeException e) {
                restoreError = e.getMessage();
            } finally {
                backup.delete();
            }
        }
        Core core = new Core(data, key);
        try {
            String saved = core.call("settings.get", "{\"key\":\"settings\"}");
            JSONObject settings = saved.equals("null") ? new JSONObject() : new JSONObject(saved);
            Core.trust(settings.optBoolean(Core.USER_CAS));
            App app = new App(core, settings, null);
            // The lock screen stays until the first screen has all it shows: no half-drawn flash.
            app.preload();
            return new Opened(app, backup != null, restoreError);
        } catch (Exception e) {
            core.close();
            throw e;
        }
    }

    /** Locks the data, then opens it again with {@code backup} restored over it. */
    void restore(File backup) {
        if (destroyed || Session.app() == null) {
            backup.delete();
            return;
        }
        restoring = backup;
        Session.lockNow();
    }

    private void opened(Opened opened) {
        App app = opened.app();
        unlocking = false;
        if (destroyed) {
            Async.run(() -> {
                app.close();
                return true;
            }, null, null);
            return;
        }
        Session.opened(this, app);
        app.ensurePersona();
        attach(app);
        if (opened.restored()) {
            if (opened.restoreError() == null) {
                shell.info("Backup restored.");
            } else {
                shell.error("Couldn't restore the backup: " + opened.restoreError() + ". Your data is as it was.");
            }
        }
        if (app.settings.flag("api.auto_connect", false)) app.connect();
        // Left while it opened: the lock timer starts now.
        if (!visible) Session.hidden();
    }

    private void attach(App app) {
        app.security = security();
        shell = new Shell(this, app);
        show(shell.view());
        allowScreenshots(app.settings.flag(SCREENSHOTS, false));
        keepAwake(app.settings.flag(KEEP_AWAKE, false));
    }

    /** Builds the main screen again from the app's state: for changes every view draws, like the icons. */
    Shell redraw() {
        shell = new Shell(this, shell.app);
        show(shell.view());
        return shell;
    }

    private void show(View page) {
        host.removeAllViews();
        host.addView(page, new FrameLayout.LayoutParams(-1, -1));
    }

    /** {@code why} null: the data locked, and opens again (asking first if protected) once in sight. */
    private void locked(String why) {
        shell = null;
        allowScreenshots(false);
        keepAwake(false);
        Fluff.apply(null);
        if (why != null) {
            show(LockScreen.locked(this, why, this::unlock, this::erase));
            return;
        }
        show(LockScreen.opening(this));
        if (visible) unlock();
    }

    private void cancelRestore() {
        if (restoring == null) return;
        restoring.delete();
        restoring = null;
    }

    /** {@code why} null: the user cancelled. */
    private void unlockFailed(String why) {
        unlocking = false;
        cancelRestore();
        if (!destroyed) show(LockScreen.locked(this, why, this::unlock, this::erase));
    }

    /** Forgets the key, which leaves the data unreadable, deletes it and starts over. */
    private void erase() {
        if (unlocking || Session.app() != null) return;
        show(LockScreen.opening(this));
        // Queued behind the closing of a core that just locked.
        Async.run(() -> {
            vault.erase(data);
            return true;
        }, ok -> unlock(), e -> unlockFailed("Couldn't erase: " + e.getMessage()));
    }

    /** Off by default (FLAG_SECURE), and always off while locked: the setting lives in the locked data. */
    void allowScreenshots(boolean on) {
        windowFlag(WindowManager.LayoutParams.FLAG_SECURE, !on);
    }

    /** The screen stays on, so the phone doesn't lock and the data stays open; off while locked, as above. */
    void keepAwake(boolean on) {
        windowFlag(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON, on);
    }

    private void windowFlag(int flag, boolean on) {
        if (on) {
            getWindow().addFlags(flag);
        } else {
            getWindow().clearFlags(flag);
        }
    }

    private App.Security security() {
        return new App.Security() {
            @Override
            public Protection protection() {
                return vault.protection();
            }

            @Override
            public String level() {
                return vault.level();
            }

            @Override
            public void protect(Protection to, Runnable done, Consumer<String> failed) {
                vault.protect(to, done, failed);
            }
        };
    }

    /**
     * A tap outside the focused field (not on another field) hides the keyboard and drops the focus;
     * a tap outside a message's open actions closes them.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        View before = getCurrentFocus();
        boolean handled = super.dispatchTouchEvent(e);
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            downX = e.getRawX();
            downY = e.getRawY();
            return handled;
        }
        if (e.getActionMasked() != MotionEvent.ACTION_UP) return handled;
        int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        boolean tap = Math.abs(e.getRawX() - downX) < slop && Math.abs(e.getRawY() - downY) < slop;
        int x = (int) e.getRawX();
        int y = (int) e.getRawY();
        if (tap && shell != null) shell.chat.tappedAt(x, y);
        if (before instanceof EditText field && getCurrentFocus() == field) {
            Rect bounds = new Rect();
            // A keyword box counts as its field.
            (field.getParent() instanceof Chips box ? box : field).getGlobalVisibleRect(bounds);
            if (tap && !bounds.contains(x, y) && (shell == null || !shell.inSendForm(x, y))) {
                getSystemService(InputMethodManager.class).hideSoftInputFromWindow(field.getWindowToken(), 0);
                field.clearFocus();
            }
        }
        return handled;
    }

    @Override
    protected void onPause() {
        super.onPause();
        App app = Session.app();
        if (app == null) return;
        app.flushSettings();
        app.flushDraft();
    }

    @Override
    protected void onStop() {
        super.onStop();
        visible = false;
        Session.hidden();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        documents.cancel();
        cancelRestore();
        shell = null;
        Session.screenGone(locked, isChangingConfigurations());
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        documents.result(requestCode, resultCode, data);
    }

    void documentError(Exception error) {
        String message = error.getMessage();
        if (shell != null) shell.error(message == null || message.isBlank() ? "Couldn't access the file." : message);
    }

    void documentSaved() {
        if (shell != null) shell.info("Export saved.");
    }

    void imageSaved() {
        if (shell != null) shell.info("Saved to Pictures/LeanTavern.");
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (shell != null && shell.back()) {
            leaveAskedAt = 0;
            return;
        }
        long now = SystemClock.uptimeMillis();
        // As long as the toast shows (LENGTH_SHORT).
        if (shell != null && (leaveAskedAt == 0 || now - leaveAskedAt > 2000)) {
            leaveAskedAt = now;
            Toast.makeText(this, "Press back again to leave", Toast.LENGTH_SHORT).show();
            return;
        }
        super.onBackPressed();
    }
}
