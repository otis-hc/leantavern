package org.leantavern;

import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * "Worlds/Lorebooks" (atlas icon): the books active in every chat,
 * the activation settings, and the editor of one book's entries with search, sorting and pages.
 * Rarely used actions sit in "⋯" menus, so the bars stay readable on a phone.
 */
final class WorldInfoPanel implements Shell.Panel, LoreEntry.Host {
    private static final List<String> SORTS = List.of("Priority", "Custom", "Title A-Z", "Title Z-A", "Tokens ↗",
            "Tokens ↘", "Depth ↗", "Depth ↘", "Order ↗", "Order ↘", "UID ↗", "UID ↘", "Trigger% ↗", "Trigger% ↘");
    private static final List<String> PAGE_SIZES = List.of("10", "25", "50", "100", "500", "1000");
    private static final int MAX_MEMO = 100;

    private final Shell shell;
    private final App app;
    private final LinearLayout active;
    private final LinearLayout bookBar;
    private final LinearLayout entryBar;
    private final LinearLayout pager;
    private final LinearLayout list;
    private final ScrollView view;
    private long editing;
    private String search = "";
    private int page;
    private List<JSONObject> loaded = new ArrayList<>();
    private final List<LoreEntry> shown = new ArrayList<>();

    WorldInfoPanel(Shell shell) {
        this.shell = shell;
        this.app = shell.app;
        var c = shell.c;
        Form f = new Form(c, app.settings);
        f.h3("Worlds/Lorebooks");

        f.standout("Active in Every Chat");
        active = f.add(Ui.column(c), Ui.margins(c, Ui.fill(), 0, 0, 0, 4));
        f.drawer("Activation Settings", true, false, d -> {
            
            d.sliders(2,
                    new Form.Spec("world_info.depth", "Scan Depth", 0, 1000, 1, 2),
                    new Form.Spec("world_info.budget", "Context %", 1, 100, 1, 25),
                    new Form.Spec("world_info.budget_cap", "Budget Cap", 0, 65536, 1, 0),
                    new Form.Spec("world_info.min_activations", "Min Activations", 0, 100, 1, 0),
                    new Form.Spec("world_info.min_activations_depth_max", "Max Depth", 0, 100, 1, 0),
                    new Form.Spec("world_info.max_recursion_steps", "Max Recursion Steps", 0, 10, 1, 0));
            d.labeledSelect("Insertion Strategy:", "world_info.character_strategy",
                    List.of("Sorted Evenly", "Character Lore First", "Global Lore First"), "Character Lore First");
            d.check("world_info.include_names", "Include Names", true);
            d.check("world_info.recursive", "Recursive Scan", false);
            d.check("world_info.case_sensitive", "Case-sensitive", false);
            d.check("world_info.match_whole_words", "Match Whole Words", false);
            d.check("world_info.use_group_scoring", "Use Group Scoring", false);
            d.check("world_info.overflow_alert", "Alert On Overflow", false);
        });

        f.standout("Edit Lorebook");
        bookBar = f.add(Ui.column(c));
        entryBar = f.add(Ui.column(c));
        pager = f.add(Ui.column(c));
        list = f.add(Ui.column(c), Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        view = f.scroll();
        refresh();
        buildEntryBar();
        showEntries();
    }

    @Override
    public View view() {
        return view;
    }

    /** Rebuilds what lists the lorebooks; the entries stay (and stay open) unless their book went away. */
    void refresh() {
        var c = shell.c;
        active.removeAllViews();
        List<String> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Model.Lorebook b : app.lorebooks) {
            ids.add(String.valueOf(b.id()));
            names.add(b.name());
        }
        List<String> chosen = new ArrayList<>();
        for (long id : app.activeBooks()) if (ids.contains(String.valueOf(id))) chosen.add(String.valueOf(id));
        Chips books = new Chips(c, ids, names, chosen, "None: tap to choose lorebooks");
        books.setListener(v -> {
            JSONArray a = new JSONArray();
            for (String id : v) a.put(Long.parseLong(id));
            app.settings.put("world_info.active", a);
            buildBookBar();
        });
        active.addView(books, Ui.fill());

        buildBookBar();
        if (book() == null && editing != 0) {
            editing = 0;
            loaded = new ArrayList<>();
            buildEntryBar();
            showEntries();
        }
    }

