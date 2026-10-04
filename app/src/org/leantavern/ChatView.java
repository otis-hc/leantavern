package org.leantavern;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** {@code #chat}: the message log, in SillyTavern's flat style. */
final class ChatView extends ScrollView {

    private final Shell shell;
    private final App app;
    private final LinearLayout list;
    /** The last message's text, which streaming rewrites in place. */
    private TextView lastText;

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
        refresh();
    }

    void refresh() {
        list.removeAllViews();
        lastText = null;
        if (app.character == null) {
            list.addView(welcome(), Ui.fill());
            return;
        }
        List<Model.Message> shown = app.visible();
        for (int i = 0; i < shown.size(); i++) {
            list.addView(message(shown.get(i), i == shown.size() - 1), Ui.fill());
        }
        post(() -> fullScroll(FOCUS_DOWN));
    }

    /** Shows the reply in progress without rebuilding the chat. */
    void stream() {
        List<Model.Message> shown = app.visible();
        if (lastText == null || shown.isEmpty()) {
            refresh();
            return;
        }
        lastText.setText(Markup.format(shown.get(shown.size() - 1).text()));
        post(() -> fullScroll(FOCUS_DOWN));
    }

    private View message(Model.Message m, boolean last) {
        Context c = getContext();
        FrameLayout frame = new FrameLayout(c);
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.TOP);
        row.setPadding(Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10), 0);
        String avatar = m.isUser() ? app.userAvatar : app.character.avatar();
        boolean live = app.generating != null && last;
        row.addView(new Avatar(c, avatar, 50), Ui.margins(c, Ui.wrap(), 0, 0, 10, 0));

        LinearLayout block = Ui.column(c);
        LinearLayout header = Ui.row(c);
        header.setGravity(Gravity.BOTTOM);
        TextView name = Ui.oneLine(Ui.bold(Ui.body(c, m.name())));
        header.addView(name, Ui.weight(1));
        if (!live && m.id() != 0) {
            header.addView(mesButton(Icon.TRASH, () -> Popups.confirm(shell, "Delete this message?", "Delete",
                    () -> app.deleteMessage(m.id()))), Ui.margins(c, Ui.wrap(), 0, 0, 8, 0));
            header.addView(mesButton(Icon.PENCIL, () -> Popups.text(shell, "Edit message", m.text(), 6,
                    text -> app.editMessage(m.id(), text))));
        }
        block.addView(header, Ui.fill());

        TextView text = Ui.body(c, Markup.format(m.text()));
        if (last) lastText = text;
        text.setLineSpacing(0, 1.13f);
        text.setTextIsSelectable(false);
        boolean swipeable = last && !m.isUser() && !live && app.chat.size() > 1;
        block.addView(text, Ui.margins(c, Ui.fill(), 0, 5, 20, swipeable ? 18 : 0));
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

    private TextView mesButton(char glyph, Runnable onClick) {
        TextView t = Ui.icon(getContext(), glyph, 16, St.BODY);
        t.setAlpha(0.3f);
        return Ui.clickable(t, onClick);
    }

    private View welcome() {
        Context c = getContext();
        LinearLayout col = Ui.column(c);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(Ui.dp(c, 20), Ui.dp(c, 40), Ui.dp(c, 20), Ui.dp(c, 20));
        TextView title = Ui.h3(c, "LeanTavern");
        title.setTextSize(28);
        col.addView(title);
        TextView sub = Ui.text(c, "SillyTavern, native on your phone.", St.FONT, St.EM);
        col.addView(sub, Ui.margins(c, Ui.wrap(), 0, 4, 0, 24));
        col.addView(hint(Icon.PLUG, "Connect to an API in the plug panel."));
        col.addView(hint(Icon.ADDRESS_CARD, "Pick or create a character in the card panel."));
        col.addView(hint(Icon.FACE_SMILE, "Set your persona name in the smiley panel."));
        return col;
    }

    private View hint(char glyph, String text) {
        Context c = getContext();
        LinearLayout r = Ui.row(c);
        r.setPadding(0, Ui.dp(c, 6), 0, Ui.dp(c, 6));
        TextView icon = Ui.icon(c, glyph, 18, St.BODY);
        icon.setAlpha(0.6f);
        r.addView(icon, Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 28), -2), 0, 0, 10, 0));
        r.addView(Ui.body(c, text), Ui.weight(1));
        return r;
    }
}
