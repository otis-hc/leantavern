package org.leantavern;

import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * One World Info entry as SillyTavern's {@code .world_entry}: a header with its switch, title, status,
 * position, depth, order and trigger chance; folded under it, the rest of its settings (built when
 * first opened). Every change is saved shortly after it's made.
 */
final class LoreEntry {
    private static final long SAVE_DELAY_MS = 500;
    static final List<String> POSITION_LABELS = List.of("↑Char", "↓Char", "↑EM", "↓EM", "↑AN", "↓AN",
            "@D ⚙️", "@D 👤", "@D 🤖", "➡️ Outlet");
    private static final List<String> POSITIONS = List.of("before_char", "after_char", "before_examples",
            "after_examples", "before_authors_note", "after_authors_note", "at_depth", "at_depth", "at_depth",
            "outlet");
    private static final List<String> ROLES = List.of("system", "user", "assistant");
    private static final List<String> LOGIC_LABELS = List.of("AND ANY", "AND ALL", "NOT ALL", "NOT ANY");
    private static final List<String> LOGIC = List.of("and_any", "and_all", "not_all", "not_any");
    private static final List<String> OVERRIDE = List.of("Use global", "Yes", "No");
    private static final List<String> TRIGGERS = List.of("normal", "continue", "swipe");
    private static final List<String> TRIGGER_LABELS = List.of("Normal", "Continue", "Swipe");
    private static final List<String> SOURCES = List.of("character_description", "character_personality",
            "scenario", "persona_description", "character_depth_prompt", "creator_notes");
    private static final List<String> SOURCE_LABELS = List.of("Character Description", "Character Personality",
            "Scenario", "Persona Description", "Character's Note", "Creator's Notes");

    /** What the panel does for an entry: reload the list, move it, keep its place in "Custom". */
    interface Host {
        void reload();

        void moveOrCopy(Settings entry);

        void duplicate(JSONObject entry);
    }

    private final Shell shell;
    private final Context c;
    private final Settings entry;
    private final Host host;
    final LinearLayout view;
    final TextView grip;
    private final LinearLayout body;
    private final TextView chevron;
    private boolean open;
    private TextView tokens;

