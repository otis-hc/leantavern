package org.leantavern;

import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** "World Info" (atlas icon): which lorebooks are active, how they're scanned, and their entries. */
final class WorldInfoPanel implements Shell.Panel {
    private static final long SAVE_DELAY_MS = 500;
    private static final List<String> POSITIONS = List.of("before_char", "after_char", "at_depth");
    private static final List<String> POSITION_LABELS = List.of("↑Char", "↓Char", "@D");

    private final Shell shell;
    private final LinearLayout books;
    private final LinearLayout entries;
    private final ScrollView view;
    private long editing;
    private String search = "";
    private List<JSONObject> loaded = new ArrayList<>();

    WorldInfoPanel(Shell shell) {
        this.shell = shell;
        Form f = new Form(shell.c, shell.app.settings);
        LinearLayout title = Ui.row(f.c);
        title.addView(Ui.icon(f.c, Icon.BOOK_ATLAS, 15, St.BODY), Ui.margins(f.c, Ui.wrap(), 2, 0, 8, 0));
        title.addView(Ui.h3(f.c, "Worlds/Lorebooks"));
        f.add(title, Ui.margins(f.c, Ui.fill(), 0, 0, 0, 6));

        f.drawer("Global World Info/Lorebook activation settings", true, false, d -> {
            d.sliders(2,
                    new Form.Spec("world_info.depth", "Scan Depth", 0, 100, 1, 2),
                    new Form.Spec("world_info.budget", "Context %", 1, 100, 1, 25));
            d.check("world_info.case_sensitive", "Case-sensitive", false);
            d.check("world_info.match_whole_words", "Match Whole Words", false);
        });
        books = f.add(Ui.column(f.c));
        entries = f.add(Ui.column(f.c));
        view = f.scroll();
        refresh();
    }

    @Override
    public View view() {
        return view;
    }

    /** Rebuilds the lorebook list; the entries stay as they are unless their book went away. */
    void refresh() {
        var c = shell.c;
        App app = shell.app;
        books.removeAllViews();
        Form f = new Form(c, app.settings);
        f.note("Active World(s) for all chats");
        List<Long> active = app.activeBooks();
        for (Model.Lorebook book : app.lorebooks) {
            Check on = f.check(null, book.name() + "  (" + book.entries() + ")", active.contains(book.id()));
            on.setListener(v -> app.setBookActive(book.id(), v));
        }
        if (app.lorebooks.isEmpty()) f.note("No lorebooks yet.");

        LinearLayout pick = Ui.row(c);
        pick.addView(Ui.menuButton(c, Icon.GLOBE, "Create", () -> Popups.text(shell, "New lorebook name", "", 1,
                name -> app.saveLorebook(0, name.trim(), id -> {
                    editing = id;
                    loadEntries();
                }))), Ui.margins(c, Ui.wrap(), 0, 0, 6, 0));
        List<String> names = new ArrayList<>(List.of("--- Pick to Edit ---"));
        int selected = 0;
        for (Model.Lorebook book : app.lorebooks) {
            names.add(book.name());
            if (book.id() == editing) selected = names.size() - 1;
        }
        Select select = new Select(c, names, selected);
        select.setListener(i -> {
            editing = i == 0 ? 0 : app.lorebooks.get(i - 1).id();
            loadEntries();
            refresh();
        });
        pick.addView(select, Ui.weight(1));
        f.add(pick, Ui.margins(c, Ui.fill(), 0, 8, 0, 2));

        Model.Lorebook book = null;
        for (Model.Lorebook b : app.lorebooks) if (b.id() == editing) book = b;
        if (book != null) {
            Model.Lorebook current = book;
            LinearLayout tools = Ui.row(c);
            tools.addView(Ui.menuButton(c, Icon.PLUS, null, this::addEntry), Ui.margins(c, Ui.wrap(), 0, 2, 4, 2));
            tools.addView(Ui.menuButton(c, Icon.PENCIL, null, () -> Popups.text(shell, "Rename lorebook",
                    current.name(), 1, name -> app.saveLorebook(current.id(), name.trim(), null))),
                    Ui.margins(c, Ui.wrap(), 0, 2, 4, 2));
            tools.addView(Ui.menuButton(c, Icon.TRASH, null, () -> Popups.confirm(shell,
                    "Delete the lorebook " + current.name() + " and its entries?", "Delete", () -> {
                        app.setBookActive(current.id(), false);
                        app.deleteLorebook(current.id());
                        editing = 0;
                        loadEntries();
                    })), Ui.margins(c, Ui.wrap(), 0, 2, 4, 2));
            EditText find = Ui.textPole(c, "Search...", 1);
            find.setText(search);
            find.addTextChangedListener(Ui.onText(text -> {
                search = text;
                showEntries();
            }));
            tools.addView(find, Ui.weight(1));
            f.add(tools);
        } else if (editing != 0) {
            editing = 0;
            entries.removeAllViews();
        }
        books.addView(f.view(), Ui.fill());
    }

