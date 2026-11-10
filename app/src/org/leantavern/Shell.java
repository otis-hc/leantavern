package org.leantavern;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Function;

/**
 * SillyTavern's page on a phone: the top bar of drawer icons, the chat ({@code #sheld}) with the send
 * form under it, and one drawer at a time opened over them.
 */
final class Shell {
    /** The top bar, left to right, as in SillyTavern. */
    enum Drawer {
        AI_CONFIG(Icon.SLIDERS, AiConfigPanel::new),
        API(Icon.PLUG_EXCLAMATION, ApiPanel::new),
        FORMATTING(Icon.FONT, s -> new PlannedPanel(s, "AI Response Formatting",
                "Not supported yet.")),
        WORLD_INFO(Icon.BOOK_ATLAS, WorldInfoPanel::new),
        USER_SETTINGS(Icon.USER_GEAR, UserSettingsPanel::new),
        IMAGES(Icon.PANORAMA, ImagesPanel::new),
        EXTENSIONS(Icon.CUBES, s -> new PlannedPanel(s, "Extensions",
                "Not supported yet. They'll be built in: no third-party code.")),
        PERSONA(Icon.FACE_SMILE, PersonaPanel::new),
        CHARACTERS(Icon.ADDRESS_CARD, CharactersPanel::new);

        final char icon;
        final Function<Shell, Panel> make;

        /** Unbuilt features keep their place in the bar, dimmer than the rest. */
        float idleAlpha() {
            return this == FORMATTING || this == EXTENSIONS ? 0.12f : 0.3f;
        }

        Drawer(char icon, Function<Shell, Panel> make) {
            this.icon = icon;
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

    /** toastr's timings. */
    private static final long TOAST_MS = 4000;
    private static final long TOAST_FADE_MS = 250;

    final Context c;
    final App app;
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
        St.loadFonts(c);
        Anim.reduced = app.settings.flag("reduced_motion", false);
        root = new Overlay(c);
        root.setBackgroundColor(St.BLUR_TINT);

        LinearLayout page = Ui.column(c);
        page.addView(topBar(), new LinearLayout.LayoutParams(-1, Ui.dp(c, St.TOP_BAR)));
        FrameLayout body = new FrameLayout(c);
        LinearLayout sheld = Ui.column(c);
        chat = new ChatView(this);
        FrameLayout chatFrame = new FrameLayout(c);
        chatFrame.addView(chat, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams jumpAt = (FrameLayout.LayoutParams) chat.jump.getLayoutParams();
        jumpAt.gravity = Gravity.BOTTOM | Gravity.END;
        jumpAt.setMargins(0, 0, Ui.dp(c, 12), Ui.dp(c, 12));
        chatFrame.addView(chat.jump, jumpAt);
        sheld.addView(chatFrame, new LinearLayout.LayoutParams(-1, 0, 1));
        input = Ui.textPole(c, "", 1);
        form = sendForm();
        form.setVisibility(app.character != null ? View.VISIBLE : View.GONE);
        updateHint();
        sheld.addView(form, Ui.margins(c, Ui.fill(), 0, 1, 0, 0));
        body.addView(sheld, new FrameLayout.LayoutParams(-1, -1));
        drawerLayer = new FrameLayout(c);
        body.addView(drawerLayer, new FrameLayout.LayoutParams(-1, -1));
        page.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));

        toasts = Ui.column(c);
        root.addView(toasts, Ui.margins(c, Ui.frame(-1, -2, Gravity.TOP), 10, St.TOP_BAR + 8, 10, 0));

        app.onChat = this::chatChanged;
        app.onCharacters = this::charactersChanged;
        app.onStream = chat::stream;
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
            TextView apiIcon = icons[Drawer.API.ordinal()];
            apiIcon.setText(String.valueOf(app.connected ? Icon.PLUG : Icon.PLUG_EXCLAMATION));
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
        bar.setBackgroundColor(St.BLUR_TINT);
        for (Drawer d : Drawer.values()) {
            TextView icon = Ui.icon(c, d.icon, 29, St.BODY);
            icon.setAlpha(d.idleAlpha());
            icon.setShadowLayer(Ui.dp(c, 2), 0, 0, St.SHADOW);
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
        icons[d.ordinal()].setAlpha(1f);
        Panel panel = panels[d.ordinal()];
        if (panel == null) {
            panel = panels[d.ordinal()] = d.make.apply(this);
        } else {
            panel.shown();
        }
        FrameLayout frame = new FrameLayout(c);
        GradientDrawable bg = Ui.box(c, St.BLUR_TINT, 0);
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
        icons[open.ordinal()].setAlpha(open.idleAlpha());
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
        return false;
    }

    // --- Send form ---

    private View sendForm() {
        LinearLayout form = Ui.row(c);
        GradientDrawable bg = Ui.box(c, St.BLUR_TINT, 0);
        float r = Ui.dp(c, 10);
        bg.setCornerRadii(new float[] {0, 0, 0, 0, r, r, r, r});
        form.setBackground(bg);
        form.setGravity(Gravity.CENTER_VERTICAL);

        TextView options = formButton(Icon.BARS, this::options);
        form.addView(options, new LinearLayout.LayoutParams(Ui.dp(c, St.FORM_BLOCK), Ui.dp(c, St.FORM_BLOCK)));

        input.setBackground(null);
        input.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        // Enter makes a new line; the paper plane sends.
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMaxLines(6);
        input.setHorizontallyScrolling(false);
        input.setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6));
        form.addView(input, Ui.weight(1));
        input.setText(app.draft);
        input.addTextChangedListener(Ui.onText(app::setDraft));

