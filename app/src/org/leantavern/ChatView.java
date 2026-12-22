package org.leantavern;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.Rect;
import android.text.PrecomputedText;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The message log, flat or as bubbles. */
final class ChatView extends ScrollView {
    /** Between the name and the text. */
    private static final int TEXT_GAP = 5;
    private static final float MESSAGE_META_ALPHA = 0.78f;
    private static final float MES_BUTTON_ALPHA = 0.4f;
    private static final float SWIPE_ALPHA = 0.45f;
    /** Around each message button: a finger-sized touch area. */
    private static final int MES_BUTTON_PAD = 8;
    /** How much the user's messages stand out from the character's, flat and as bubbles; and the others' bubbles. */
    private static final int USER_TINT = 0x0A, USER_BUBBLE = 0x1C, BUBBLE = 0x0E;
    /** Around a bubble: apart from the screen's edges and from the next one. */
    private static final int BUBBLE_SIDE = 6, BUBBLE_GAP = 4;

    static final String AVATARS = "chat.avatars";
    static final String FOLLOW = "chat.follow";
    static final String SWIPE = "chat.swipe";
    static final String OPEN_REASONING = "chat.open_reasoning";
    /** A flick this fast (dp/s) swipes, however short. */
    private static final int FLING = 600;

    private final Shell shell;
    private final App app;
    private final LinearLayout list;
    /** Shown while the chat is scrolled up from its end. */
    final TextView jump;
    /** The reply being written, updated in place as it streams; null when none is shown. */
    private Pieces liveText;
    private Thoughts liveBox;
    /** What {@code liveText} shows, as the app rendered it (empty: the placeholder): unchanged polls leave it be. */
    private List<Pieces.Piece> liveShown;
    /** The id the reply being written is saved under, so its reasoning stays open once it's done. */
    private long liveSaved;
    /** Keeps the end of the chat in view while the reply grows. */
    private boolean follow;
    /** Messages whose reasoning was opened or closed from the default, by id (a new reply being written: 0). */
    private final Set<Long> toggledThoughts = new HashSet<>();
    /** After loading older messages: the distance kept from the content's end (-1: none). */
    private int anchor = -1;
    /** Applied at the next layout, before it's drawn: the distance from the content's end to keep (-1: none), or the end. */
    private int keepFromEnd = -1;
    private boolean toEnd;
    /** The row a search opened the chat at, scrolled to on the next layout. */
    private View focusRow;
    /** Distance from the content's end kept while the keyboard changes the viewport height. */
    private int resizeAnchor = Integer.MIN_VALUE;
    /** Scrolls made by layout itself, which must not let go of the end. */
    private boolean laying;
    private final Renderer renderer;

