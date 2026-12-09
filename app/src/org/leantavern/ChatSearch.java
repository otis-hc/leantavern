package org.leantavern;

import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Arrays;
import java.util.List;

/** Finding chats by their name, their character's, or the words in their messages. */
final class ChatSearch {
    /** Typing pauses this long before a search runs. */
    private static final long WAIT_MS = 300;

    private ChatSearch() {}

    /** "Search Chats": every character's chats. */
    static void everyone(Shell shell) {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        LinearLayout list = Ui.column(c);
        body.addView(field(shell, 0, list, () -> {}), Ui.margins(c, Ui.fill(), 0, 0, 0, 4));
        body.addView(list, Ui.fill());
        shell.root.show(Popups.frame(shell, "Search Chats", body), true);
    }

    /**
     * A field that fills {@code list} with the chats of {@code characterId} (0: everyone's) its words
     * find; {@code idle} fills it again once the field is empty.
     */
    static EditText field(Shell shell, long characterId, LinearLayout list, Runnable idle) {
        var c = shell.c;
        EditText field = Ui.textPole(c, "Search by name or words in the chat", 1);
        field.setImeOptions(field.getImeOptions() | EditorInfo.IME_ACTION_SEARCH);
        // Results of a search typed over before they came are dropped.
        int[] latest = {0};
        Runnable search = () -> {
            String query = field.getText().toString().trim();
            int asked = ++latest[0];
            if (query.isEmpty()) {
                list.removeAllViews();
                idle.run();
                return;
            }
            List<String> words = Arrays.asList(lower(query).split("\\s+"));
            shell.app.searchChats(query, characterId, found -> {
                if (asked != latest[0]) return;
                list.removeAllViews();
                if (found.isEmpty()) {
                    TextView none = Ui.text(c, "No chats found.", Fluff.FONT * 0.9f, Fluff.EM);
                    none.setGravity(Gravity.CENTER);
                    list.addView(none, Ui.margins(c, Ui.fill(), 0, 10, 0, 10));
                }
                for (Model.Found f : found) {
                    list.addView(entry(shell, f, words, characterId == 0), Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
                }
            });
        };
        field.addTextChangedListener(Ui.onText(t -> {
            field.removeCallbacks(search);
            field.postDelayed(search, WAIT_MS);
        }));
        return field;
    }

    /** A chat found: who and which chat, how many messages matched, and the newest one around the match. */
    private static View entry(Shell shell, Model.Found found, List<String> words, boolean everyone) {
        var c = shell.c;
        Model.Chat chat = found.chat();
        Model.Summary who = null;
        for (Model.Summary s : shell.app.characters) if (s.id() == chat.characterId()) who = s;
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.TOP);
        row.setBackground(Ui.box(c, chat.id() == shell.app.chatId ? Fluff.WHITE30 : Fluff.BLACK30, 10));
        row.setPadding(Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 8), Ui.dp(c, 6));
        if (everyone && who != null) row.addView(new Avatar(c, who.avatar(), 40), Ui.margins(c, Ui.wrap(), 0, 2, 8, 0));

        LinearLayout info = Ui.column(c);
        LinearLayout head = Ui.row(c);
        CharSequence title = everyone && who != null
                ? TextUtils.concat(Markup.bold(who.name()), " – ", chat.title())
                : Markup.bold(chat.title());
        head.addView(Ui.oneLine(Ui.body(c, highlight(title, words))), Ui.weight(1));
        if (found.hits() > 0) {
            String hits = found.hits() + (found.hits() == 1 ? " match" : " matches");
            head.addView(Ui.small(c, hits), Ui.margins(c, Ui.wrap(), 6, 0, 0, 0));
        }
        info.addView(head, Ui.fill());
        String text = found.snippet().isEmpty() ? chat.last().strip().replaceAll("\\s+", " ") : found.snippet();
        if (!text.isEmpty()) {
            TextView snippet = Ui.text(c, highlight(text, words), Fluff.FONT * 0.85f, Fluff.EM);
            snippet.setMaxLines(3);
            snippet.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(snippet, Ui.margins(c, Ui.fill(), 0, 2, 0, 0));
        }
        row.addView(info, Ui.weight(1));
        return Ui.clickable(row, () -> {
            shell.root.dismiss();
            shell.app.openChatAt(chat.id(), found.messageId(), found.after());
        });
    }

    /** {@code text} with each of {@code words} in it marked, found as the core finds them. */
    private static CharSequence highlight(CharSequence text, List<String> words) {
        SpannableString s = new SpannableString(text);
        String lower = lower(text.toString());
        // Lowercasing changed a length: the places wouldn't line up.
        if (lower.length() != text.length()) return s;
        for (String w : words) {
            if (w.isEmpty()) continue;
            for (int at = lower.indexOf(w); at >= 0; at = lower.indexOf(w, at + w.length())) {
                s.setSpan(new ForegroundColorSpan(Fluff.QUOTE), at, at + w.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                s.setSpan(new TypefaceSpan(Fluff.font(true, false)), at, at + w.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return s;
    }

    /** A code point at a time, like the core: a word lowercases the same alone as inside a text. */
    private static String lower(String text) {
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints().forEach(cp -> out.appendCodePoint(Character.toLowerCase(cp)));
        return out.toString();
    }
}