        sendButton = formButton(Icon.PAPER_PLANE, () -> {
            if (app.generating != null) {
                app.stop();
            } else if (!app.coolingDown()) {
                send();
            }
        });
        form.addView(sendButton, new LinearLayout.LayoutParams(Ui.dp(c, St.FORM_BLOCK), Ui.dp(c, St.FORM_BLOCK)));
        return form;
    }

    /** Whether a screen point is on the send form, whose buttons keep the keyboard up while chatting. */
    boolean inSendForm(int x, int y) {
        android.graphics.Rect r = new android.graphics.Rect();
        return form.getGlobalVisibleRect(r) && r.contains(x, y);
    }

    private TextView formButton(char glyph, Runnable onClick) {
        TextView t = Ui.icon(c, glyph, 26, St.BODY);
        t.setAlpha(0.6f);
        return Ui.clickable(t, onClick);
    }

    private void send() {
        String text = input.getText().toString().trim();
        input.setText("");
        app.send(text);
    }

    private void updateHint() {
        input.setHint(app.connected ? "Type a message..." : "Connect to an API first");
    }

    /** {@code #options}: the burger menu over the send form. */
    void options() {
        LinearLayout menu = Ui.column(c);
        menu.setBackground(Ui.box(c, St.BLUR_TINT, 10));
        menu.setPadding(Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2));
        option(menu, Icon.COMMENTS, "Start new chat", app::newChat);
        option(menu, Icon.XMARK, "Close chat", app::closeChat);
        option(menu, Icon.ADDRESS_BOOK, "Manage chat files", () -> Popups.chatHistory(this));
        if (app.parentChat != 0) {
            long parent = app.parentChat;
            option(menu, Icon.LEFT_LONG, "Back to parent chat", () -> app.openChat(parent));
        }
        option(menu, Icon.TRASH, "Delete last message", () -> {
            if (!app.chat.isEmpty()) {
                Model.Message last = app.chat.get(app.chat.size() - 1);
                Popups.confirm(this, "Delete the last message?", "Delete", () -> app.deleteMessage(last.id()));
            }
        });
        option(menu, Icon.REPEAT, "Regenerate", app::regenerate);
        option(menu, Icon.ARROW_RIGHT, "Continue", app::continueReply);
        if (app.profiles().length() > 1) {
            option(menu, Icon.PLUG, "Connection: " + app.profile().optString("name"), this::switchConnection);
        }
        // Just above the send form, which grows with the text in it.
        int above = Math.max(form.getHeight(), Ui.dp(c, St.FORM_BLOCK)) + Ui.dp(c, 2);
        root.showAt(menu, Gravity.START | Gravity.BOTTOM, Ui.dp(c, 2), above);
    }

    /** The connection profiles, to switch to another without opening API Connections. */
    private void switchConnection() {
        LinearLayout list = Ui.column(c);
        org.json.JSONArray all = app.profiles();
        for (int i = 0; i < all.length(); i++) {
            org.json.JSONObject p = all.optJSONObject(i);
            boolean current = p == app.profile();
            android.text.SpannableString model = new android.text.SpannableString(p.optString("model").trim());
            model.setSpan(new android.text.style.ForegroundColorSpan(St.EM), 0, model.length(), 0);
            CharSequence label = android.text.TextUtils.concat(p.optString("name"), "  ", model);
            TextView item = Ui.menuButton(c, current ? Icon.CHECK : Icon.PLUG, label, () -> {
                root.dismiss();
                if (!current) app.selectProfile(p.optString("id"));
            });
            item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            list.addView(item, Ui.margins(c, Ui.fill(), 0, 3, 0, 3));
        }
        root.show(Popups.frame(this, "Switch connection", list), false);
    }

    private void option(LinearLayout menu, char glyph, String label, Runnable action) {
        LinearLayout item = Ui.menuItem(c, glyph, label, () -> {
            root.dismiss();
            action.run();
        });
        item.setAlpha(0.5f);
        menu.addView(item, Ui.fill());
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
            if (characters instanceof CharactersPanel p) p.refresh();
            // Its pin menu names the open character.
            refreshAiConfig();
        }
    }

    private void updateSendButton() {
        sendButton.setText(String.valueOf(app.generating != null ? Icon.CIRCLE_STOP : Icon.PAPER_PLANE));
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

    private void toast(String message, int color) {
        TextView t = Ui.body(c, message);
        t.setTextColor(0xFFFFFFFF);
        t.setPadding(Ui.dp(c, 14), Ui.dp(c, 10), Ui.dp(c, 14), Ui.dp(c, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(Ui.dp(c, 6));
        t.setBackground(bg);
        toasts.addView(t, Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        Anim.fadeIn(t, TOAST_FADE_MS);
        Runnable hide = () -> {
            if (t.getParent() != null) Anim.fadeOut(t, TOAST_FADE_MS, () -> toasts.removeView(t));
        };
        Ui.clickable(t, hide);
        t.postDelayed(hide, TOAST_MS);
    }
}
