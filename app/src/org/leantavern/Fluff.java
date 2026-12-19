package org.leantavern;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;

import java.util.List;

/**
 * The app's look: colors and sizes in dp, the dark theme's unless the user's theme changes them
 * ({@link #apply}). Fonts are Noto Sans and Font Awesome.
 */
final class Fluff {
    private Fluff() {}

    /** A color the user can change: its setting, its label in User Settings, and its default. */
    record Themed(String key, String label, int def) {
        int of(Settings s) {
            Integer saved = s == null ? null : parseHex(s.string(key, ""));
            return saved == null ? def : saved;
        }
    }

    /** {@code #RRGGBB} (the {@code #} optional) as an opaque color, or null. */
    static Integer parseHex(String text) {
        String t = text.trim();
        if (t.startsWith("#")) t = t.substring(1);
        if (!t.matches("[0-9a-fA-F]{6}")) return null;
        return 0xFF000000 | Integer.parseInt(t, 16);
    }

    static final Themed TEXT = new Themed("theme.text", "Text", 0xFFDCDCD2);
    static final Themed ITALICS = new Themed("theme.italics", "Italics", 0xFF919191);
    static final Themed QUOTES = new Themed("theme.quotes", "Quotes", 0xFFE18A24);
    static final Themed BACKGROUND = new Themed("theme.background", "Background", 0xFF171717);
    static final List<Themed> COLORS = List.of(TEXT, ITALICS, QUOTES, BACKGROUND);

    static final String CHAT_FONT_KEY = "theme.chat_font";
    static final List<String> CHAT_FONT_SIZES = List.of("Small", "Normal", "Large", "Larger", "Largest");
    private static final float[] CHAT_FONT_SP = {13, 15, 17, 19, 22};
    static final String MESSAGES_KEY = "theme.messages";
    static final List<String> MESSAGE_STYLES = List.of("Flat", "Bubbles");

    static int BODY = TEXT.def();
    static final int EM = 0xFF919191;
    static int ITALIC = ITALICS.def();
    static final int UNDERLINE = 0xFFBCE7CF;
    static int QUOTE = QUOTES.def();
    static int BLUR_TINT = BACKGROUND.def();
    static int CHAT_TINT = BACKGROUND.def();
    static final int USER_MES = 0xE61E1E1E;
    static final int BOT_MES = 0xE61E1E1E;
    static final int BORDER = 0xFF000000;
    static final int SHADOW = 0xFF000000;

    static final int BLACK30 = 0x4D000000;
    static final int BLACK50 = 0x80000000;
    static final int BLACK70 = 0xB3000000;
    static final int WHITE30 = 0x4DFFFFFF;
    static final int GREY30 = 0xFF323232;
    static final int GREY30A = 0x4D323232;
    static final int CRIMSON70 = 0xB3640000;
    static final int OK_GREEN70 = 0xB3006400;
    static final int RED_WARNING = 0xE6FF0000;
    static final int GOLDEN = 0xFFF8D300;

    /** {@code --mainFontSize}. */
    static final float FONT = 15;
    /** Messages' text, which the theme can make bigger or smaller than the rest. */
    static float CHAT_FONT = FONT;
    /** Each message on a rounded card of its own, instead of rows across the chat. */
    static boolean BUBBLES;
    /** {@code --topBarBlockSize}: a 30px icon plus padding. */
    static final int TOP_BAR = 35;
    /** {@code --bottomFormBlockSize}. */
    static final int FORM_BLOCK = 35;

    /**
     * Takes the user's theme, read as views are built: the screen must be built again to show a
     * change. {@code null}: the defaults, as while locked, when the theme can't be read.
     */
    static void apply(Settings s) {
        BODY = TEXT.of(s);
        ITALIC = ITALICS.of(s);
        QUOTE = QUOTES.of(s);
        BLUR_TINT = CHAT_TINT = BACKGROUND.of(s);
        int size = s == null ? -1 : CHAT_FONT_SIZES.indexOf(s.string(CHAT_FONT_KEY, ""));
        CHAT_FONT = size < 0 ? FONT : CHAT_FONT_SP[size];
        BUBBLES = s != null && s.string(MESSAGES_KEY, "").equals("Bubbles");
        Avatar.shape = s == null ? 0 : Math.max(0, Avatar.SHAPES.indexOf(s.string(Avatar.SHAPE_KEY, "")));
    }

    /** Back to the defaults: every theme setting removed. */
    static void reset(Settings s) {
        for (Themed color : COLORS) s.remove(color.key());
        for (String key : List.of(CHAT_FONT_KEY, MESSAGES_KEY, Avatar.SHAPE_KEY)) s.remove(key);
    }

    /** A see-through wash that stands out from the background: white on a dark one, black on a light one. */
    static int lift(int alpha) {
        // 0.18: where black and white contrast equally with it (WCAG 2 contrast ratio).
        return (alpha << 24) | (Color.luminance(CHAT_TINT) > 0.18f ? 0 : 0xFFFFFF);
    }

    private static Typeface regular, italic, bold, boldItalic, icons;

    static void loadFonts(Context c) {
        if (icons != null) return;
        regular = Typeface.createFromAsset(c.getAssets(), "fonts/NotoSans-Regular.ttf");
        italic = Typeface.createFromAsset(c.getAssets(), "fonts/NotoSans-Italic.ttf");
        bold = Typeface.createFromAsset(c.getAssets(), "fonts/NotoSans-Bold.ttf");
        boldItalic = Typeface.createFromAsset(c.getAssets(), "fonts/NotoSans-BoldItalic.ttf");
        icons = Typeface.createFromAsset(c.getAssets(), "fonts/fa-solid-900.ttf");
    }

    static Typeface font(boolean isBold, boolean isItalic) {
        return isBold ? (isItalic ? boldItalic : bold) : (isItalic ? italic : regular);
    }

    static Typeface icons() {
        return icons;
    }
}
