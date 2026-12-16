package org.leantavern;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * "Persona Management" (smiley icon): the persona list, the current
 * persona (description and where it goes, lore, connections) and the global persona settings.
 */
final class PersonaPanel implements Shell.Panel {
    private static final long SAVE_DELAY_MS = 500;
    private static final List<String> POSITIONS = List.of("None (disabled)", "In Story String / Prompt Manager",
            "In-chat @ Depth");
    private static final List<String> POSITION_KEYS = List.of("none", "prompt", "at_depth");
    private static final List<String> ROLES = List.of("system", "user", "assistant");
    private static final List<String> NAME_AND_TITLE = List.of("Persona name:",
            "Persona Title (optional, display only)");

    private final Shell shell;
    private final FrameLayout root;
    private final LinearLayout list;
    private final LinearLayout current;
    private String search = "";

    PersonaPanel(Shell shell) {
        this.shell = shell;
        var c = shell.c;
        Form f = new Form(c, shell.app.settings);
        f.h3("Persona Management");

        LinearLayout tools = Ui.row(c);
        tools.addView(Ui.menuButton(c, Icon.PERSON_QUESTION, "Create", () -> Popups.fields(shell, "Create Persona",
                NAME_AND_TITLE, List.of("", ""), v -> shell.app.savePersona(
                        Model.Persona.of(0, v.get(0), "").with("title", v.get(1)), true))),
                Ui.margins(c, Ui.wrap(), 0, 0, 5, 0));
        tools.addView(Ui.toolButton(c, Icon.FILE_IMPORT, "Import persona", this::importPersona),
                Ui.margins(c, Ui.wrap(), 0, 0, 5, 0));
        EditText find = Ui.textPole(c, "Search...", 1);
        find.addTextChangedListener(Ui.onText(text -> {
            search = text;
            fillList();
        }));
        tools.addView(find, Ui.weight(1));
        Select sort = new Select(c, List.of("A-Z", "Z-A"), shell.app.settings.string("persona.sort", "A-Z").equals("Z-A") ? 1 : 0);
        sort.setListener(i -> {
            shell.app.settings.put("persona.sort", i == 1 ? "Z-A" : "A-Z");
            fillList();
        });
        tools.addView(sort, Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 64), -2), 5, 0, 0, 0));
        TextView grid = Ui.toolButton(c, gridView() ? Icon.LIST : Icon.GRID,
                gridView() ? "List view" : "Grid view", null);
        Ui.clickable(grid, () -> {
            shell.app.settings.put("persona.grid", !gridView());
            grid.setText(Markup.icon(gridView() ? Icon.LIST : Icon.GRID));
            Ui.named(grid, gridView() ? "List view" : "Grid view");
            fillList();
        });
        tools.addView(grid, Ui.margins(c, Ui.wrap(), 5, 0, 0, 0));
        f.add(tools, Ui.margins(c, Ui.fill(), 0, 4, 0, 6));

        list = f.add(Ui.column(c));
        current = f.add(Ui.column(c));

        f.standout("Global Settings");
        f.check("persona.show_notifications", "Show notifications on switching personas", true);
        f.check("persona.allow_multi", "Allow multiple persona connections per character", false);
        f.check("persona.auto_lock", "Auto-lock a chosen persona to the chat", false);

        root = new FrameLayout(c);
        root.addView(f.scroll(), new FrameLayout.LayoutParams(-1, -1));
        refresh();
    }

    @Override
    public View view() {
        return root;
    }

    private boolean gridView() {
        return shell.app.settings.flag("persona.grid", false);
    }

    void refresh() {
        fillList();
        fillCurrent();
    }

    // --- List ---

    private void fillList() {
        App app = shell.app;
        list.removeAllViews();
        List<Model.Persona> shown = new ArrayList<>();
        String q = search.toLowerCase(Locale.ROOT);
        for (Model.Persona p : app.personas) {
            if (q.isEmpty() || (p.name() + " " + p.description()).toLowerCase(Locale.ROOT).contains(q)) shown.add(p);
        }
        shown.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        if (app.settings.string("persona.sort", "A-Z").equals("Z-A")) java.util.Collections.reverse(shown);
        if (app.personas.isEmpty()) {
            list.addView(Ui.text(shell.c, "No personas yet: you're \"User\" until you create one.", Fluff.FONT,
                    Fluff.EM));
            return;
        }
        Model.Persona selected = app.persona();
        LinearLayout row = null;
        int perRow = 3;
        for (int i = 0; i < shown.size(); i++) {
            Model.Persona p = shown.get(i);
            boolean on = selected != null && p.id() == selected.id();
            if (!gridView()) {
                list.addView(entry(p, on), Ui.margins(shell.c, Ui.fill(), 0, 2, 0, 2));
                continue;
            }
            if (i % perRow == 0) {
                row = Ui.row(shell.c);
                row.setGravity(Gravity.TOP);
                list.addView(row, Ui.fill());
            }
            row.addView(tile(p, on), Ui.gridCell(shell.c, i % perRow, perRow));
        }
        if (row != null) for (int i = shown.size() % perRow; i > 0 && i < perRow; i++) row.addView(new View(shell.c), Ui.gridCell(shell.c, i, perRow));
    }

    /** List view: avatar, then one line of name, title and badges over the start of the description. */
    private View entry(Model.Persona p, boolean selected) {
        var c = shell.c;
        LinearLayout r = Ui.row(c);
        r.setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 12), Ui.dp(c, 6));
        r.setBackground(selected ? selectedBox(c) : Ui.box(c, Fluff.BLACK30, 10));
        r.addView(new Avatar(c, p.avatar(), 46), Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));
        LinearLayout text = Ui.column(c);
        LinearLayout head = Ui.row(c);
        SpannableStringBuilder line = new SpannableStringBuilder(p.name());
        line.setSpan(new StyleSpan(Typeface.BOLD), 0, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!p.title().isEmpty()) {
            int from = line.length();
            line.append("  ").append(p.title());
            line.setSpan(new RelativeSizeSpan(0.85f), from, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            line.setSpan(new ForegroundColorSpan(Fluff.EM), from, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        head.addView(Ui.oneLine(Ui.body(c, line)), Ui.weight(1));
        LinearLayout marks = badges(p, false);
        if (marks.getChildCount() > 0) head.addView(marks, Ui.margins(c, Ui.wrap(), 6, 0, 0, 0));
        text.addView(head, Ui.fill());
        TextView description = Ui.oneLine(Ui.text(c, p.description().isEmpty() ? "[No description]" : p.description(),
                Fluff.FONT * 0.85f, Fluff.EM));
        text.addView(description, Ui.fill());
        r.addView(text, Ui.weight(1));
        Ui.clickable(r, () -> shell.app.selectPersona(p.id()));
        return r;
    }

    /** A faint fill with a bright outline, so the grey description stays readable on it. */
    private static GradientDrawable selectedBox(android.content.Context c) {
        GradientDrawable d = Ui.box(c, 0x1AFFFFFF, 10);
        d.setStroke(Math.max(1, Ui.dp(c, 1)), 0xB3FFFFFF);
        return d;
    }

    /** Grid view: avatar and name, with the badges stacked in the tile's corner beside the avatar. */
    private View tile(Model.Persona p, boolean selected) {
        var c = shell.c;
        FrameLayout tile = new FrameLayout(c);
        tile.setBackground(selected ? selectedBox(c) : Ui.box(c, Fluff.BLACK30, 10));
        LinearLayout col = Ui.column(c);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(Ui.dp(c, 6), Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 8));
        col.addView(new Avatar(c, p.avatar(), 56), Ui.wrap());
        TextView label = Ui.oneLine(Ui.small(c, p.name()));
        label.setGravity(Gravity.CENTER);
        col.addView(label, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        tile.addView(col, new FrameLayout.LayoutParams(-1, -2));
        LinearLayout marks = badges(p, true);
        tile.addView(marks, Ui.margins(c, Ui.frame(-2, -2, Gravity.TOP | Gravity.END), 0, 5, 5, 0));
        Ui.clickable(tile, () -> shell.app.selectPersona(p.id()));
        return tile;
    }

    /** Crown: the default persona. Lock: locked to the open chat. Card: locked to the open character. */
    private LinearLayout badges(Model.Persona p, boolean stacked) {
        App app = shell.app;
        LinearLayout row = stacked ? Ui.column(shell.c) : Ui.row(shell.c);
        row.setGravity(Gravity.CENTER);
        if (app.settings.number("persona.default", 0) == p.id()) badge(row, Icon.CROWN);
        if (app.chatPersona == p.id() && app.chatId != 0) badge(row, Icon.LOCK);
        if (app.character != null && p.characters().contains(app.character.id())) badge(row, Icon.ADDRESS_CARD);
        return row;
    }

    private void badge(LinearLayout row, char icon) {
        TextView t = Ui.icon(shell.c, icon, 12, Fluff.GOLDEN);
        int glow = Ui.dp(shell.c, 2);
        t.setShadowLayer(glow, 0, 0, Fluff.SHADOW);
        // Room for the glow and the glyph's overhang, which the text's own width leaves out.
        t.setPadding(glow, glow, glow, glow);
        int gap = 0;
        boolean stacked = row.getOrientation() == LinearLayout.VERTICAL;
        row.addView(t, Ui.margins(shell.c, Ui.wrap(), stacked ? 0 : gap, stacked ? gap : 0, 0, 0));
    }

    // --- Current persona ---

    private void fillCurrent() {
        current.removeAllViews();
        Model.Persona p = shell.app.persona();
        if (p == null) {
            if (!shell.app.personas.isEmpty()) current.addView(Ui.text(shell.c, "Tap a persona to use it.", Fluff.FONT, Fluff.EM));
            return;
        }
        Form f = new Form(shell.c, shell.app.settings);
        f.standout("Current Persona");
        controls(f, p);
        description(f, p);
        connections(f, p);
        current.addView(f.view(), Ui.fill());
    }

    private void controls(Form f, Model.Persona p) {
        App app = shell.app;
        var c = f.c;
        LinearLayout r = Ui.row(c);
        r.addView(Ui.oneLine(Ui.bold(Ui.text(c, p.name(), 17, Fluff.BODY))), Ui.weight(1));
        button(r, Icon.PENCIL, "Rename", () -> Popups.fields(shell, "Rename Persona", List.of(
                NAME_AND_TITLE.get(0), NAME_AND_TITLE.get(1)), List.of(p.name(), p.title()),
                v -> app.savePersona(latest(p).with("name", v.get(0)).with("title", v.get(1)), false)));
        button(r, Icon.SYNC, "Use for all my messages in this chat", () -> {
            if (app.chatId == 0) {
                shell.error("Open a chat first.");
                return;
            }
            Popups.confirm(shell, "Name all your messages in this chat " + p.name() + "?", "Re-assign",
                    app::syncUserNames);
        });
        TextView picture = button(r, Icon.IMAGE, "Change avatar", null);
        Ui.clickable(picture, () -> Cropper.avatarMenu(shell, picture, "persona", p.id(), p.avatar(), key -> {}));
        button(r, Icon.GLOBE, "Persona lorebook", () -> lorebook(p))
                .setTextColor(p.lorebook() != 0 ? Fluff.GOLDEN : Fluff.BODY);
        button(r, Icon.CLONE, "Duplicate", () -> app.savePersona(latest(p).with("id", 0), true));
        button(r, Icon.FILE_EXPORT, "Export as JSON", () -> exportPersona(p, "json"));
        button(r, Icon.PANORAMA, "Export as PNG", () -> exportPersona(p, "png"));
        TextView delete = button(r, Icon.SKULL, "Delete persona", () -> {
            if (app.personas.size() <= 1) {
                shell.error("You need at least one persona.");
                return;
            }
            Popups.confirm(shell, "Delete the persona " + p.name() + "?", "Delete", () -> app.deletePersona(p.id()));
        });
        delete.setBackground(Ui.box(c, Fluff.CRIMSON70, 5));
        f.add(r, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
    }

    private TextView button(LinearLayout r, char icon, String name, Runnable action) {
        TextView b = Ui.toolButton(shell.c, icon, name, action);
        r.addView(b, Ui.margins(shell.c, Ui.wrap(), 4, 0, 0, 0));
        return b;
    }

    private void importPersona() {
        MainActivity activity = (MainActivity) shell.c;
        activity.documents.open(new String[] {"application/json", "image/png"}, picked ->
                shell.app.importData("personas.import", picked.data(), id -> {
                    shell.info("Persona imported.");
                    shell.app.loadPersonas(() -> shell.app.selectPersona(id));
                }));
    }

    private void exportPersona(Model.Persona persona, String format) {
        shell.app.exportData("personas.export", persona.id(), format, data -> {
            String type = format.equals("png") ? "image/png" : "application/json";
            ((MainActivity) shell.c).documents.save(persona.name() + "." + format, type, data);
        });
    }

    /** The persona as last saved (edits on this screen replace the list's copy). */
    private Model.Persona latest(Model.Persona p) {
        Model.Persona now = shell.app.persona(p.id());
        return now == null ? p : now;
    }

    private void description(Form f, Model.Persona p) {
        App app = shell.app;
        var c = f.c;
        f.h4("Persona Description");
        EditText description = f.add(Ui.textPole(c, "Example:\n[{{user}} is a retired sailor who runs a bookshop by the harbor.]", 8),
                Ui.poleMargins(c));
        description.setText(p.description());

        LinearLayout head = Ui.row(c);
        head.addView(Ui.h4(c, "Position"), Ui.weight(1));
        TextView tokens = Ui.small(c, "Tokens: counting...");
        head.addView(tokens);
        f.add(head);
        app.countTokens(List.of(p.description()), n -> tokens.setText("Tokens: " + n.get(0)));
        Runnable[] pending = new Runnable[1];
        description.addTextChangedListener(Ui.onText(text -> {
            if (pending[0] != null) description.removeCallbacks(pending[0]);
            pending[0] = () -> {
                app.countTokens(List.of(text), n -> tokens.setText("Tokens: " + n.get(0)));
                app.updatePersona(latest(p).with("description", text));
            };
            description.postDelayed(pending[0], SAVE_DELAY_MS);
        }));

        Select position = new Select(c, POSITIONS, Math.max(0, POSITION_KEYS.indexOf(p.position())));
        f.add(position, Ui.poleMargins(c));
        LinearLayout depthRow = Ui.row(c);
        LinearLayout depthCol = Ui.column(c);
        depthCol.addView(Ui.small(c, "Depth:"));
        EditText depth = Ui.textPole(c, "2", 1);
        depth.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        depth.setText(String.valueOf(p.data().optInt("depth", 2)));
        depthCol.addView(depth, Ui.fill());
        depthRow.addView(depthCol, Ui.margins(c, Ui.weight(1), 0, 0, 4, 0));
        LinearLayout roleCol = Ui.column(c);
        roleCol.addView(Ui.small(c, "Role:"));
        Select role = new Select(c, List.of("System", "User", "Assistant"),
                Math.max(0, ROLES.indexOf(p.data().optString("role", "system"))));
        roleCol.addView(role, Ui.fill());
        depthRow.addView(roleCol, Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        depthRow.setVisibility(p.position().equals("at_depth") ? View.VISIBLE : View.GONE);
        f.add(depthRow, Ui.margins(c, Ui.fill(), 0, 0, 0, 4));

        position.setListener(i -> {
            app.updatePersona(latest(p).with("position", POSITION_KEYS.get(i)));
            boolean atDepth = i == 2;
            if (atDepth != (depthRow.getVisibility() == View.VISIBLE)) Anim.slide(depthRow, atDepth);
        });
        depth.addTextChangedListener(Ui.onText(text -> {
            try {
                app.updatePersona(latest(p).with("depth", Math.max(0, Integer.parseInt(text))));
            } catch (NumberFormatException ignored) {
                // Half-typed; the last valid depth stays.
            }
        }));
        role.setListener(i -> app.updatePersona(latest(p).with("role", ROLES.get(i))));
    }

    private void connections(Form f, Model.Persona p) {
        App app = shell.app;
        var c = f.c;
        f.h4("Connections");
        LinearLayout r = Ui.row(c);
        boolean isDefault = app.settings.number("persona.default", 0) == p.id();
        connection(r, Icon.CROWN, "Default", isDefault, () -> {
            if (isDefault) {
                app.settings.remove("persona.default");
            } else {
                app.settings.put("persona.default", p.id());
            }
            refresh();
        });
        Model.Character ch = app.character;
        boolean toCharacter = ch != null && p.characters().contains(ch.id());
        connection(r, toCharacter ? Icon.LOCK : Icon.UNLOCK, "Character", toCharacter, () -> {
            if (ch == null) {
                shell.error("Select a character first.");
                return;
            }
            app.connectPersona(p.id(), ch.id(), !toCharacter);
        });
        boolean toChat = app.chatId != 0 && app.chatPersona == p.id();
        connection(r, toChat ? Icon.LOCK : Icon.UNLOCK, "Chat", toChat, () -> {
            if (app.chatId == 0) {
                shell.error("Open a chat first.");
                return;
            }
            app.lockPersonaToChat(toChat ? 0 : p.id());
        });
        f.add(r);
        List<String> names = new ArrayList<>();
        for (long id : p.characters()) {
            for (Model.Summary s : app.characters) if (s.id() == id) names.add(s.name());
        }
        f.note(names.isEmpty() ? "Not connected to any character." : "Connected to: " + String.join(", ", names));
    }

    private void connection(LinearLayout r, char icon, String label, boolean on, Runnable action) {
        TextView b = Ui.menuButton(shell.c, icon, label, action);
        if (on) b.setBackground(Ui.box(shell.c, Fluff.WHITE30, 5));
        r.addView(b, Ui.buttonMargins(shell.c));
    }


    /** "Persona Lore": the lorebook that's active whenever this persona is. */
    private void lorebook(Model.Persona p) {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        body.addView(Ui.text(c, "Active in every chat while this persona is selected.", Fluff.FONT * 0.85f,
                Fluff.EM), Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        List<String> names = new ArrayList<>(List.of("--- None ---"));
        int selected = 0;
        for (int i = 0; i < shell.app.lorebooks.size(); i++) {
            names.add(shell.app.lorebooks.get(i).name());
            if (shell.app.lorebooks.get(i).id() == p.lorebook()) selected = i + 1;
        }
        Select books = new Select(c, names, selected);
        body.addView(books, Ui.poleMargins(c));
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(Ui.menuButton(c, Icon.CHECK, "Save", () -> {
            int i = books.selected();
            long id = i == 0 ? 0 : shell.app.lorebooks.get(i - 1).id();
            shell.root.dismiss();
            shell.app.savePersona(latest(p).with("lorebook", id), false);
        }), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss), Ui.buttonMargins(c));
        body.addView(buttons, Ui.fill());
        shell.root.show(Popups.frame(shell, "Persona Lore", body), false);
    }
}
