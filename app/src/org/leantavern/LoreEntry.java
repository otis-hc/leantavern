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
 * One World Info entry: a header with its switch, title, strategy,
 * position, depth, order and trigger chance, and a line of its keywords; folded under it, the content
 * and the rest of its settings in sections (built when first opened). Every change is saved shortly
 * after it's made.
 */
final class LoreEntry {
    private static final long SAVE_DELAY_MS = 500;
    private static final List<String> POSITION_LABELS = List.of("Before Character", "After Character",
            "Before Examples", "After Examples", "Before Author's Note", "After Author's Note", "At Depth as System",
            "At Depth as User", "At Depth as Assistant", "Outlet");
    private static final List<String> POSITION_BRIEF = List.of("↑ Char", "↓ Char", "↑ Examples", "↓ Examples",
            "↑ AN", "↓ AN", "@D System", "@D User", "@D AI", "Outlet");
    private static final List<String> POSITIONS = List.of("before_char", "after_char", "before_examples",
            "after_examples", "before_authors_note", "after_authors_note", "at_depth", "at_depth", "at_depth",
            "outlet");
    private static final List<String> ROLES = List.of("system", "user", "assistant");
    private static final List<String> STRATEGIES = List.of("🔵 Constant: always in", "🟢 Keywords: when they match");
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
    /** The keywords at a glance, while folded. */
    private final TextView summary;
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
        card.setBackground(Ui.box(c, Fluff.BLACK30, 10));
        card.setPadding(Ui.dp(c, 6), Ui.dp(c, 4), Ui.dp(c, 6), Ui.dp(c, 5));
        LinearLayout header = Ui.row(c);
        grip = Ui.text(c, "☰", Fluff.FONT * 1.1f, Fluff.BODY);
        grip.setPadding(0, Ui.dp(c, 4), Ui.dp(c, 6), Ui.dp(c, 4));
        header.addView(grip);
        chevron = Ui.named(Ui.roomy(Ui.icon(c, Icon.CIRCLE_CHEVRON_DOWN, 18, Fluff.BODY)), "Open or close");
        chevron.setAlpha(0.75f);
        chevron.setPadding(0, Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4));
        Ui.clickable(chevron, () -> setOpen(!open));
        header.addView(chevron);
        TextView kill = Ui.named(Ui.roomy(Ui.icon(c, Icon.TOGGLE_ON, 18, Fluff.BODY)), "Turn entry on or off");
        kill.setPadding(0, Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4));
        Runnable showKill = () -> {
            boolean on = entry.flag("enabled", true);
            kill.setText(String.valueOf(on ? Icon.TOGGLE_ON : Icon.TOGGLE_OFF));
            kill.setTextColor(on ? Fluff.QUOTE : Fluff.BODY);
            card.setAlpha(on ? 1f : 0.45f);
        };
        showKill.run();
        Ui.clickable(kill, () -> {
            entry.put("enabled", !entry.flag("enabled", true));
            showKill.run();
        });
        header.addView(kill);
        EditText title = Ui.textPole(c, "Entry Title/Memo", 1);
        title.setText(entry.string("comment", ""));
        title.addTextChangedListener(Ui.onText(t -> entry.put("comment", t)));
        header.addView(title, Ui.weight(1));
        Select strategy = new Select(c, STRATEGIES, entry.flag("constant", false) ? 0 : 1);
        strategy.setBrief(List.of("🔵", "🟢"));
        strategy.setListener(i -> {
            entry.put("constant", i == 0);
            summarize();
        });
        header.addView(strategy, Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 50), -2), 4, 0, 0, 0));
        TextView more = Ui.toolButton(c, Icon.ELLIPSIS, "Entry actions", null);
        Ui.clickable(more, () -> Popups.menu(shell, more, List.of(
                new Popups.Item(Icon.RIGHT_LEFT, "Move or copy to another lorebook", () -> host.moveOrCopy(entry)),
                new Popups.Item(Icon.PASTE, "Duplicate", () -> host.duplicate(entry.copy())),
                new Popups.Item(Icon.TRASH_CAN, "Delete", () -> Popups.confirm(shell, "Delete this entry?", "Delete",
                        () -> shell.app.deleteEntry(id(), host::reload))))));
        header.addView(more, Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        card.addView(header, Ui.fill());
        card.addView(placement(), Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        summary = Ui.oneLine(Ui.text(c, "", Fluff.FONT * 0.8f, Fluff.EM));
        card.addView(summary, Ui.margins(c, Ui.fill(), 2, 5, 2, 1));
        summarize();
        body = Ui.column(c);
        body.setVisibility(View.GONE);
        card.addView(body, Ui.fill());
        view.addView(card, Ui.margins(c, Ui.fill(), 0, 0, 0, 5));
    }

    long id() {
        return (long) entry.number("id", 0);
    }

    boolean isOpen() {
        return open;
    }

    JSONObject json() {
        return entry.copy();
    }

    void setOpen(boolean show) {
        if (show == open) return;
        open = show;
        if (show && body.getChildCount() == 0) buildBody();
        chevron.setText(String.valueOf(show ? Icon.CIRCLE_CHEVRON_UP : Icon.CIRCLE_CHEVRON_DOWN));
        summarize();
        if (body.getParent() != null && ((View) body.getParent()).getWidth() > 0) {
            Anim.slide(body, show);
        } else {
            body.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    // --- Header ---

    /** Position, depth, order and trigger chance. */
    private View placement() {
        LinearLayout controls = Ui.row(c);
        controls.setGravity(Gravity.BOTTOM);
        EditText depth = number(String.valueOf((long) entry.number("depth", 4)), "",
                v -> entry.put("depth", v == null ? 4 : Math.max(0, v)));
        Select position = new Select(c, POSITION_LABELS, positionIndex());
        position.setBrief(POSITION_BRIEF);
        Runnable depthState = () -> {
            boolean atDepth = entry.string("position", "before_char").equals("at_depth");
            depth.setEnabled(atDepth);
            depth.setAlpha(atDepth ? 1f : 0.4f);
        };
        position.setListener(i -> {
            entry.put("position", POSITIONS.get(i));
            if (i >= 6 && i <= 8) entry.put("role", ROLES.get(i - 6));
            depthState.run();
            if (open) rebuildBody();
        });
        depthState.run();
        controls.addView(labeled("Position", position), Ui.weight(1.5f));
        controls.addView(labeled("Depth", depth), Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        controls.addView(labeled("Order", number(String.valueOf((long) entry.number("order", 100)), "",
                v -> entry.put("order", v == null ? 100 : Math.max(0, v)))), Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        controls.addView(labeled("Trigger %", number(String.valueOf((long) entry.number("probability", 100)), "",
                v -> entry.put("probability", v == null ? 100 : Math.max(0, Math.min(100, v))))),
                Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
        return controls;
    }

    private int positionIndex() {
        String position = entry.string("position", "before_char");
        if (position.equals("at_depth")) return 6 + Math.max(0, ROLES.indexOf(entry.string("role", "system")));
        return Math.max(0, POSITIONS.indexOf(position));
    }

    /** While folded: when the entry triggers, so a list of them can be read without opening each. */
    private void summarize() {
        summary.setVisibility(open ? View.GONE : View.VISIBLE);
        List<String> keys = Model.strings(entry.array("keys"));
        summary.setTextColor(Fluff.EM);
        if (entry.flag("constant", false)) {
            summary.setText("Always in the prompt");
        } else if (keys.isEmpty()) {
            summary.setText("No keywords yet: it never triggers");
            summary.setTextColor(Fluff.QUOTE);
        } else {
            List<String> filter = Model.strings(entry.array("secondary_keys"));
            summary.setText("Keys: " + String.join(", ", keys) + (filter.isEmpty() ? ""
                    : "  ·  " + LOGIC_LABELS.get(Math.max(0, LOGIC.indexOf(entry.string("logic", "and_any"))))
                            + ": " + String.join(", ", filter)));
        }
    }

    // --- Body ---

    private void rebuildBody() {
        body.removeAllViews();
        buildBody();
    }

    private void buildBody() {
        Form b = new Form(c, entry);
        if (entry.string("position", "").equals("outlet")) {
            EditText outlet = Ui.textPole(c, "Outlet Name", 1);
            outlet.setText(entry.string("outlet_name", ""));
            outlet.addTextChangedListener(Ui.onText(t -> entry.put("outlet_name", t.trim())));
            b.add(heading("Outlet Name"), Ui.margins(c, Ui.fill(), 0, 8, 0, 0));
            b.add(outlet, Ui.poleMargins(c));
        }

        b.add(heading("Primary Keywords", keyMode()), Ui.margins(c, Ui.fill(), 0, 8, 0, 3));
        b.add(keys("keys", "Keywords or /regexes/"));
        Select logic = new Select(c, LOGIC_LABELS, Math.max(0, LOGIC.indexOf(entry.string("logic", "and_any"))));
        logic.setListener(i -> entry.put("logic", LOGIC.get(i)));
        b.add(heading("Optional Filter", sized(logic, 104)), Ui.margins(c, Ui.fill(), 0, 8, 0, 3));
        b.add(keys("secondary_keys", "Also needed (or not) with the keywords"));

        tokens = Ui.text(c, "counting... · UID " + id(), Fluff.FONT * 0.8f, Fluff.EM);
        b.add(heading("Content", tokens), Ui.margins(c, Ui.fill(), 0, 8, 0, 0));
        EditText content = Ui.textPole(c, "The text the AI gets when this entry triggers", 6);
        content.setText(entry.string("content", ""));
        Runnable count = () -> shell.app.countTokens(List.of(entry.string("content", "")),
                n -> tokens.setText(n.get(0) + " tokens · UID " + id()));
        content.addTextChangedListener(Ui.onText(t -> {
            entry.put("content", t);
            tokens.removeCallbacks(count);
            tokens.postDelayed(count, SAVE_DELAY_MS);
        }));
        count.run();
        b.add(content, Ui.poleMargins(c));

        matching(b);
        recursion(b);
        group(b);
        timing(b);
        filters(b);
        body.addView(b.view(), Ui.fill());
    }

    /** Scan overrides and the card fields scanned besides the chat; open when any is set. */
    private void matching(Form b) {
        Object scan = entry.get("scan_depth");
        List<String> sources = Model.strings(entry.array("match_sources"));
        boolean set = scan instanceof Number || entry.get("case_sensitive") instanceof Boolean
                || entry.get("match_whole_words") instanceof Boolean
                || nested("group").opt("scoring") instanceof Boolean || !sources.isEmpty();
        b.drawer("Matching", false, set, d -> {
            List<View> overrides = List.of(
                    labeled("Scan Depth", number(scan instanceof Number n ? String.valueOf(n.longValue()) : "",
                            "Global", v -> entry.put("scan_depth", v == null ? JSONObject.NULL
                                    : Math.max(0, Math.min(1000, v))))),
                    labeled("Case-Sensitive", override("case_sensitive")),
                    labeled("Whole Words", override("match_whole_words")),
                    labeled("Group Scoring", nestedOverride("group", "scoring")));
            d.add(pairs(overrides));
            d.add(heading("Also match in"), Ui.margins(c, Ui.fill(), 0, 8, 0, 2));
            LinearLayout cols = Ui.row(c);
            cols.setGravity(Gravity.TOP);
            for (int half = 0; half < 2; half++) {
                LinearLayout col = Ui.column(c);
                for (int i = half * 3; i < half * 3 + 3; i++) {
                    String source = SOURCES.get(i);
                    col.addView(check(SOURCE_LABELS.get(i), sources.contains(source), on -> {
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
    }

    private void recursion(Form b) {
        JSONObject r = nested("recursion");
        long level = (long) r.optDouble("delay_until", 0);
        boolean set = r.optBoolean("exclude") || r.optBoolean("prevent") || level > 0
                || entry.flag("ignore_budget", false);
        b.drawer("Recursion & Budget", false, set, d -> {
            d.add(nestedCheck("Non-recursable: other entries can't trigger it", "recursion", "exclude"));
            d.add(nestedCheck("Prevent further recursion", "recursion", "prevent"));
            d.add(check("Delay until recursion", level > 0, on -> {
                putNested("recursion", "delay_until", on ? 1 : 0);
                rebuildBody();
            }));
            if (level > 0) {
                LinearLayout r2 = Ui.row(c);
                r2.addView(Ui.small(c, "Recursion level"), Ui.weight(1));
                r2.addView(sized(number(String.valueOf(level), "1",
                        v -> putNested("recursion", "delay_until", v == null ? 1 : Math.max(1, v))), 80));
                d.add(r2, Ui.margins(c, Ui.fill(), 22, 2, 0, 2));
            }
            d.add(check("Ignore budget: always fits", entry.flag("ignore_budget", false),
                    on -> entry.put("ignore_budget", on)));
        });
    }

    private void group(Form b) {
        JSONObject group = nested("group");
        b.drawer("Inclusion Group", false, !group.optString("names").isEmpty(), d -> {
            d.note("Of the triggered entries sharing a group, only one goes in: picked by weight, "
                    + "or the highest Order with Prioritize.");
            EditText groups = Ui.textPole(c, "Group names, comma separated", 1);
            groups.setText(group.optString("names"));
            groups.addTextChangedListener(Ui.onText(t -> putNested("group", "names", t)));
            d.add(groups, Ui.poleMargins(c));
            LinearLayout r = Ui.row(c);
            r.addView(nestedCheck("Prioritize", "group", "prioritize"), Ui.weight(1));
            r.addView(Ui.small(c, "Weight"), Ui.margins(c, Ui.wrap(), 0, 0, 6, 0));
            r.addView(sized(number(String.valueOf(group.optLong("weight", 100)), "100",
                    v -> putNested("group", "weight", v == null ? 100 : Math.max(1, v))), 80));
            d.add(r);
        });
    }

    private void timing(Form b) {
        boolean set = entry.number("sticky", 0) > 0 || entry.number("cooldown", 0) > 0 || entry.number("delay", 0) > 0;
        b.drawer("Timed Effects", false, set, d -> {
            d.note("Counted in messages; empty is off.");
            LinearLayout r = Ui.row(c);
            r.setGravity(Gravity.BOTTOM);
            r.addView(labeled("Sticky", timed("sticky", "Off")), Ui.weight(1));
            r.addView(labeled("Cooldown", timed("cooldown", "Off")), Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
            r.addView(labeled("Delay", timed("delay", "Off")), Ui.margins(c, Ui.weight(1), 4, 0, 0, 0));
            d.add(r);
        });
    }

    private void filters(Form b) {
        JSONObject filter = nested("character_filter");
        boolean set = !Model.strings(filter.optJSONArray("names")).isEmpty()
                || !Model.strings(filter.optJSONArray("tags")).isEmpty()
                || !Model.strings(entry.array("triggers")).isEmpty();
        b.drawer("Filters", false, set, d -> {
            d.add(characterFilter());
            Chips triggers = new Chips(c, TRIGGERS, TRIGGER_LABELS, Model.strings(entry.array("triggers")),
                    "Any generation");
            triggers.setListener(v -> entry.put("triggers", new JSONArray(v)));
            d.add(heading("Generation Types"), Ui.margins(c, Ui.fill(), 0, 8, 0, 3));
            d.add(triggers);
        });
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
        Chips chips = new Chips(c, values, labels, chosen, "Every character");
        chips.setListener(v -> {
            JSONArray names = new JSONArray();
            JSONArray tags = new JSONArray();
            for (String x : v) (x.startsWith("t:") ? tags : names).put(x.substring(2));
            putNested("character_filter", "names", names);
            putNested("character_filter", "tags", tags);
        });
        boolean exclude = filter.optBoolean("is_exclude");
        LinearLayout col = Ui.column(c);
        col.addView(heading(exclude ? "All Characters Except" : "Only for Characters or Tags",
                check("Exclude", exclude, on -> {
                    putNested("character_filter", "is_exclude", on);
                    rebuildBody();
                })), Ui.margins(c, Ui.fill(), 0, 0, 0, 3));
        col.addView(chips, Ui.fill());
        return col;
    }

    /** The ⌨️ / ✨ switch between keyword chips and a comma-separated line. */
    private View keyMode() {
        boolean plain = shell.app.settings.flag("world_info.plaintext_keys", false);
        TextView mode = Ui.roomy(Ui.icon(c, plain ? Icon.SPARKLES : Icon.KEYBOARD, Fluff.FONT * 0.9f, Fluff.BODY));
        mode.setAlpha(0.7f);
        mode.setPadding(Ui.dp(c, 6), Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2));
        Ui.clickable(mode, () -> {
            shell.app.settings.put("world_info.plaintext_keys", !plain);
            rebuildBody();
        });
        return mode;
    }

    /** Keywords as chips, or as a comma-separated line in plaintext mode. */
    private View keys(String key, String hint) {
        List<String> current = Model.strings(entry.array(key));
        if (shell.app.settings.flag("world_info.plaintext_keys", false)) {
            EditText e = Ui.textPole(c, "Comma separated list", 1);
            e.setText(String.join(", ", current));
            e.addTextChangedListener(Ui.onText(text -> {
                JSONArray list = new JSONArray();
                for (String k : text.split(",")) if (!k.isBlank()) list.put(k.trim());
                entry.put(key, list);
            }));
            return e;
        }
        Chips chips = new Chips(c, null, null, current, hint);
        chips.setListener(v -> entry.put(key, new JSONArray(v)));
        return chips;
    }

    // --- Controls ---

    /** A small bold title with {@code end} on its right. */
    private View heading(String title, View... end) {
        LinearLayout r = Ui.row(c);
        r.addView(Ui.bold(Ui.text(c, title, Fluff.FONT * 0.85f, Fluff.BODY)), Ui.weight(1));
        for (View v : end) {
            var lp = v.getLayoutParams() instanceof LinearLayout.LayoutParams sized ? sized : Ui.wrap();
            r.addView(v, Ui.margins(c, lp, 4, 0, 0, 0));
        }
        return r;
    }

    /** A small title over a control. */
    private View labeled(String label, View control) {
        LinearLayout col = Ui.column(c);
        col.addView(Ui.oneLine(Ui.text(c, label, Fluff.FONT * 0.8f, Fluff.EM)), Ui.margins(c, Ui.fill(), 2, 0, 0, 0));
        col.addView(control, Ui.margins(c, Ui.fill(), 0, 2, 0, 0));
        return col;
    }

    private <V extends View> V sized(V v, int widthDp) {
        v.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(c, widthDp), -2));
        return v;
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
        r.addView(Ui.text(c, label, Fluff.FONT * 0.85f, Fluff.BODY), Ui.weight(1));
        r.setPadding(0, Ui.dp(c, 3), Ui.dp(c, 4), Ui.dp(c, 3));
        // As in Form: the tick is the feedback, not a box washing over the row.
        r.setOnClickListener(v -> box.setChecked(!box.isChecked(), true));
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