    private void loadEntries() {
        if (editing == 0) {
            loaded = new ArrayList<>();
            showEntries();
            return;
        }
        shell.app.entries(editing, list -> {
            loaded = list;
            showEntries();
        });
    }

    private void addEntry() {
        try {
            shell.app.saveEntry(new JSONObject().put("book_id", editing), id -> {
                loadEntries();
                shell.app.loadLorebooks();
            });
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private void showEntries() {
        entries.removeAllViews();
        String q = search.toLowerCase(Locale.ROOT);
        for (JSONObject entry : loaded) {
            String haystack = (entry.optString("comment") + " " + entry.optJSONArray("keys")).toLowerCase(Locale.ROOT);
            if (q.isEmpty() || haystack.contains(q)) entries.addView(entry(entry), Ui.fill());
        }
        if (editing != 0 && loaded.isEmpty()) {
            entries.addView(Ui.text(shell.c, "No entries yet: add one with the plus button.", St.FONT, St.EM));
        }
    }

    /** One entry, folded under its title; every change is saved shortly after it's made. */
    private View entry(JSONObject json) {
        var c = shell.c;
        Settings entry = new Settings(json, null);
        Runnable save = () -> shell.app.saveEntry(entry.copy(), null);
        entry.setOnChange(() -> {
            entries.removeCallbacks(save);
            entries.postDelayed(save, SAVE_DELAY_MS);
        });
        Form outer = new Form(c, entry);
        String title = entry.string("comment", "");
        if (title.isEmpty()) title = String.join(", ", Model.strings(entry.array("keys")));
        outer.drawer(title.isEmpty() ? "New entry" : title, false, false, f -> {
            f.check("enabled", "Enabled", true);
            f.h4("Title / Memo");
            f.input("comment", "");
            f.h4("Primary Keywords");
            keys(f, entry, "keys");
            f.h4("Optional Filter (any of)");
            keys(f, entry, "secondary_keys");
            f.h4("Content");
            f.textarea("content", "What the AI should know when a keyword comes up.", 4);
            f.check("constant", "Constant (always inserted)", false);
            LinearLayout place = Ui.row(c);
            place.addView(Ui.body(c, "Position"), Ui.margins(c, Ui.wrap(), 0, 0, 6, 0));
            Select position = new Select(c, POSITION_LABELS,
                    Math.max(0, POSITIONS.indexOf(entry.string("position", "before_char"))));
            position.setListener(i -> entry.put("position", POSITIONS.get(i)));
            place.addView(position, Ui.weight(1));
            place.addView(Ui.body(c, "Depth"), Ui.margins(c, Ui.wrap(), 8, 0, 6, 0));
            place.addView(number(entry, "depth", 4), new LinearLayout.LayoutParams(Ui.dp(c, 54), -2));
            place.addView(Ui.body(c, "Order"), Ui.margins(c, Ui.wrap(), 8, 0, 6, 0));
            place.addView(number(entry, "order", 100), new LinearLayout.LayoutParams(Ui.dp(c, 60), -2));
            f.add(place, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
            TextView delete = Ui.menuButton(c, Icon.TRASH, "Delete entry", () -> Popups.confirm(shell,
                    "Delete this entry?", "Delete", () -> shell.app.deleteEntry((long) entry.number("id", 0), () -> {
                        loadEntries();
                        shell.app.loadLorebooks();
                    })));
            f.buttons(delete);
        });
        View v = outer.view();
        v.setBackground(Ui.box(c, St.BLACK30, 8));
        v.setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 4), Ui.dp(c, 2));
        v.setLayoutParams(Ui.margins(c, Ui.fill(), 0, 3, 0, 3));
        return v;
    }

    /** A comma-separated list of keywords, kept as a JSON array. */
    private static void keys(Form f, Settings entry, String key) {
        EditText e = Ui.textPole(f.c, "Comma separated", 1);
        e.setText(String.join(", ", Model.strings(entry.array(key))));
        e.addTextChangedListener(Ui.onText(text -> {
            JSONArray list = new JSONArray();
            for (String k : text.split(",")) if (!k.isBlank()) list.put(k.trim());
            entry.put(key, list);
        }));
        f.add(e, Ui.poleMargins(f.c));
    }

    private EditText number(Settings entry, String key, int def) {
        EditText e = Ui.textPole(shell.c, "", 1);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setText(String.valueOf((long) entry.number(key, def)));
        e.addTextChangedListener(Ui.onText(text -> {
            try {
                entry.put(key, Long.parseLong(text.trim()));
            } catch (NumberFormatException ignored) {
                // Half-typed; the last valid number stays.
            }
        }));
        return e;
    }
}
