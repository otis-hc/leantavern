package org.leantavern;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.function.Function;

/**
 * The main screen: the top bar of drawer icons, the chat with the send
 * form under it, and one drawer at a time opened over them.
 */
final class Shell {
    static final String ENTER_SENDS = "chat.enter_sends";

    /** The top bar, left to right. */
    enum Drawer {
        AI_CONFIG(Icon.SLIDERS, "AI Response Configuration", AiConfigPanel::new),
        API(Icon.PLUG_EXCLAMATION, "API Connection", ApiPanel::new),
        FORMATTING(Icon.FONT, "AI Response Formatting", s -> new PlannedPanel(s, "AI Response Formatting",
                "Context and instruct templates for Text Completion APIs. Chat Completion works without them.")),
        WORLD_INFO(Icon.BOOK_ATLAS, "Worlds/Lorebooks", WorldInfoPanel::new),
        USER_SETTINGS(Icon.USER_GEAR, "User Settings", UserSettingsPanel::new),
        IMAGES(Icon.PANORAMA, "Image Generation", ImagesPanel::new),
        EXTENSIONS(Icon.CUBES, "Extensions", ExtensionsPanel::new),
        PERSONA(Icon.FACE_SMILE, "Persona Management", PersonaPanel::new),
        CHARACTERS(Icon.ADDRESS_CARD, "Characters", CharactersPanel::new);

        final char icon;
        final String title;
        final Function<Shell, Panel> make;

        /** Unbuilt features keep their place in the bar, dimmer than the rest. */
        float idleAlpha() {
            return this == FORMATTING ? 0.12f : 0.45f;
        }

        Drawer(char icon, String title, Function<Shell, Panel> make) {
            this.icon = icon;
            this.title = title;
            this.make = make;
        }
    }

    /** A drawer's content. */
    interface Panel {
        View view();

        /** The drawer was opened: a chance to catch up with what changed while it was closed. */
        default void shown() {}

        /** Fill the screen's height instead of only what the content needs. */
        default boolean fullHeight() {
            return false;
        }
    }

    /** toastr's timings, stretched for longer messages at a slow reading pace. */
    private static final long TOAST_MS = 4000;
    private static final long TOAST_MAX_MS = 15000;
    private static final long TOAST_MS_PER_CHAR = 60;
    private static final long TOAST_FADE_MS = 250;
    private static final int MAX_TOASTS = 3;

    final Context c;
    final App app;
    /** Shows the replies that started or ended in the chat history, while it's open. */
    Runnable onChatsShown = () -> {};
    final Overlay root;
    private final TextView[] icons = new TextView[Drawer.values().length];
    final Panel[] panels = new Panel[Drawer.values().length];
    private final FrameLayout drawerLayer;
    private FrameLayout drawerFrame;
    final ChatView chat;
    private final EditText input;
    private TextView sendButton;
    private View form;
    private final LinearLayout toasts;
    private Drawer open;
    private long shownCharacter;

