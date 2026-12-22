package org.leantavern;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;

import java.util.concurrent.ThreadLocalRandom;

/** The dice popup: rolls the dice set up in Extensions, and can put the roll in the message. */
final class Dice {
    private Dice() {}

    static final String ENABLED = "ext.dice.enabled";
    static final String SIDES = "ext.dice.sides";
    static final String COUNT = "ext.dice.count";
    static final int[] FACES = {4, 6, 8, 10, 12, 20, 100};
    static final int MAX_DICE = 4;

    /** How long the first die tumbles; each next one lands a little later, as thrown dice do. */
    private static final long TUMBLE_MS = 950;
    private static final long STAGGER_MS = 170;

    static int sides(Settings s) {
        return (int) s.number(SIDES, 20);
    }

    static int count(Settings s) {
        return Math.max(1, Math.min(MAX_DICE, (int) s.number(COUNT, 1)));
    }

    /** {@code 2d20}. */
    static String name(Settings s) {
        return count(s) + "d" + sides(s);
    }

    static void show(Shell shell) {
        var c = shell.c;
        int sides = sides(shell.app.settings), count = count(shell.app.settings);
        LinearLayout body = Ui.column(c);
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.CENTER);
        Die[] dice = new Die[count];
        int size = Ui.dp(c, count > 2 ? 62 : 76);
        for (int i = 0; i < count; i++) {
            dice[i] = new Die(c, sides);
            row.addView(dice[i], Ui.margins(c, new LinearLayout.LayoutParams(size, size), 5, 12, 5, 8));
        }
        body.addView(row, Ui.fill());
        TextView total = Ui.text(c, " ", Fluff.FONT, Fluff.EM);
        total.setGravity(Gravity.CENTER);
        body.addView(total, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));

        String name = count + "d" + sides;
        int[][] shown = {null};
        // A second throw mid-tumble would land the dice on one roll and report the other.
        boolean[] rolling = {false};
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        Runnable roll = () -> {
            if (rolling[0]) return;
            rolling[0] = true;
            shown[0] = null;
            total.setText(" ");
            throwDice(shell, dice, rolls -> {
                rolling[0] = false;
                shown[0] = rolls;
                total.setText(summary(rolls, sides));
            });
        };
        buttons.addView(Ui.menuButton(c, Icon.DICE_D20, "Roll again", roll), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, Icon.PENCIL, "Into message", () -> {
            if (shown[0] == null) return;
            shell.root.dismiss();
            shell.insert(describe(name, shown[0]));
        }), Ui.buttonMargins(c));
        body.addView(buttons, Ui.fill());
        shell.root.show(Popups.frame(shell, "Roll " + name, body), true);
        roll.run();
    }

    /** {@code 2d20: 7 + 13 = 20}, or {@code 1d20: 7}. */
    static String describe(String name, int[] rolls) {
        StringBuilder out = new StringBuilder(name).append(": ");
        int sum = 0;
        for (int i = 0; i < rolls.length; i++) {
            if (i > 0) out.append(" + ");
            out.append(rolls[i]);
            sum += rolls[i];
        }
        if (rolls.length > 1) out.append(" = ").append(sum);
        return out.toString();
    }

    private static String summary(int[] rolls, int sides) {
        if (rolls.length == 0) return "The roll failed.";
        int sum = 0;
        for (int r : rolls) sum += r;
        return rolls.length > 1 ? "Total " + sum : rolls[0] == sides ? "Natural " + sides + "!" : "d" + sides;
    }

    /**
     * The dice tumble while the core rolls (from its cryptographic generator), then land one after
     * another on the roll; {@code landed} gets it once the last one is down (empty if it failed).
     */
    private static void throwDice(Shell shell, Die[] dice, java.util.function.Consumer<int[]> landed) {
        int[][] result = {null};
        long start = SystemClock.uptimeMillis();
        for (Die d : dice) d.toss();
        String args = App.args("sides", dice[0].sides, "count", dice.length).toString();
        shell.app.run(() -> {
            JSONArray rolls = new JSONArray(shell.app.core.call("dice.roll", args));
            int[] out = new int[rolls.length()];
            for (int i = 0; i < out.length; i++) out[i] = rolls.getInt(i);
            return out;
        }, rolls -> result[0] = rolls, () -> result[0] = new int[0]);
        Runnable[] frame = {null};
        frame[0] = () -> {
            if (!dice[0].isAttachedToWindow()) return;
            long now = SystemClock.uptimeMillis();
            boolean all = true;
            for (int i = 0; i < dice.length; i++) {
                long length = Anim.reduced ? 0 : TUMBLE_MS + i * STAGGER_MS;
                int[] r = result[0];
                if (r != null && now - start >= length) {
                    dice[i].land(i < r.length ? r[i] : 0);
                } else {
                    // Without the roll yet, a die keeps tumbling at its slowest.
                    dice[i].tumble(Math.min(1f, (now - start) / (float) Math.max(1, length)), now);
                    all = false;
                }
            }
            if (all) {
                landed.accept(result[0]);
            } else {
                dice[0].postOnAnimation(frame[0]);
            }
        };
        dice[0].postOnAnimation(frame[0]);
    }

    /** One die, drawn in its shape (a triangle for a d4, a hexagon for a d20, ...) with its face. */
    private static final class Die extends View {
        final int sides;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint face = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shape = new Path();
        private int value;
        private boolean down = true;
        /** The turns it spins through in all, ending upright; the sign is the direction. */
        private float spin;
        private long nextFace;

        Die(Context c, int sides) {
            super(c);
            this.sides = sides;
            fill.setColor(Fluff.BLACK50);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(Ui.dp(c, 2));
            edge.setStrokeJoin(Paint.Join.ROUND);
            face.setTypeface(Fluff.font(true, false));
            face.setTextAlign(Paint.Align.CENTER);
            setLayerType(LAYER_TYPE_HARDWARE, null);
        }

        void toss() {
            down = false;
            ThreadLocalRandom r = ThreadLocalRandom.current();
            spin = (r.nextBoolean() ? 1 : -1) * 360f * r.nextInt(2, 4);
            nextFace = 0;
            value = r.nextInt(1, sides + 1);
            invalidate();
        }

        /** A frame of the tumble, {@code t} of the way through it: it spins and bounces less and less. */
        void tumble(float t, long now) {
            float ease = 1 - (1 - t) * (1 - t) * (1 - t);
            setRotation(spin * ease);
            float bounce = (float) Math.abs(Math.sin(Math.PI * 3 * t)) * (1 - t);
            setTranslationY(-getHeight() * 0.22f * bounce);
            if (now >= nextFace) {
                int was = value;
                ThreadLocalRandom r = ThreadLocalRandom.current();
                while (value == was && sides > 1) value = r.nextInt(1, sides + 1);
                // The faces flick by fast at first, then slow as it settles.
                nextFace = now + (long) (35 + 190 * t * t);
                invalidate();
            }
        }

        void land(int roll) {
            if (down) return;
            down = true;
            value = roll;
            setRotation(0);
            setTranslationY(0);
            invalidate();
            if (Anim.reduced) return;
            setScaleX(1.18f);
            setScaleY(1.18f);
            animate().scaleX(1).scaleY(1).setDuration(180).start();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            outline(w, h);
        }

        /** Its outline: as many corners as its shape has, seen from above. */
        private void outline(int w, int h) {
            shape.reset();
            float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) / 2f - edge.getStrokeWidth();
            int corners;
            double turn;
            switch (sides) {
                case 4 -> { corners = 3; turn = -Math.PI / 2; }
                case 6 -> { corners = 4; turn = Math.PI / 4; }
                case 8 -> { corners = 4; turn = 0; }
                case 12 -> { corners = 5; turn = -Math.PI / 2; }
                case 20 -> { corners = 6; turn = Math.PI / 6; }
                default -> { corners = 10; turn = 0; }
            }
            if (sides == 6) r *= 0.9f;
            for (int i = 0; i < corners; i++) {
                double a = turn + 2 * Math.PI * i / corners;
                float x = cx + r * (float) Math.cos(a), y = cy + r * (float) Math.sin(a);
                if (i == 0) shape.moveTo(x, y);
                else shape.lineTo(x, y);
            }
            shape.close();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int highlight = !down ? Fluff.EM : value == sides ? Fluff.GOLDEN : value == 1 ? Fluff.RED_WARNING : Fluff.QUOTE;
            edge.setColor(highlight);
            canvas.drawPath(shape, fill);
            canvas.drawPath(shape, edge);
            if (value <= 0) return;
            String label = String.valueOf(value);
            // A d4's face sits low in its triangle.
            float cy = getHeight() / 2f + (sides == 4 ? getHeight() * 0.1f : 0);
            face.setTextSize(getHeight() * (label.length() > 2 ? 0.26f : sides == 4 ? 0.3f : 0.36f));
            face.setColor(down ? Fluff.BODY : Fluff.EM);
            canvas.drawText(label, getWidth() / 2f, cy - (face.descent() + face.ascent()) / 2, face);
        }
    }
}
