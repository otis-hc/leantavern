package org.leantavern;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.text.style.ReplacementSpan;

import java.util.Map;

/**
 * Font Awesome's people, as furries: each is Font Awesome's outline (CC BY 4.0) with its round head
 * swapped for {@link #HEAD}, drawn by {@link #span} where the font's glyph would be. Opt-in ("Fluff up
 * icons"); off, the font's own people show. See NOTICE.md.
 */
final class Furry {
    private Furry() {}

    static final String SETTING = "fluff_up";

    /** Whether people are drawn as furries; set from {@link #SETTING} when the screen is built. */
    static boolean on;

    /** The eared head with a tuft, on a circle of radius 128 at (224, 208); the ears reach y = 0. */
    private static final String HEAD = "M82.57 0c-.65.01-1.23.1-1.73.29-31.95 13.18-9.34 138.85 13.25 181.11.76 1.58 2.26 3.1 "
            + "4.19 4.46A128 128 0 0 0 224 336a128 128 0 0 0 125.65-151.85c1.47-1.17 2.63-2.44 3.26-3.76C375.5 "
            + "138.14 398.11 13.47 366.16.29 352.36-4.77 280.79 57.61 261.72 86.33a128 128 0 0 0-37.72-6.33 128 "
            + "128 0 0 0-6.65.65c3.66-7.77 18.33-19.77 11.49-20.65-12.7 4.84-36.2 11.04-44.04 25.6C165.74 57.64 "
            + "99.63-.27 82.57 0z";
    private static final float HEAD_X = 224, HEAD_Y = 208, HEAD_R = 128;
    private static final Path HEAD_PATH = SvgPath.parse(HEAD);

    /** Font Awesome's "user" without its head; user-plus and user-check add their mark beside it. */
    private static final String USER_BODY = "M0 482.3C0 383.8 79.8 304 178.3 304h91.4C368.2 304 448 383.8 448 482.3"
            + "c0 16.4-13.3 29.7-29.7 29.7H29.7C13.3 512 0 498.7 0 482.3z";

    /** Font Awesome's em: 512 units, the baseline 448 down. */
    private static final float EM = 512, ASCENT = 448;

    /** {@code top}: where the ears reach (0 or above); the icon shrinks to keep them inside the em. */
    private record Glyph(Path path, float width, float top) {}