    Shell(Context c, App app) {
        this.c = c;
        this.app = app;
        Fluff.loadFonts(c);
        Anim.reduced = app.settings.flag("reduced_motion", false);
        Furry.on = app.settings.flag(Furry.SETTING, false);
        Fluff.apply(app.settings);
        root = new Overlay(c);
        root.setBackgroundColor(Fluff.BLUR_TINT);

        LinearLayout page = Ui.column(c);
        page.addView(topBar(), new LinearLayout.LayoutParams(-1, Ui.dp(c, Fluff.TOP_BAR)));
        LinearLayout sheld = Ui.column(c);
        chat = new ChatView(this);
        FrameLayout chatFrame = new FrameLayout(c);
        chatFrame.addView(chat, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams jumpAt = (FrameLayout.LayoutParams) chat.jump.getLayoutParams();
        jumpAt.gravity = Gravity.BOTTOM | Gravity.END;
        jumpAt.setMargins(0, 0, Ui.dp(c, 12), Ui.dp(c, 12));
        chatFrame.addView(chat.jump, jumpAt);
        // Drawers open over the chat only, ending where the send form starts.
        drawerLayer = new FrameLayout(c);
        chatFrame.addView(drawerLayer, new FrameLayout.LayoutParams(-1, -1));
        sheld.addView(chatFrame, new LinearLayout.LayoutParams(-1, 0, 1));
        input = Ui.textPole(c, "", 1);
        form = sendForm();
        form.setVisibility(app.character != null ? View.VISIBLE : View.GONE);
        // Built again (Fluff mode, a recreated activity) while connected or replying: show that, not the defaults.
        updateHint();
        updateApiIcon();
        updateSendButton();
        sheld.addView(form, Ui.margins(c, Ui.fill(), 0, 1, 0, 0));
        page.addView(sheld, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));

        toasts = Ui.column(c);
        root.addView(toasts, Ui.margins(c, Ui.frame(-1, -2, Gravity.TOP), 10, Fluff.TOP_BAR + 8, 10, 0));
        root.pin(toasts);

        app.onChat = this::chatChanged;
        app.onCharacters = this::charactersChanged;
        app.onStream = chat::stream;
        app.onReplies = () -> {
            chat.repliesChanged();
            onChatsShown.run();
        };
        app.onMessage = chat::messageChanged;
        app.onTail = () -> {
            chat.refreshTail();
            updateSendButton();
        };
        app.onPersonas = () -> {
            if (panels[Drawer.PERSONA.ordinal()] instanceof PersonaPanel p) p.refresh();
        };
        app.onPreset = this::refreshAiConfig;
        app.onLorebooks = () -> {
            if (panels[Drawer.WORLD_INFO.ordinal()] instanceof WorldInfoPanel p) p.refresh();
        };
        app.onConnection = () -> {
            updateHint();
            updateApiIcon();
            if (panels[Drawer.API.ordinal()] instanceof ApiPanel p) p.refresh();
        };
        app.onError = this::error;
        app.onInfo = this::info;
        app.onWarning = this::warning;
        app.onChoosePersona = (options, pick) -> {
            LinearLayout list = Ui.column(c);
            for (Model.Persona p : options) {
                list.addView(Ui.menuButton(c, Icon.FACE_SMILE, p.name(), () -> {
                    root.dismiss();
                    pick.accept(p.id());
                }), Ui.margins(c, Ui.fill(), 0, 3, 0, 3));
            }
            root.show(Popups.frame(this, "Choose a persona", list), false);
        };
    }

    View view() {
        return root;
    }

    // --- Top bar and drawers ---

    private View topBar() {
        LinearLayout bar = Ui.row(c);
        bar.setBackgroundColor(Fluff.BLUR_TINT);
        for (Drawer d : Drawer.values()) {
            TextView icon = Ui.named(Ui.icon(c, d.icon, 29, Fluff.BODY), d.title);
            Ui.dim(icon, d.idleAlpha());
            icon.setShadowLayer(Ui.dp(c, 2), 0, 0, Fluff.SHADOW);
            Ui.clickable(icon, () -> toggle(d));
            icons[d.ordinal()] = icon;
            bar.addView(icon, new LinearLayout.LayoutParams(0, -1, 1));
        }
        return bar;
    }

    void toggle(Drawer d) {
        if (open == d) {
            close();
        } else {
            show(d);
        }
    }