    private Model.Lorebook book() {
        for (Model.Lorebook b : app.lorebooks) if (b.id() == editing) return b;
        return null;
    }

    /** The book being edited, a new one, and the book's actions under "⋯". */
    private void buildBookBar() {
        var c = shell.c;
        bookBar.removeAllViews();
        LinearLayout bar = Ui.row(c);
        List<String> names = new ArrayList<>(List.of("Pick a lorebook to edit"));
        int selected = 0;
        for (Model.Lorebook b : app.lorebooks) {
            names.add(b.name());
            if (b.id() == editing) selected = names.size() - 1;
        }
        Select pick = new Select(c, names, selected);
        pick.setListener(i -> edit(i == 0 ? 0 : app.lorebooks.get(i - 1).id()));
        bar.addView(pick, Ui.weight(1));
        bar.addView(Ui.toolButton(c, Icon.FILE_PLUS, "New lorebook", this::createBook),
                Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        TextView more = Ui.toolButton(c, Icon.ELLIPSIS, "Lorebook actions", null);
        Ui.clickable(more, () -> Popups.menu(shell, more, bookActions()));
        bar.addView(more, Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        bookBar.addView(bar, Ui.margins(c, Ui.fill(), 0, 0, 0, 2));

        Model.Lorebook book = book();
        String summary;
        if (book != null) {
            boolean on = app.activeBooks().contains(book.id());
            summary = (book.entries() == 1 ? "1 entry" : book.entries() + " entries")
                    + (on ? " · active in every chat" : "");
        } else {
            summary = app.lorebooks.isEmpty() ? "No lorebooks yet: create or import one."
                    : "Pick a lorebook to see and edit its entries.";
        }
        bookBar.addView(Ui.text(c, summary, Fluff.FONT * 0.85f, Fluff.EM), Ui.margins(c, Ui.fill(), 2, 2, 0, 2));
    }

    private List<Popups.Item> bookActions() {
        List<Popups.Item> items = new ArrayList<>();
        items.add(new Popups.Item(Icon.FILE_PLUS, "New lorebook", this::createBook));
        items.add(new Popups.Item(Icon.FILE_IMPORT, "Import", this::importBook));
        Model.Lorebook book = book();
        if (book == null) return items;
        items.add(new Popups.Item(Icon.FILE_EXPORT, "Export", () -> exportBook(book)));
        items.add(new Popups.Item(Icon.PENCIL, "Rename", () -> Popups.text(shell, "Rename lorebook", book.name(), 1,
                name -> {
                    if (!name.isBlank()) app.saveLorebook(book.id(), name.trim(), null);
                })));
        items.add(new Popups.Item(Icon.PASTE, "Duplicate", () -> Popups.text(shell,
                "Duplicate lorebook\nName for the copy:", freeName(book.name()), 1, name -> {
                    if (!name.isBlank()) app.duplicateLorebook(book.id(), name.trim(), this::edit);
                })));
        items.add(new Popups.Item(Icon.TRASH_CAN, "Delete", () -> Popups.confirm(shell,
                "Delete \"" + book.name() + "\" and all its entries? This can't be undone.", "Delete", () -> {
                    app.setBookActive(book.id(), false);
                    app.deleteLorebook(book.id());
                    edit(0);
                })));
        return items;
    }

    private void createBook() {
        Popups.text(shell, "New lorebook\nWhat should it be called?", freeName("New World"), 1, name -> {
            if (name.isBlank()) return;
            app.saveLorebook(0, name.trim(), this::edit);
        });
    }

    private void importBook() {
        MainActivity activity = (MainActivity) shell.c;
        activity.documents.open(new String[] {"application/json"}, picked -> {
            String name = Documents.stem(picked.name());
            app.importJson("lorebooks.import", name, picked.data(), result -> {
                long id = Long.parseLong(result);
                shell.info("Lorebook imported.");
                app.loadLorebooks(() -> edit(id));
            });
        });
    }

    private void exportBook(Model.Lorebook book) {
        app.exportJson("lorebooks.export", App.args("id", book.id()), data ->
                ((MainActivity) shell.c).documents.save(book.name() + ".json", "application/json", data));
    }

    /** A free name: "name (1)", "name (2)", ... */
    private String freeName(String base) {
        base = base.replaceAll("\\s*\\(\\d+\\)$", "");
        for (int i = 1; ; i++) {
            String name = base + " (" + i + ")";
            boolean taken = false;
            for (Model.Lorebook b : app.lorebooks) taken |= b.name().equals(name);
            if (!taken) return name;
        }
    }

    void edit(long id) {
        editing = id;
        search = "";
        page = 0;
        loaded = new ArrayList<>();
        buildBookBar();
        buildEntryBar();
        showEntries();
        reload();
    }

    /** Search, sort, a new entry, and the tools for the whole book under "⋯". */
    private void buildEntryBar() {
        var c = shell.c;
        entryBar.removeAllViews();
        if (book() == null) return;
        LinearLayout bar = Ui.row(c);
        EditText find = Ui.textPole(c, "Search titles, keys, content...", 1);
        find.setText(search);
        Runnable show = this::showEntries;
        find.addTextChangedListener(Ui.onText(text -> {
            search = text;
            page = 0;
            find.removeCallbacks(show);
            find.postDelayed(show, CharactersPanel.SEARCH_DELAY_MS);
        }));
        bar.addView(find, new LinearLayout.LayoutParams(0, -1, 1));
        Select sort = new Select(c, SORTS, Math.max(0, SORTS.indexOf(app.settings.string("world_info.sort", "Priority"))));
        sort.setListener(i -> {
            app.settings.put("world_info.sort", SORTS.get(i));
            showEntries();
        });
        bar.addView(sort, Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 118), -2), 4, 0, 0, 0));
        entryBar.addView(bar, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));

        LinearLayout tools = Ui.row(c);
        tools.addView(Ui.menuButton(c, Icon.PLUS, "New Entry", this::newEntry), Ui.weight(1));
        tools.addView(Ui.toolButton(c, Icon.EXPAND, "Open all entries", () -> openAll(true)),
                Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        tools.addView(Ui.toolButton(c, Icon.COMPRESS, "Close all entries", () -> openAll(false)),
                Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        TextView more = Ui.toolButton(c, Icon.ELLIPSIS, "Entry tools", null);
        Ui.clickable(more, () -> Popups.menu(shell, more, List.of(
                new Popups.Item(Icon.NOTES_MEDICAL, "Fill empty titles with keywords", this::backfillMemos),
                new Popups.Item(Icon.SORT_9_1, "Apply current sorting as Order", this::applySorting),
                new Popups.Item(Icon.SYNC, "Reload entries", this::reload))));
        tools.addView(more, Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        entryBar.addView(tools, Ui.margins(c, Ui.fill(), 0, 6, 0, 0));
    }

    @Override
    public void reload() {
        if (editing == 0) {
            showEntries();
            return;
        }
        long book = editing;
        app.entries(book, entries -> {
            if (book != editing) return;
            setEntries(entries);
            app.loadLorebooks();
        });
    }

    // --- Entries ---

    void setEntries(List<JSONObject> entries) {
        loaded = entries;
        showEntries();
    }

    void openAll(boolean open) {
        for (LoreEntry e : shown) e.setOpen(open);
    }

    private List<JSONObject> sorted() {
        String q = search.toLowerCase(Locale.ROOT).trim();
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject e : loaded) {
            String haystack = String.join(" ", e.optString("comment"), e.optString("content"),
                    String.valueOf(e.optJSONArray("keys")), String.valueOf(e.optJSONArray("secondary_keys")),
                    e.optJSONObject("group") == null ? "" : e.optJSONObject("group").optString("names"),
                    String.valueOf(e.optLong("id"))).toLowerCase(Locale.ROOT);
            if (q.isEmpty() || haystack.contains(q)) out.add(e);
        }
        String sort = app.settings.string("world_info.sort", "Priority");
        Comparator<JSONObject> primary = switch (sort) {
            case "Custom" -> Comparator.comparingLong(e -> e.optLong("display_index"));
            case "Title A-Z", "Title Z-A" -> Comparator.comparing(e -> e.optString("comment"), String.CASE_INSENSITIVE_ORDER);
            case "Tokens ↗", "Tokens ↘" -> Comparator.comparingInt(e -> e.optString("content").length());
            case "Depth ↗", "Depth ↘" -> Comparator.comparingLong(e -> e.optLong("depth", 4));
            case "Order ↗", "Order ↘" -> Comparator.comparingLong(e -> e.optLong("order", 100));
            case "UID ↗", "UID ↘" -> Comparator.comparingLong(e -> e.optLong("id"));
            case "Trigger% ↗", "Trigger% ↘" -> Comparator.comparingLong(e -> e.optLong("probability", 100));
            default -> Comparator.comparingInt(e -> !e.optBoolean("enabled", true) ? 2 : e.optBoolean("constant") ? 0 : 1);
        };
        if (sort.endsWith("↘") || sort.equals("Title Z-A")) primary = primary.reversed();
        out.sort(primary.thenComparing(Comparator.comparingLong((JSONObject e) -> e.optLong("order", 100)).reversed())
                .thenComparingLong(e -> e.optLong("id")));
        return out;
    }

    private int pageSize() {
        return Integer.parseInt(app.settings.string("world_info.per_page", "25"));
    }

    private void showEntries() {
        var c = shell.c;
        list.removeAllViews();
        pager.removeAllViews();
        // Entries still listed after a reload (one deleted or moved, a search) stay as they were.
        java.util.Set<Long> open = new java.util.HashSet<>();
        for (LoreEntry e : shown) if (e.isOpen()) open.add(e.id());
        shown.clear();
        if (editing == 0) return;
        List<JSONObject> all = sorted();
        int size = pageSize();
        int pages = Math.max(1, (all.size() + size - 1) / size);
        page = Math.max(0, Math.min(page, pages - 1));
        List<JSONObject> slice = all.subList(page * size, Math.min(all.size(), (page + 1) * size));
        boolean custom = app.settings.string("world_info.sort", "Priority").equals("Custom");
        for (JSONObject json : slice) {
            LoreEntry e = new LoreEntry(shell, json, this);
            if (open.contains(e.id())) e.setOpen(true);
            e.grip.setVisibility(custom ? View.VISIBLE : View.GONE);
            if (custom) Drag.reorder(e.grip, e.view, list, () -> saveCustomOrder(all, slice));
            shown.add(e);
            list.addView(e.view, Ui.fill());
        }
        if (all.isEmpty()) {
            TextView none = Ui.text(c, loaded.isEmpty() ? "No entries yet: add one with New Entry."
                    : "No entries match \"" + search.trim() + "\".", Fluff.FONT * 0.9f, Fluff.EM);
            none.setGravity(Gravity.CENTER);
            list.addView(none, Ui.margins(c, Ui.fill(), 0, 12, 0, 12));
        }
        // The smallest page size: below it, there's nothing to page through or resize.
        if (all.size() > Integer.parseInt(PAGE_SIZES.get(0))) buildPager(all.size(), pages);
    }

    /** "‹ 1-25 of 120 ›" and the page size. */
    private void buildPager(int total, int pages) {
        var c = shell.c;
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        int size = pageSize();
        TextView prev = Ui.toolButton(c, Icon.CHEVRON_LEFT, "Previous page", () -> {
            page--;
            showEntries();
        });
        prev.setEnabled(page > 0);
        prev.setAlpha(page > 0 ? 1f : 0.4f);
        r.addView(prev, Ui.margins(c, Ui.wrap(), 0, 0, 5, 0));
        TextView where = Ui.small(c, (page * size + 1) + "-" + Math.min(total, (page + 1) * size) + " of " + total);
        where.setGravity(Gravity.CENTER);
        r.addView(where, Ui.weight(1));
        TextView next = Ui.toolButton(c, Icon.CHEVRON_RIGHT, "Next page", () -> {
            page++;
            showEntries();
        });
        next.setEnabled(page < pages - 1);
        next.setAlpha(page < pages - 1 ? 1f : 0.4f);
        r.addView(next, Ui.margins(c, Ui.wrap(), 5, 0, 5, 0));
        Select per = new Select(c, PAGE_SIZES.stream().map(s -> s + " / page").toList(),
                Math.max(0, PAGE_SIZES.indexOf(String.valueOf(size))));
        per.setListener(i -> {
            app.settings.put("world_info.per_page", PAGE_SIZES.get(i));
            page = 0;
            showEntries();
        });
        r.addView(per, new LinearLayout.LayoutParams(Ui.dp(c, 110), -2));
        pager.addView(r, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
    }

    /** After a drag in "Custom": the whole list numbered again, this page in its new order. */
    private void saveCustomOrder(List<JSONObject> all, List<JSONObject> slice) {
        List<Long> pageOrder = new ArrayList<>();
        for (int i = 0; i < list.getChildCount(); i++) {
            for (LoreEntry e : shown) if (e.view == list.getChildAt(i)) pageOrder.add(e.id());
        }
        int start = all.indexOf(slice.isEmpty() ? null : slice.get(0));
        List<JSONObject> order = new ArrayList<>(all);
        for (int i = 0; i < pageOrder.size(); i++) {
            for (JSONObject e : all) if (e.optLong("id") == pageOrder.get(i)) order.set(start + i, e);
        }
        for (int i = 0; i < order.size(); i++) {
            JSONObject e = order.get(i);
            if (e.optLong("display_index") == i) continue;
            put(e, "display_index", i);
            app.saveEntry(e, null);
        }
    }

    private void newEntry() {
        long next = 0;
        for (JSONObject e : loaded) next = Math.max(next, e.optLong("display_index") + 1);
        JSONObject e = new JSONObject();
        put(e, "book_id", editing);
        put(e, "display_index", next);
        app.saveEntry(e, id -> app.entries(editing, entries -> {
            loaded = entries;
            search = "";
            List<JSONObject> all = sorted();
            for (int i = 0; i < all.size(); i++) if (all.get(i).optLong("id") == id) page = i / pageSize();
            buildEntryBar();
            showEntries();
            for (LoreEntry shownEntry : shown) if (shownEntry.id() == id) shownEntry.setOpen(true);
            app.loadLorebooks();
        }));
    }

    /** "Fill empty Memo/Titles with Keywords". */
    private void backfillMemos() {
        int n = 0;
        for (JSONObject e : loaded) {
            List<String> keys = Model.strings(e.optJSONArray("keys"));
            if (!e.optString("comment").isEmpty() || keys.isEmpty()) continue;
            String memo = String.join(", ", keys);
            put(e, "comment", memo.length() > MAX_MEMO ? memo.substring(0, MAX_MEMO) : memo);
            app.saveEntry(e, null);
            n++;
        }
        if (n > 0) {
            shell.info("Backfilled " + n + " titles");
            showEntries();
        }
    }

    /** "Apply current sorting as Order": the shown order becomes the entries' Order values. */
    private void applySorting() {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        body.addView(Ui.body(c, "Numbers every entry's Order to match the list as it's sorted now. By default "
                + "the top entry gets the highest number, so it goes into the prompt first."));
        body.addView(Ui.small(c, "(" + loaded.size() + " entries total)"), Ui.margins(c, Ui.fill(), 0, 4, 0, 6));
        body.addView(Ui.small(c, "Starting value"));
        EditText start = Ui.textPole(c, "", 1);
        start.setInputType(InputType.TYPE_CLASS_NUMBER);
        start.setText("100");
        body.addView(start, Ui.poleMargins(c));
        body.addView(Ui.small(c, "Step"));
        EditText step = Ui.textPole(c, "", 1);
        step.setInputType(InputType.TYPE_CLASS_NUMBER);
        step.setText("1");
        body.addView(step, Ui.poleMargins(c));
        LinearLayout asc = Ui.row(c);
        Check ascending = new Check(c, false);
        asc.addView(ascending, Ui.margins(c, Ui.wrap(), 0, 0, 8, 0));
        asc.addView(Ui.body(c, "Ascending order"));
        Ui.clickable(asc, () -> ascending.setChecked(!ascending.isChecked(), true));
        body.addView(asc, Ui.margins(c, Ui.fill(), 0, 4, 0, 6));
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(Ui.menuButton(c, (char) 0, "Apply", () -> {
            int from;
            int by;
            try {
                from = Integer.parseInt(start.getText().toString().trim());
                by = Integer.parseInt(step.getText().toString().trim());
            } catch (NumberFormatException e) {
                shell.error("Starting value and step must be whole numbers.");
                return;
            }
            if (from < 0 || by < 1) {
                shell.error(from < 0 ? "The starting value can't be negative." : "The step must be at least 1.");
                return;
            }
            shell.root.dismiss();
            String saved = search;
            search = "";
            List<JSONObject> all = sorted();
            search = saved;
            int updated = 0;
            for (int i = 0; i < all.size(); i++) {
                long order = ascending.isChecked() ? from + (long) i * by : Math.max(from - (long) i * by, 0);
                JSONObject e = all.get(i);
                if (e.optLong("order", 100) == order) continue;
                put(e, "order", order);
                app.saveEntry(e, null);
                updated++;
            }
            shell.info(updated > 0 ? "Updated " + updated + " Order values" : "Nothing to change");
            showEntries();
        }), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss), Ui.buttonMargins(c));
        body.addView(buttons, Ui.fill());
        shell.root.show(Popups.frame(shell, "Apply Current Sorting", body), true);
    }

    @Override
    public void duplicate(JSONObject entry) {
        put(entry, "id", 0);
        app.saveEntry(entry, id -> reload());
    }

    /** "Move/Copy Entry to Another Lorebook". */
    @Override
    public void moveOrCopy(Settings entry) {
        var c = shell.c;
        List<Model.Lorebook> targets = new ArrayList<>();
        for (Model.Lorebook b : app.lorebooks) if (b.id() != editing) targets.add(b);
        if (targets.isEmpty()) {
            shell.warning("Create another lorebook first.");
            return;
        }
        LinearLayout body = Ui.column(c);
        String title = entry.string("comment", "");
        body.addView(Ui.body(c, "Move/Copy '" + title + "' to:"));
        List<String> names = new ArrayList<>(List.of("-- Select Target Lorebook --"));
        for (Model.Lorebook b : targets) names.add(b.name());
        Select target = new Select(c, names, 0);
        body.addView(target, Ui.margins(c, Ui.fill(), 0, 8, 0, 8));
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        for (boolean move : new boolean[] {true, false}) {
            buttons.addView(Ui.menuButton(c, (char) 0, move ? "Move" : "Copy", () -> {
                if (target.selected() == 0) {
                    shell.warning("Choose a lorebook first.");
                    return;
                }
                shell.root.dismiss();
                JSONObject e = entry.copy();
                put(e, "book_id", targets.get(target.selected() - 1).id());
                if (!move) put(e, "id", 0);
                app.saveEntry(e, id -> {
                    reload();
                    app.loadLorebooks();
                });
            }), Ui.buttonMargins(c));
        }
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss), Ui.buttonMargins(c));
        body.addView(buttons, Ui.fill());
        shell.root.show(Popups.frame(shell, "Move/Copy Entry", body), true);
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
