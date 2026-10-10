package org.leantavern;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewPropertyAnimator;
import android.view.animation.DecelerateInterpolator;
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
    /** Around each message button: a finger-sized touch area. */
    private static final int MES_BUTTON_PAD = 8;
    /** Tells the user's messages from the character's at a glance. */
    private static final int USER_TINT = 0x0AFFFFFF;
    /** A flick this fast (dp/s) swipes, however short. */
    private static final int FLING = 600;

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

    /** Content that shrinks to fit (a message deleted from the top) can leave the scroll where it was. */
    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (atBottom()) showJump(false);
    }

    private boolean atBottom() {
        return list.getBottom() - getHeight() - getScrollY() < Ui.dp(getContext(), 48);
    }

    /** Whether the jump button is (or is fading) in; a fade-out ending late leaves it alone. */
    private boolean jumpShown;

    private void showJump(boolean show) {
        if (show == jumpShown) return;
        jumpShown = show;
        if (show) {
            jump.setVisibility(VISIBLE);
            Anim.fadeIn(jump, Anim.FAST);
        } else {
            Anim.fadeOut(jump, Anim.FAST, () -> {
                if (!jumpShown) jump.setVisibility(GONE);
            });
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
        int slideFrom = swipeIn;
        swipeIn = 0;
        list.removeAllViews();
        lastText = null;
        lastThoughts = null;
        lastThoughtsTitle = null;
        openActions = null;
        openHint = null;
        recentList = null;
        swipeRow = null;
        dragged = null;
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
            boolean last = i == shown.size() - 1;
            View row = message(shown.get(i), last);
            list.addView(row, Ui.fill());
            if (last && slideFrom != 0) slideIn(row, slideFrom);
        }
        if (shown.isEmpty()) list.addView(emptyChat(), Ui.fill());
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

    private View emptyChat() {
        Context c = getContext();
        TextView t = Ui.text(c, "No messages yet. Say something to " + app.character.name() + ".",
                St.FONT * 0.9f, St.EM);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(c, 20), Ui.dp(c, 40), Ui.dp(c, 20), 0);
        return t;
    }

    /** Shows the reply in progress without rebuilding the chat; follows it only from the end. */
    void stream() {
        if (!app.writingHere()) return;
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
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.TOP);
        row.setPadding(Ui.dp(c, 10), Ui.dp(c, 12), Ui.dp(c, 10), Ui.dp(c, 12));
        if (m.isUser()) row.setBackgroundColor(USER_TINT);
        boolean live = app.writingHere() && last;
        boolean editing = m.id() != 0 && m.id() == editingId;

        CharSequence title = m.isSystem() ? TextUtils.concat(m.name(), "  ", Markup.icon(Icon.GHOST)) : m.name();
        TextView name = Ui.oneLine(Ui.bold(Ui.body(c, title)));
        name.setLineSpacing(0, 1);
        boolean waiting = live && m.text().equals("...") && m.thoughts().isEmpty();
        // Streaming reuses this view for the reply: it keeps the body color, the markup greys the placeholder.
        TextView text = Ui.body(c, Markup.format(waiting ? "*" + m.name() + " is writing...*" : m.text()));
        text.setLineSpacing(0, 1.13f);
        text.setTextIsSelectable(false);

        String avatar = m.isUser() ? app.userAvatar : app.character.avatar();
        Rect place = avatarBounds(name, text);
        LinearLayout.LayoutParams square = new LinearLayout.LayoutParams(place.height(), place.height());
        square.setMargins(0, place.top, Ui.dp(c, 10), 0);
        row.addView(new Avatar(c, avatar, 50), square);

        LinearLayout block = Ui.column(c);
        LinearLayout header = Ui.row(c);
        header.addView(name, Ui.weight(1));
        if (!editing && !live && m.id() != 0) header.addView(mesButtons(m));
        block.addView(header, Ui.fill());

        if (editing) {
            block.addView(editor(), Ui.margins(c, Ui.fill(), 0, TEXT_GAP, 0, 0));
            block.addView(editBar(m), Ui.margins(c, Ui.fill(), 0, 6, 0, 0));
            row.addView(block, Ui.weight(1));
            return row;
        }
        if (!m.thoughts().isEmpty()) {
            block.addView(thoughts(m, live, last), Ui.margins(c, Ui.fill(), 0, TEXT_GAP, 6, 0));
        }
        if (last) lastText = text;
        block.addView(text, Ui.margins(c, Ui.fill(), 0, TEXT_GAP, 6, 0));
        boolean greetings = app.onlyGreeting() && m.swipes().size() > 1;
        if (last && !live && app.lastIsReply() && (app.chat.size() > 1 || greetings)) {
            LinearLayout.LayoutParams lp = Ui.margins(c, Ui.wrap(), 0, 2, -10, -10);
            lp.gravity = Gravity.END;
            block.addView(swipes(m), lp);
            swipeRow = row;
            swipeBack = m.swipeId() > 0;
        }
        row.addView(block, Ui.weight(1));
        return row;
    }

    /** "‹ 2/3 ›" under the last reply: older swipes, and past the newest a new one. */
    private View swipes(Model.Message m) {
        Context c = getContext();
        LinearLayout swipes = Ui.row(c);
        TextView left = swipeButton(Icon.CHEVRON_LEFT, () -> swipeTo(-1));
        // Kept in place, so the counter and the right arrow don't move between swipes.
        if (m.swipeId() == 0) left.setVisibility(INVISIBLE);
        swipes.addView(left);
        if (m.swipes().size() > 1) {
            TextView counter = Ui.text(c, (m.swipeId() + 1) + "/" + m.swipes().size(), 12, St.BODY);
            counter.setAlpha(0.4f);
            swipes.addView(counter);
        }
        swipes.addView(swipeButton(Icon.CHEVRON_RIGHT, () -> swipeTo(1)));
        return swipes;
    }

    private TextView swipeButton(char glyph, Runnable action) {
        TextView t = Ui.iconButton(getContext(), glyph, 18, action);
        int pad = Ui.dp(getContext(), 10);
        t.setPadding(pad, pad, pad, pad);
        t.setAlpha(0.4f);
        return t;
    }

    // --- Swiping the last reply ---

    /** The last reply while it can be swiped, and whether it has an older swipe to go back to. */
    private View swipeRow;
    private boolean swipeBack;
    /** The side the next last reply slides in from: 1 the right, -1 the left, 0 none. */
    private int swipeIn;
    /** The row under a touch that may become a swipe, where it began, and whether it has. */
    private View dragged;
    private float downX, downY;
    private boolean swiping;
    private final VelocityTracker velocity = VelocityTracker.obtain();

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        return swipeGesture(e) || super.onInterceptTouchEvent(e);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        return swipeGesture(e) || super.onTouchEvent(e);
    }

    /**
     * A sideways drag on the last reply: it follows the finger, then on release goes to the next
     * swipe (dragged left) or the previous one (right), or springs back. True once it has taken the
     * touch from the scroll. A touch may arrive here twice (intercept, then touch), so each step
     * must be safe to repeat.
     */
    private boolean swipeGesture(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            float y = e.getY() + getScrollY();
            dragged = swipeRow != null && y >= swipeRow.getTop() && y < swipeRow.getBottom() ? swipeRow : null;
            downX = e.getX();
            downY = e.getY();
            swiping = false;
            velocity.clear();
            velocity.addMovement(e);
            return false;
        }
        View row = dragged;
        if (row == null) return false;
        velocity.addMovement(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE -> {
                if (!swiping) {
                    int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    float dx = e.getX() - downX;
                    float dy = e.getY() - downY;
                    if (Math.abs(dy) > slop && Math.abs(dy) >= Math.abs(dx)) {
                        dragged = null;
                        return false;
                    }
                    if (Math.abs(dx) <= slop) return false;
                    swiping = true;
                    // From here the row moves with the finger, without first jumping by the slop.
                    downX += Math.signum(dx) * slop;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                follow(row, e.getX() - downX);
                return true;
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragged = null;
                if (!swiping) return false;
                swiping = false;
                velocity.computeCurrentVelocity(1000);
                float offset = row.getTranslationX();
                float fling = velocity.getXVelocity();
                int delta = offset < 0 ? 1 : -1;
                boolean far = Math.abs(offset) > getWidth() / 4f
                        || (Math.abs(fling) > Ui.dp(getContext(), FLING) && Math.signum(fling) == Math.signum(offset));
                boolean possible = delta > 0 || swipeBack;
                if (e.getActionMasked() == MotionEvent.ACTION_UP && far && possible && row == swipeRow) {
                    swipeTo(delta);
                } else {
                    settle(row);
                }
                return true;
            }
            default -> {
                return swiping;
            }
        }
    }

    private void follow(View row, float offset) {
        // Nothing older to go back to: the row resists.
        if (offset > 0 && !swipeBack) offset /= 4;
        row.setTranslationX(offset);
        row.setAlpha(1 - 0.7f * Math.min(1, Math.abs(offset) / getWidth()));
    }

    /** The last reply leaves to its side; then the next swipe (delta 1) or the previous (-1) slides in. */
    private void swipeTo(int delta) {
        View row = swipeRow;
        if (row == null) return;
        swipeRow = null;
        slide(row, -delta * getWidth(), 0).withEndAction(() -> {
            swipeIn = delta;
            app.swipe(delta, () -> {
                swipeIn = 0;
                if (row.getParent() == null) return;
                swipeRow = row;
                settle(row);
            });
        });
    }

    private void slideIn(View row, int from) {
        row.setTranslationX(from * getWidth());
        row.setAlpha(0);
        settle(row);
    }

    private void settle(View row) {
        slide(row, 0, 1);
    }

    private ViewPropertyAnimator slide(View row, float x, float alpha) {
        return row.animate().translationX(x).alpha(alpha).setDuration(Anim.reduced ? 0 : Anim.SWIPE)
                .setInterpolator(new DecelerateInterpolator());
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
            title.setText(thoughtsTitle(m, app.writingHere() && last, opening));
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
        actions.addView(mesButton(m.isSystem() ? Icon.EYE_SLASH : Icon.EYE, () -> app.hideMessage(m.id(), !m.isSystem())));
        actions.addView(mesButton(Icon.CODE_BRANCH, () -> app.branchChat(m.id())));
        actions.addView(mesButton(Icon.COPY, () -> copy(m.text())));
        buttons.addView(actions);
        TextView hint = mesButton(Icon.ELLIPSIS, null);
        Ui.clickable(hint, () -> openActions(hint, actions));
        buttons.addView(hint);
        buttons.addView(mesButton(Icon.PENCIL, () -> edit(m)));
        // The buttons' padding is their touch area: it overhangs the header instead of growing it.
        buttons.setLayoutParams(Ui.margins(c, Ui.wrap(), 0, -MES_BUTTON_PAD, -MES_BUTTON_PAD, -MES_BUTTON_PAD));
        return buttons;
    }

    private TextView mesButton(char glyph, Runnable onClick) {
        TextView t = Ui.roomy(Ui.icon(getContext(), glyph, 16, St.BODY));
        int pad = Ui.dp(getContext(), MES_BUTTON_PAD);
        t.setPadding(pad, pad, pad, pad);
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

    /** {@code .mes_edit_buttons} under the text: move, copy and delete on the left; cancel and save on the right. */
    private View editBar(Model.Message m) {
        Context c = getContext();
        LinearLayout bar = Ui.row(c);
        int index = app.chat.indexOf(m);
        bar.addView(editButton(Icon.CHEVRON_UP, index > 0, () -> move(m, true)));
        bar.addView(editButton(Icon.CHEVRON_DOWN, index >= 0 && index < app.chat.size() - 1, () -> move(m, false)));
        bar.addView(editButton(Icon.COPY, true, () -> copy(draft)));
        bar.addView(editButton(Icon.TRASH_CAN, true, () -> Popups.confirm(shell, "Delete this message?", "Delete",
                () -> {
                    editingId = 0;
                    app.deleteMessage(m.id());
                })));
        bar.addView(new View(c), new LinearLayout.LayoutParams(0, 0, 1));
        bar.addView(editButton(Icon.XMARK, true, this::cancel));
        TextView save = Ui.menuButton(c, Icon.CHECK, "Save", this::save);
        save.setBackground(Ui.box(c, St.OK_GREEN70, 5));
        save.setMinHeight(Ui.dp(c, 34));
        bar.addView(save);
        return bar;
    }

    private TextView editButton(char glyph, boolean enabled, Runnable action) {
        Context c = getContext();
        TextView t = Ui.icon(c, glyph, St.FONT, St.BODY);
        t.setBackground(Ui.box(c, St.BLUR_TINT, 5));
        int size = Ui.dp(c, 34);
        t.setAlpha(enabled ? 0.7f : 0.25f);
        t.setLayoutParams(Ui.margins(c, new LinearLayout.LayoutParams(size, size), 0, 0, 5, 0));
        return enabled ? Ui.clickable(t, action) : t;
    }

    /** Marked sensitive, so Android 13+ keeps it out of the clipboard preview. */
    private void copy(String text) {
        android.content.ClipData clip = android.content.ClipData.newPlainText("message", text);
        android.os.PersistableBundle extras = new android.os.PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        getContext().getSystemService(android.content.ClipboardManager.class).setPrimaryClip(clip);
        shell.info("Copied.");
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
        TextView name = Ui.bold(Ui.body(c, "LeanTavern"));
        name.setTextSize(St.FONT * 1.3f);
        title.addView(name, Ui.margins(c, Ui.wrap(), 0, 0, 6, 0));
        title.addView(Ui.text(c, version(), St.FONT * 0.8f, St.EM), Ui.weight(1));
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
        boolean hasApi = !app.settings.string("api.url", "").isBlank();
        if (!hasApi || app.characters.isEmpty()) page.addView(gettingStarted(hasApi), Ui.fill());
        return page;
    }

    /** SillyTavern's welcome prompt as a checklist, until there's an API and a character. */
    private View gettingStarted(boolean hasApi) {
        Context c = getContext();
        LinearLayout block = Ui.column(c);
        block.setPadding(Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10));
        TextView how = Ui.bold(Ui.body(c, "Getting started"));
        how.setTextSize(St.FONT * 1.1f);
        block.addView(how, Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        block.addView(step(1, "Connect to an API", "Any OpenAI-compatible server", hasApi, Shell.Drawer.API),
                Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        block.addView(step(2, "Pick a character", "Create one, or import a card", !app.characters.isEmpty(),
                Shell.Drawer.CHARACTERS), Ui.fill());
        LinearLayout privacy = Ui.row(c);
        privacy.setGravity(Gravity.TOP);
        privacy.setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 4), 0);
        TextView shield = Ui.icon(c, Icon.SHIELD_HALVED, St.FONT, St.QUOTE);
        privacy.addView(shield, Ui.margins(c, Ui.wrap(), 0, 2, 10, 0));
        privacy.addView(Ui.text(c, "Chats, characters and keys stay on this device, encrypted. Nothing is sent "
                + "anywhere but the API you connect to.", St.FONT * 0.85f, St.EM), Ui.weight(1));
        block.addView(privacy, Ui.margins(c, Ui.fill(), 0, 14, 0, 0));
        return block;
    }

    /** A tappable checklist row that opens the drawer where the step is done. */
    private View step(int n, String label, String hint, boolean done, Shell.Drawer drawer) {
        Context c = getContext();
        LinearLayout row = Ui.row(c);
        row.setBackground(Ui.box(c, St.BLACK30, 10));
        row.setPadding(Ui.dp(c, 10), Ui.dp(c, 8), Ui.dp(c, 10), Ui.dp(c, 8));
        int size = Ui.dp(c, 24);
        TextView mark;
        if (done) {
            mark = Ui.icon(c, Icon.CIRCLE_CHECK, 20, St.OK_GREEN70 | 0xFF000000);
        } else {
            mark = Ui.bold(Ui.text(c, String.valueOf(n), St.FONT * 0.85f, St.BODY));
            mark.setGravity(Gravity.CENTER);
            GradientDrawable ring = new GradientDrawable();
            ring.setShape(GradientDrawable.OVAL);
            ring.setStroke(Ui.dp(c, 1.5f), St.EM);
            mark.setBackground(ring);
        }
        row.addView(mark, Ui.margins(c, new LinearLayout.LayoutParams(size, size), 0, 0, 10, 0));
        LinearLayout texts = Ui.column(c);
        TextView title = Ui.body(c, label);
        if (done) title.setAlpha(0.6f);
        texts.addView(title);
        texts.addView(Ui.text(c, hint, St.FONT * 0.8f, St.EM), Ui.margins(c, Ui.fill(), 0, 2, 0, 0));
        row.addView(texts, Ui.weight(1));
        TextView go = Ui.icon(c, drawer.icon, 18, St.BODY);
        go.setAlpha(0.5f);
        row.addView(Ui.roomy(go));
        return Ui.clickable(row, () -> shell.show(drawer));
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
            none.addView(Ui.body(c, "No recent chats yet"));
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
            list.addView(row, Ui.margins(c, Ui.fill(), 0, 3, 0, 3));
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

    /** {@code .recentChat}: avatar, "Character – chat" with its menu, the last message, then counts. */
    private View recentChat(Model.Chat chat, boolean pinned) {
        Context c = getContext();
        Model.Summary who = summary(chat.characterId());
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.TOP);
        row.setBackground(Ui.box(c, St.BLACK30, 10));
        row.setPadding(Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 2), Ui.dp(c, 8));
        row.addView(new Avatar(c, who.avatar(), 50), Ui.margins(c, Ui.wrap(), 0, 2, 10, 0));

        LinearLayout info = Ui.column(c);
        LinearLayout head = Ui.row(c);
        CharSequence title = TextUtils.concat(Markup.bold(who.name()), " – ", chat.title());
        head.addView(Ui.oneLine(Ui.body(c, title)), Ui.weight(1));
        TextView more = Ui.roomy(Ui.icon(c, Icon.ELLIPSIS, 16, St.BODY));
        more.setAlpha(0.5f);
        more.setPadding(Ui.dp(c, 10), Ui.dp(c, 2), Ui.dp(c, 10), Ui.dp(c, 2));
        Ui.clickable(more, () -> Popups.menu(shell, more, List.of(
                new Popups.Item(Icon.THUMBTACK, pinned ? "Unpin" : "Pin to top", () -> togglePin(chat.id())),
                new Popups.Item(Icon.EDIT, "Rename", () -> Popups.text(shell, "Rename this chat:", chat.title(), 1,
                        name -> {
                            if (!name.isBlank()) app.renameChat(chat.id(), name.trim(), this::refresh);
                        })),
                new Popups.Item(Icon.TRASH_CAN, "Delete", () -> Popups.confirm(shell,
                        "Delete the chat " + chat.title() + " of " + who.name() + "?", "Delete",
                        () -> app.deleteChat(chat.id(), this::refresh))))));
        head.addView(more);
        info.addView(head, Ui.fill());

        TextView last = Ui.text(c, Markup.format(chat.last()), St.FONT * 0.85f, St.BODY);
        last.setMaxLines(2);
        last.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(last, Ui.margins(c, Ui.fill(), 0, 2, 8, 0));

        CharSequence stats = TextUtils.concat(Markup.icon(Icon.COMMENT), " ", String.valueOf(chat.messages()),
                "   ", size(chat.size()));
        TextView meta = Ui.text(c, stats, St.FONT * 0.75f, St.EM);
        if (pinned) {
            meta.setText(TextUtils.concat(Markup.icon(Icon.THUMBTACK), " Pinned   ", stats));
        }
        info.addView(meta, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        row.addView(info, Ui.weight(1));
        return Ui.clickable(row, () -> app.openChat(chat.characterId(), chat.id()));
    }

    private void togglePin(long chat) {
        List<Long> ids = pinned();
        if (!ids.remove(chat)) ids.add(chat);
        org.json.JSONArray a = new org.json.JSONArray();
        for (long id : ids) a.put(id);
        app.settings.put(RECENT + "pinned", a);
        refresh();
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
