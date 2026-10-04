package org.leantavern;

import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * "API Connections" (plug icon): one OpenAI-compatible endpoint, SillyTavern's "Custom" chat
 * completion source, optionally through an HTTP or SOCKS5 proxy. Keys and passwords go to the
 * core's encrypted store when you connect and are never shown again.
 */
final class ApiPanel implements Shell.Panel {
    private final Shell shell;
    private final View view;
    private final EditText key;
    private final EditText proxyPassword;
    private final EditText model;
    private final Select models;
    private final TextView dot;
    private final TextView connect;
    private final TextView status;

    ApiPanel(Shell shell) {
        this.shell = shell;
        App app = shell.app;
        Form f = new Form(shell.c, app.settings);
        f.h3("API Connection");
        f.note("Connect LeanTavern to any OpenAI-compatible server.");

        LinearLayout connection = Ui.row(shell.c);
        connection.setGravity(android.view.Gravity.CENTER_VERTICAL);
        connection.setBackground(Ui.box(shell.c, St.BLACK30, 8));
        connection.setPadding(Ui.dp(shell.c, 10), Ui.dp(shell.c, 8), Ui.dp(shell.c, 10), Ui.dp(shell.c, 8));
        dot = Ui.icon(shell.c, Icon.CIRCLE, 12, 0);
        connection.addView(dot, Ui.margins(shell.c, Ui.wrap(), 0, 0, 8, 0));
        status = Ui.body(shell.c, "");
        connection.addView(status, Ui.weight(1));
        f.add(connection, Ui.margins(shell.c, Ui.fill(), 0, 4, 0, 10));

        f.standout("Server");
        f.h4("Endpoint URL");
        f.note("Example: http://127.0.0.1:5000/v1");
        uri(f.input("api.url", "https://example.com/v1")).addTextChangedListener(Ui.onText(t -> app.disconnect()));

        f.h4("API key");
        key = secretRow(f, "api.key");
        f.note("Optional for local servers.");

        f.h4("Model");
        model = f.input("api.model", "Model ID (optional)");
        models = new Select(f.c, List.of("Connect to load available models"), 0);
        models.setListener(i -> {
            if (!app.models.isEmpty()) model.setText(app.models.get(i));
        });
        f.add(models, Ui.poleMargins(f.c));

        LinearLayout extra = Ui.row(shell.c);
        extra.addView(Ui.menuButton(shell.c, Icon.SLIDERS, "Additional Parameters", this::additional),
                Ui.buttonMargins(shell.c));
        f.add(extra);

        EditText[] password = new EditText[1];
        f.drawer("Proxy", false, !app.settings.string("proxy.type", "None").equals("None"), d -> {
            d.note("Send every request through a proxy. SOCKS5 also resolves names there, so lookups don't "
                    + "leak around it (Tor: 127.0.0.1:9050).");
            Select type = d.select("proxy.type", List.of("None", "HTTP", "SOCKS5"), "None");
            type.setListener(i -> {
                app.settings.put("proxy.type", List.of("None", "HTTP", "SOCKS5").get(i));
                app.disconnect();
            });
            d.h4("Address");
            uri(d.input("proxy.address", "host:port")).addTextChangedListener(Ui.onText(t -> app.disconnect()));
            d.h4("Username (optional)");
            d.input("proxy.user", "").addTextChangedListener(Ui.onText(t -> app.disconnect()));
            d.h4("Password (optional)");
            password[0] = secretRow(d, "proxy.password");
        });
        proxyPassword = password[0];

        connect = Ui.menuButton(shell.c, Icon.PLUG, "Connect", this::connect);
        connect.setGravity(android.view.Gravity.CENTER);
        f.add(connect, Ui.margins(shell.c, Ui.fill(), 0, 10, 0, 6));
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
        String connected = app.models.size() == 1 ? "Connected · 1 model" : "Connected · " + app.models.size() + " models";
        status.setText(app.connecting ? "Checking server..." : app.connected ? connected : "Not connected");
        connect.setText(app.connecting ? "Connecting..." : app.connected ? "Reconnect" : "Connect");
        connect.setEnabled(!app.connecting);
        connect.setAlpha(app.connecting ? 0.5f : 1);
        List<String> list = app.models.isEmpty() ? List.of("Connect to load available models") : new ArrayList<>(app.models);
        models.setOptions(list, Math.max(0, list.indexOf(app.settings.string("api.model", ""))));
    }

    /** A password field for a secret the core keeps: shows whether one is saved, never its value. */
    private EditText secretRow(Form f, String name) {
        LinearLayout r = Ui.row(f.c);
        EditText e = Ui.textPole(f.c, "", 1);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        // Field and button share one height.
        r.addView(e, new LinearLayout.LayoutParams(0, -1, 1));
        r.addView(Ui.menuButton(f.c, Icon.TRASH, null, () -> shell.app.setSecret(name, "", () -> {
            showSaved(e, false);
            shell.app.disconnect();
        })),
                Ui.margins(f.c, new LinearLayout.LayoutParams(-2, -1), 5, 0, 0, 0));
        f.add(r, Ui.poleMargins(f.c));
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
        done.setGravity(android.view.Gravity.CENTER);
        done.addView(Ui.menuButton(f.c, (char) 0, "Close", shell.root::dismiss), Ui.buttonMargins(f.c));
        f.add(done);
        shell.root.show(Popups.frame(shell, "Additional Parameters", f.view()), false);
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