    // Font Awesome 6.5.2 paths without the head circle; width, then the head's center and radius.
    private static final Map<Character, Glyph> GLYPHS = Map.of(
            Icon.USER_GEAR, glyph(640, 224, 128, 128, "M178.3 304h91.4c11.8 0 23.4 1.2 34.5 3.3c-2.1 18.5 7.4 35.6 "
                    + "21.8 44.8c-16.6 10.6-26.7 31.6-20 53.3c4 12.9 9.4 25.5 16.4 37.6s15.2 23.1 24.4 33c15.7 16.9 39.6 "
                    + "18.4 57.2 8.7v.9c0 9.2 2.7 18.5 7.9 26.3H29.7C13.3 512 0 498.7 0 482.3C0 383.8 79.8 304 178.3 "
                    + "304zM436 218.2c0-7 4.5-13.3 11.3-14.8c10.5-2.4 21.5-3.7 32.7-3.7s22.2 1.3 32.7 3.7c6.8 1.5 11.3 "
                    + "7.8 11.3 14.8v17.7c0 7.8 4.8 14.8 11.6 18.7c6.8 3.9 15.1 4.5 21.8 .6l13.8-7.9c6.1-3.5 13.7-2.7 "
                    + "18.5 2.4c7.6 8.1 14.3 17.2 20.1 27.2s10.3 20.4 13.5 31c2.1 6.7-1.1 13.7-7.2 17.2l-14.4 8.3c-6.5 "
                    + "3.7-10 10.9-10 18.4s3.5 14.7 10 18.4l14.4 8.3c6.1 3.5 9.2 10.5 7.2 17.2c-3.3 10.6-7.8 21-13.5 "
                    + "31s-12.5 19.1-20.1 27.2c-4.8 5.1-12.5 5.9-18.5 2.4l-13.8-7.9c-6.7-3.9-15.1-3.3-21.8 .6c-6.8 "
                    + "3.9-11.6 10.9-11.6 18.7v17.7c0 7-4.5 13.3-11.3 14.8c-10.5 2.4-21.5 3.7-32.7 3.7s-22.2-1.3-32.7-3.7"
                    + "c-6.8-1.5-11.3-7.8-11.3-14.8V467.8c0-7.9-4.9-14.9-11.7-18.9c-6.8-3.9-15.2-4.5-22-.6l-13.5 "
                    + "7.8c-6.1 3.5-13.7 2.7-18.5-2.4c-7.6-8.1-14.3-17.2-20.1-27.2s-10.3-20.4-13.5-31c-2.1-6.7 1.1-13.7 "
                    + "7.2-17.2l14-8.1c6.5-3.8 10.1-11.1 10.1-18.6s-3.5-14.8-10.1-18.6l-14-8.1c-6.1-3.5-9.2-10.5-7.2-17.2"
                    + "c3.3-10.6 7.7-21 13.5-31s12.5-19.1 20.1-27.2c4.8-5.1 12.4-5.9 18.5-2.4l13.6 7.8c6.8 3.9 15.2 3.3 "
                    + "22-.6c6.9-3.9 11.7-11 11.7-18.9V218.2zm92.1 133.5a48.1 48.1 0 1 0 -96.1 0 48.1 48.1 0 1 0 96.1 0z"),
            // Font Awesome's eyes; the mouth is a cat's "ω" in place of its grin.
            Icon.FACE_SMILE, glyph(512, 256, 256, 256, "M179 320A45 45 0 0 0 256 351.64A45 45 0 0 0 333 320"
                    + "A13 13 0 0 0 307 320A19 19 0 0 1 269 320A13 13 0 0 0 243 320A19 19 0 0 1 205 320"
                    + "A13 13 0 0 0 179 320zM144.4 208a32 32 0 1 1 64 0 32 32 0 1 1 -64 0zm192-32a32 32 0 1 1 0 64 "
                    + "32 32 0 1 1 0-64z"),
            Icon.ADDRESS_CARD, glyph(576, 176, 192, 64, "M64 32C28.7 32 0 60.7 0 96V416c0 35.3 28.7 64 64 64H512c35.3 "
                    + "0 64-28.7 64-64V96c0-35.3-28.7-64-64-64H64zm80 256h64c44.2 0 80 35.8 80 80c0 8.8-7.2 16-16 "
                    + "16H80c-8.8 0-16-7.2-16-16c0-44.2 35.8-80 80-80zM368 160H496c8.8 0 16 7.2 16 16s-7.2 16-16 "
                    + "16H368c-8.8 0-16-7.2-16-16s7.2-16 16-16zm0 64H496c8.8 0 16 7.2 16 16s-7.2 16-16 16H368c-8.8 "
                    + "0-16-7.2-16-16s7.2-16 16-16zm0 64H496c8.8 0 16 7.2 16 16s-7.2 16-16 16H368c-8.8 0-16-7.2-16-16"
                    + "s7.2-16 16-16z"),
            Icon.USER_PLUS, glyph(640, 224, 128, 128, USER_BODY + "M504 312V248H440c-13.3 "
                    + "0-24-10.7-24-24s10.7-24 24-24h64V136c0-13.3 10.7-24 24-24s24 10.7 24 24v64h64c13.3 0 24 10.7 24 "
                    + "24s-10.7 24-24 24H552v64c0 13.3-10.7 24-24 24s-24-10.7-24-24z"),
            Icon.USER_CHECK, glyph(640, 224, 128, 128, USER_BODY + "M625 177L497 305c-9.4 "
                    + "9.4-24.6 9.4-33.9 0l-64-64c-9.4-9.4-9.4-24.6 0-33.9s24.6-9.4 33.9 0l47 47L591 143c9.4-9.4 24.6-"
                    + "9.4 33.9 0s9.4 24.6 0 33.9z"),
            Icon.PERSON_QUESTION, glyph(576, 160, 48, 48, "M152 352V480c0 17.7-14.3 32-32 32s-32-14.3-32-32V256.9"
                    + "L59.4 304.5c-9.1 15.1-28.8 20-43.9 10.9s-20-28.8-10.9-43.9l58.3-97c17.4-28.9 48.6-46.6 82.3-46.6"
                    + "h29.7c33.7 0 64.9 17.7 82.3 46.6l44.9 74.7c-16.1 17.6-28.6 38.5-36.6 61.5c-1.9-1.8-3.5-3.9-4.9-6.3"
                    + "L232 256.9V480c0 17.7-14.3 32-32 32s-32-14.3-32-32V352H152zM432 224a144 144 0 1 1 0 288 144 144 "
                    + "0 1 1 0-288zm0 240a24 24 0 1 0 0-48 24 24 0 1 0 0 48zM368 321.6V328c0 8.8 7.2 16 16 16s16-7.2 "
                    + "16-16v-6.4c0-5.3 4.3-9.6 9.6-9.6h40.5c7.7 0 13.9 6.2 13.9 13.9c0 5.2-2.9 9.9-7.4 12.3l-32 16.8"
                    + "c-5.3 2.8-8.6 8.2-8.6 14.2V384c0 8.8 7.2 16 16 16s16-7.2 16-16v-5.1l23.5-12.3c15.1-7.9 24.5-23.6 "
                    + "24.5-40.6c0-25.4-20.6-45.9-45.9-45.9H409.6c-23 0-41.6 18.6-41.6 41.6z"),
            Icon.ADDRESS_BOOK, glyph(512, 240, 192, 64, "M96 0C60.7 0 32 28.7 32 64V448c0 35.3 28.7 64 64 64H384c35.3 "
                    + "0 64-28.7 64-64V64c0-35.3-28.7-64-64-64H96zM208 288h64c44.2 0 80 35.8 80 80c0 8.8-7.2 16-16 "
                    + "16H144c-8.8 0-16-7.2-16-16c0-44.2 35.8-80 80-80zM512 80c0-8.8-7.2-16-16-16s-16 7.2-16 16v64c0 "
                    + "8.8 7.2 16 16 16s16-7.2 16-16V80zM496 192c-8.8 0-16 7.2-16 16v64c0 8.8 7.2 16 16 16s16-7.2 "
                    + "16-16V208c0-8.8-7.2-16-16-16zm16 144c0-8.8-7.2-16-16-16s-16 7.2-16 16v64c0 8.8 7.2 16 16 16"
                    + "s16-7.2 16-16V336z"));