    ChatView(Shell shell) {
        super(shell.c);
        Context c = shell.c;
        this.shell = shell;
        this.app = shell.app;
        setBackgroundColor(Fluff.CHAT_TINT);
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);
        list = Ui.column(c);
        list.setPadding(0, 0, 0, Ui.dp(c, 10));
        addView(list, new LayoutParams(-1, -2));
        jump = Ui.named(Ui.icon(c, Icon.CHEVRON_DOWN, 16, Fluff.BODY), "Jump to the newest message");
        jump.setBackground(Ui.box(c, Fluff.GREY30, 20));
        jump.setLayoutParams(new FrameLayout.LayoutParams(Ui.dp(c, 40), Ui.dp(c, 40)));
        jump.setVisibility(GONE);
        Ui.clickable(jump, () -> smoothScrollTo(0, Math.max(0, list.getBottom() - getHeight())));
        renderer = new Renderer(c);
        app.render = renderer;
        refresh();
    }

    /**
     * Formats and measures off the UI thread, for text views made as the message ones are: putting
     * it on screen then only breaks it into lines. That's the reply being written, and the finished
     * reply about to take its place.
     */
    private static final class Renderer implements App.Render {
        private final PrecomputedText.Params text, thoughts;
        /** The finished reply rendered ahead: its text and raw reasoning, as rendered. */
        private volatile Prepared prepared;

        private record Prepared(String text, List<Pieces.Piece> shownText, String thoughts,
                List<Pieces.Piece> shownThoughts) {}

        Renderer(Context c) {
            text = messageText(c).getTextMetricsParams();
            thoughts = Thoughts.textView(c).getTextMetricsParams();
        }

        @Override
        public List<Pieces.Piece> render(String s, boolean isThoughts, List<Pieces.Piece> before) {
            return pieces(s, true, isThoughts, before);
        }

        /** Done, the reply's pieces are those it streamed in, but for the last one. */
        @Override
        public void prepare(Model.Message reply, App.Live last) {
            String t = reply.text(), th = reply.thoughts();
            List<Pieces.Piece> before = last.shownThoughts() == null ? List.of() : last.shownThoughts();
            prepared = new Prepared(t, pieces(t, false, false, last.shownText()), th,
                    pieces(Thoughts.tidy(th), false, true, before));
        }

        private List<Pieces.Piece> pieces(String s, boolean live, boolean isThoughts, List<Pieces.Piece> before) {
            PrecomputedText.Params params = isThoughts ? thoughts : text;
            return Pieces.render(s, live, before, shown -> PrecomputedText.create(shown, params));
        }

        /** Shows a message's text, rendered ahead when it's the finished reply. */
        void text(Pieces view, String s) {
            Prepared p = prepared;
            if (p != null && p.text().equals(s)) {
                view.show(p.shownText());
            } else {
                view.show(s, false);
            }
        }

        /** Shows a message's reasoning, from its raw form. */
        void thoughts(Pieces view, String raw) {
            Prepared p = prepared;
            if (p != null && p.thoughts().equals(raw)) {
                view.show(p.shownThoughts());
            } else {
                view.show(Thoughts.tidy(raw), false);
            }
        }
    }

    @Override
    protected void onScrollChanged(int x, int y, int oldX, int oldY) {
        super.onScrollChanged(x, y, oldX, oldY);
        boolean bottom = atBottom();
        showJump(app.character != null && !bottom);
        // The user's scroll up lets go of the end, even close to it: else each new piece of the
        // reply would pull a drag or fling back down. Coming back down to it holds it again, as
        // does layout landing there (content shrinking at the end).
        if (laying) {
            if (bottom) follow = true;
        } else if (y < oldY) {
            follow = false;
        } else if (bottom) {
            follow = true;
        }
    }

    /**
     * Held at the end, the chat stays there while the last reply changes size (streaming, or swiping
     * between swipes of different lengths). Content that shrinks to fit (a message deleted from the
     * top) can leave the scroll where it was.
     */
    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        laying = true;
        super.onLayout(changed, l, t, r, b);
        if (resizeAnchor != Integer.MIN_VALUE) {
            scrollTo(0, Math.max(0, list.getBottom() - getHeight() - resizeAnchor));
            resizeAnchor = Integer.MIN_VALUE;
        }
        if (keepFromEnd >= 0) {
            scrollTo(0, list.getHeight() - keepFromEnd);
            keepFromEnd = -1;
        }
        if (toEnd || (follow && ((liveText != null && following()) || neighbor != null))) {
            toEnd = false;
            scrollTo(0, Math.max(0, list.getBottom() - getHeight()));
        }
        if (focusRow != null) {
            scrollTo(0, Math.max(0, list.getTop() + focusRow.getTop() - Ui.dp(getContext(), 60)));
            flash(focusRow);
            focusRow = null;
        }
        laying = false;
        if (atBottom()) showJump(false);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        if (oldH > 0 && h != oldH) resizeAnchor = list.getBottom() - oldH - getScrollY();
        super.onSizeChanged(w, h, oldW, oldH);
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
        if (editField != null) {
            draftStart = editField.getSelectionStart();
            draftEnd = editField.getSelectionEnd();
            draftFocused = editField.hasFocus();
            editField = null;
        }
        if (editingId != 0 && (app.character == null || editing() == null)) editingId = 0;
        List<Model.Message> shown = app.character == null ? List.of() : app.visible();
        boolean down = toBottom && anchor < 0 && (atBottom() || shown.size() != shownCount);
        list.removeAllViews();
        forgetRows();
        openActions = null;
        openHint = null;
        follow = down;
        recentList = null;
        if (app.character == null) {
            shownCount = 0;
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
        firstRow = list.getChildCount();
        addRows(shown, 0);
        if (!app.writingHere()) loadRecent();
        // Before the rebuilt chat is first drawn; otherwise the scroll stays where it was.
        keepFromEnd = anchor;
        anchor = -1;
        toEnd = keepFromEnd < 0 && down && editingId == 0;
        focusRow = focused(shown);
        if (focusRow != null) {
            keepFromEnd = -1;
            toEnd = false;
            follow = false;
        }
    }

    /** The row of the message the app asked to bring into view, if it's shown; asked once. */
    private View focused(List<Model.Message> shown) {
        long id = app.focusMessage;
        app.focusMessage = 0;
        if (id == 0) return null;
        for (int i = 0; i < shown.size(); i++) {
            if (shown.get(i).id() == id) return list.getChildAt(firstRow + i);
        }
        return null;
    }

    /** Lights {@code row} up for a moment. */
    private void flash(View row) {
        GradientDrawable glow = Ui.box(getContext(), Fluff.WHITE30, 10);
        row.setForeground(Fluff.BUBBLES ? inBubble(getContext(), glow) : glow);
        ValueAnimator fade = ValueAnimator.ofInt(255, 0);
        fade.setStartDelay(800);
        fade.setDuration(Anim.reduced ? 0 : 900);
        fade.addUpdateListener(a -> glow.setAlpha((int) a.getAnimatedValue()));
        fade.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                row.setForeground(null);
            }
        });
        fade.start();
    }

    /**
     * A reply started or finished: the messages before the last one shown are as they were, so only
     * it and what follows are built again. The end stays in view if it was.
     */
    void refreshTail() {
        List<Model.Message> shown = app.character == null ? List.of() : app.visible();
        int keep = Math.max(0, shownCount - 1);
        if (app.character == null || editingId != 0 || shown.size() < keep || firstRow + keep > list.getChildCount()) {
            refresh();
            return;
        }
        boolean down = follow || atBottom();
        closeActions();
        list.removeViews(firstRow + keep, list.getChildCount() - firstRow - keep);
        forgetRows();
        addRows(shown, keep);
        if (!app.writingHere()) loadRecent();
        follow = down;
        // A reply starting shows its place; one done stays where it's read from, unless the chat follows replies.
        toEnd = down && (following() || app.writingHere());
    }

    /**
     * One message changed (swiped, edited, hidden): its row alone is built again. The last one's
     * row also carries the swipes, so it goes through {@link #refreshTail}.
     */
    void messageChanged(int index) {
        List<Model.Message> shown = app.character == null ? List.of() : app.visible();
        int at = firstRow + index;
        boolean same = index < shown.size() && index < app.chat.size()
                && shown.get(index).id() == app.chat.get(index).id();
        if (index >= shownCount - 1) {
            // Held at the end, it stays there as a swipe of another length takes the reply's place.
            boolean down = follow || atBottom();
            refreshTail();
            if (down && editingId == 0) toEnd = true;
        } else if (editingId != 0 || !same || shown.size() != shownCount || at >= list.getChildCount()) {
            refresh();
        } else {
            boolean down = atBottom();
            closeActions();
            list.removeViewAt(at);
            list.addView(message(shown.get(index), false, false), at, Ui.fill());
            toEnd = down;
        }
    }

    /** Whether the chat keeps the end of a reply in view as it's written. */
    private boolean following() {
        return app.settings.flag(FOLLOW, true);
    }

    /** The views that belong to the rows being thrown away. */
    private void forgetRows() {
        if (!app.writingHere()) {
            if (liveSaved != 0 && toggledThoughts.remove(0L)) toggledThoughts.add(liveSaved);
            liveSaved = 0;
        }
        liveText = null;
        liveBox = null;
        liveShown = null;
        swipeRow = null;
        swipePage = null;
        neighbor = null;
        dragging = false;
        turning = false;
        if (swipeAnim != null) {
            ValueAnimator running = swipeAnim;
            swipeAnim = null;
            running.cancel();
        }
    }

    /** Rows for {@code shown} from {@code from} on, after those already in the list. */
    private void addRows(List<Model.Message> shown, int from) {
        shownCount = shown.size();
        for (int i = from; i < shown.size(); i++) {
            boolean last = i == shown.size() - 1;
            View row = message(shown.get(i), last, false);
            if (row == swipeRow) {
                swipePage = new FrameLayout(getContext());
                swipePage.addView(row, new FrameLayout.LayoutParams(-1, -2));
                list.addView(swipePage, Ui.fill());
            } else {
                list.addView(row, Ui.fill());
            }
        }
        if (shown.isEmpty()) list.addView(emptyChat(), Ui.fill());
    }

    private View emptyChat() {
        Context c = getContext();
        TextView t = Ui.text(c, "No messages yet. Say something to " + app.character.name() + ".",
                Fluff.FONT * 0.9f, Fluff.EM);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(c, 20), Ui.dp(c, 40), Ui.dp(c, 20), 0);
        return t;
    }

    /** Shows the reply in progress without rebuilding the chat; follows it only from the end. */
    void stream() {
        if (!app.writingHere()) return;
        if (liveText == null) {
            refreshTail();
            return;
        }
        showLive(app.liveMessage());
    }

    private void bindLive(Model.Message m, Pieces text, Thoughts box) {
        liveText = text;
        liveBox = box;
        app.liveThoughtsOpen = box.isOpen();
        showLive(m);
    }

    private void showLive(Model.Message m) {
        App.Live live = app.live();
        liveSaved = app.liveId();
        boolean thoughts = !m.thoughts().isEmpty();
        if (thoughts && liveBox.getVisibility() != VISIBLE) {
            liveBox.setVisibility(VISIBLE);
            Anim.fadeIn(liveBox, Anim.FAST);
        } else if (!thoughts) {
            liveBox.setVisibility(GONE);
        }
        liveBox.setState(live.thinking(), m.thoughtTime(), live.heading());
        liveBox.setLive(live.tidy(), live.shownThoughts());
        if (m.text().isEmpty()) {
            if (liveShown == null || !liveShown.isEmpty()) {
                liveShown = List.of();
                liveText.show("*" + m.name() + " is writing...*", false);
            }
            // While it reasons, the header says so: no placeholder under it.
            liveText.setVisibility(thoughts ? GONE : VISIBLE);
        } else if (live.shownText() != liveShown) {
            liveShown = live.shownText();
            liveText.setVisibility(VISIBLE);
            liveText.show(liveShown);
        }
    }

    /** {@code preview}: a swipe being dragged in, which never becomes the swipeable reply itself. */
    private View message(Model.Message m, boolean last, boolean preview) {
        Context c = getContext();
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.TOP);
        if (Fluff.BUBBLES) {
            int side = Ui.dp(c, BUBBLE_SIDE), gap = Ui.dp(c, BUBBLE_GAP), pad = Ui.dp(c, 10);
            row.setBackground(inBubble(c, Ui.box(c, Fluff.lift(m.isUser() ? USER_BUBBLE : BUBBLE), 12)));
            row.setPadding(side + pad, gap + pad, side + pad, gap + pad);
        } else {
            row.setPadding(Ui.dp(c, 10), Ui.dp(c, 12), Ui.dp(c, 10), Ui.dp(c, 12));
            if (m.isUser()) row.setBackgroundColor(Fluff.lift(USER_TINT));
        }
        boolean live = !preview && app.writingHere() && last;
        boolean editing = !live && !preview && m.id() != 0 && m.id() == editingId;

        CharSequence title = m.isSystem() ? TextUtils.concat(m.name(), "  ", Markup.icon(Icon.GHOST)) : m.name();
        TextView name = Ui.oneLine(Ui.bold(Ui.text(c, title, Fluff.CHAT_FONT, Fluff.BODY)));
        name.setAlpha(MESSAGE_META_ALPHA);
        name.setLineSpacing(0, 1);
        Pieces text = new Pieces(c, () -> {
            TextView t = messageText(c);
            t.setTextIsSelectable(false);
            CodeBlock.onCopy(t, this::copy);
            return t;
        });
        if (!live) renderer.text(text, m.text());

        if (app.settings.flag(AVATARS, true)) {
            String avatar = m.isUser() ? app.userAvatar() : app.character.avatar();
            Rect place = avatarBounds(name, text.first());
            LinearLayout.LayoutParams square = new LinearLayout.LayoutParams(place.height(), place.height());
            square.setMargins(0, place.top, Ui.dp(c, 10), 0);
            row.addView(new Avatar(c, avatar, 50), square);
        }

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
        Thoughts box = live || !m.thoughts().isEmpty() ? thoughts(m, live) : null;
        if (box != null) block.addView(box, Ui.margins(c, Ui.fill(), 0, TEXT_GAP, 6, 0));
        block.addView(text, Ui.margins(c, Ui.fill(), 0, TEXT_GAP, 6, 0));
        if (live) bindLive(m, text, box);
        boolean greetings = app.onlyGreeting() && m.swipes().size() > 1;
        if (last && !live && app.lastIsReply() && (app.chat.size() > 1 || greetings)) {
            LinearLayout.LayoutParams lp = Ui.margins(c, Ui.wrap(), 0, 2, -10, -10);
            lp.gravity = Gravity.END;
            block.addView(swipes(m), lp);
            if (!preview) {
                swipeRow = row;
                swipeBack = m.swipeId() > 0;
            }
        }
        row.addView(block, Ui.weight(1));
        return row;
    }

    /** A message's text view; the renderer measures text for views made just like it. */
    private static TextView messageText(Context c) {
        TextView t = Ui.text(c, "", Fluff.CHAT_FONT, Fluff.BODY);
        t.setLineSpacing(0, 1.13f);
        return t;
    }

    /** Fits {@code d} to a bubble, inset from the row's edges: the gaps between bubbles are the row's own. */
    private static Drawable inBubble(Context c, Drawable d) {
        int side = Ui.dp(c, BUBBLE_SIDE), gap = Ui.dp(c, BUBBLE_GAP);
        return new InsetDrawable(d, side, gap, side, gap);
    }

    /** "‹ 2/3 ›" under the last reply: older swipes, and past the newest a new one. */
    private View swipes(Model.Message m) {
        Context c = getContext();
        LinearLayout swipes = Ui.row(c);
        TextView left = swipeButton(Icon.CHEVRON_LEFT, "Previous reply", () -> turn(-1));
        // Kept in place, so the counter and the right arrow don't move between swipes.
        if (m.swipeId() == 0) left.setVisibility(INVISIBLE);
        swipes.addView(left);
        if (m.swipes().size() > 1) {
            TextView counter = Ui.text(c, (m.swipeId() + 1) + "/" + m.swipes().size(), 12, Fluff.BODY);
            counter.setAlpha(SWIPE_ALPHA);
            swipes.addView(counter);
        }
        swipes.addView(swipeButton(Icon.CHEVRON_RIGHT, "Next reply, or a new one", () -> turn(1)));
        return swipes;
    }

    private TextView swipeButton(char glyph, String name, Runnable action) {
        TextView t = Ui.iconButton(getContext(), glyph, 18, name, action);
        int pad = Ui.dp(getContext(), 10);
        t.setPadding(pad, pad, pad, pad);
        Ui.dim(t, SWIPE_ALPHA);
        return t;
    }

    // --- Swiping the last reply ---

    /**
     * The last reply while it can be swiped, and the frame it sits in with the swipe beside it while
     * dragged: like pages, the neighbor follows the finger in from its side.
     */
    private View swipeRow;
    private FrameLayout swipePage;
    private boolean swipeBack;
    /** The swipe beside the reply, and its side: 1 the next (on the right), -1 the previous. */
    private View neighbor;
    private int neighborSide;
    /** Their heights while side by side: the frame goes from one to the other as the drag goes. */
    private int rowHeight, neighborHeight;
    private ValueAnimator swipeAnim;
    /** A swipe was let go onto: everything waits for the chat to show it. */
    private boolean turning;
    /** Whether a touch on the reply may become a swipe, where it began, and whether it has. */
    private boolean dragging;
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
     * A sideways drag on the last reply: it and its neighbor follow the finger, then on release the
     * neighbor settles in (the next swipe from the right, the previous from the left) or both spring
     * back. True once it has taken the touch from the scroll. A touch may arrive here twice
     * (intercept, then touch), so each step must be safe to repeat.
     */
    private boolean swipeGesture(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            float y = e.getY() + getScrollY();
            View page = swipePage;
            dragging = page != null && swipeAnim == null && !turning && !app.writingHere()
                    && y >= page.getTop() && y < page.getBottom() && app.settings.flag(SWIPE, true);
            downX = e.getX();
            downY = e.getY();
            swiping = false;
            velocity.clear();
            velocity.addMovement(e);
            return false;
        }
        if (!dragging) return false;
        velocity.addMovement(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE -> {
                if (!swiping) {
                    int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    float dx = e.getX() - downX;
                    float dy = e.getY() - downY;
                    if (Math.abs(dy) > slop && Math.abs(dy) >= Math.abs(dx)) {
                        dragging = false;
                        return false;
                    }
                    if (Math.abs(dx) <= slop) return false;
                    swiping = true;
                    // From here the reply moves with the finger, without first jumping by the slop.
                    downX += Math.signum(dx) * slop;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                drag(e.getX() - downX);
                return true;
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false;
                if (!swiping) return false;
                swiping = false;
                velocity.computeCurrentVelocity(1000);
                float offset = swipeRow.getTranslationX();
                float fling = velocity.getXVelocity();
                int side = offset < 0 ? 1 : -1;
                boolean far = Math.abs(offset) > getWidth() / 4f
                        || (Math.abs(fling) > Ui.dp(getContext(), FLING) && Math.signum(fling) == Math.signum(offset));
                if (e.getActionMasked() == MotionEvent.ACTION_UP && far && neighbor != null && neighborSide == side) {
                    turn(side);
                } else {
                    settle();
                }
                return true;
            }
            default -> {
                return swiping;
            }
        }
    }

    private void drag(float offset) {
        int side = offset < 0 ? 1 : -1;
        if (side < 0 && !swipeBack) {
            // Nothing older to go back to: the reply resists.
            dropNeighbor();
            offset /= 4;
        } else if (offset != 0) {
            showNeighbor(side);
        }
        place(offset);
    }

    private void place(float offset) {
        swipeRow.setTranslationX(offset);
        if (neighbor == null) return;
        int width = swipePage.getWidth();
        neighbor.setTranslationX(offset + neighborSide * width);
        float progress = Math.min(1, Math.abs(offset) / Math.max(1, width));
        setHeight(swipePage, Math.round(rowHeight + (neighborHeight - rowHeight) * progress));
    }

    private static void setHeight(View v, int height) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp.height == height) return;
        lp.height = height;
        v.setLayoutParams(lp);
    }

    /** Brings in the swipe on {@code side} (the arrows, or a drag let go far enough), then shows it for real. */
    private void turn(int side) {
        if (swipeRow == null || swipeAnim != null || turning) return;
        showNeighbor(side);
        if (neighbor == null) return;
        turning = true;
        animateTo(-side * swipePage.getWidth(), () -> app.swipe(side, this::settle));
    }

    private void settle() {
        turning = false;
        animateTo(0, this::dropNeighbor);
    }

    private void animateTo(float target, Runnable end) {
        ValueAnimator running = swipeAnim;
        swipeAnim = null;
        if (running != null) running.cancel();
        ValueAnimator a = ValueAnimator.ofFloat(swipeRow.getTranslationX(), target);
        a.setDuration(Anim.reduced ? 0 : Anim.SWIPE);
        a.setInterpolator(new DecelerateInterpolator(1.5f));
        a.addUpdateListener(x -> place((Float) x.getAnimatedValue()));
        a.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator x) {
                if (swipeAnim != a) return;
                swipeAnim = null;
                end.run();
            }
        });
        swipeAnim = a;
        a.start();
    }

    private void showNeighbor(int side) {
        if (neighbor != null && neighborSide == side) return;
        dropNeighbor();
        neighbor = neighborRow(side);
        if (neighbor == null) return;
        neighborSide = side;
        int width = swipePage.getWidth();
        neighbor.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        neighborHeight = neighbor.getMeasuredHeight();
        rowHeight = swipeRow.getHeight();
        // Each at its own full height, cut off by the frame while it's shorter.
        setHeight(swipeRow, rowHeight);
        swipePage.addView(neighbor, new FrameLayout.LayoutParams(-1, neighborHeight));
        neighbor.setTranslationX(side * width);
    }

    private void dropNeighbor() {
        if (neighbor == null) return;
        swipePage.removeView(neighbor);
        neighbor = null;
        neighborSide = 0;
        setHeight(swipeRow, ViewGroup.LayoutParams.WRAP_CONTENT);
        setHeight(swipePage, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /**
     * The reply as the swipe on {@code side} shows it: the next one (past the newest, the new one
     * about to be written; a greeting alone wraps around) or the previous one.
     */
    private View neighborRow(int side) {
        Model.Message m = app.chat.get(app.chat.size() - 1);
        int next = m.swipeId() + side;
        if (next < 0) return null;
        if (next < m.swipes().size()) return message(m.withSwipe(next), true, true);
        if (app.onlyGreeting()) return message(m.withSwipe(0), true, true);
        Model.Message writing = new Model.Message(0, m.name(), false, false,
                List.of("*" + m.name() + " is writing...*"), 0, List.of(), List.of());
        return message(writing, true, true);
    }

    /** The message's reasoning, closed at first; a live one is filled as it streams. */
    private Thoughts thoughts(Model.Message m, boolean live) {
        long id = m.id();
        boolean byDefault = app.settings.flag(OPEN_REASONING, false);
        Thoughts box = new Thoughts(getContext(), byDefault != toggledThoughts.contains(id), open -> {
            if (open != byDefault) {
                toggledThoughts.add(id);
            } else {
                toggledThoughts.remove(id);
            }
            if (live) app.liveThoughtsOpen = open;
            // The header stays under the finger: what's below moves, not what's above.
            follow = false;
        }, this::copy);
        if (!live) {
            box.setState(false, m.thoughtTime(), "");
            renderer.thoughts(box.text, m.thoughts());
        }
        return box;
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
     * The ellipsis gives way to the message actions (hide or unhide, branch,
     * copy) until a tap anywhere else; then edit.
     */
    private View mesButtons(Model.Message m) {
        Context c = getContext();
        LinearLayout buttons = Ui.row(c);
        LinearLayout actions = Ui.row(c);
        actions.setVisibility(GONE);
        String hide = m.isSystem() ? "Unhide from the AI" : "Hide from the AI";
        char eye = m.isSystem() ? Icon.EYE_SLASH : Icon.EYE;
        actions.addView(mesButton(eye, hide, () -> app.hideMessage(m.id(), !m.isSystem())));
        actions.addView(mesButton(Icon.CODE_BRANCH, "Branch from here", () -> app.branchChat(m.id())));
        actions.addView(mesButton(Icon.COPY, "Copy", () -> copy(m.text())));
        buttons.addView(actions);
        TextView hint = mesButton(Icon.ELLIPSIS, "More actions", null);
        Ui.clickable(hint, () -> openActions(hint, actions));
        buttons.addView(hint);
        buttons.addView(mesButton(Icon.PENCIL, "Edit", () -> edit(m)));
        // The buttons' padding is their touch area: it overhangs the header instead of growing it.
        buttons.setLayoutParams(Ui.margins(c, Ui.wrap(), 0, -MES_BUTTON_PAD, -MES_BUTTON_PAD, -MES_BUTTON_PAD));
        return buttons;
    }

    private TextView mesButton(char glyph, String name, Runnable onClick) {
        TextView t = Ui.named(Ui.roomy(Ui.icon(getContext(), glyph, 16, Fluff.BODY)), name);
        int pad = Ui.dp(getContext(), MES_BUTTON_PAD);
        t.setPadding(pad, pad, pad, pad);
        Ui.dim(t, MES_BUTTON_ALPHA);
        return Ui.clickable(t, onClick);
    }

    // --- Message actions ---

    /** The open message actions and the ellipsis they replaced; null when none are open. */
    private View openActions;
    private View openHint;

    /** The ellipsis fades out, then the actions fade in. One message at a time. */
    private void openActions(View hint, View actions) {
        // A second tap while the ellipsis fades would close what's still opening.
        if (hint == openHint) return;
        closeActions();
        openHint = hint;
        openActions = actions;
        // Settle its press glow first, or that and the fade pull its alpha both ways.
        hint.setPressed(false);
        hint.getStateListAnimator().jumpToCurrentState();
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
            // Its release brightened it back mid-fade: start the fade-in from nothing.
            hint.setAlpha(0);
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
    /** The edit box on screen, and its cursor and focus as the chat is built again around it (a reply ending). */
    private android.widget.EditText editField;
    private int draftStart, draftEnd;
    private boolean draftFocused;
    /** Messages shown, and the list index of the first one's row. */
    private int shownCount;
    private int firstRow;

    void edit(Model.Message m) {
        if (editingId != 0 && editingId != m.id()) save();
        editingId = m.id();
        draft = m.text();
        editField = null;
        draftStart = draftEnd = draft.length();
        draftFocused = true;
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

    /** Back: cancels an edit, else closes open message actions; false when neither is there. */
    boolean back() {
        if (editingId != 0) {
            cancel();
            return true;
        }
        if (openActions == null) return false;
        closeActions();
        return true;
    }

    private Model.Message editing() {
        for (Model.Message m : app.chat) if (m.id() == editingId) return m;
        return null;
    }

    /** The edit box: grows with its text; opened with the keyboard up and the cursor at the end. */
    private View editor() {
        Context c = getContext();
        android.widget.EditText field = Ui.textPole(c, "", 2);
        field.setTextSize(Fluff.CHAT_FONT);
        field.setBackground(Ui.box(c, Fluff.BLACK50, 5));
        field.setPadding(Ui.dp(c, 5), Ui.dp(c, 5), Ui.dp(c, 5), Ui.dp(c, 5));
        field.setLineSpacing(0, 1.13f);
        field.setText(draft);
        field.addTextChangedListener(Ui.onText(text -> draft = text));
        int start = Math.min(draftStart, field.length()), end = Math.min(draftEnd, field.length());
        field.setSelection(Math.max(0, start), Math.max(0, end));
        // Built again after the keyboard was put away: it stays away.
        if (draftFocused) {
            post(() -> {
                field.requestFocus();
                field.setSelection(Math.max(0, start), Math.max(0, end));
                Ui.showKeyboard(field);
            });
        }
        editField = field;
        return field;
    }

    /** The edit buttons under the text: move, copy and delete on the left; cancel and save on the right. */
    private View editBar(Model.Message m) {
        Context c = getContext();
        LinearLayout bar = Ui.row(c);
        int index = app.chat.indexOf(m);
        bar.addView(editButton(Icon.CHEVRON_UP, index > 0, () -> move(m, true)));
        bar.addView(editButton(Icon.CHEVRON_DOWN, index >= 0 && index < app.chat.size() - 1, () -> move(m, false)));
        bar.addView(editButton(Icon.COPY, true, () -> copy(draft)));
        bar.addView(editButton(Icon.TRASH_CAN, true, () -> Popups.deleteMessage(shell, m, () -> editingId = 0)));
        bar.addView(new View(c), new LinearLayout.LayoutParams(0, 0, 1));
        bar.addView(editButton(Icon.XMARK, true, this::cancel));
        TextView save = Ui.menuButton(c, Icon.CHECK, "Save", this::save);
        save.setBackground(Ui.box(c, Fluff.OK_GREEN70, 5));
        save.setMinHeight(Ui.dp(c, 34));
        bar.addView(save);
        return bar;
    }

    private TextView editButton(char glyph, boolean enabled, Runnable action) {
        Context c = getContext();
        TextView t = Ui.icon(c, glyph, Fluff.FONT, Fluff.BODY);
        t.setBackground(Ui.box(c, Fluff.BLUR_TINT, 5));
        int size = Ui.dp(c, 34);
        if (enabled) Ui.dim(t, 0.7f);
        else t.setAlpha(0.25f);
        t.setLayoutParams(Ui.margins(c, new LinearLayout.LayoutParams(size, size), 0, 0, 5, 0));
        return enabled ? Ui.clickable(t, action) : t;
    }

    private void copy(String text) {
        Ui.copy(getContext(), text);
        shell.info("Copied.");
    }

    // --- Welcome panel: recent chats ---

    private static final String RECENT = App.RECENT;
    private static final int DEFAULT_MAX = App.RECENT_MAX;
    private static final int DEFAULT_COLLAPSED = 3;
    /** Whether the hidden recent chats are shown (until the next start). */
    private boolean expanded;
    private LinearLayout recentList;

    /**
     * The welcome panel, then the welcome prompt: the app and its version, the latest chats of
     * any character (pinned ones first), and how to start.
     */
    private View welcome() {
        Context c = getContext();
        LinearLayout page = Ui.column(c);
        LinearLayout panel = Ui.column(c);
        panel.setBackground(Ui.box(c, Fluff.BOT_MES, 10));
        panel.setPadding(Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10));
        boolean hidden = app.settings.flag(RECENT + "hidden", false);

        LinearLayout title = Ui.row(c);
        title.addView(new Logo(c, 30), Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));
        TextView name = Ui.bold(Ui.body(c, "LeanTavern"));
        name.setTextSize(Fluff.FONT * 1.3f);
        title.addView(name, Ui.margins(c, Ui.wrap(), 0, 0, 6, 0));
        title.addView(Ui.text(c, version(), Fluff.FONT * 0.8f, Fluff.EM), Ui.weight(1));
        if (!app.characters.isEmpty()) title.addView(headerButton(Icon.SEARCH, "Search chats", () -> ChatSearch.everyone(shell)));
        if (hidden) {
            title.addView(headerButton(Icon.CIRCLE_CHEVRON_DOWN, "Show recent chats", () -> setRecentHidden(false)));
        } else {
            title.addView(headerButton(Icon.GEAR, "Recent chats settings", this::recentSettings));
            title.addView(headerButton(Icon.CIRCLE_XMARK, "Hide recent chats", () -> setRecentHidden(true)));
        }
        panel.addView(title, Ui.fill());

        if (!hidden) {
            TextView heading = Ui.bold(Ui.body(c, "Recent Chats"));
            heading.setTextSize(Fluff.FONT * 1.15f);
            panel.addView(heading, Ui.margins(c, Ui.fill(), 0, 8, 0, 5));
        }
        if (!hidden) {
            recentList = Ui.column(c);
            panel.addView(recentList, Ui.fill());
            // Kept fresh while a chat is open: shown at once, redrawn only when they change.
            if (app.recent != null) showRecent(app.recent);
            loadRecent();
        }
        page.addView(panel, Ui.margins(c, Ui.fill(), 10, 10, 10, 5));
        boolean hasApi = app.hasApi();
        if (!hasApi || app.characters.isEmpty()) page.addView(gettingStarted(hasApi), Ui.fill());
        return page;
    }

    /** The welcome prompt as a checklist, until there's an API and a character. */
    private View gettingStarted(boolean hasApi) {
        Context c = getContext();
        LinearLayout block = Ui.column(c);
        block.setPadding(Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10));
        TextView how = Ui.bold(Ui.body(c, "Getting started"));
        how.setTextSize(Fluff.FONT * 1.1f);
        block.addView(how, Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        block.addView(step(1, "Connect to an API", "Any OpenAI-compatible server", hasApi, Shell.Drawer.API),
                Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        block.addView(step(2, "Pick a character", "Create one, or import a card", !app.characters.isEmpty(),
                Shell.Drawer.CHARACTERS), Ui.fill());
        LinearLayout privacy = Ui.row(c);
        privacy.setGravity(Gravity.TOP);
        TextView shield = Ui.icon(c, Icon.SHIELD_HALVED, Fluff.FONT, Fluff.QUOTE);
        privacy.addView(shield, Ui.margins(c, Ui.wrap(), 0, 2, 10, 0));
        privacy.addView(Ui.text(c, "Stays on this device, encrypted. Only your API sees chats.", Fluff.FONT * 0.85f, Fluff.EM), Ui.weight(1));
        block.addView(privacy, Ui.margins(c, Ui.fill(), 0, 14, 0, 0));
        return block;
    }

    /** A tappable checklist row that opens the drawer where the step is done. */
    private View step(int n, String label, String hint, boolean done, Shell.Drawer drawer) {
        Context c = getContext();
        LinearLayout row = Ui.row(c);
        row.setBackground(Ui.box(c, Fluff.BLACK30, 10));
        row.setPadding(Ui.dp(c, 10), Ui.dp(c, 8), Ui.dp(c, 10), Ui.dp(c, 8));
        int size = Ui.dp(c, 24);
        TextView mark;
        if (done) {
            mark = Ui.icon(c, Icon.CIRCLE_CHECK, 20, Fluff.OK_GREEN70 | 0xFF000000);
        } else {
            mark = Ui.bold(Ui.text(c, String.valueOf(n), Fluff.FONT * 0.85f, Fluff.BODY));
            mark.setGravity(Gravity.CENTER);
            GradientDrawable ring = new GradientDrawable();
            ring.setShape(GradientDrawable.OVAL);
            ring.setStroke(Ui.dp(c, 1.5f), Fluff.EM);
            mark.setBackground(ring);
        }
        row.addView(mark, Ui.margins(c, new LinearLayout.LayoutParams(size, size), 0, 0, 10, 0));
        LinearLayout texts = Ui.column(c);
        TextView title = Ui.body(c, label);
        if (done) title.setAlpha(0.6f);
        texts.addView(title);
        texts.addView(Ui.text(c, hint, Fluff.FONT * 0.8f, Fluff.EM), Ui.margins(c, Ui.fill(), 0, 2, 0, 0));
        row.addView(texts, Ui.weight(1));
        TextView go = Ui.icon(c, drawer.icon, 18, Fluff.BODY);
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

    private TextView headerButton(char glyph, String name, Runnable action) {
        TextView t = Ui.named(Ui.dim(Ui.roomy(Ui.icon(getContext(), glyph, 18, Fluff.BODY)), 0.7f), name);
        t.setPadding(Ui.dp(getContext(), 6), Ui.dp(getContext(), 4), Ui.dp(getContext(), 6), Ui.dp(getContext(), 4));
        return Ui.clickable(t, action);
    }

    private void loadRecent() {
        if (app.characters.isEmpty()) {
            showRecent(List.of());
            return;
        }
        app.recentChats(chats -> {
            if (chats.equals(app.recent)) return;
            showRecent(chats);
        });
    }

    void showRecent(List<Model.Chat> chats) {
        app.recent = chats;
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
            none.addView(Ui.icon(c, Icon.COMMENT_DOTS, Fluff.FONT, Fluff.BODY), Ui.margins(c, Ui.wrap(), 0, 0, 5, 0));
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
        TextView more = Ui.toolButton(c, Icon.CHEVRON_DOWN, "More chats", null);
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

    /** A recent chat: avatar, "Character – chat" with its menu, the last message, then counts. */
    private View recentChat(Model.Chat chat, boolean pinned) {
        Context c = getContext();
        Model.Summary who = summary(chat.characterId());
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.TOP);
        row.setBackground(Ui.box(c, Fluff.BLACK30, 10));
        row.setPadding(Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 2), Ui.dp(c, 8));
        row.addView(new Avatar(c, who.avatar(), 50), Ui.margins(c, Ui.wrap(), 0, 2, 10, 0));

        LinearLayout info = Ui.column(c);
        LinearLayout head = Ui.row(c);
        CharSequence title = TextUtils.concat(Markup.bold(who.name()), " – ", chat.title());
        head.addView(Ui.oneLine(Ui.body(c, title)), Ui.weight(1));
        if (app.replyingIn(chat.id())) head.addView(replyingMark(c), Ui.margins(c, Ui.wrap(), 6, 2, 0, 0));
        TextView more = Ui.named(Ui.roomy(Ui.icon(c, Icon.ELLIPSIS, 16, Fluff.BODY)), "Chat actions");
        Ui.dim(more, 0.5f);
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

        TextView last = Ui.text(c, excerpt(app, chat, who.name()), Fluff.FONT * 0.85f, Fluff.BODY);
        last.setMaxLines(2);
        last.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(last, Ui.margins(c, Ui.fill(), 0, 2, 8, 0));

        CharSequence stats = TextUtils.concat(Markup.icon(Icon.COMMENT), " ", String.valueOf(chat.messages()),
                "   ", size(chat.size()));
        TextView meta = Ui.text(c, stats, Fluff.FONT * 0.75f, Fluff.EM);
        if (pinned) {
            meta.setText(TextUtils.concat(Markup.icon(Icon.THUMBTACK), " Pinned   ", stats));
        }
        info.addView(meta, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        row.addView(info, Ui.weight(1));
        return Ui.clickable(row, () -> app.openChat(chat.characterId(), chat.id()));
    }

    /**
     * A chat card's last message as one paragraph, so line breaks and code fences don't spend the
     * lines it gets; or what stands in for it while {@code who} writes a reply, or when there's none.
     */
    static CharSequence excerpt(App app, Model.Chat chat, String who) {
        String text = chat.last().strip().replaceAll("\\s+", " ");
        if (app.replyingIn(chat.id())) text = "*" + who + " is writing...*";
        else if (text.isEmpty()) text = chat.messages() == 0 ? "*No messages yet.*" : "*Empty message.*";
        return Markup.format(text);
    }

    /** Marks a chat card whose chat a reply is being written to. */
    static TextView replyingMark(Context c) {
        return Ui.named(Ui.icon(c, Icon.COMMENT_DOTS, 14, Fluff.UNDERLINE), "Replying");
    }

    /** A reply started or ended somewhere: the recent chats show which are being written to. */
    void repliesChanged() {
        if (app.character != null || app.recent == null) return;
        showRecent(app.recent);
        loadRecent();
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
        return app.pinnedChats();
    }

    private int setting(String name, int def) {
        return app.recentSetting(name, def);
    }

    private void setRecentHidden(boolean hidden) {
        app.settings.put(RECENT + "hidden", hidden);
        refresh();
    }

    /** "Recent Chats Settings": how many to list, and how many before "show more". */
    private void recentSettings() {
        Popups.fields(shell, "Recent Chats Settings", List.of("Max recent chats", "Collapsed recent chats"),
                List.of(String.valueOf(setting("max", DEFAULT_MAX)), String.valueOf(setting("collapsed", DEFAULT_COLLAPSED))),
                android.text.InputType.TYPE_CLASS_NUMBER, v -> {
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

    /** Bytes as a short file size. */
    private static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.2f KB", bytes / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024));
    }
}
