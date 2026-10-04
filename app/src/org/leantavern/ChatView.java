package org.leantavern;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** {@code #chat}: the message log, in SillyTavern's flat style. */
final class ChatView extends ScrollView {
    /** Between the name and the text. */
    private static final int TEXT_GAP = 5;
    private static final float MES_BUTTON_ALPHA = 0.3f;

    private final Shell shell;
    private final App app;
    private final LinearLayout list;
    /** Shown while the chat is scrolled up from its end. */
    final TextView jump;
    /** The last message's text and reasoning, which streaming rewrites in place. */
    private TextView lastText;
    private TextView lastThoughts;
    private TextView lastThoughtsTitle;
    /** Messages whose reasoning is open, by id (the reply being written: 0). */
    private final Set<Long> openThoughts = new HashSet<>();
    /** After loading older messages: the distance kept from the content's end (-1: none). */
    private int anchor = -1;

    ChatView(Shell shell) {
        super(shell.c);
        Context c = shell.c;
        this.shell = shell;
        this.app = shell.app;
        setBackgroundColor(St.CHAT_TINT);
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);
        list = Ui.column(c);
        list.setPadding(0, 0, 0, Ui.dp(c, 10));
        addView(list, new LayoutParams(-1, -2));
        jump = Ui.icon(c, Icon.CHEVRON_DOWN, 16, St.BODY);
        jump.setBackground(Ui.box(c, St.GREY30, 20));
        jump.setLayoutParams(new FrameLayout.LayoutParams(Ui.dp(c, 40), Ui.dp(c, 40)));
        jump.setVisibility(GONE);
        Ui.clickable(jump, () -> fullScroll(FOCUS_DOWN));
        refresh();
    }

    @Override
    protected void onScrollChanged(int x, int y, int oldX, int oldY) {
        super.onScrollChanged(x, y, oldX, oldY);
        showJump(app.character != null && !atBottom());
    }

    private boolean atBottom() {
        return list.getBottom() - getHeight() - getScrollY() < Ui.dp(getContext(), 48);
    }

    private void showJump(boolean show) {
        if (show == (jump.getVisibility() == VISIBLE)) return;
        if (show) {
            jump.setVisibility(VISIBLE);
            Anim.fadeIn(jump, Anim.FAST);
        } else {
            Anim.fadeOut(jump, Anim.FAST, () -> jump.setVisibility(GONE));
        }
    }

    void refresh() {
        refresh(true);
    }

    private void refresh(boolean toBottom) {
        if (editingId != 0 && (app.character == null || editing() == null)) editingId = 0;
        int y = getScrollY();
        boolean down = toBottom && anchor < 0 && (atBottom() || app.visible().size() != shownCount);
        shownCount = app.character == null ? 0 : app.visible().size();
        list.removeAllViews();
        lastText = null;
        lastThoughts = null;
        lastThoughtsTitle = null;
        openActions = null;
        openHint = null;
        recentList = null;
        if (app.character == null) {
            list.addView(welcome(), Ui.fill());
            showJump(false);
            return;
        }
        if (app.olderMessages) {
            TextView more = Ui.menuButton(getContext(), (char) 0, "Show more messages", () -> {
                anchor = list.getHeight() - getScrollY();
                app.loadOlder();
            });
            LinearLayout.LayoutParams lp = Ui.margins(getContext(), Ui.wrap(), 0, 10, 0, 0);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            list.addView(more, lp);
        }
        List<Model.Message> shown = app.visible();
        for (int i = 0; i < shown.size(); i++) {
            list.addView(message(shown.get(i), i == shown.size() - 1), Ui.fill());
        }
        if (app.generating == null) loadRecent();
        int from = anchor;
        anchor = -1;
        post(() -> {
            if (from >= 0) {
                scrollTo(0, list.getHeight() - from);
            } else if (down && editingId == 0) {
                fullScroll(FOCUS_DOWN);
            } else {
                scrollTo(0, y);
            }
        });
    }

    /** Shows the reply in progress without rebuilding the chat; follows it only from the end. */
    void stream() {
        List<Model.Message> shown = app.visible();
        Model.Message m = shown.isEmpty() ? null : shown.get(shown.size() - 1);
        if (m == null || lastText == null || (lastThoughts == null && !m.thoughts().isEmpty())) {
            refresh();
            return;
        }
        boolean follow = atBottom();
        lastText.setText(Markup.format(m.text()));
        if (lastThoughts != null) {
            lastThoughts.setText(Markup.format(m.thoughts()));
            lastThoughtsTitle.setText(thoughtsTitle(m, true, openThoughts.contains(m.id())));
        }
        if (follow) post(() -> fullScroll(FOCUS_DOWN));
    }

    private View message(Model.Message m, boolean last) {
        Context c = getContext();
        FrameLayout frame = new FrameLayout(c);
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.TOP);
        row.setPadding(Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10), 0);
        boolean live = app.generating != null && last;
        boolean editing = m.id() != 0 && m.id() == editingId;

        CharSequence title = m.isSystem() ? TextUtils.concat(m.name(), "  ", Markup.icon(Icon.GHOST)) : m.name();
        TextView name = Ui.oneLine(Ui.bold(Ui.body(c, title)));
        name.setLineSpacing(0, 1);
        TextView text = Ui.body(c, Markup.format(m.text()));
        text.setLineSpacing(0, 1.13f);
        text.setTextIsSelectable(false);

        String avatar = m.isUser() ? app.userAvatar : app.character.avatar();
        Rect place = avatarBounds(name, text);
        LinearLayout.LayoutParams square = new LinearLayout.LayoutParams(place.height(), place.height());
        square.setMargins(0, place.top, Ui.dp(c, 10), 0);
        row.addView(new Avatar(c, avatar, 50), square);

        LinearLayout block = Ui.column(c);
        LinearLayout header = Ui.row(c);
        header.setGravity(editing ? Gravity.CENTER_VERTICAL : Gravity.BOTTOM);
        header.addView(name, Ui.weight(1));
        if (editing) {
            header.addView(editButtons(m));
        } else if (!live && m.id() != 0) {
            header.addView(mesButtons(m));
        }
        block.addView(header, Ui.fill());

        if (editing) {
            block.addView(editor(), Ui.margins(c, Ui.fill(), 0, TEXT_GAP, 0, 0));
            row.addView(block, Ui.weight(1));
            frame.addView(row, new FrameLayout.LayoutParams(-1, -2));
            return frame;
        }
        if (!m.thoughts().isEmpty()) {
            block.addView(thoughts(m, live, last), Ui.margins(c, Ui.fill(), 0, TEXT_GAP, 20, 0));
        }
        if (last) lastText = text;
        boolean swipeable = last && !live && app.lastIsReply() && app.chat.size() > 1;
        block.addView(text, Ui.margins(c, Ui.fill(), 0, TEXT_GAP, 20, swipeable ? 18 : 0));
        row.addView(block, Ui.weight(1));
        frame.addView(row, new FrameLayout.LayoutParams(-1, -2));

        if (swipeable) {
            LinearLayout swipes = Ui.row(c);
            if (m.swipes().size() > 1) {
                TextView counter = Ui.text(c, (m.swipeId() + 1) + "/" + m.swipes().size(), 12, St.BODY);
                counter.setAlpha(0.3f);
                swipes.addView(counter, Ui.margins(c, Ui.wrap(), 0, 0, 6, 0));
            }
            TextView right = Ui.iconButton(c, Icon.CHEVRON_RIGHT, 18, () -> app.swipe(1));
            right.setAlpha(0.3f);
            swipes.addView(right);
            frame.addView(swipes, Ui.frame(-2, -2, Gravity.END | Gravity.BOTTOM));
            if (m.swipeId() > 0) {
                TextView left = Ui.iconButton(c, Icon.CHEVRON_LEFT, 18, () -> app.swipe(-1));
                left.setAlpha(0.3f);
                FrameLayout.LayoutParams lp = Ui.frame(-2, -2, Gravity.START | Gravity.BOTTOM);
                lp.leftMargin = Ui.dp(c, 22);
                frame.addView(left, lp);
            }
        }
        return frame;
    }

    /**
     * {@code .mes_reasoning_details}: the model's reasoning, under a header that opens and closes
     * it (closed at first).
     */
    private View thoughts(Model.Message m, boolean live, boolean last) {
        Context c = getContext();
        boolean open = openThoughts.contains(m.id());
        LinearLayout box = Ui.column(c);
        TextView title = Ui.text(c, thoughtsTitle(m, live, open), St.FONT * 0.9f, St.BODY);
        title.setBackground(Ui.box(c, St.GREY30, 5));
        title.setPadding(Ui.dp(c, 14), Ui.dp(c, 7), Ui.dp(c, 14), Ui.dp(c, 7));
        box.addView(title, Ui.wrap());

        LinearLayout body = Ui.row(c);
        body.setGravity(Gravity.TOP);
        View bar = new View(c);
        bar.setBackgroundColor(St.EM);
        body.addView(bar, new LinearLayout.LayoutParams(Ui.dp(c, 2), -1));
        TextView text = Ui.text(c, Markup.format(m.thoughts()), St.FONT * 0.9f, St.EM);
        text.setLineSpacing(0, 1.13f);
        body.addView(text, Ui.margins(c, Ui.weight(1), 12, 5, 0, 5));
        body.setVisibility(open ? VISIBLE : GONE);
        box.addView(body, Ui.margins(c, Ui.fill(), 0, 5, 0, 0));

        Ui.clickable(title, () -> {
            boolean opening = openThoughts.add(m.id());
            if (!opening) openThoughts.remove(m.id());
            title.setText(thoughtsTitle(m, app.generating != null && last, opening));
            Anim.slide(body, opening);
        });
        if (last) {
            lastThoughts = text;
            lastThoughtsTitle = title;
        }
        return box;
    }

    private static CharSequence thoughtsTitle(Model.Message m, boolean live, boolean open) {
        String label = live && m.text().isEmpty() ? "Thinking..." : "Thought for some time";
        return TextUtils.concat(label, "  ", Markup.icon(open ? Icon.CHEVRON_UP : Icon.CHEVRON_DOWN));
    }

    /**
     * Where the avatar goes, from the top of the name: from its capitals (not the ascent, which
     * leaves room for accents above them) to the bottom of the text's first line.
     */
    private Rect avatarBounds(TextView name, TextView text) {
        Paint.FontMetricsInt n = name.getPaint().getFontMetricsInt();
        Paint.FontMetricsInt t = text.getPaint().getFontMetricsInt();
        Rect cap = new Rect();
        name.getPaint().getTextBounds("H", 0, 1, cap);
        int top = -n.ascent + cap.top;
        int bottom = n.descent - n.ascent + Ui.dp(getContext(), TEXT_GAP) + t.descent - t.ascent;
        return new Rect(0, top, 0, bottom);
    }

    /**
     * {@code .mes_buttons}: the ellipsis gives way to the message actions (hide or unhide, branch,
     * copy) until a tap anywhere else; then edit.
     */
    private View mesButtons(Model.Message m) {
        Context c = getContext();
        LinearLayout buttons = Ui.row(c);
        LinearLayout actions = Ui.row(c);
        actions.setVisibility(GONE);
        actions.addView(mesButton(m.isSystem() ? Icon.EYE_SLASH : Icon.EYE, () -> app.hideMessage(m.id(), !m.isSystem())),
                Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));
        actions.addView(mesButton(Icon.CODE_BRANCH, () -> app.branchChat(m.id())), Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));
        actions.addView(mesButton(Icon.COPY, () -> copy(m.text())), Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));
        buttons.addView(actions);
        TextView hint = mesButton(Icon.ELLIPSIS, null);
        Ui.clickable(hint, () -> openActions(hint, actions));
        buttons.addView(hint, Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));
        buttons.addView(mesButton(Icon.PENCIL, () -> edit(m)));
        return buttons;
    }

    private TextView mesButton(char glyph, Runnable onClick) {
        TextView t = Ui.roomy(Ui.icon(getContext(), glyph, 16, St.BODY));
        t.setAlpha(MES_BUTTON_ALPHA);
        return Ui.clickable(t, onClick);
    }

    // --- Message actions ---

    /** The open message actions and the ellipsis they replaced; null when none are open. */
    private View openActions;
    private View openHint;

    /** As SillyTavern: the ellipsis fades out, then the actions fade in. One message at a time. */
    private void openActions(View hint, View actions) {
        closeActions();
        openHint = hint;
        openActions = actions;
        Anim.fadeOut(hint, Anim.FAST, () -> {
            hint.setVisibility(GONE);
            actions.setVisibility(VISIBLE);
            Anim.fadeIn(actions, Anim.FAST);
        });
    }

    private void closeActions() {
        View hint = openHint;
        View actions = openActions;
        if (actions == null) return;
        openHint = null;
        openActions = null;
        Anim.fadeOut(actions, Anim.FAST, () -> {
            actions.setVisibility(GONE);
            hint.setVisibility(VISIBLE);
            hint.animate().alpha(MES_BUTTON_ALPHA).setDuration(Anim.reduced ? 0 : Anim.FAST).start();
        });
    }

    /** A tap anywhere on screen (raw coordinates): outside the open actions, it closes them. */
    void tappedAt(int x, int y) {
        if (openActions == null) return;
        Rect bounds = new Rect();
        if (openActions.getGlobalVisibleRect(bounds) && bounds.contains(x, y)) return;
        closeActions();
    }

    // --- Editing a message in place ---

    /** The message being edited (0: none) and its unsaved text, which survives a rebuild. */
    private long editingId;
    private String draft;
    private int shownCount;

    void edit(Model.Message m) {
        if (editingId != 0 && editingId != m.id()) save();
        editingId = m.id();
        draft = m.text();
        refresh(false);
    }

    private void save() {
        Model.Message m = editing();
        long id = editingId;
        String text = draft;
        editingId = 0;
        if (m != null && !text.equals(m.text())) {
            app.editMessage(id, text);
        } else {
            refresh(false);
        }
    }

    private void move(Model.Message m, boolean up) {
        app.moveMessage(m.id(), up, id -> editingId = id);
    }

    private void cancel() {
        editingId = 0;
        refresh(false);
    }

    private Model.Message editing() {
        for (Model.Message m : app.chat) if (m.id() == editingId) return m;
        return null;
    }

    /** {@code .edit_textarea}: grows with its text, the keyboard up and the cursor at the end. */
    private View editor() {
        Context c = getContext();
        android.widget.EditText field = Ui.textPole(c, "", 2);
        field.setBackground(Ui.box(c, St.BLACK50, 5));
        field.setPadding(Ui.dp(c, 5), Ui.dp(c, 5), Ui.dp(c, 5), Ui.dp(c, 5));
        field.setLineSpacing(0, 1.13f);
        field.setText(draft);
        field.addTextChangedListener(Ui.onText(text -> draft = text));
        post(() -> {
            field.requestFocus();
            field.setSelection(field.length());
            Ui.showKeyboard(field);
        });
        return field;
    }

    /** {@code .mes_edit_buttons}: confirm, copy, delete, move up or down, cancel. */
    private View editButtons(Model.Message m) {
        Context c = getContext();
        LinearLayout buttons = Ui.row(c);
        int index = app.chat.indexOf(m);
        buttons.addView(editButton(Icon.CHECK, St.OK_GREEN70, true, this::save));
        buttons.addView(editButton(Icon.COPY, St.BLUR_TINT, true, () -> copy(draft)));
        buttons.addView(editButton(Icon.TRASH_CAN, St.BLUR_TINT, true, () -> Popups.confirm(shell,
                "Delete this message?", "Delete", () -> {
                    editingId = 0;
                    app.deleteMessage(m.id());
                })));
        buttons.addView(editButton(Icon.CHEVRON_UP, St.BLUR_TINT, index > 0, () -> move(m, true)));
        buttons.addView(editButton(Icon.CHEVRON_DOWN, St.BLUR_TINT, index >= 0 && index < app.chat.size() - 1,
                () -> move(m, false)));
        buttons.addView(editButton(Icon.XMARK, St.BLUR_TINT, true, this::cancel));
        return buttons;
    }

    private TextView editButton(char glyph, int fill, boolean enabled, Runnable action) {
        Context c = getContext();
        TextView t = Ui.icon(c, glyph, St.FONT, St.BODY);
        t.setBackground(Ui.box(c, fill, 5));
        int size = Ui.dp(c, 32);
        t.setMinWidth(size);
        t.setMinHeight(size);
        t.setAlpha(enabled ? 0.7f : 0.25f);
        t.setLayoutParams(Ui.margins(c, new LinearLayout.LayoutParams(size, size), 5, 0, 0, 0));
        return enabled ? Ui.clickable(t, action) : t;
    }

    /** Marked sensitive, so Android 13+ keeps it out of the clipboard preview. */
    private void copy(String text) {
        android.content.ClipData clip = android.content.ClipData.newPlainText("message", text);
        android.os.PersistableBundle extras = new android.os.PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        getContext().getSystemService(android.content.ClipboardManager.class).setPrimaryClip(clip);
    }

    // --- Welcome panel: recent chats ---

    private static final String RECENT = "recent_chats.";
    private static final int DEFAULT_MAX = 15;
    private static final int DEFAULT_COLLAPSED = 3;
    /** Whether the hidden recent chats are shown (until the next start). */
    private boolean expanded;
    private LinearLayout recentList;
    /**
     * The recent chats last loaded, kept fresh while a chat is open: the welcome page shows them at
     * once and redraws only when they change.
     */
    private List<Model.Chat> recent;

    /**
     * {@code .welcomePanel}, then the welcome prompt: the app and its version, the latest chats of
     * any character (pinned ones first), and how to start.
     */
    private View welcome() {
        Context c = getContext();
        LinearLayout page = Ui.column(c);
        LinearLayout panel = Ui.column(c);
        panel.setBackground(Ui.box(c, St.BOT_MES, 10));
        panel.setPadding(Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10));
        boolean hidden = app.settings.flag(RECENT + "hidden", false);

        LinearLayout title = Ui.row(c);
        title.addView(new Logo(c, 30), Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));
        TextView name = Ui.bold(Ui.body(c, "LeanTavern " + version()));
        name.setTextSize(St.FONT * 1.3f);
        title.addView(name, Ui.weight(1));
        if (hidden) {
            title.addView(headerButton(Icon.CIRCLE_CHEVRON_DOWN, () -> setRecentHidden(false)));
        } else {
            title.addView(headerButton(Icon.GEAR, this::recentSettings));
            title.addView(headerButton(Icon.CIRCLE_XMARK, () -> setRecentHidden(true)));
        }
        panel.addView(title, Ui.fill());

        if (!hidden) {
            TextView heading = Ui.bold(Ui.body(c, "Recent Chats"));
            heading.setTextSize(St.FONT * 1.15f);
            panel.addView(heading, Ui.margins(c, Ui.fill(), 0, 8, 0, 5));
        }
        if (!hidden) {
            recentList = Ui.column(c);
            panel.addView(recentList, Ui.fill());
            if (recent != null) showRecent(recent);
            loadRecent();
        }
        page.addView(panel, Ui.margins(c, Ui.fill(), 10, 10, 10, 5));
        page.addView(welcomePrompt(), Ui.fill());
        return page;
    }

    /** SillyTavern's welcome prompt, from the app itself: what to do first, and where data goes. */
    private View welcomePrompt() {
        Context c = getContext();
        LinearLayout block = Ui.column(c);
        block.setPadding(Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10));
        TextView how = Ui.bold(Ui.body(c, "Getting started"));
        how.setTextSize(St.FONT * 1.1f);
        block.addView(how, Ui.margins(c, Ui.fill(), 0, 0, 0, 4));
        block.addView(Ui.body(c, "1. Connect to an API.\n2. Pick a character."), Ui.fill());
        LinearLayout buttons = Ui.row(c);
        buttons.addView(fitted(Icon.PLUG, "API Connections", Shell.Drawer.API), Ui.margins(c, Ui.weight(1), 0, 0, 3, 0));
        buttons.addView(fitted(Icon.ADDRESS_CARD, "Character Management", Shell.Drawer.CHARACTERS),
                Ui.margins(c, Ui.weight(1), 3, 0, 0, 0));
        block.addView(buttons, Ui.margins(c, Ui.fill(), 0, 8, 0, 0));
        LinearLayout privacy = Ui.row(c);
        privacy.setGravity(Gravity.TOP);
        privacy.setBackground(Ui.box(c, St.BLACK30, 5));
        privacy.setPadding(Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 8), Ui.dp(c, 6));
        TextView shield = Ui.icon(c, Icon.SHIELD_HALVED, St.FONT, St.QUOTE);
        privacy.addView(shield, Ui.margins(c, Ui.wrap(), 0, 2, 8, 0));
        privacy.addView(Ui.text(c, "Chats, characters and keys stay on this device, encrypted. Nothing is sent "
                + "anywhere but the API you connect to.", St.FONT * 0.9f, St.EM), Ui.weight(1));
        block.addView(privacy, Ui.margins(c, Ui.fill(), 0, 10, 0, 0));
        return block;
    }

    /** A drawer button whose label shrinks to stay on one line. */
    private TextView fitted(char glyph, String label, Shell.Drawer drawer) {
        TextView t = Ui.menuButton(getContext(), glyph, label, () -> shell.show(drawer));
        t.setMaxLines(1);
        t.setAutoSizeTextTypeUniformWithConfiguration(9, (int) St.FONT, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        return t;
    }

    private String version() {
        try {
            String v = getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    private TextView headerButton(char glyph, Runnable action) {
        TextView t = Ui.roomy(Ui.icon(getContext(), glyph, 18, St.BODY));
        t.setAlpha(0.7f);
        t.setPadding(Ui.dp(getContext(), 6), Ui.dp(getContext(), 4), Ui.dp(getContext(), 6), Ui.dp(getContext(), 4));
        return Ui.clickable(t, action);
    }

    private void loadRecent() {
        app.recentChats(setting("max", DEFAULT_MAX), pinned(), chats -> {
            if (chats.equals(recent)) return;
            showRecent(chats);
        });
    }

    void showRecent(List<Model.Chat> chats) {
        recent = chats;
        if (recentList == null || app.character != null) return;
        LinearLayout list = recentList;
        Context c = getContext();
        list.removeAllViews();
        List<Long> pinned = pinned();
        List<Model.Chat> known = new java.util.ArrayList<>();
        for (Model.Chat chat : chats) if (summary(chat.characterId()) != null) known.add(chat);
        known.sort(java.util.Comparator.comparing(chat -> !pinned.contains(chat.id())));
        if (known.isEmpty()) {
            LinearLayout none = Ui.row(c);
            none.setGravity(Gravity.CENTER);
            none.setPadding(Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10));
            none.addView(Ui.icon(c, Icon.COMMENT_DOTS, St.FONT, St.BODY), Ui.margins(c, Ui.wrap(), 0, 0, 5, 0));
            none.addView(Ui.body(c, "No recent chats"));
            list.addView(none, Ui.fill());
            return;
        }
        int collapsed = Math.min(setting("collapsed", DEFAULT_COLLAPSED), setting("max", DEFAULT_MAX));
        List<View> extra = new java.util.ArrayList<>();
        for (int i = 0; i < known.size(); i++) {
            View row = recentChat(known.get(i), pinned.contains(known.get(i).id()));
            if (i >= collapsed) {
                extra.add(row);
                row.setVisibility(expanded ? VISIBLE : GONE);
            }
            list.addView(row, Ui.margins(c, Ui.fill(), 0, 1, 0, 1));
        }
        if (extra.isEmpty()) return;
        TextView more = Ui.menuButton(c, Icon.CHEVRON_DOWN, null, null);
        more.setRotation(expanded ? 180 : 0);
        Ui.clickable(more, () -> {
            expanded = !expanded;
            more.animate().rotation(expanded ? 180 : 0).setDuration(Anim.reduced ? 0 : Anim.FAST).start();
            for (View row : extra) Anim.slide(row, expanded);
        });
        LinearLayout.LayoutParams lp = Ui.margins(c, Ui.wrap(), 0, 5, 0, 0);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        list.addView(more, lp);
    }

    /** {@code .recentChat}: avatar, "Character – chat", actions, last message and counts. */
    private View recentChat(Model.Chat chat, boolean pinned) {
        Context c = getContext();
        Model.Summary who = summary(chat.characterId());
        FrameLayout frame = new FrameLayout(c);
        frame.setBackground(Ui.box(c, 0, 10));
        LinearLayout row = Ui.row(c);
        row.setPadding(Ui.dp(c, 10), Ui.dp(c, 5), Ui.dp(c, 10), Ui.dp(c, 5));
        row.addView(new Avatar(c, who.avatar(), 50), Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));

        LinearLayout info = Ui.column(c);
        LinearLayout head = Ui.row(c);
        CharSequence title = android.text.TextUtils.concat(Markup.bold(who.name()), " – ", chat.title());
        head.addView(Ui.oneLine(Ui.body(c, title)), Ui.weight(1));
        head.addView(chatAction(Icon.THUMBTACK, pinned, () -> {
            List<Long> ids = pinned();
            if (!ids.remove(chat.id())) ids.add(chat.id());
            org.json.JSONArray a = new org.json.JSONArray();
            for (long id : ids) a.put(id);
            app.settings.put(RECENT + "pinned", a);
            refresh();
        }), Ui.margins(c, Ui.wrap(), 5, 0, 0, 0));
        head.addView(chatAction(Icon.EDIT, false, () -> Popups.text(shell, "Rename this chat:",
                chat.title(), 1, name -> {
                    if (!name.isBlank()) app.renameChat(chat.id(), name.trim(), this::refresh);
                })), Ui.margins(c, Ui.wrap(), 5, 0, 0, 0));
        head.addView(chatAction(Icon.TRASH_CAN, false, () -> Popups.confirm(shell,
                "Delete the chat " + chat.title() + " of " + who.name() + "?", "Delete",
                () -> app.deleteChat(chat.id(), this::refresh))), Ui.margins(c, Ui.wrap(), 5, 0, 0, 0));
        info.addView(head, Ui.fill());

        LinearLayout body = Ui.row(c);
        body.setGravity(Gravity.TOP);
        TextView last = Ui.text(c, Markup.format(chat.last()), St.FONT * 0.85f, St.BODY);
        last.setMaxLines(2);
        last.setEllipsize(android.text.TextUtils.TruncateAt.END);
        body.addView(last, Ui.weight(1));
        CharSequence stats = android.text.TextUtils.concat(Markup.icon(Icon.COMMENT), " ", String.valueOf(chat.messages()),
                "  |  ", size(chat.size()));
        body.addView(Ui.text(c, stats, St.FONT * 0.8f, St.BODY), Ui.margins(c, Ui.wrap(), 5, 0, 0, 0));
        info.addView(body, Ui.margins(c, Ui.fill(), 0, 2, 0, 0));
        row.addView(info, Ui.weight(1));
        frame.addView(row, new FrameLayout.LayoutParams(-1, -2));
        if (pinned) {
            TextView pin = Ui.icon(c, Icon.THUMBTACK, 10, St.QUOTE);
            pin.setAlpha(0.8f);
            FrameLayout.LayoutParams lp = Ui.frame(-2, -2, Gravity.START | Gravity.TOP);
            lp.leftMargin = Ui.dp(c, 3);
            lp.topMargin = Ui.dp(c, 3);
            frame.addView(pin, lp);
        }
        Ui.clickable(frame, () -> app.openChat(chat.characterId(), chat.id()));
        return frame;
    }

    private TextView chatAction(char glyph, boolean active, Runnable action) {
        TextView t = Ui.menuButton(getContext(), glyph, null, action);
        t.setTextSize(St.FONT * 0.8f);
        t.setMinWidth(Ui.dp(getContext(), 26));
        t.setMinHeight(Ui.dp(getContext(), 24));
        if (active) t.setBackground(Ui.box(getContext(), St.WHITE30, 5));
        return t;
    }

    private Model.Summary summary(long characterId) {
        for (Model.Summary s : app.characters) if (s.id() == characterId) return s;
        return null;
    }

    private List<Long> pinned() {
        List<Long> out = new java.util.ArrayList<>();
        org.json.JSONArray a = app.settings.array(RECENT + "pinned");
        for (int i = 0; i < a.length(); i++) out.add(a.optLong(i));
        return out;
    }

    private int setting(String name, int def) {
        return Math.max(1, (int) app.settings.number(RECENT + name, def));
    }

    private void setRecentHidden(boolean hidden) {
        app.settings.put(RECENT + "hidden", hidden);
        refresh();
    }

    /** "Recent Chats Settings": how many to list, and how many before "show more". */
    private void recentSettings() {
        Popups.fields(shell, "Recent Chats Settings", List.of("Max recent chats", "Collapsed recent chats"),
                List.of(String.valueOf(setting("max", DEFAULT_MAX)), String.valueOf(setting("collapsed", DEFAULT_COLLAPSED))),
                v -> {
                    int max = clamp(v.get(0), DEFAULT_MAX, 1000);
                    app.settings.put(RECENT + "max", max);
                    app.settings.put(RECENT + "collapsed", clamp(v.get(1), DEFAULT_COLLAPSED, max));
                    refresh();
                });
    }

    private static int clamp(String text, int def, int max) {
        try {
            return Math.max(1, Math.min(max, Integer.parseInt(text.trim())));
        } catch (NumberFormatException e) {
            return Math.min(def, max);
        }
    }

    /** Bytes as SillyTavern shows file sizes. */
    private static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.2f KB", bytes / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024));
    }
}