    /** Font Awesome's "user", 448 wide, from the ears at y = -80 down to 512. */
    private static final Path FURRY_USER = glyph(448, 224, 128, 128, USER_BODY).path();
    /** The same with Font Awesome's round head, from y = 0. */
    private static final Path HUMAN_USER = SvgPath.parse(USER_BODY);

    static {
        HUMAN_USER.addCircle(HEAD_X, 128, HEAD_R, Path.Direction.CW);
    }

    /** The default avatar's silhouette, 448 wide, its feet at y = 512. */
    static Path user() {
        return on ? FURRY_USER : HUMAN_USER;
    }

    /** Draws {@code glyph} in its furry form; null while off, or for a glyph that isn't a person. */
    static ReplacementSpan span(char glyph) {
        Glyph g = on ? GLYPHS.get(glyph) : null;
        return g == null ? null : new Span(g);
    }

    private static Glyph glyph(float width, float headX, float headY, float headR, String rest) {
        Path path = SvgPath.parse(rest);
        float k = headR / HEAD_R;
        Matrix m = new Matrix();
        m.setScale(k, k);
        m.postTranslate(headX - HEAD_X * k, headY - HEAD_Y * k);
        path.addPath(HEAD_PATH, m);
        // The head and the face or card cut-outs keep Font Awesome's holes whichever way they wind.
        path.setFillType(Path.FillType.EVEN_ODD);
        return new Glyph(path, width, Math.min(0, headY - HEAD_Y * k));
    }

    private static final class Span extends ReplacementSpan {
        private final Glyph g;

        Span(Glyph g) {
            this.g = g;
        }

        private float scale(Paint p) {
            return p.getTextSize() / (EM - g.top);
        }

        @Override
        public int getSize(Paint p, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            if (fm != null) p.getFontMetricsInt(fm);
            return Math.round(g.width * scale(p));
        }

        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom,
                Paint p) {
            float s = scale(p);
            canvas.save();
            canvas.translate(x, y - ASCENT / EM * p.getTextSize());
            canvas.scale(s, s);
            canvas.translate(0, -g.top);
            canvas.drawPath(g.path, p);
            canvas.restore();
        }
    }
}
