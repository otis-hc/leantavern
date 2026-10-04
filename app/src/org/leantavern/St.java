package org.leantavern;

import android.content.Context;
import android.graphics.Typeface;

/**
 * SillyTavern's look: the "Dark Lite" default theme's colors and the sizes from its style.sheet,
 * where one CSS pixel on a phone is one dp. Fonts are the ones ST ships (Noto Sans, Font Awesome).
 */
final class St {
    private St() {}

    static final int BODY = 0xFFDCDCD2;
    static final int EM = 0xFF919191;
    static final int UNDERLINE = 0xFFBCE7CF;
    static final int QUOTE = 0xFFE18A24;
    static final int BLUR_TINT = 0xFF171717;
    static final int CHAT_TINT = 0xFF171717;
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
    /** {@code --topBarBlockSize}: a 30px icon plus padding. */
    static final int TOP_BAR = 35;
    /** {@code --bottomFormBlockSize}. */
    static final int FORM_BLOCK = 35;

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
