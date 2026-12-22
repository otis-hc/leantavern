package org.leantavern;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** "Character Management" (card icon): the character list, and the editor for the open one. */
final class CharactersPanel implements Shell.Panel {
    private final Shell shell;
    private final LinearLayout root;
    private final LinearLayout content;
    private static final String COUNTING = "Tokens: counting...";
    private static final long COUNT_DELAY_MS = 300;
    private static final long SAVE_DELAY_MS = 500;
    /** Typing pauses this long before the list is built again: each keystroke would rebuild every row. */
    static final long SEARCH_DELAY_MS = 150;

    private boolean editing;
    /** The card in the editor (-1: none, 0: a new one), so reloads don't throw away edits. */
    private long shown = -1;
    private String search = "";

    CharactersPanel(Shell shell) {
        this.shell = shell;
        root = Ui.column(shell.c);
        LinearLayout top = Ui.row(shell.c);
        TextView list = Ui.iconButton(shell.c, Icon.LIST_UL, 27, "Character list", () -> show(false));
        Ui.dim(list, 0.9f);
        top.addView(list);
        // The glyph, not its touch padding, lines up with the buttons under it.
        root.addView(top, Ui.margins(shell.c, Ui.fill(), -3, 0, 0, 4));
        content = Ui.column(shell.c);
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        editing = shell.app.character != null;
        refresh();
    }

    @Override
    public View view() {
        return root;
    }

    @Override
    public boolean fullHeight() {
        return true;
    }

    /** A chat opened for another character, or closed: its card, or the list. A new card's draft stays. */
    void chatChanged() {
        if (shown != 0) editing = shell.app.character != null;
        refresh();
    }

    /** Follows the app: the list when it changes, the editor when another card opens. */
    void refresh() {
        Model.Character ch = shell.app.character;
        if (editing && shown == 0) return;
        if (editing && ch != null) {
            if (ch.id() != shown) edit(ch.data(), ch.avatar());
        } else {
            show(false);
        }
    }

    private void show(boolean edit) {
        editing = edit;
        if (edit) {
            Model.Character ch = shell.app.character;
            if (ch != null) {
                edit(ch.data(), ch.avatar());
            } else {
                edit(new JSONObject(), Model.DEFAULT_AVATAR);
            }
            return;
        }
        shown = -1;
        content.removeAllViews();
        content.addView(list(), new LinearLayout.LayoutParams(-1, -1));
    }

