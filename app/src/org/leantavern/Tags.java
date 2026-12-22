package org.leantavern;

import android.graphics.Paint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Tags: the registry ("tags" setting: name, color, folder type, hidden on cards, in
 * sort order), the filter states, the tag chip, and the "Manage tags" popup. Cards keep their tags
 * by name, as V2 cards do.
 */
final class Tags {
    private Tags() {}

    static final String KEY = "tags";
    static final String FILTER = "tags.filter";

    /** Folder types, in the order a tap cycles them. */
    static final List<String> FOLDERS = List.of("NONE", "OPEN", "CLOSED");

    /** Tag colors to pick from; 0 is the theme's. */
    private static final int[] COLORS = {0, 0x80FF0000, 0x80FF8C00, 0x80FFD700, 0x8032CD32, 0x8000CED1, 0x801E90FF,
        0x809370DB, 0x80FF69B4, 0x80808080};

    record Tag(String name, int color, String folder, boolean hidden) {
        boolean isFolder() {
            return !folder.equals("NONE");
        }

        JSONObject json() {
            try {
                return new JSONObject().put("name", name).put("color", color).put("folder", folder)
                        .put("hidden", hidden);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }

        static Tag of(JSONObject o) {
            return new Tag(o.optString("name"), o.optInt("color"), o.optString("folder", "NONE"),
                    o.optBoolean("hidden"));
        }

        static Tag named(String name) {
            return new Tag(name, 0, "NONE", false);
        }
    }

    /** Every tag: the registry's, then any on cards it doesn't list yet. */
    static List<Tag> all(App app) {
        List<Tag> out = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        JSONArray a = app.settings.array(KEY);
        for (int i = 0; i < a.length(); i++) {
            Tag t = Tag.of(a.optJSONObject(i));
            if (names.add(t.name())) out.add(t);
        }
        for (Model.Summary s : app.characters) {
            for (String n : s.tags()) if (names.add(n)) out.add(Tag.named(n));
        }
        return out;
    }

    static Tag find(App app, String name) {
        for (Tag t : all(app)) if (t.name().equals(name)) return t;
        return Tag.named(name);
    }

    static void save(App app, List<Tag> tags) {
        JSONArray a = new JSONArray();
        for (Tag t : tags) a.put(t.json());
        app.settings.put(KEY, a);
    }

    private static void replace(App app, String name, Tag with) {
        List<Tag> tags = all(app);
        for (int i = 0; i < tags.size(); i++) if (tags.get(i).name().equals(name)) tags.set(i, with);
        save(app, tags);
    }

    // --- Filter states: 1 selected (must have), -1 excluded (must not have), 0 neither ---

    static int state(App app, String key) {
        return app.settings.object(FILTER).optInt(key);
    }

    /** Off, selected, excluded, off...: three-state filter tags. */
    static void cycle(App app, String key) {
        setState(app, key, switch (state(app, key)) {
            case 0 -> 1;
            case 1 -> -1;
            default -> 0;
        });
    }

