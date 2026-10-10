package org.leantavern;

import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * "API Connections" (plug icon): OpenAI-compatible servers (SillyTavern's "Custom" chat completion
 * source) saved as connection profiles, each with its own endpoint, model, extra parameters and keys,
 * optionally through an HTTP or SOCKS5 proxy. Keys and passwords go to the core's encrypted store and
 * are never shown again.
 */
final class ApiPanel implements Shell.Panel {
    private static final int MAX_SUGGESTIONS = 8;
    /** Quick fills for the proxy address: the defaults of Tor (and Orbot), Tor Browser and I2P. */
    private static final List<String> PRESETS = List.of("Tor", "Tor Browser", "I2P");
    private static final List<String> PRESET_ADDRESSES = List.of("socks5://127.0.0.1:9050",
            "socks5://127.0.0.1:9150", "http://127.0.0.1:4444");

    private final Shell shell;
    private final App app;
    private final FrameLayout root;
    /** The profile the form shows; a switch made elsewhere rebuilds it. */
    private JSONObject profile;
    private Settings fields;
    private EditText newKey;
    private EditText proxyPassword;
    private EditText model;
    /** The server's models that match what's typed, under the model field while it has focus. */
    private LinearLayout suggestions;
    private EditText proxyAddress;
    private TextView proxyInfo;
    private TextView dot;
    private TextView connect;
    private TextView status;

    ApiPanel(Shell shell) {
        this.shell = shell;
        this.app = shell.app;
        root = new FrameLayout(shell.c);
        build();
    }

    @Override
    public View view() {
        return root;
    }

    private void build() {
        var c = shell.c;
        profile = app.profile();
        fields = new Settings(profile, app::saveProfiles);
        Form f = new Form(c, app.settings);
        f.h3("API Connection");
        f.note("Save each server and its keys as a connection, then switch between them in one tap. "
                + "AI Response Configuration presets stay as they are.");

        f.standout("Connection");
        f.add(profileRow(c), Ui.margins(c, Ui.fill(), 0, 0, 0, 4));

        Form s = new Form(c, fields);
        s.h4("Endpoint URL");
        resetting(uri(s.input("url", "https://example.com/v1")));
        s.note("Any OpenAI-compatible server. Example: http://127.0.0.1:5000/v1");
        s.h4("API keys");
        s.add(keyRow(c), Ui.poleMargins(c));
        s.add(newKeyRow(c), Ui.poleMargins(c));
        s.note("Keep several keys and pick the one to use. Optional for local servers.");
        s.h4("Model");
        model = s.input("model", "Model ID (optional)");
        suggestions = Ui.column(c);
        suggestions.setBackground(Ui.box(c, St.BLUR_TINT, 5));
        suggestions.setVisibility(View.GONE);
        s.add(suggestions, Ui.margins(c, Ui.fill(), 0, 0, 0, 5));
        model.addTextChangedListener(Ui.onText(t -> suggest()));
        // Later: a tap on a suggestion takes the focus first, and hiding the list then would drop the tap.
        model.setOnFocusChangeListener((v, focused) -> model.post(this::suggest));
        s.buttons(Ui.menuButton(c, Icon.SLIDERS, "Additional Parameters", this::additional));
        f.add(s.view());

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
        p.note("socks5:// or http://; without one, the port decides (9050: Tor). Used by every connection.");
        proxyPassword = passwordField(c);
        app.hasSecret("proxy.password", saved -> showSaved(proxyPassword, saved));
        p.cells(new String[] {"Username (optional)", "Password (optional)"},
                resetting(p.bind(Ui.textPole(c, "", 1), "proxy.user")), withButton(c, proxyPassword, Icon.TRASH,
                        () -> app.setSecret("proxy.password", "", () -> {
                            showSaved(proxyPassword, false);
                            app.disconnect();
                        })));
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

        f.standout("Status");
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
        int y = root.getChildCount() > 0 ? root.getChildAt(0).getScrollY() : 0;
        View scroll = f.scroll();
        root.removeAllViews();
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        scroll.post(() -> scroll.scrollTo(0, y));
        refresh();
    }

