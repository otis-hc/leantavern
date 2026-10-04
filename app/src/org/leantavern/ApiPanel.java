package org.leantavern;

import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * "API Connections" (plug icon): one OpenAI-compatible endpoint, SillyTavern's "Custom" chat
 * completion source, optionally through an HTTP or SOCKS5 proxy. Keys and passwords go to the
 * core's encrypted store when you connect and are never shown again.
 */
final class ApiPanel implements Shell.Panel {
    private static final int MAX_SUGGESTIONS = 8;
    /** Quick fills for the proxy address: the defaults of Tor (and Orbot), Tor Browser and I2P. */
    private static final List<String> PRESETS = List.of("Tor", "Tor Browser", "I2P");
    private static final List<String> PRESET_ADDRESSES = List.of("socks5://127.0.0.1:9050",
            "socks5://127.0.0.1:9150", "http://127.0.0.1:4444");

    private final Shell shell;
    private final View view;
    private final EditText key;
    private final EditText proxyPassword;
    private final EditText model;
    /** The server's models that match what's typed, under the model field while it has focus. */
    private final LinearLayout suggestions;
    private final EditText proxyAddress;
    private final TextView proxyInfo;
    private final TextView dot;
    private final TextView connect;
    private final TextView status;

    ApiPanel(Shell shell) {
        this.shell = shell;
        App app = shell.app;
        var c = shell.c;
        Form f = new Form(c, app.settings);
        f.h3("API Connection");
        f.note("Connect LeanTavern to any OpenAI-compatible server.");

        f.standout("Server");
        f.h4("Endpoint URL");
        resetting(uri(f.input("api.url", "https://example.com/v1")));
        f.note("Example: http://127.0.0.1:5000/v1");
        f.h4("API key");
        key = secret("api.key");
        f.add((View) key.getParent(), Ui.poleMargins(c));
        f.note("Optional for local servers.");
        f.h4("Model");
        model = f.input("api.model", "Model ID (optional)");
        suggestions = Ui.column(c);
        suggestions.setBackground(Ui.box(c, St.BLUR_TINT, 5));
        suggestions.setVisibility(View.GONE);
        f.add(suggestions, Ui.margins(c, Ui.fill(), 0, 0, 0, 5));
        model.addTextChangedListener(Ui.onText(t -> suggest()));
        model.setOnFocusChangeListener((v, focused) -> suggest());
        f.buttons(Ui.menuButton(c, Icon.SLIDERS, "Additional Parameters", this::additional));

        f.standout("Proxy");
        Check enabled = f.check("proxy.enabled", "Send requests through a proxy", false);
        Form p = new Form(c, app.settings);
        p.h4("Address");
        proxyAddress = resetting(uri(p.input("proxy.address", "socks5://127.0.0.1:9050")));
        proxyInfo = Ui.text(c, "", St.FONT * 0.85f, St.EM);
        // Hidden until the core describes the address, so it holds no blank line meanwhile.
        proxyInfo.setVisibility(View.GONE);
        p.add(proxyInfo, Ui.margins(c, Ui.fill(), 0, 0, 0, 4));
        proxyAddress.addTextChangedListener(Ui.onText(this::describe));
        LinearLayout presets = Ui.row(c);
        presets.addView(Ui.small(c, "Fill in:"), Ui.margins(c, Ui.wrap(), 0, 0, 3, 0));
        for (int i = 0; i < PRESETS.size(); i++) {
            String preset = PRESET_ADDRESSES.get(i);
            presets.addView(Ui.menuButton(c, (char) 0, PRESETS.get(i), () -> proxyAddress.setText(preset)),
                    Ui.margins(c, Ui.wrap(), 4, 2, 0, 2));
        }
        p.add(presets, Ui.margins(c, Ui.fill(), 0, 0, 0, 4));
        p.note("socks5:// or http://; without one, the port decides (9050: Tor).");
        proxyPassword = secret("proxy.password");
        p.cells(new String[] {"Username (optional)", "Password (optional)"},
                resetting(p.bind(Ui.textPole(c, "", 1), "proxy.user")), (View) proxyPassword.getParent());
        p.check("proxy.skip_local", "Connect directly to local servers", false).setListener(on -> {
            app.settings.put("proxy.skip_local", on);
            app.disconnect();
        });
        View proxy = f.add(p.view());
        proxy.setVisibility(enabled.isChecked() ? View.VISIBLE : View.GONE);
        enabled.setListener(on -> {
            app.settings.put("proxy.enabled", on);
            Anim.slide(proxy, on);
            app.disconnect();
        });
        describe(proxyAddress.getText().toString());

        f.standout("Connection");
        LinearLayout state = Ui.row(c);
        state.setBackground(Ui.box(c, St.BLACK30, 5));
        state.setPadding(Ui.dp(c, 10), Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4));
        dot = Ui.icon(c, Icon.CIRCLE, 12, 0);
        state.addView(dot, Ui.margins(c, Ui.wrap(), 0, 0, 8, 0));
        status = Ui.oneLine(Ui.body(c, ""));
        state.addView(status, Ui.weight(1));
        connect = Ui.menuButton(c, Icon.PLUG, "Connect", this::connect);
        state.addView(connect, Ui.margins(c, Ui.wrap(), 6, 0, 0, 0));
        f.add(state, Ui.margins(c, Ui.fill(), 0, 4, 0, 6));
        f.check("api.auto_connect", "Auto-connect to Last Server", false);
        view = f.scroll();
        refresh();
    }

    @Override
    public View view() {
        return view;
    }

    /** Follows the connection: status, and the server's models to pick from. */
    void refresh() {
        App app = shell.app;
        dot.setTextColor(app.connecting ? St.GOLDEN : app.connected ? 0xFF58B600 : 0xFFDD0000);
        int n = app.models.size();
        // Some servers don't list their models: that's still a working connection.
        String connected = n == 0 ? "Connected" : n == 1 ? "Connected · 1 model" : "Connected · " + n + " models";
        if (app.settings.flag("proxy.enabled", false)) connected += " · proxy";
        status.setText(app.connecting ? "Checking server..." : app.connected ? connected : "Not connected");
        connect.setText(TextUtils.concat(Markup.icon(Icon.PLUG), "  ",
                app.connecting ? "Connecting..." : app.connected ? "Reconnect" : "Connect"));
        connect.setEnabled(!app.connecting);
        connect.setAlpha(app.connecting ? 0.5f : 1);
        model.setHint(n == 0 ? "Model ID (optional)" : "Model ID: type to search " + n + " models");
        suggest();
    }

    /** Shows how the core will use the typed address, or why it can't. */
    private void describe(String address) {
        if (address.isBlank()) {
            showInfo("No address yet.", St.EM);
            return;
        }
        shell.app.describeProxy(address, d -> {
            if (!address.equals(proxyAddress.getText().toString())) return;
            if (!d.optString("error").isEmpty()) {
                showInfo(d.optString("error"), St.RED_WARNING);
                return;
            }
            boolean socks = d.optString("kind").equals("SOCKS5");
            showInfo(d.optString("kind") + (d.optBoolean("guessed") ? " (from the port)" : "")
                    + (socks ? ", DNS through the proxy" : "") + " · " + d.optString("url"), St.EM);
        });
    }

    private void showInfo(String text, int color) {
        proxyInfo.setText(text);
        proxyInfo.setTextColor(color);
        proxyInfo.setVisibility(View.VISIBLE);
    }

    /** Lists the models containing the typed text; hidden when nothing (or only the exact one) matches. */
    private void suggest() {
        var c = shell.c;
        String typed = model.getText().toString().trim();
        String query = typed.toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        if (model.hasFocus()) {
            for (String m : shell.app.models) {
                if (m.toLowerCase(Locale.ROOT).contains(query)) matches.add(m);
            }
        }
        suggestions.removeAllViews();
        if (matches.isEmpty() || matches.equals(List.of(typed))) {
            suggestions.setVisibility(View.GONE);
            return;
        }
        for (String m : matches.subList(0, Math.min(MAX_SUGGESTIONS, matches.size()))) {
            TextView item = Ui.oneLine(Ui.body(c, m));
            item.setPadding(Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8));
            Ui.clickable(item, () -> {
                model.setText(m);
                model.setSelection(model.length());
                model.clearFocus();
            });
            suggestions.addView(item, Ui.fill());
        }
        if (matches.size() > MAX_SUGGESTIONS) {
            TextView more = Ui.text(c, (matches.size() - MAX_SUGGESTIONS) + " more: keep typing to narrow it down",
                    St.FONT * 0.8f, St.EM);
            more.setPadding(Ui.dp(c, 8), Ui.dp(c, 4), Ui.dp(c, 8), Ui.dp(c, 6));
            suggestions.addView(more, Ui.fill());
        }
        suggestions.setVisibility(View.VISIBLE);
    }

    /**
     * A password field for a secret the core keeps, in a row with its clear button (not yet placed):
     * shows whether one is saved, never its value.
     */
    private EditText secret(String name) {
        var c = shell.c;
        LinearLayout r = Ui.row(c);
        EditText e = Ui.textPole(c, "", 1);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        // Field and button share one height.
        r.addView(e, new LinearLayout.LayoutParams(0, -1, 1));
        r.addView(Ui.menuButton(c, Icon.TRASH, null, () -> shell.app.setSecret(name, "", () -> {
            showSaved(e, false);
            shell.app.disconnect();
        })), Ui.margins(c, new LinearLayout.LayoutParams(-2, -1), 4, 0, 0, 0));
        shell.app.hasSecret(name, saved -> showSaved(e, saved));
        return e;
    }

    /** SillyTavern's "Additional Parameters" for custom servers: anything else the server takes. */
    private void additional() {
        Form f = new Form(shell.c, shell.app.settings);
        f.h4("Include Body Parameters");
        f.note("One per line, key: value. Values are JSON (numbers, true, [lists]...) or text. "
                + "Example: top_k: 40");
        f.textarea("api.include_body", "top_k: 40\nmin_p: 0.05", 4);
        f.h4("Exclude Body Parameters");
        f.note("Keys to leave out of the request, one per line.");
        f.textarea("api.exclude_body", "frequency_penalty", 3);
        f.h4("Include Request Headers");
        f.note("One per line, Name: value. Names with auth, key, token, secret or cookie are hidden in the "
                + "debug log.");
        f.textarea("api.include_headers", "X-Example: value", 3);
        LinearLayout done = Ui.row(f.c);
        done.setGravity(Gravity.CENTER);
        done.addView(Ui.menuButton(f.c, (char) 0, "Close", shell.root::dismiss), Ui.buttonMargins(f.c));
        f.add(done);
        shell.root.show(Popups.frame(shell, "Additional Parameters", f.view()), false);
    }

    /** A connection field: changing it drops the connection until the next check. */
    private EditText resetting(EditText e) {
        e.addTextChangedListener(Ui.onText(t -> shell.app.disconnect()));
        return e;
    }

    private static EditText uri(EditText e) {
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        return e;
    }

    private static void showSaved(EditText e, boolean saved) {
        e.setHint(saved ? "•••••••• (saved)" : "");
    }

    private void connect() {
        App app = shell.app;
        for (EditText field : new EditText[] {key, proxyPassword}) {
            String value = field.getText().toString();
            if (value.isEmpty()) continue;
            String name = field == key ? "api.key" : "proxy.password";
            field.setText("");
            app.setSecret(name, value, () -> showSaved(field, true));
        }
        app.connect();
    }
}