    private void edit(JSONObject card, String avatar) {
        editing = true;
        Settings draft;
        try {
            draft = new Settings(new JSONObject(card.toString()), null);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        shown = (long) draft.number("id", 0);
        content.removeAllViews();
        content.addView(editor(draft, avatar), new LinearLayout.LayoutParams(-1, -1));
    }

    // --- List ---

    private static final List<String> SORTS = List.of("A-Z", "Z-A", "Newest", "Oldest", "Favorites", "Recent",
            "Most chats", "Least chats", "Most tokens", "Least tokens", "Random");
    private static final String FAV = "\u0001fav";
    private static final String FOLDERS = "\u0001folders";

    /** Drawn on first use, then fixed per panel, so "Random" keeps its order while you scroll and filter. */
    private long randomSeed;
    private final java.util.Set<Long> selected = new java.util.HashSet<>();
    private boolean bulk;

    /** Buttons and sort, search, tag filters, the list. */
    private View list() {
        var c = shell.c;
        Settings settings = shell.app.settings;
        LinearLayout col = Ui.column(c);
        LinearLayout bar = Ui.row(c);
        bar.addView(Ui.toolButton(c, Icon.USER_PLUS, "New character",
                () -> edit(new JSONObject(), Model.DEFAULT_AVATAR)),
                Ui.margins(c, Ui.wrap(), 0, 0, 4, 0));
        bar.addView(Ui.toolButton(c, Icon.FILE_IMPORT, "Import character", this::importCard),
                Ui.margins(c, Ui.wrap(), 0, 0, 4, 0));
        Select sort = new Select(c, SORTS, Math.max(0, SORTS.indexOf(settings.string("characters.sort", "A-Z"))));
        bar.addView(sort, Ui.weight(1));
        EditText find = Ui.textPole(c, "Search...", 1);
        find.setText(search);
        Reveal findBar = new Reveal(c, find);
        findBar.setVisibility(settings.flag("characters.search_bar", true) ? View.VISIBLE : View.GONE);
        TextView toggle = Ui.toolButton(c, Icon.SEARCH, "Search", null);
        Runnable mark = () -> toggle.setBackground(Ui.box(c,
                findBar.getVisibility() == View.VISIBLE ? Fluff.WHITE30 : Fluff.BLUR_TINT, 5));
        mark.run();
        Ui.clickable(toggle, () -> {
            boolean show = findBar.getVisibility() != View.VISIBLE;
            settings.put("characters.search_bar", show);
            Anim.slide(findBar, show, Anim.DRAWER);
            mark.run();
            if (show) {
                find.requestFocus();
                Ui.showKeyboard(find);
            } else {
                Ui.hideKeyboard(find);
                find.clearFocus();
                if (!search.isEmpty()) find.setText("");
            }
        });
        bar.addView(toggle, Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        col.addView(bar, Ui.fill());
        col.addView(findBar, Ui.poleMargins(c));

        Flow filters = new Flow(c);
        col.addView(filters, Ui.margins(c, Ui.fill(), 0, 2, 0, 2));
        Flow drill = new Flow(c);
        col.addView(drill, Ui.margins(c, Ui.fill(), 0, 2, 0, 2));
        LinearLayout pages = Ui.row(c);
        pages.setGravity(Gravity.CENTER);
        col.addView(pages, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));

        LinearLayout entries = Ui.column(c);
        Runnable[] fill = new Runnable[1];
        fill[0] = () -> {
            filterBar(filters, fill[0]);
            breadcrumbs(drill, fill[0]);
            pagination(pages, fill[0]);
            entries.removeAllViews();
            List<Object> shown = entities(SORTS.get(sort.selected()));
            boolean grid = settings.flag("characters.grid", false);
            LinearLayout row = null;
            int perRow = 3;
            int n = 0;
            for (Object e : shown) {
                View v = e instanceof Model.Summary s ? (grid ? tile(s, fill[0]) : entry(s, fill[0]))
                        : folder((Tags.Tag) e, grid, fill[0]);
                if (!grid) {
                    entries.addView(v, Ui.margins(c, Ui.fill(), 0, 2, 0, 2));
                    continue;
                }
                int column = n++ % perRow;
                if (column == 0) {
                    row = Ui.row(c);
                    row.setGravity(Gravity.TOP);
                    entries.addView(row, Ui.fill());
                }
                row.addView(v, Ui.gridCell(c, column, perRow));
            }
            if (row != null) {
                for (int i = n % perRow; i > 0 && i < perRow; i++) row.addView(new View(c), Ui.gridCell(c, i, perRow));
            }
            if (shown.isEmpty()) {
                TextView empty = Ui.text(c, shell.app.characters.isEmpty()
                        ? "No characters yet. Create one with the person-plus button." : "No characters match.",
                        Fluff.FONT, Fluff.EM);
                empty.setGravity(Gravity.CENTER);
                entries.addView(empty, Ui.margins(c, Ui.fill(), 0, 20, 0, 0));
            }
        };
        sort.setListener(i -> {
            settings.put("characters.sort", SORTS.get(i));
            fill[0].run();
        });
        Runnable refill = () -> fill[0].run();
        find.addTextChangedListener(Ui.onText(text -> {
            search = text;
            find.removeCallbacks(refill);
            find.postDelayed(refill, SEARCH_DELAY_MS);
        }));
        fill[0].run();
        ScrollView scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(entries);
        col.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        return col;
    }

    /** Favorites, folders, manage, show tags, clear; then the tags when shown. */
    private void filterBar(Flow bar, Runnable refill) {
        App app = shell.app;
        bar.removeAllViews();
        bar.addView(Tags.action(shell, Icon.STAR, 0x80FFFF00, Tags.state(app, FAV), () -> {
            Tags.cycle(app, FAV);
            refill.run();
        }));
        if (app.settings.flag("bogus_folders", true)) {
            bar.addView(Tags.action(shell, Icon.FOLDER_PLUS, 0x80787878, Tags.state(app, FOLDERS), () -> {
                Tags.cycle(app, FOLDERS);
                refill.run();
            }));
        }
        bar.addView(Tags.action(shell, Icon.GEAR, 0x80966464, 0, () -> Tags.manage(shell, refill)));
        boolean showTags = app.settings.flag("characters.show_tags", false);
        bar.addView(Tags.action(shell, Icon.TAGS, 0x80966464, showTags ? 1 : 0, () -> {
            app.settings.put("characters.show_tags", !showTags);
            refill.run();
        }));
        bar.addView(Tags.action(shell, Icon.FILTER_CLEAR, Fluff.BLACK50, 0, () -> {
            app.settings.remove(Tags.FILTER);
            app.settings.remove("characters.path");
            refill.run();
        }));
        if (!showTags) return;
        for (Tags.Tag t : Tags.all(app)) {
            bar.addView(Tags.chip(shell, t, (char) 0, Tags.state(app, t.name()), () -> {
                Tags.cycle(app, t.name());
                if (Tags.state(app, t.name()) != 1) leaveFolder(t.name());
                refill.run();
            }));
        }
    }

    /** The folders you're in; tap one to go back to it. */
    private void breadcrumbs(Flow bar, Runnable refill) {
        bar.removeAllViews();
        List<String> path = Model.strings(shell.app.settings.array("characters.path"));
        bar.setVisibility(path.isEmpty() ? View.GONE : View.VISIBLE);
        for (int i = 0; i < path.size(); i++) {
            int depth = i;
            bar.addView(Tags.chip(shell, Tags.find(shell.app, path.get(i)), Icon.ANGLES_RIGHT, 0, () -> {
                List<String> keep = path.subList(0, depth);
                for (String gone : path.subList(depth, path.size())) Tags.setState(shell.app, gone, 0);
                shell.app.settings.put("characters.path", new JSONArray(keep));
                refill.run();
            }));
        }
    }

    private void leaveFolder(String tag) {
        List<String> path = Model.strings(shell.app.settings.array("characters.path"));
        if (path.remove(tag)) shell.app.settings.put("characters.path", new JSONArray(path));
    }

    /** Grid view and bulk editing. */
    private void pagination(LinearLayout bar, Runnable refill) {
        var c = shell.c;
        App app = shell.app;
        bar.removeAllViews();
        boolean grid = app.settings.flag("characters.grid", false);
        bar.addView(Ui.toolButton(c, grid ? Icon.LIST : Icon.GRID, grid ? "List view" : "Grid view", () -> {
            app.settings.put("characters.grid", !grid);
            refill.run();
        }), Ui.margins(c, Ui.wrap(), 3, 0, 3, 0));
        TextView edit = Ui.toolButton(c, Icon.EDIT, "Select several", () -> {
            bulk = !bulk;
            selected.clear();
            refill.run();
        });
        if (bulk) edit.setBackground(Ui.box(c, Fluff.WHITE30, 5));
        bar.addView(edit, Ui.margins(c, Ui.wrap(), 3, 0, 3, 0));
        if (!bulk) return;
        bar.addView(Ui.small(c, selected.size() + " selected"), Ui.margins(c, Ui.wrap(), 6, 0, 6, 0));
        bar.addView(Ui.toolButton(c, Icon.CHECK_DOUBLE, "Select all", () -> {
            for (Object e : entities(app.settings.string("characters.sort", "A-Z"))) {
                if (e instanceof Model.Summary s) selected.add(s.id());
            }
            refill.run();
        }), Ui.margins(c, Ui.wrap(), 3, 0, 3, 0));
        bar.addView(Ui.toolButton(c, Icon.TRASH, "Delete selected", () -> {
            if (selected.isEmpty()) return;
            Popups.confirm(shell, "Delete " + selected.size() + " character(s) and all their chats?", "Delete", () -> {
                for (long id : selected) app.deleteCharacter(id);
                selected.clear();
                bulk = false;
            });
        }), Ui.margins(c, Ui.wrap(), 3, 0, 3, 0));
    }

    /** What the list shows: folders (Tags as Folders) first, then characters, filtered and sorted. */
    private List<Object> entities(String order) {
        App app = shell.app;
        String q = search.trim().toLowerCase(Locale.ROOT);
        List<String> want = new ArrayList<>();
        List<String> reject = new ArrayList<>();
        JSONObject states = app.settings.object(Tags.FILTER);
        states.keys().forEachRemaining(k -> {
            if (k.startsWith("\u0001")) return;
            (states.optInt(k) == 1 ? want : reject).add(k);
        });
        int fav = Tags.state(app, FAV);
        List<Tags.Tag> closed = new ArrayList<>();
        List<Tags.Tag> folders = new ArrayList<>();
        boolean useFolders = app.settings.flag("bogus_folders", true);
        for (Tags.Tag t : Tags.all(app)) {
            if (!useFolders || !t.isFolder() || want.contains(t.name()) || reject.contains(t.name())) continue;
            folders.add(t);
            if (t.folder().equals("CLOSED")) closed.add(t);
        }
        List<Model.Summary> chars = new ArrayList<>();
        for (Model.Summary s : app.characters) {
            if (!q.isEmpty() && !(s.name() + " " + s.excerpt() + " " + String.join(" ", s.tags()))
                    .toLowerCase(Locale.ROOT).contains(q)) continue;
            if (!s.tags().containsAll(want)) continue;
            if (reject.stream().anyMatch(s.tags()::contains)) continue;
            if (fav == 1 && !s.fav() || fav == -1 && s.fav()) continue;
            chars.add(s);
        }
        sort(chars, order);
        List<Object> out = new ArrayList<>();
        boolean inFolder = !Model.strings(app.settings.array("characters.path")).isEmpty();
        int folderState = Tags.state(app, FOLDERS);
        if (!inFolder && folderState != -1) {
            for (Tags.Tag t : folders) {
                if (chars.stream().anyMatch(s -> s.tags().contains(t.name())) || !q.isEmpty()) out.add(t);
            }
        }
        if (folderState == 1) return out;
        for (Model.Summary s : chars) {
            // A closed folder keeps its characters to itself, unless you're inside it.
            if (closed.stream().anyMatch(t -> s.tags().contains(t.name()))) continue;
            out.add(s);
        }
        return out;
    }

    private void sort(List<Model.Summary> list, String order) {
        java.util.Comparator<Model.Summary> byName = (a, b) -> a.name().compareToIgnoreCase(b.name());
        switch (order) {
            case "Z-A" -> list.sort(byName.reversed());
            case "Newest" -> list.sort((a, b) -> Long.compare(b.id(), a.id()));
            case "Oldest" -> list.sort((a, b) -> Long.compare(a.id(), b.id()));
            case "Favorites" -> list.sort((a, b) -> a.fav() != b.fav() ? (a.fav() ? -1 : 1) : byName.compare(a, b));
            case "Recent" -> list.sort((a, b) -> Long.compare(b.recent(), a.recent()));
            case "Most chats" -> list.sort((a, b) -> Long.compare(b.chats(), a.chats()));
            case "Least chats" -> list.sort((a, b) -> Long.compare(a.chats(), b.chats()));
            case "Most tokens" -> list.sort((a, b) -> Long.compare(b.size(), a.size()));
            case "Least tokens" -> list.sort((a, b) -> Long.compare(a.size(), b.size()));
            case "Random" -> java.util.Collections.shuffle(list, new java.util.Random(randomSeed()));
            default -> list.sort(byName);
        }
    }

    private long randomSeed() {
        if (randomSeed == 0) randomSeed = java.nio.ByteBuffer.wrap(Core.random(Long.BYTES)).getLong();
        return randomSeed;
    }

    /** A character in list view: avatar, then one line of name, version and star over the excerpt and tags. */
    private View entry(Model.Summary ch, Runnable refill) {
        var c = shell.c;
        LinearLayout r = Ui.row(c);
        r.setGravity(ch.excerpt().isBlank() ? Gravity.CENTER_VERTICAL : Gravity.TOP);
        card(r, bulk && selected.contains(ch.id()));
        r.setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 12), Ui.dp(c, 6));
        if (bulk) {
            Check box = new Check(c, selected.contains(ch.id()));
            // The row toggles the selection.
            box.setClickable(false);
            r.addView(box, Ui.margins(c, Ui.wrap(), 0, 16, 8, 0));
        }
        r.addView(new Avatar(c, ch.avatar(), 50), Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));
        LinearLayout text = Ui.column(c);
        LinearLayout head = Ui.row(c);
        SpannableStringBuilder line = new SpannableStringBuilder(ch.name());
        line.setSpan(new StyleSpan(Typeface.BOLD), 0, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!ch.version().isEmpty()) {
            int from = line.length();
            line.append("  ").append(ch.version());
            line.setSpan(new RelativeSizeSpan(0.85f), from, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            line.setSpan(new ForegroundColorSpan(Fluff.EM), from, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        head.addView(Ui.oneLine(Ui.body(c, line)), Ui.weight(1));
        if (ch.fav()) head.addView(star(), Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        text.addView(head, Ui.fill());
        if (!ch.excerpt().isBlank()) {
            TextView description = Ui.oneLine(Ui.text(c, ch.excerpt(), Fluff.FONT * 0.85f, Fluff.EM));
            text.addView(description, Ui.margins(c, Ui.fill(), 0, 2, 0, 0));
        }
        Flow tags = new Flow(c);
        for (String t : ch.tags()) {
            Tags.Tag tag = Tags.find(shell.app, t);
            if (!tag.hidden()) tags.addView(Tags.chip(shell, tag, (char) 0, 0, null));
        }
        if (tags.getChildCount() > 0) text.addView(tags, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        r.addView(text, Ui.weight(1));
        Ui.clickable(r, () -> pick(ch, refill));
        return r;
    }

    /** A character in grid view: avatar and name, with its star in the tile's corner. */
    private View tile(Model.Summary ch, Runnable refill) {
        var c = shell.c;
        FrameLayout tile = new FrameLayout(c);
        card(tile, bulk && selected.contains(ch.id()));
        LinearLayout col = Ui.column(c);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(Ui.dp(c, 6), Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 8));
        col.addView(new Avatar(c, ch.avatar(), 64), Ui.wrap());
        TextView name = Ui.oneLine(Ui.small(c, ch.name()));
        name.setGravity(Gravity.CENTER);
        col.addView(name, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        tile.addView(col, new FrameLayout.LayoutParams(-1, -2));
        if (ch.fav()) tile.addView(star(), Ui.margins(c, Ui.frame(-2, -2, Gravity.TOP | Gravity.END), 0, 5, 5, 0));
        Ui.clickable(tile, () -> pick(ch, refill));
        return tile;
    }

    /** A tag folder: opening it filters to its characters and adds it to the breadcrumbs. */
    private View folder(Tags.Tag t, boolean grid, Runnable refill) {
        var c = shell.c;
        long count = shell.app.characters.stream().filter(s -> s.tags().contains(t.name())).count();
        LinearLayout r = grid ? Ui.column(c) : Ui.row(c);
        r.setGravity(grid ? Gravity.CENTER_HORIZONTAL : Gravity.CENTER_VERTICAL);
        card(r, false);
        r.setPadding(Ui.dp(c, 6), Ui.dp(c, grid ? 8 : 6), Ui.dp(c, grid ? 6 : 12), Ui.dp(c, grid ? 8 : 6));
        TextView icon = Ui.icon(c, Icon.FOLDER, grid ? 44 : 34, t.color() != 0 ? t.color() | 0xFF000000 : Fluff.BODY);
        r.addView(icon, grid ? new LinearLayout.LayoutParams(Ui.dp(c, 64), Ui.dp(c, 64))
                : Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 50), Ui.dp(c, 50)), 0, 0, 10, 0));
        LinearLayout text = Ui.column(c);
        TextView name = Ui.oneLine(Ui.bold(grid ? Ui.small(c, t.name()) : Ui.body(c, t.name())));
        if (grid) name.setGravity(Gravity.CENTER);
        text.addView(name, Ui.fill());
        TextView info = Ui.oneLine(Ui.text(c, count + " character" + (count == 1 ? "" : "s")
                + (t.folder().equals("CLOSED") ? " (closed folder)" : ""), Fluff.FONT * 0.85f, Fluff.EM));
        if (grid) info.setGravity(Gravity.CENTER);
        text.addView(info, Ui.fill());
        r.addView(text, grid ? Ui.margins(c, Ui.fill(), 0, 4, 0, 0) : Ui.weight(1));
        Ui.clickable(r, () -> {
            Tags.setState(shell.app, t.name(), 1);
            List<String> path = Model.strings(shell.app.settings.array("characters.path"));
            path.add(t.name());
            shell.app.settings.put("characters.path", new JSONArray(path));
            refill.run();
        });
        return r;
    }

    /** The rounded box every list row and grid tile sits in; brighter when selected. */
    private void card(View v, boolean on) {
        v.setBackground(Ui.box(shell.c, on ? Fluff.WHITE30 : Fluff.BLACK30, 10));
    }

    /** The favorite's star, with room for its glow and the glyph's overhang. */
    private TextView star() {
        TextView t = Ui.icon(shell.c, Icon.STAR, 13, Fluff.GOLDEN);
        int glow = Ui.dp(shell.c, 2);
        t.setShadowLayer(glow, 0, 0, Fluff.SHADOW);
        t.setPadding(glow, glow, glow, glow);
        return t;
    }

    /**
     * Opens the character, or in bulk edit toggles its selection. The open one goes straight to its
     * editor, leaving the chat where it is.
     */
    private void pick(Model.Summary ch, Runnable refill) {
        if (bulk) {
            if (!selected.remove(ch.id())) selected.add(ch.id());
            refill.run();
            return;
        }
        Model.Character open = shell.app.character;
        if (open != null && open.id() == ch.id()) {
            edit(open.data(), open.avatar());
            return;
        }
        editing = true;
        shown = -1;
        shell.app.open(ch.id());
    }

    /**
     * The card editor. An existing character saves itself as you type; a new
     * one is a draft until the create button (user with a check).
     */
    private View editor(Settings card, String avatar) {
        var c = shell.c;
        long id = (long) card.number("id", 0);
        boolean creating = id == 0;
        Form f = new Form(c, card);
        if (creating) {
            f.input("name", "Name this character");
        } else {
            f.add(Ui.oneLine(Ui.bold(Ui.text(c, card.string("name", ""), 19, Fluff.BODY))));
        }
        TextView tokens = Ui.small(c, COUNTING);
        tokens.setGravity(Gravity.END);
        f.add(tokens);

        LinearLayout head = Ui.row(c);
        head.setGravity(Gravity.TOP);
        Avatar picture = new Avatar(c, avatar, 64);
        // The avatar is the button that changes it, once the character exists.
        if (!creating) {
            String[] showing = {avatar};
            Ui.clickable(picture, () -> Cropper.avatarMenu(shell, picture, "character", id, showing[0], key -> {
                showing[0] = key;
                picture.setImage(key);
            }));
        }
        head.addView(picture, Ui.margins(c, Ui.wrap(), 0, 4, 10, 0));
        LinearLayout side = Ui.column(c);
        Flow buttons = new Flow(c, true);
        if (creating) button(buttons, Icon.LEFT_LONG, "Back to the list", () -> show(false));
        TextView star = button(buttons, Icon.STAR, "Favorite", null);
        star.setTextColor(card.flag("fav", false) ? Fluff.GOLDEN : Fluff.BODY);
        Ui.clickable(star, () -> {
            card.put("fav", !card.flag("fav", false));
            star.setTextColor(card.flag("fav", false) ? Fluff.GOLDEN : Fluff.BODY);
        });
        button(buttons, Icon.BOOK, "Advanced definitions", () -> Popups.advancedDefinitions(shell, card));
        TextView world = button(buttons, Icon.GLOBE, "Character lorebook", () -> Popups.linkLorebook(shell, card));
        world.setTextColor(card.number("world", 0) != 0 ? Fluff.GOLDEN : Fluff.BODY);
        if (creating) {
            button(buttons, Icon.USER_CHECK, "Create character", () -> create(card));
        } else {
            String name = card.string("name", "Character");
            button(buttons, Icon.FILE_EXPORT, "Export as JSON", () -> exportCard(id, name, "json"));
            button(buttons, Icon.PANORAMA, "Export as PNG", () -> exportCard(id, name, "png"));
            button(buttons, Icon.FACE_SMILE, "Connected personas", () -> connectedPersonas(id));
            button(buttons, Icon.CLONE, "Duplicate", () -> duplicate(card));
            TextView delete = button(buttons, Icon.SKULL, "Delete character", () -> Popups.confirm(shell,
                    "Delete " + card.string("name", "this character") + " and all their chats?", "Delete", () -> {
                        shell.app.deleteCharacter(id);
                        show(false);
                    }));
            delete.setBackground(Ui.box(c, Fluff.CRIMSON70, 5));
        }
        side.addView(buttons, Ui.fill());
        side.addView(more(card, creating), Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        head.addView(side, Ui.weight(1));
        f.add(head, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        tags(f, card);

        f.drawer("Creator's Notes", true, false, d -> {
            String notes = card.string("creator_notes", "");
            d.note(notes.isEmpty() ? "The creator left no notes." : notes);
        });

        f.add(Ui.body(c, "Description"), Ui.margins(c, Ui.fill(), 0, 8, 0, 0));
        f.textarea("description", "Who is this character? Looks, personality, background...", 9);
        TextView descTokens = f.add(alignEnd(Ui.small(c, COUNTING)));

        LinearLayout firstHead = Ui.row(c);
        firstHead.addView(Ui.body(c, "First message"));
        firstHead.addView(new View(c), Ui.weight(1));
        firstHead.addView(Ui.menuButton(c, (char) 0, "Alt. Greetings", () -> Popups.greetings(shell, card)));
        f.add(firstHead, Ui.margins(c, Ui.fill(), 0, 8, 0, 0));
        f.textarea("first_mes", "What the character says to open each new chat.", 9);
        TextView firstTokens = f.add(alignEnd(Ui.small(c, COUNTING)));

        Runnable count = () -> shell.app.countTokens(List.of(card.string("description", ""),
                card.string("first_mes", ""), card.string("personality", ""), card.string("scenario", ""),
                card.string("mes_example", ""), card.string("name", "")), n -> {
                    tokens.setText("Tokens: " + n.stream().mapToInt(Integer::intValue).sum());
                    descTokens.setText("Tokens: " + n.get(0));
                    firstTokens.setText("Tokens: " + n.get(1));
                });
        Runnable save = () -> shell.app.saveCharacter(card.copy(), null);
        card.setOnChange(() -> {
            tokens.removeCallbacks(count);
            tokens.postDelayed(count, COUNT_DELAY_MS);
            if (!creating) {
                tokens.removeCallbacks(save);
                tokens.postDelayed(save, SAVE_DELAY_MS);
            }
        });
        count.run();
        return f.scroll();
    }

    private TextView button(Flow row, char icon, String name, Runnable action) {
        TextView b = Ui.toolButton(shell.c, icon, name, action);
        row.addView(b);
        return b;
    }

    private void importCard() {
        MainActivity activity = (MainActivity) shell.c;
        activity.documents.open(new String[] {"application/json", "image/png"}, picked ->
                shell.app.importData("characters.import", picked.data(), id -> {
                    shell.info("Character imported.");
                    shell.app.loadCharacters(() -> {
                        editing = true;
                        shown = -1;
                        shell.app.open(id);
                    });
                }));
    }

    private void exportCard(long id, String name, String format) {
        shell.app.exportData("characters.export", id, format, data -> {
            String type = format.equals("png") ? "image/png" : "application/json";
            ((MainActivity) shell.c).documents.save(name + "." + format, type, data);
        });
    }

    private void create(Settings card) {
        if (card.string("name", "").isBlank()) {
            shell.error("Name the character first.");
            return;
        }
        shell.app.saveCharacter(card.copy(), saved -> {
            editing = true;
            shown = -1;
            shell.app.open(saved);
        });
    }

    private void duplicate(Settings card) {
        JSONObject copy = card.copy();
        try {
            copy.put("id", 0);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        shell.app.saveCharacter(copy, saved -> {
            shell.info("Duplicated " + card.string("name", "the character") + ".");
            editing = true;
            shown = -1;
            shell.app.open(saved);
        });
    }

    /** {@code #char-management-dropdown}: the less common actions. */
    private View more(Settings card, boolean creating) {
        List<String> options = new ArrayList<>(List.of("More...", "Link to World Info"));
        if (!creating) options.addAll(List.of("Rename", "Convert to Persona"));
        Select more = new Select(shell.c, options, 0);
        more.setListener(i -> {
            more.select(0, false);
            switch (options.get(i)) {
                case "Link to World Info" -> Popups.linkLorebook(shell, card);
                case "Rename" -> Popups.text(shell, "Rename Character", card.string("name", ""), 1, n -> {
                    if (n.isBlank()) return;
                    card.put("name", n.trim());
                    // The editor shows the new name; the open chat stays open.
                    shell.app.saveCharacter(card.copy(), saved -> {
                        shown = -1;
                        refresh();
                    });
                });
                case "Convert to Persona" -> Popups.confirm(shell, "Create a persona with "
                        + card.string("name", "this character") + "'s name and description?", "Convert", () -> {
                            shell.app.savePersona(Model.Persona.of(0, card.string("name", ""),
                                    card.string("description", "")), true);
                            shell.info("Persona " + card.string("name", "") + " created.");
                        });
                default -> {}
            }
        });
        return more;
    }

    /** "Search / Create tags" with matches to pick, the tag list button, the card's tags. */
    private void tags(Form f, Settings card) {
        var c = shell.c;
        App app = shell.app;
        LinearLayout controls = Ui.row(c);
        EditText input = Ui.textPole(c, "Search / Create tags", 1);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        controls.addView(input, new LinearLayout.LayoutParams(0, -1, 1));
        TextView list = Ui.toolButton(c, Icon.TAGS, "All tags", null);
        controls.addView(list, Ui.margins(c, new LinearLayout.LayoutParams(-2, -1), 5, 0, 0, 0));
        f.add(controls, Ui.margins(c, Ui.fill(), 0, 6, 0, 2));
        Flow suggestions = f.add(new Flow(c));
        Flow chips = f.add(new Flow(c));
        Runnable[] fill = new Runnable[1];
        java.util.function.Consumer<String> add = tag -> {
            String t = tag.trim();
            List<String> now = Model.strings(card.array("tags"));
            if (t.isEmpty() || now.contains(t)) return;
            now.add(t);
            card.put("tags", new JSONArray(now));
            List<Tags.Tag> known = Tags.all(app);
            if (known.stream().noneMatch(k -> k.name().equals(t))) {
                known.add(Tags.Tag.named(t));
                Tags.save(app, known);
            }
            input.setText("");
            fill[0].run();
        };
        fill[0] = () -> {
            chips.removeAllViews();
            List<String> now = Model.strings(card.array("tags"));
            for (String t : now) {
                chips.addView(Tags.chip(shell, Tags.find(app, t), Icon.XMARK, 0, () -> {
                    List<String> left = Model.strings(card.array("tags"));
                    left.remove(t);
                    card.put("tags", new JSONArray(left));
                    fill[0].run();
                }));
            }
            suggestions.removeAllViews();
            String typed = input.getText().toString().trim();
            String q = typed.toLowerCase(Locale.ROOT);
            if (q.isEmpty()) return;
            boolean exists = false;
            for (Tags.Tag t : Tags.all(app)) {
                exists |= t.name().equals(typed);
                if (!now.contains(t.name()) && t.name().toLowerCase(Locale.ROOT).contains(q)) {
                    suggestions.addView(Tags.chip(shell, t, Icon.PLUS, 0, () -> add.accept(t.name())));
                }
            }
            if (!exists) suggestions.addView(Tags.chip(shell, Tags.Tag.named("Create \"" + typed + "\""), Icon.PLUS, 0,
                    () -> add.accept(typed)));
        };
        Ui.clickable(list, () -> {
            Flow all = new Flow(c);
            List<String> now = Model.strings(card.array("tags"));
            for (Tags.Tag t : Tags.all(app)) {
                if (now.contains(t.name())) continue;
                all.addView(Tags.chip(shell, t, Icon.PLUS, 0, () -> {
                    shell.root.dismiss();
                    add.accept(t.name());
                }));
            }
            if (all.getChildCount() == 0) all.addView(Ui.text(c, "No other tags yet: type one to create it.",
                    Fluff.FONT, Fluff.EM));
            shell.root.show(Popups.frame(shell, "Add Tags", all), true);
        });
        input.addTextChangedListener(Ui.onText(t -> fill[0].run()));
        input.setOnEditorActionListener((v, action, e) -> {
            add.accept(input.getText().toString());
            return true;
        });
        fill[0].run();
    }

    /** The personas locked to this character, to switch on and off. */
    private void connectedPersonas(long character) {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        Runnable[] fill = new Runnable[1];
        fill[0] = () -> {
            body.removeAllViews();
            if (shell.app.personas.isEmpty()) body.addView(Ui.text(c, "No personas yet.", Fluff.FONT, Fluff.EM));
            for (Model.Persona p : shell.app.personas) {
                boolean on = p.characters().contains(character);
                LinearLayout r = Ui.row(c);
                r.setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6));
                r.setBackground(Ui.box(c, on ? Fluff.WHITE30 : Fluff.BLACK30, 10));
                r.addView(new Avatar(c, p.avatar(), 32), Ui.margins(c, Ui.wrap(), 0, 0, 8, 0));
                r.addView(Ui.oneLine(Ui.body(c, p.name())), Ui.weight(1));
                r.addView(Ui.icon(c, on ? Icon.LOCK : Icon.UNLOCK, 14, on ? Fluff.GOLDEN : Fluff.BODY));
                Ui.clickable(r, () -> {
                    shell.app.connectPersona(p.id(), character, !on);
                    fill[0].run();
                });
                body.addView(r, Ui.margins(c, Ui.fill(), 0, 3, 0, 3));
            }
        };
        fill[0].run();
        shell.root.show(Popups.frame(shell, "Connected Personas", body), true);
    }

    private static TextView alignEnd(TextView t) {
        t.setGravity(Gravity.END);
        return t;
    }
}