    /** Follows the connection: status, and the server's models to pick from. */
    void refresh() {
        if (app.profile() != profile) {
            build();
            return;
        }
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

    // --- Profiles ---

    private View profileRow(android.content.Context c) {
        LinearLayout r = Ui.row(c);
        JSONArray all = app.profiles();
        List<String> names = new ArrayList<>();
        int selected = 0;
        for (int i = 0; i < all.length(); i++) {
            names.add(name(all.optJSONObject(i)));
            if (all.optJSONObject(i) == profile) selected = i;
        }
        Select select = new Select(c, names, selected);
        select.setListener(i -> app.selectProfile(all.optJSONObject(i).optString("id")));
        r.addView(select, Ui.weight(1));
        r.addView(Ui.menuButton(c, Icon.PLUS, null, () -> Popups.text(shell, "New connection", "", 1, n -> {
            if (!n.isBlank()) app.addProfile(n.trim());
        })), Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        TextView more = Ui.menuButton(c, Icon.ELLIPSIS, null, null);
        Ui.clickable(more, () -> Popups.menu(shell, more, List.of(
                new Popups.Item(Icon.PENCIL, "Rename", () -> Popups.text(shell, "Rename connection", name(profile), 1,
                        n -> {
                            if (n.isBlank()) return;
                            fields.put("name", n.trim());
                            build();
                        })),
                new Popups.Item(Icon.CLONE, "Duplicate (without keys)",
                        () -> app.addProfile(name(profile) + " (copy)", profile)),
                new Popups.Item(Icon.TRASH, "Delete", () -> Popups.confirm(shell,
                        "Delete the connection \"" + name(profile) + "\" and its keys?", "Delete",
                        () -> app.deleteProfile(profile.optString("id")))))));
        r.addView(more, Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        return r;
    }

    private static String name(JSONObject profile) {
        String name = profile.optString("name").trim();
        return name.isEmpty() ? "Unnamed" : name;
    }

    // --- Keys ---

    private JSONArray keys() {
        JSONArray keys = profile.optJSONArray("keys");
        if (keys == null) {
            keys = new JSONArray();
            fields.put("keys", keys);
        }
        return keys;
    }

    /** The saved keys to pick from, with rename and delete; nothing until there's one. */
    private View keyRow(android.content.Context c) {
        LinearLayout r = Ui.row(c);
        JSONArray keys = keys();
        if (keys.length() == 0) {
            r.setVisibility(View.GONE);
            return r;
        }
        List<String> labels = new ArrayList<>();
        int selected = 0;
        for (int i = 0; i < keys.length(); i++) {
            JSONObject k = keys.optJSONObject(i);
            labels.add(k.optString("label"));
            if (k.optString("id").equals(profile.optString("key"))) selected = i;
        }
        // A key that's gone (or none chosen yet) falls back to the first.
        useKey(keys.optJSONObject(selected).optString("id"), false);
        Select select = new Select(c, labels, selected);
        select.setListener(i -> useKey(keys.optJSONObject(i).optString("id"), true));
        r.addView(select, new LinearLayout.LayoutParams(0, -1, 1));
        r.addView(Ui.menuButton(c, Icon.PENCIL, null, () -> {
            JSONObject k = keys.optJSONObject(select.selected());
            Popups.text(shell, "Rename key", k.optString("label"), 1, n -> {
                if (n.isBlank()) return;
                put(k, "label", n.trim());
                app.saveProfiles();
                build();
            });
        }), Ui.margins(c, new LinearLayout.LayoutParams(-2, -1), 4, 0, 0, 0));
        r.addView(Ui.menuButton(c, Icon.TRASH, null, () -> {
            JSONObject k = keys.optJSONObject(select.selected());
            Popups.confirm(shell, "Delete the key \"" + k.optString("label") + "\"?", "Delete",
                    () -> deleteKey(k.optString("id")));
        }), Ui.margins(c, new LinearLayout.LayoutParams(-2, -1), 4, 0, 0, 0));
        return r;
    }

    private View newKeyRow(android.content.Context c) {
        newKey = passwordField(c);
        newKey.setHint(keys().length() == 0 ? "Paste a key" : "Paste another key");
        return withButton(c, newKey, Icon.PLUS, () -> addKey(null));
    }

    private void useKey(String id, boolean changed) {
        if (id.equals(profile.optString("key"))) return;
        fields.put("key", id);
        if (changed) app.disconnect();
    }

    /** Saves the typed key as a new one of this profile and picks it; then {@code done}, if any. */
    private void addKey(Runnable done) {
        String value = newKey.getText().toString().trim();
        if (value.isEmpty()) {
            if (done != null) done.run();
            return;
        }
        newKey.setText("");
        String id = App.newId();
        String label = "Key " + (keys().length() + 1);
        app.setSecret(App.keySecret(id), value, () -> {
            JSONObject k = new JSONObject();
            put(k, "id", id);
            put(k, "label", label);
            keys().put(k);
            fields.put("key", id);
            app.disconnect();
            build();
            shell.info("Saved as \"" + label + "\".");
            if (done != null) done.run();
        });
    }

    private void deleteKey(String id) {
        app.setSecret(App.keySecret(id), "", null);
        JSONArray kept = new JSONArray();
        JSONArray keys = keys();
        for (int i = 0; i < keys.length(); i++) {
            if (!keys.optJSONObject(i).optString("id").equals(id)) kept.put(keys.optJSONObject(i));
        }
        fields.put("keys", kept);
        if (id.equals(profile.optString("key"))) {
            fields.put("key", kept.length() == 0 ? "" : kept.optJSONObject(0).optString("id"));
            app.disconnect();
        }
        build();
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- Fields ---

    /** Shows how the core will use the typed address, or why it can't. */
    private void describe(String address) {
        if (address.isBlank()) {
            showInfo("No address yet.", St.EM);
            return;
        }
        app.describeProxy(address, d -> {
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
            for (String m : app.models) {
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

    private static EditText passwordField(android.content.Context c) {
        EditText e = Ui.textPole(c, "", 1);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return e;
    }

    /** A field and a button sharing one height. */
    private static LinearLayout withButton(android.content.Context c, EditText field, char icon, Runnable action) {
        LinearLayout r = Ui.row(c);
        r.addView(field, new LinearLayout.LayoutParams(0, -1, 1));
        r.addView(Ui.menuButton(c, icon, null, action), Ui.margins(c, new LinearLayout.LayoutParams(-2, -1), 4, 0, 0, 0));
        return r;
    }

    /** SillyTavern's "Additional Parameters" for custom servers: anything else the server takes. */
    private void additional() {
        Form f = new Form(shell.c, fields);
        f.note("For the connection \"" + name(profile) + "\".");
        f.h4("Include Body Parameters");
        f.note("One per line, key: value. Values are JSON (numbers, true, [lists]...) or text. "
                + "Example: top_k: 40");
        f.textarea("include_body", "top_k: 40\nmin_p: 0.05", 4);
        f.h4("Exclude Body Parameters");
        f.note("Keys to leave out of the request, one per line.");
        f.textarea("exclude_body", "frequency_penalty", 3);
        f.h4("Include Request Headers");
        f.note("One per line, Name: value. Names with auth, key, token, secret or cookie are hidden in the "
                + "debug log.");
        f.textarea("include_headers", "X-Example: value", 3);
        LinearLayout done = Ui.row(f.c);
        done.setGravity(Gravity.CENTER);
        done.addView(Ui.menuButton(f.c, (char) 0, "Close", shell.root::dismiss), Ui.buttonMargins(f.c));
        f.add(done);
        shell.root.show(Popups.frame(shell, "Additional Parameters", f.view()), false);
    }

    /** A connection field: changing it drops the connection until the next check. */
    private EditText resetting(EditText e) {
        e.addTextChangedListener(Ui.onText(t -> app.disconnect()));
        return e;
    }

    private static EditText uri(EditText e) {
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        return e;
    }

    private static void showSaved(EditText e, boolean saved) {
        e.setHint(saved ? "•••••••• (saved)" : "");
    }

    /** Saves what was typed in the secret fields first: a pasted key is used right away. */
    private void connect() {
        String password = proxyPassword.getText().toString();
        if (!password.isEmpty()) {
            proxyPassword.setText("");
            app.setSecret("proxy.password", password, () -> showSaved(proxyPassword, true));
        }
        addKey(app::connect);
    }
}
