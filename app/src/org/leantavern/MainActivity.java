package org.leantavern;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Bundle;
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
    private FrameLayout host;
    private Vault vault;
    private File data;
    private App app;
    private Shell shell;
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
        host.removeAllViews();
        vault.unlock(key -> Async.run(() -> {
            Core core = new Core(data, key);
            String saved = core.call("settings.get", "{\"key\":\"settings\"}");
            return new App(core, saved.equals("null") ? new JSONObject() : new JSONObject(saved), security());
        }, this::ready, e -> locked("Couldn't open your data: " + e.getMessage())), this::locked);
    }

    private void ready(App opened) {
        app = opened;
        shell = new Shell(this, app);
        host.removeAllViews();
        host.addView(shell.view(), new FrameLayout.LayoutParams(-1, -1));
        app.loadCharacters();
        app.loadPersonas();
        app.loadLorebooks();
        if (app.settings.flag("api.auto_connect", false)) app.connect();
    }

    /** What shows while the data is locked: why, and the way forward. */
    private void locked(String why) {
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

    /** A tap outside the focused field (not on another field) hides the keyboard and drops the focus. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        View before = getCurrentFocus();
        boolean handled = super.dispatchTouchEvent(e);
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            downX = e.getRawX();
            downY = e.getRawY();
        } else if (e.getActionMasked() == MotionEvent.ACTION_UP && before instanceof EditText field
                && getCurrentFocus() == field) {
            int slop = ViewConfiguration.get(this).getScaledTouchSlop();
            Rect bounds = new Rect();
            // A keyword box counts as its field.
            (field.getParent() instanceof Chips box ? box : field).getGlobalVisibleRect(bounds);
            boolean tap = Math.abs(e.getRawX() - downX) < slop && Math.abs(e.getRawY() - downY) < slop;
            int x = (int) e.getRawX();
            int y = (int) e.getRawY();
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
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (shell == null || !shell.back()) super.onBackPressed();
    }
}