    static void setState(App app, String key, int state) {
        JSONObject f = app.settings.object(FILTER);
        try {
            if (state == 0) {
                f.remove(key);
            } else {
                f.put(key, state);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        app.settings.put(FILTER, f);
    }

    // --- Views ---

    /**
     * A tag: rounded label in the tag's color, with an optional action icon. A selected
     * filter shows brighter, an excluded one struck through.
     */
    static TextView chip(Shell shell, Tag tag, char icon, int state, Runnable action) {
        var c = shell.c;
        CharSequence label = icon == 0 ? tag.name() : TextUtils.concat(tag.name(), "  ", Markup.icon(icon));
        TextView t = Ui.text(c, label, Fluff.FONT * 0.85f, Fluff.BODY);
        int fill = tag.color() != 0 ? tag.color() : Fluff.BLACK50;
        t.setBackground(Ui.box(c, state == 1 ? Fluff.WHITE30 : fill, 12));
        if (state == -1) t.setPaintFlags(t.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        if (state != 0) t.setTextColor(state == 1 ? Fluff.GOLDEN : Fluff.RED_WARNING);
        t.setPadding(Ui.dp(c, 8), Ui.dp(c, 3), Ui.dp(c, 8), Ui.dp(c, 3));
        return action == null ? t : Ui.clickable(t, action);
    }

    /** An icon-only filter or action chip ({@code ACTIONABLE_TAGS}). */
    static TextView action(Shell shell, char icon, int color, int state, Runnable action) {
        var c = shell.c;
        int glyph = state == 0 ? Fluff.BODY : state == 1 ? Fluff.GOLDEN : Fluff.RED_WARNING;
        TextView t = Ui.icon(c, icon, Fluff.FONT * 0.85f, glyph);
        t.setBackground(Ui.box(c, color, 12));
        t.setPadding(Ui.dp(c, 9), Ui.dp(c, 5), Ui.dp(c, 9), Ui.dp(c, 5));
        return Ui.clickable(t, action);
    }

    // --- Manage tags ---

    /** Every tag to rename, recolor, make a folder, hide on cards, delete or reorder. */
    static void manage(Shell shell, Runnable changed) {
        var c = shell.c;
        App app = shell.app;
        LinearLayout body = Ui.column(c);
        LinearLayout tools = Ui.row(c);
        LinearLayout rows = Ui.column(c);
        Runnable[] fill = new Runnable[1];
        tools.addView(Ui.menuButton(c, Icon.PLUS, "Create", () -> Popups.fields(shell, "Create Tag",
                List.of("Tag name:"), List.of(""), v -> {
                    List<Tag> tags = all(app);
                    for (Tag t : tags) {
                        if (t.name().equals(v.get(0))) {
                            shell.error("The tag " + t.name() + " already exists.");
                            return;
                        }
                    }
                    tags.add(Tag.named(v.get(0)));
                    save(app, tags);
                    fill[0].run();
                    changed.run();
                })), Ui.buttonMargins(c));
        body.addView(tools);
        body.addView(Ui.text(c, "Drag to reorder. Folder button: none → open → closed.", Fluff.FONT * 0.8f, Fluff.EM),
                Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        body.addView(rows, Ui.fill());
        fill[0] = () -> {
            rows.removeAllViews();
            List<Tag> tags = all(app);
            if (tags.isEmpty()) rows.addView(Ui.text(c, "No tags yet.", Fluff.FONT, Fluff.EM));
            for (Tag t : tags) rows.addView(manageRow(shell, t, rows, () -> {
                fill[0].run();
                changed.run();
            }), Ui.fill());
        };
        fill[0].run();
        shell.root.show(Popups.frame(shell, "Tag Management", body), true);
    }

    private static View manageRow(Shell shell, Tag t, LinearLayout rows, Runnable changed) {
        var c = shell.c;
        App app = shell.app;
        LinearLayout r = Ui.row(c);
        r.setTag(t.name());
        r.setPadding(0, Ui.dp(c, 3), 0, Ui.dp(c, 3));
        TextView grip = Ui.icon(c, Icon.GRIP, 16, Fluff.BODY);
        grip.setAlpha(0.6f);
        grip.setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 8), Ui.dp(c, 6));
        Drag.reorder(grip, r, rows, () -> {
            List<Tag> tags = all(app);
            List<Tag> sorted = new ArrayList<>();
            for (int i = 0; i < rows.getChildCount(); i++) {
                Object name = rows.getChildAt(i).getTag();
                for (Tag x : tags) if (x.name().equals(name)) sorted.add(x);
            }
            save(app, sorted);
            changed.run();
        });
        r.addView(grip);
        View swatch = new View(c);
        swatch.setBackground(Ui.box(c, t.color() != 0 ? t.color() : Fluff.BLACK50, 10));
        Ui.clickable(swatch, () -> pickColor(shell, color -> {
            replace(app, t.name(), new Tag(t.name(), color, t.folder(), t.hidden()));
            changed.run();
        }));
        r.addView(swatch, Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 22), Ui.dp(c, 22)), 0, 0, 8, 0));
        TextView name = Ui.oneLine(Ui.body(c, t.name()));
        Ui.clickable(name, () -> Popups.fields(shell, "Rename Tag", List.of("Tag name:"), List.of(t.name()), v -> {
            String to = v.get(0);
            if (to.equals(t.name())) return;
            replace(app, t.name(), new Tag(to, t.color(), t.folder(), t.hidden()));
            app.retag(t.name(), to, changed);
        }));
        r.addView(name, Ui.weight(1));
        String folder = switch (t.folder()) {
            case "OPEN" -> "✔";
            case "CLOSED" -> "👁";
            default -> "✕";
        };
        TextView folderButton = Ui.menuButton(c, (char) 0, folder, () -> {
            String next = FOLDERS.get((FOLDERS.indexOf(t.folder()) + 1) % FOLDERS.size());
            replace(app, t.name(), new Tag(t.name(), t.color(), next, t.hidden()));
            changed.run();
        });
        r.addView(Ui.named(folderButton, "Folder mode"), Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        String hide = t.hidden() ? "Show tag" : "Hide tag";
        TextView hidden = Ui.toolButton(c, t.hidden() ? Icon.EYE_SLASH : Icon.EYE, hide, () -> {
            replace(app, t.name(), new Tag(t.name(), t.color(), t.folder(), !t.hidden()));
            changed.run();
        });
        r.addView(hidden, Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        r.addView(Ui.toolButton(c, Icon.TRASH, "Delete tag", () -> Popups.confirm(shell, "Delete the tag " + t.name()
                + "? It comes off every character.", "Delete", () -> {
                    List<Tag> tags = all(app);
                    tags.removeIf(x -> x.name().equals(t.name()));
                    save(app, tags);
                    setState(app, t.name(), 0);
                    app.retag(t.name(), null, changed);
                })), Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        return r;
    }

    private static void pickColor(Shell shell, Consumer<Integer> picked) {
        var c = shell.c;
        LinearLayout grid = Ui.row(c);
        grid.setGravity(Gravity.CENTER);
        for (int color : COLORS) {
            View swatch = new View(c);
            swatch.setBackground(Ui.box(c, color != 0 ? color : Fluff.BLACK50, 14));
            Ui.clickable(swatch, () -> {
                shell.root.dismiss();
                picked.accept(color);
            });
            grid.addView(swatch, Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 28), Ui.dp(c, 28)), 3, 3, 3, 3));
        }
        android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(c);
        scroll.addView(grid);
        shell.root.show(Popups.frame(shell, "Tag Color", scroll), true);
    }
}