    void show(Drawer d) {
        close();
        open = d;
        icons[d.ordinal()].setActivated(true);
        Panel panel = panels[d.ordinal()];
        if (panel == null) {
            panel = panels[d.ordinal()] = d.make.apply(this);
        } else {
            panel.shown();
        }
        FrameLayout frame = new FrameLayout(c);
        GradientDrawable bg = Ui.box(c, Fluff.BLUR_TINT, 0);
        float r = Ui.dp(c, 20);
        bg.setCornerRadii(new float[] {0, 0, 0, 0, r, r, r, r});
        frame.setBackground(bg);
        frame.setPadding(Ui.dp(c, 12), Ui.dp(c, 5), Ui.dp(c, 12), Ui.dp(c, 10));
        View v = panel.view();
        if (v.getParent() instanceof FrameLayout old) old.removeView(v);
        frame.addView(v, new FrameLayout.LayoutParams(-1, -1));
        frame.setClickable(true);
        // Only as tall as the content, up to the screen (fit-content with a max-height).
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, panel.fullHeight() ? -1 : -2);
        lp.bottomMargin = Ui.dp(c, 10);
        drawerLayer.addView(frame, lp);
        drawerFrame = frame;
        Anim.grow(frame, drawerLayer.getWidth(), drawerLayer.getHeight() - lp.bottomMargin, Anim.DRAWER);
    }

    void close() {
        if (open == null) return;
        icons[open.ordinal()].setActivated(false);
        FrameLayout frame = drawerFrame;
        Anim.shrink(frame, Anim.DRAWER, () -> drawerLayer.removeView(frame));
        drawerFrame = null;
        open = null;
        // The welcome checklist follows what was set up in the drawer.
        if (app.character == null) chat.refresh();
    }

    /** Back closes what's on top; false when there was nothing to close. */
    boolean back() {
        if (root.isShowing()) {
            root.dismiss();
            return true;
        }
        if (open != null) {
            close();
            return true;
        }
        if (chat.back()) return true;
        if (app.character != null) {
            app.closeChat();
            return true;
        }
        return false;
    }

    // --- Send form ---

    private View sendForm() {
        LinearLayout form = Ui.row(c);
        GradientDrawable bg = Ui.box(c, Fluff.BLUR_TINT, 0);
        float r = Ui.dp(c, 10);
        bg.setCornerRadii(new float[] {0, 0, 0, 0, r, r, r, r});
        form.setBackground(bg);
        form.setGravity(Gravity.CENTER_VERTICAL);

        TextView options = Ui.named(formButton(Icon.BARS, this::options), "Chat options");
        form.addView(options, new LinearLayout.LayoutParams(Ui.dp(c, Fluff.FORM_BLOCK), Ui.dp(c, Fluff.FORM_BLOCK)));

        input.setBackground(null);
        input.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMaxLines(6);
        input.setHorizontallyScrolling(false);
        enterSends(app.settings.flag(ENTER_SENDS, false));
        input.setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6));
        form.addView(input, Ui.weight(1));
        input.setText(app.draft);
        input.addTextChangedListener(Ui.onText(app::setDraft));

        sendButton = formButton(Icon.PAPER_PLANE, () -> {
            if (app.writingHere()) {
                app.stop();
            } else if (!app.coolingDown()) {
                send();
            }
        });
        Ui.named(sendButton, "Send");
        form.addView(sendButton, new LinearLayout.LayoutParams(Ui.dp(c, Fluff.FORM_BLOCK), Ui.dp(c, Fluff.FORM_BLOCK)));
        return form;
    }

    /**
     * Off, Enter makes a new line and only the paper plane sends. On, Enter sends and the keyboard
     * shows a send key; Shift+Enter on a hardware keyboard still makes a new line.
     */
    void enterSends(boolean on) {
        int type = android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
        // Raw: the field stays multi-line (wrapping, pasted lines) while the keyboard is told it isn't.
        input.setRawInputType(on ? type : type | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        int flags = input.getImeOptions() & ~EditorInfo.IME_MASK_ACTION;
        input.setImeOptions(flags | (on ? EditorInfo.IME_ACTION_SEND : EditorInfo.IME_ACTION_UNSPECIFIED));
        // A hardware Enter comes here only without modifiers, down then up: one send.
        input.setOnEditorActionListener(!on ? null : (v, action, event) -> {
            boolean enter = event != null && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER);
            if (action != EditorInfo.IME_ACTION_SEND && !enter) return false;
            boolean once = !enter || event.getAction() == KeyEvent.ACTION_DOWN;
            if (once && !app.writingHere() && !app.coolingDown()) send();
            return true;
        });
    }

    /** Whether a screen point is on the send form, whose buttons keep the keyboard up while chatting. */
    boolean inSendForm(int x, int y) {
        android.graphics.Rect r = new android.graphics.Rect();
        return form.getGlobalVisibleRect(r) && r.contains(x, y);
    }

    private TextView formButton(char glyph, Runnable onClick) {
        return Ui.clickable(Ui.dim(Ui.icon(c, glyph, 26, Fluff.BODY), 0.6f), onClick);
    }

    /** Adds {@code text} to the message being written, on a line of its own. */
    void insert(String text) {
        String now = input.getText().toString();
        String joined = now.isBlank() ? text : now.stripTrailing() + "\n" + text;
        input.setText(joined);
        input.setSelection(joined.length());
    }

    private void send() {
        String text = input.getText().toString().trim();
        input.setText("");
        app.send(text);
    }

    private void updateHint() {
        input.setHint(app.connected ? "Type a message..." : "Connect to an API first");
    }

    /** The burger menu over the send form. */
    void options() {
        LinearLayout menu = Ui.column(c);
        menu.setBackground(Ui.box(c, Fluff.BLUR_TINT, 10));
        menu.setPadding(Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2));
        option(menu, Icon.COMMENTS, "Start new chat", app::newChat);
        option(menu, Icon.XMARK, "Close chat", app::closeChat);
        option(menu, Icon.ADDRESS_BOOK, "Manage chat files", () -> Popups.chatHistory(this));
        if (app.parentChat != 0) {
            long parent = app.parentChat;
            option(menu, Icon.LEFT_LONG, "Back to parent chat", () -> app.openChat(parent));
        }
        option(menu, Icon.TRASH, "Delete last message", () -> {
            if (!app.chat.isEmpty()) Popups.deleteMessage(this, app.chat.get(app.chat.size() - 1), () -> {});
        });
        option(menu, Icon.REPEAT, "Regenerate", app::regenerate);
        option(menu, Icon.ARROW_RIGHT, "Continue", app::continueReply);
        if (app.settings.flag(Dice.ENABLED, false)) {
            option(menu, Icon.DICE_D20, "Roll " + Dice.name(app.settings), () -> Dice.show(this));
        }
        boolean manyProfiles = app.profiles().length() > 1;
        if (manyProfiles || !App.savedModels(app.profile()).isEmpty()) {
            option(menu, Icon.PLUG, manyProfiles ? app.profile().optString("name")
                    : modelName(app.profile().optString("model")), this::switchConnection);
        }
        // Just above the send form, which grows with the text in it.
        int above = Math.max(form.getHeight(), Ui.dp(c, Fluff.FORM_BLOCK)) + Ui.dp(c, 2);
        root.showAt(menu, Gravity.START | Gravity.BOTTOM, Ui.dp(c, 2), above);
    }

    /**
     * Each connection's saved models, and the model it's set to, to switch without opening API
     * Connections. Grouped under the connections' names when there's more than one.
     */
    void switchConnection() {
        LinearLayout list = Ui.column(c);
        org.json.JSONArray all = app.profiles();
        for (int i = 0; i < all.length(); i++) {
            org.json.JSONObject p = all.optJSONObject(i);
            if (all.length() > 1) list.addView(Ui.h4(c, p.optString("name")), Ui.margins(c, Ui.fill(), 2, i == 0 ? 0 : 6, 0, 0));
            String set = p.optString("model").trim();
            List<String> models = App.savedModels(p);
            if (!models.contains(set)) models.add(0, set);
            for (String m : models) {
                boolean current = p == app.profile() && m.equals(set);
                TextView item = Ui.oneLine(Ui.menuButton(c, (char) 0, modelName(m), () -> {
                    root.dismiss();
                    if (!current) app.useModel(p, m);
                }));
                item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                item.setPadding(Ui.dp(c, 10), Ui.dp(c, 6), Ui.dp(c, 10), Ui.dp(c, 6));
                if (current) {
                    item.setBackground(Ui.chosenBox(c));
                    item.setTextColor(Fluff.GOLDEN);
                }
                list.addView(item, Ui.margins(c, Ui.fill(), 0, 3, 0, 3));
            }
        }
        root.show(Popups.frame(this, "Switch model", list), true);
    }

    private static String modelName(String model) {
        return model.isBlank() ? "Server's default model" : model.trim();
    }

    private void option(LinearLayout menu, char glyph, String label, Runnable action) {
        LinearLayout item = Ui.menuItem(c, glyph, label, () -> {
            root.dismiss();
            action.run();
        });
        menu.addView(Ui.dim(item, 0.8f), Ui.fill());
    }

    // --- Updates ---

    private void chatChanged() {
        chat.refresh();
        // Without a chat there's nothing to write to: the welcome page has the screen.
        boolean chatOpen = app.character != null;
        if (!chatOpen && input.hasFocus()) {
            input.clearFocus();
            c.getSystemService(android.view.inputmethod.InputMethodManager.class)
                    .hideSoftInputFromWindow(input.getWindowToken(), 0);
        }
        form.setVisibility(chatOpen ? View.VISIBLE : View.GONE);
        updateSendButton();
        long character = app.character == null ? 0 : app.character.id();
        if (character != shownCharacter) {
            shownCharacter = character;
            Panel characters = panels[Drawer.CHARACTERS.ordinal()];
            if (characters instanceof CharactersPanel p) p.chatChanged();
            // Its pin menu names the open character.
            refreshAiConfig();
        }
        if (open == Drawer.EXTENSIONS && panels[Drawer.EXTENSIONS.ordinal()] instanceof ExtensionsPanel p) p.shown();
    }

    private void updateApiIcon() {
        icons[Drawer.API.ordinal()].setText(Markup.icon(app.connected ? Icon.PLUG : Icon.PLUG_EXCLAMATION));
    }

    private void updateSendButton() {
        boolean stop = app.writingHere();
        sendButton.setText(Markup.icon(stop ? Icon.CIRCLE_STOP : Icon.PAPER_PLANE));
        Ui.named(sendButton, stop ? "Stop" : "Send");
    }

    private void refreshAiConfig() {
        if (panels[Drawer.AI_CONFIG.ordinal()] instanceof AiConfigPanel p) p.refresh();
    }

    private void charactersChanged() {
        Panel characters = panels[Drawer.CHARACTERS.ordinal()];
        if (characters instanceof CharactersPanel p) p.refresh();
        // Character summaries give the welcome page its recent-chat names and avatars.
        if (app.character == null) chat.refresh();
    }

    /** A toastr-style error under the top bar that fades on its own. */
    void error(String message) {
        toast(message, 0xF2BD362F);
    }

    void warning(String message) {
        toast(message, 0xF2F89406);
    }

    void info(String message) {
        toast(message, 0xF22F96B4);
    }

    /** The first line says what happened and what to do; the rest, smaller, is the detail behind it. */
    private void toast(String message, int color) {
        TextView t = Ui.body(c, toastText(message));
        t.setTextColor(0xFFFFFFFF);
        t.setPadding(Ui.dp(c, 14), Ui.dp(c, 10), Ui.dp(c, 14), Ui.dp(c, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(Ui.dp(c, 6));
        t.setBackground(bg);
        // Repeated taps (Copy) don't stack toasts down the screen.
        while (toasts.getChildCount() >= MAX_TOASTS) toasts.removeViewAt(0);
        toasts.addView(t, Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        Anim.fadeIn(t, TOAST_FADE_MS);
        Runnable hide = () -> {
            if (t.getParent() != null) Anim.fadeOut(t, TOAST_FADE_MS, () -> toasts.removeView(t));
        };
        // Held, it stays (even mid-fade); let go, it closes.
        t.setOnClickListener(v -> hide.run());
        t.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    t.removeCallbacks(hide);
                    t.animate().cancel();
                    t.setAlpha(1);
                }
                case MotionEvent.ACTION_UP -> v.performClick();
                case MotionEvent.ACTION_CANCEL -> hide.run();
                default -> {}
            }
            return true;
        });
        t.postDelayed(hide, Math.min(TOAST_MAX_MS, Math.max(TOAST_MS, message.length() * TOAST_MS_PER_CHAR)));
    }

    private static CharSequence toastText(String message) {
        int lineEnd = message.indexOf('\n');
        if (lineEnd < 0) return message;
        SpannableString text = new SpannableString(message);
        int end = message.length();
        text.setSpan(new RelativeSizeSpan(0.85f), lineEnd + 1, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(0xD9FFFFFF), lineEnd + 1, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text;
    }
}
