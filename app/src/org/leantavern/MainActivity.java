package org.leantavern;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.content.Intent;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewStructure;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private static final String LOCK_TIMEOUT = "security.lock_timeout";
    static final String SCREENSHOTS = "security.screenshots";

    private FrameLayout host;
    private Vault vault;
    private File data;
    private App app;
    private Shell shell;
    private final Handler main = new Handler(Looper.getMainLooper());
    private long lockAt = Long.MAX_VALUE;
    private boolean foreground;
    private boolean unlocking;
    private boolean destroyed;
    private final Runnable lockWhenDue = this::lockWhenDue;
    final Documents documents = new Documents(this);
    private float downX, downY;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Quiet.install();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        St.loadFonts(this);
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
        host.setBackgroundColor(St.BLUR_TINT);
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
        unlock();
    }

    private void unlock() {
        if (unlocking || destroyed) return;
        unlocking = true;
        host.removeAllViews();
        vault.unlock(key -> Async.run(() -> {
            Core core = new Core(data, key);
            String saved = core.call("settings.get", "{\"key\":\"settings\"}");
            return new App(core, saved.equals("null") ? new JSONObject() : new JSONObject(saved), security());
        }, this::ready, e -> unlockFailed("Couldn't open your data: " + e.getMessage())), this::unlockFailed);
    }

    private void ready(App opened) {
        unlocking = false;
        if (destroyed) {
            Async.run(() -> {
                opened.close();
                return true;
            }, null, null);
            return;
        }
        app = opened;
        shell = new Shell(this, app);
        host.removeAllViews();
        host.addView(shell.view(), new FrameLayout.LayoutParams(-1, -1));
        allowScreenshots(app.settings.flag(SCREENSHOTS, false));
        app.bootstrap();
        if (app.settings.flag("api.auto_connect", false)) app.connect();
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        main.removeCallbacks(lockWhenDue);
        if (app != null && SystemClock.elapsedRealtime() >= lockAt) lockNow();
        lockAt = Long.MAX_VALUE;
    }

    /** What shows while the data is locked: why, and the way forward. */
    private void locked(String why) {
        allowScreenshots(false);
        LinearLayout col = Ui.column(this);
        col.setGravity(Gravity.CENTER);
        col.setPadding(Ui.dp(this, 24), 0, Ui.dp(this, 24), 0);
        col.addView(Ui.icon(this, Icon.LOCK, 48, St.BODY), Ui.margins(this, Ui.wrap(), 0, 0, 0, 16));
        TextView message = Ui.body(this, why);
        message.setGravity(Gravity.CENTER);
        col.addView(message, Ui.margins(this, Ui.fill(), 0, 0, 0, 16));
        col.addView(Ui.menuButton(this, Icon.UNLOCK, "Unlock", this::unlock), Ui.buttonMargins(this));
        boolean[] armed = {false};
        TextView[] erase = new TextView[1];
        erase[0] = Ui.menuButton(this, Icon.TRASH, "Erase all data and start over", () -> {
            if (!armed[0]) {
                armed[0] = true;
                erase[0].setText("Tap again: everything will be gone for good");
                erase[0].setBackground(Ui.box(this, St.CRIMSON70, 5));
                return;
            }
            try {
                vault.erase(data);
                unlock();
            } catch (Exception e) {
                locked("Couldn't erase: " + e.getMessage());
            }
        });
        col.addView(erase[0], Ui.margins(this, Ui.wrap(), 0, 24, 0, 0));
        host.removeAllViews();
        host.addView(col, new FrameLayout.LayoutParams(-1, -1));
    }

    private void unlockFailed(String why) {
        unlocking = false;
        if (!destroyed) locked(why);
    }

    /** Off by default (FLAG_SECURE), and always off while locked: the setting lives in the locked data. */
    void allowScreenshots(boolean on) {
        if (on) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    private App.Security security() {
        return new App.Security() {
            @Override
            public boolean requiresAuth() {
                return vault.requiresAuth();
            }

            @Override
            public String level() {
                return vault.level();
            }

            @Override
            public void setRequireAuth(boolean on, Runnable done, Consumer<String> failed) {
                vault.setRequireAuth(on, done, failed);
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
        if (app != null) app.flushSettings();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        App closing = app;
        app = null;
        shell = null;
        if (closing != null) {
            Async.run(() -> {
                closing.close();
                return true;
            }, null, null);
        }
        super.onDestroy();
    }


    @Override
    protected void onStop() {
        super.onStop();
        foreground = false;
        if (app == null) return;
        long delay = lockDelay(app.settings.string(LOCK_TIMEOUT, "5 minutes"));
        if (delay == Long.MAX_VALUE) return;
        lockAt = SystemClock.elapsedRealtime() + delay;
        main.postDelayed(lockWhenDue, delay);
    }

    private void lockWhenDue() {
        if (!foreground && app != null && SystemClock.elapsedRealtime() >= lockAt) lockNow();
    }

    /**
     * The data leaves the screen at once; the core closes after the calls queued before it, which
     * can take a while (a slow server). Unlocking again queues behind the close.
     */
    private void lockNow() {
        App closing = app;
        if (closing == null) return;
        app = null;
        shell = null;
        locked("LeanTavern locked after being left unattended.");
        Async.run(() -> {
            closing.close();
            return true;
        }, null, e -> locked("Couldn't lock your data: " + e.getMessage()));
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

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        documents.result(requestCode, resultCode, data);
    }

    void documentError(Exception error) {
        if (shell != null) shell.error(error.getMessage());
    }

    void documentSaved() {
        if (shell != null) shell.info("Export saved.");
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (shell == null || !shell.back()) super.onBackPressed();
    }
}