    LoreEntry(Shell shell, JSONObject json, Host host) {
        this.shell = shell;
        this.c = shell.c;
        this.host = host;
        entry = new Settings(json, null);
        Runnable save = () -> shell.app.saveEntry(entry.copy(), null);
        view = Ui.column(c);
        entry.setOnChange(() -> {
            view.removeCallbacks(save);
            view.postDelayed(save, SAVE_DELAY_MS);
        });

        LinearLayout card = Ui.column(c);
        card.setBackground(Ui.box(c, 0, 10));
        card.setPadding(Ui.dp(c, 5), Ui.dp(c, 3), Ui.dp(c, 5), Ui.dp(c, 3));
        LinearLayout header = Ui.row(c);
        grip = Ui.text(c, "☰", St.FONT * 1.1f, St.BODY);
        grip.setPadding(0, Ui.dp(c, 4), Ui.dp(c, 6), Ui.dp(c, 4));
        header.addView(grip);
        chevron = Ui.roomy(Ui.icon(c, Icon.CIRCLE_CHEVRON_DOWN, 18, St.BODY));
        chevron.setAlpha(0.75f);
        chevron.setPadding(0, Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4));
        Ui.clickable(chevron, () -> setOpen(!open));
        header.addView(chevron);
        TextView kill = Ui.roomy(Ui.icon(c, Icon.TOGGLE_ON, 18, St.BODY));
        kill.setPadding(0, Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4));
        Runnable showKill = () -> {
            boolean on = entry.flag("enabled", true);
            kill.setText(String.valueOf(on ? Icon.TOGGLE_ON : Icon.TOGGLE_OFF));
            kill.setTextColor(on ? St.QUOTE : St.BODY);
            card.setAlpha(on ? 1f : 0.4f);
        };
        showKill.run();
        Ui.clickable(kill, () -> {
            entry.put("enabled", !entry.flag("enabled", true));
            showKill.run();
        });
        header.addView(kill);
        header.addView(titleRow(), Ui.weight(1));
        for (View b : List.of(
                Ui.menuButton(c, Icon.RIGHT_LEFT, null, () -> host.moveOrCopy(entry)),
                Ui.menuButton(c, Icon.PASTE, null, () -> host.duplicate(entry.copy())),
                Ui.menuButton(c, Icon.TRASH_CAN, null, () -> Popups.confirm(shell, "Delete this entry?", "Delete",
                        () -> shell.app.deleteEntry(id(), host::reload))))) {
            header.addView(b, Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        }
        card.addView(header, Ui.fill());
        card.addView(headerControls(), Ui.margins(c, Ui.fill(), 0, 3, 0, 2));
        body = Ui.column(c);
        body.setVisibility(View.GONE);
        card.addView(body, Ui.fill());
        view.addView(card, Ui.margins(c, Ui.fill(), 0, 0, 0, 2));
    }

    long id() {
        return (long) entry.number("id", 0);
    }

    JSONObject json() {
        return entry.copy();
    }

    void setOpen(boolean show) {
        if (show == open) return;
        open = show;
        if (show && body.getChildCount() == 0) buildBody();
        chevron.setText(String.valueOf(show ? Icon.CIRCLE_CHEVRON_UP : Icon.CIRCLE_CHEVRON_DOWN));
        if (body.getParent() != null && ((View) body.getParent()).getWidth() > 0) {
            Anim.slide(body, show);
        } else {
            body.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    // --- Header ---

    /** {@code .WIEntryTitleAndStatus}: the title and whether it's constant (🔵) or keyed (🟢). */
    private View titleRow() {
        LinearLayout titleRow = Ui.row(c);
        EditText title = Ui.textPole(c, "Entry Title/Memo", 1);
        title.setText(entry.string("comment", ""));
        title.addTextChangedListener(Ui.onText(t -> entry.put("comment", t)));
        titleRow.addView(title, Ui.weight(1));
        Select state = new Select(c, List.of("🔵", "🟢"), entry.flag("constant", false) ? 0 : 1);
        state.setListener(i -> entry.put("constant", i == 0));
        titleRow.addView(state, Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 52), -2), 4, 0, 0, 0));
        return titleRow;
    }

    /** {@code .WIEnteryHeaderControls}: position, depth, order and trigger chance. */
    private View headerControls() {
        LinearLayout controls = Ui.row(c);
        controls.setGravity(Gravity.BOTTOM);
        EditText depth = number(String.valueOf((long) entry.number("depth", 4)), "",
                v -> entry.put("depth", v == null ? 4 : Math.max(0, v)));
        Select position = new Select(c, POSITION_LABELS, positionIndex());
        Runnable depthState = () -> {
            boolean atDepth = entry.string("position", "before_char").equals("at_depth");
            depth.setEnabled(atDepth);
            depth.setAlpha(atDepth ? 1f : 0.5f);
        };
        position.setListener(i -> {
            entry.put("position", POSITIONS.get(i));
            if (i >= 6 && i <= 8) entry.put("role", ROLES.get(i - 6));
            depthState.run();
            if (open) rebuildBody();
        });
        depthState.run();
        controls.addView(labeled("Position:", position), Ui.weight(1.4f));
        controls.addView(labeled("Depth:", depth), Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        controls.addView(labeled("Order:", number(String.valueOf((long) entry.number("order", 100)), "",
                v -> entry.put("order", v == null ? 100 : Math.max(0, v)))), Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        controls.addView(labeled("Trigger %:", number(String.valueOf((long) entry.number("probability", 100)), "",
                v -> entry.put("probability", v == null ? 100 : Math.max(0, Math.min(100, v))))),
                Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        return controls;
    }

    private int positionIndex() {
        String position = entry.string("position", "before_char");
        if (position.equals("at_depth")) return 6 + Math.max(0, ROLES.indexOf(entry.string("role", "system")));
        return Math.max(0, POSITIONS.indexOf(position));
    }

    // --- Body ---

    private void rebuildBody() {
        body.removeAllViews();
        buildBody();
    }

    private void buildBody() {
        LinearLayout keys = Ui.row(c);
        keys.setGravity(Gravity.TOP);
        keys.addView(labeled("Primary Keywords", keys("keys", "Keywords or Regexes")), Ui.weight(1));
        Select logic = new Select(c, LOGIC_LABELS, Math.max(0, LOGIC.indexOf(entry.string("logic", "and_any"))));
        logic.setListener(i -> entry.put("logic", LOGIC.get(i)));
        keys.addView(labeled("Logic", logic), Ui.margins(c, Ui.wrap(), 4, 0, 4, 0));
        body.addView(keys, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        body.addView(labeled("Optional Filter", keys("secondary_keys", "Keywords or Regexes (ignored if empty)")),
                Ui.margins(c, Ui.fill(), 0, 4, 0, 0));

        List<View> overrides = new ArrayList<>();
        if (entry.string("position", "").equals("outlet")) {
            EditText outlet = Ui.textPole(c, "Outlet Name", 1);
            outlet.setText(entry.string("outlet_name", ""));
            outlet.addTextChangedListener(Ui.onText(t -> entry.put("outlet_name", t.trim())));
            overrides.add(labeled("Outlet Name", outlet));
        }
        Object scan = entry.get("scan_depth");
        overrides.add(labeled("Scan Depth", number(scan instanceof Number n ? String.valueOf(n.longValue()) : "",
                "Use global setting", v -> entry.put("scan_depth", v == null ? JSONObject.NULL : Math.max(0, Math.min(1000, v))))));
        overrides.add(labeled("Case-Sensitive", override("case_sensitive")));
        overrides.add(labeled("Whole Words", override("match_whole_words")));
        overrides.add(labeled("Group Scoring", nestedOverride("group", "scoring")));
        long level = (long) nested("recursion").optDouble("delay_until", 0);
        if (level > 0) {
            overrides.add(labeled("Recursion Level", number(String.valueOf(level), "1",
                    v -> putNested("recursion", "delay_until", v == null ? 1 : Math.max(1, v)))));
        }
        body.addView(pairs(overrides), Ui.margins(c, Ui.fill(), 0, 6, 0, 0));

        LinearLayout contentHead = Ui.row(c);
        contentHead.addView(Ui.small(c, "Content"), Ui.weight(1));
        tokens = Ui.small(c, "(Tokens: counting...)  UID: " + id());
        contentHead.addView(tokens);
        body.addView(contentHead, Ui.margins(c, Ui.fill(), 0, 6, 0, 0));
        LinearLayout flags = Ui.row(c);
        LinearLayout left = Ui.column(c);
        LinearLayout right = Ui.column(c);
        left.addView(nestedCheck("Non-recursable", "recursion", "exclude"));
        left.addView(nestedCheck("Prevent further recursion", "recursion", "prevent"));
        right.addView(check("Delay until recursion", level > 0, on -> {
            putNested("recursion", "delay_until", on ? 1 : 0);
            rebuildBody();
        }));
        right.addView(check("Ignore budget", entry.flag("ignore_budget", false), on -> entry.put("ignore_budget", on)));
        flags.addView(left, Ui.weight(1));
        flags.addView(right, Ui.weight(1));
        body.addView(flags, Ui.fill());
        EditText content = Ui.textPole(c, "What this keyword should mean to the AI, sent verbatim", 8);
        content.setText(entry.string("content", ""));
        Runnable count = () -> shell.app.countTokens(List.of(entry.string("content", "")),
                n -> tokens.setText("(Tokens: " + n.get(0) + ")  UID: " + id()));
        content.addTextChangedListener(Ui.onText(t -> {
            entry.put("content", t);
            tokens.removeCallbacks(count);
            tokens.postDelayed(count, SAVE_DELAY_MS);
        }));
        count.run();
        body.addView(content, Ui.poleMargins(c));

        JSONObject group = nested("group");
        LinearLayout groupHead = Ui.row(c);
        groupHead.addView(Ui.small(c, "Inclusion Group"), Ui.weight(1));
        groupHead.addView(nestedCheck("Prioritize", "group", "prioritize"));
        body.addView(groupHead, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        EditText groups = Ui.textPole(c, "Only one entry with the same label will be activated", 1);
        groups.setText(group.optString("names"));
        groups.addTextChangedListener(Ui.onText(t -> putNested("group", "names", t)));
        body.addView(groups, Ui.poleMargins(c));
        LinearLayout timing = Ui.row(c);
        timing.setGravity(Gravity.BOTTOM);
        timing.addView(labeled("Group Weight", number(String.valueOf(group.optLong("weight", 100)), "100",
                v -> putNested("group", "weight", v == null ? 100 : Math.max(1, v)))), Ui.weight(1));
        timing.addView(labeled("Sticky", timed("sticky", "Non-sticky")), Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        timing.addView(labeled("Cooldown", timed("cooldown", "No cooldown")), Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        timing.addView(labeled("Delay", timed("delay", "No delay")), Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        body.addView(timing, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));

        body.addView(characterFilter(), Ui.margins(c, Ui.fill(), 0, 6, 0, 0));
        Chips triggers = new Chips(c, TRIGGERS, TRIGGER_LABELS, Model.strings(entry.array("triggers")),
                "Only chosen types will trigger this entry");
        triggers.setListener(v -> entry.put("triggers", new JSONArray(v)));
        body.addView(labeled("Filter to Generation Triggers", triggers), Ui.margins(c, Ui.fill(), 0, 6, 0, 0));

        Form sources = new Form(c, entry);
        sources.drawer("Additional Matching Sources", false, false, d -> {
            LinearLayout cols = Ui.row(c);
            cols.setGravity(Gravity.TOP);
            for (int half = 0; half < 2; half++) {
                LinearLayout col = Ui.column(c);
                for (int i = half * 3; i < half * 3 + 3; i++) {
                    String source = SOURCES.get(i);
                    col.addView(check(SOURCE_LABELS.get(i), Model.strings(entry.array("match_sources")).contains(source),
                            on -> {
                                List<String> list = new ArrayList<>(Model.strings(entry.array("match_sources")));
                                list.remove(source);
                                if (on) list.add(source);
                                entry.put("match_sources", new JSONArray(list));
                            }));
                }
                cols.addView(col, Ui.weight(1));
            }
            d.add(cols);
        });
        body.addView(sources.view(), Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
    }

    /** "Filter to Characters or Tags", with "Exclude" turning it around. */
    private View characterFilter() {
        JSONObject filter = nested("character_filter");
        List<String> values = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (Model.Summary s : shell.app.characters) {
            if (values.contains("c:" + s.name())) continue;
            values.add("c:" + s.name());
            labels.add(s.name());
        }
        for (Tags.Tag t : Tags.all(shell.app)) {
            values.add("t:" + t.name());
            labels.add("#" + t.name());
        }
        List<String> chosen = new ArrayList<>();
        for (String n : Model.strings(filter.optJSONArray("names"))) chosen.add("c:" + n);
        for (String t : Model.strings(filter.optJSONArray("tags"))) chosen.add("t:" + t);
        for (String v : chosen) {
            if (!values.contains(v)) {
                values.add(v);
                labels.add(v.startsWith("t:") ? "#" + v.substring(2) : v.substring(2));
            }
        }
        Chips chips = new Chips(c, values, labels, chosen, "Tie this entry to specific characters or characters with specific tags");
        chips.setListener(v -> {
            JSONArray names = new JSONArray();
            JSONArray tags = new JSONArray();
            for (String x : v) (x.startsWith("t:") ? tags : names).put(x.substring(2));
            putNested("character_filter", "names", names);
            putNested("character_filter", "tags", tags);
        });
        LinearLayout col = Ui.column(c);
        LinearLayout head = Ui.row(c);
        boolean exclude = filter.optBoolean("is_exclude");
        TextView label = Ui.small(c, exclude ? "Exclude Character(s)" : "Filter to Characters or Tags");
        head.addView(label, Ui.weight(1));
        head.addView(check("Exclude", exclude, on -> {
            putNested("character_filter", "is_exclude", on);
            label.setText(on ? "Exclude Character(s)" : "Filter to Characters or Tags");
        }));
        col.addView(head, Ui.fill());
        col.addView(chips, Ui.fill());
        return col;
    }

    /** Keywords as chips, or as a comma-separated line in plaintext mode (⌨️ / ✨ switches). */
    private View keys(String key, String hint) {
        boolean plain = shell.app.settings.flag("world_info.plaintext_keys", false);
        LinearLayout row = Ui.row(c);
        List<String> current = Model.strings(entry.array(key));
        if (plain) {
            EditText e = Ui.textPole(c, "Comma separated list", 1);
            e.setText(String.join(", ", current));
            e.addTextChangedListener(Ui.onText(text -> {
                JSONArray list = new JSONArray();
                for (String k : text.split(",")) if (!k.isBlank()) list.put(k.trim());
                entry.put(key, list);
            }));
            row.addView(e, Ui.weight(1));
        } else {
            Chips chips = new Chips(c, null, null, current, hint);
            chips.setListener(v -> entry.put(key, new JSONArray(v)));
            row.addView(chips, Ui.weight(1));
        }
        TextView mode = Ui.roomy(Ui.icon(c, plain ? Icon.SPARKLES : Icon.KEYBOARD, St.FONT * 0.9f, St.BODY));
        mode.setAlpha(0.7f);
        mode.setPadding(Ui.dp(c, 4), Ui.dp(c, 4), 0, Ui.dp(c, 4));
        Ui.clickable(mode, () -> {
            shell.app.settings.put("world_info.plaintext_keys", !plain);
            rebuildBody();
        });
        row.addView(mode);
        return row;
    }

    // --- Controls ---

    /** A small centered title over a control ({@code .world_entry_form_control}). */
    private View labeled(String label, View control) {
        LinearLayout col = Ui.column(c);
        TextView t = Ui.small(c, label);
        t.setGravity(Gravity.CENTER);
        col.addView(t, Ui.fill());
        col.addView(control, Ui.margins(c, Ui.fill(), 0, 1, 0, 0));
        return col;
    }

    /** Two equal columns, so every row spans the card's full width. */
    private View pairs(List<View> views) {
        LinearLayout grid = Ui.column(c);
        for (int i = 0; i < views.size(); i += 2) {
            LinearLayout r = Ui.row(c);
            r.setGravity(Gravity.BOTTOM);
            r.addView(views.get(i), Ui.weight(1));
            View second = i + 1 < views.size() ? views.get(i + 1) : new View(c);
            r.addView(second, Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
            grid.addView(r, Ui.margins(c, Ui.fill(), 0, i == 0 ? 0 : 4, 0, 0));
        }
        return grid;
    }

    /** A whole number; empty means {@code null} (the default). */
    private EditText number(String text, String hint, Consumer<Integer> changed) {
        EditText e = Ui.textPole(c, hint, 1);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setGravity(Gravity.CENTER);
        e.setText(text);
        e.addTextChangedListener(Ui.onText(t -> {
            if (t.isBlank()) {
                changed.accept(null);
                return;
            }
            try {
                changed.accept(Integer.parseInt(t.trim()));
            } catch (NumberFormatException ignored) {
                // Too long: the last valid number stays.
            }
        }));
        return e;
    }

    /** Sticky, cooldown, delay: a number of messages, 0 (empty) for off. */
    private EditText timed(String key, String hint) {
        long v = (long) entry.number(key, 0);
        return number(v > 0 ? String.valueOf(v) : "", hint, n -> entry.put(key, n == null ? 0 : Math.max(0, n)));
    }

    /** "Use global" / "Yes" / "No" for an optional flag. */
    private Select override(String key) {
        Object v = entry.get(key);
        Select s = new Select(c, OVERRIDE, v instanceof Boolean b ? (b ? 1 : 2) : 0);
        s.setListener(i -> entry.put(key, i == 0 ? JSONObject.NULL : i == 1));
        return s;
    }

    private Select nestedOverride(String object, String key) {
        Object v = nested(object).opt(key);
        Select s = new Select(c, OVERRIDE, v instanceof Boolean b ? (b ? 1 : 2) : 0);
        s.setListener(i -> putNested(object, key, i == 0 ? JSONObject.NULL : i == 1));
        return s;
    }

    private View check(String label, boolean value, Check.Listener changed) {
        LinearLayout r = Ui.row(c);
        Check box = new Check(c, value);
        box.setListener(changed);
        r.addView(box, Ui.margins(c, Ui.wrap(), 0, 0, 6, 0));
        r.addView(Ui.text(c, label, St.FONT * 0.85f, St.BODY), Ui.weight(1));
        r.setPadding(0, Ui.dp(c, 3), Ui.dp(c, 4), Ui.dp(c, 3));
        Ui.clickable(r, () -> box.setChecked(!box.isChecked(), true));
        return r;
    }

    private View nestedCheck(String label, String object, String key) {
        return check(label, nested(object).optBoolean(key), on -> putNested(object, key, on));
    }

    private JSONObject nested(String key) {
        return entry.object(key);
    }

    private void putNested(String object, String key, Object value) {
        JSONObject o = nested(object);
        try {
            o.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        entry.put(object, o);
    }
}
