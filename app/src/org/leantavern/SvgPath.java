package org.leantavern;

import android.graphics.Path;

/** SVG path data ({@code <path d="...">}) as a {@link Path}: every command, arcs included. */
final class SvgPath {
    private final String d;
    private int i;

    private SvgPath(String d) {
        this.d = d;
    }

    static Path parse(String d) {
        return new SvgPath(d).build();
    }

    private Path build() {
        Path p = new Path();
        float x = 0, y = 0, startX = 0, startY = 0, ctrlX = 0, ctrlY = 0;
        char cmd = 0, last = 0;
        while (skip()) {
            if (Character.isLetter(d.charAt(i))) {
                cmd = d.charAt(i++);
            } else if (cmd == 0) {
                throw new IllegalArgumentException("path data must start with a command");
            }
            char op = Character.toUpperCase(cmd);
            float ox = cmd == op ? 0 : x, oy = cmd == op ? 0 : y;
            switch (op) {
                case 'M' -> {
                    x = startX = num() + ox;
                    y = startY = num() + oy;
                    p.moveTo(x, y);
                    // Pairs after a move are lines.
                    cmd = cmd == op ? 'L' : 'l';
                }
                case 'L' -> p.lineTo(x = num() + ox, y = num() + oy);
                case 'H' -> p.lineTo(x = num() + ox, y);
                case 'V' -> p.lineTo(x, y = num() + oy);
                case 'C', 'S' -> {
                    boolean smooth = op == 'S';
                    boolean reflect = smooth && (last == 'C' || last == 'S');
                    float x1 = smooth ? (reflect ? 2 * x - ctrlX : x) : num() + ox;
                    float y1 = smooth ? (reflect ? 2 * y - ctrlY : y) : num() + oy;
                    ctrlX = num() + ox;
                    ctrlY = num() + oy;
                    p.cubicTo(x1, y1, ctrlX, ctrlY, x = num() + ox, y = num() + oy);
                }
                case 'Q', 'T' -> {
                    boolean smooth = op == 'T';
                    boolean reflect = smooth && (last == 'Q' || last == 'T');
                    ctrlX = smooth ? (reflect ? 2 * x - ctrlX : x) : num() + ox;
                    ctrlY = smooth ? (reflect ? 2 * y - ctrlY : y) : num() + oy;
                    p.quadTo(ctrlX, ctrlY, x = num() + ox, y = num() + oy);
                }
                case 'A' -> {
                    float rx = num(), ry = num(), rotation = num();
                    boolean large = flag(), sweep = flag();
                    float toX = num() + ox, toY = num() + oy;
                    arc(p, x, y, rx, ry, rotation, large, sweep, toX, toY);
                    x = toX;
                    y = toY;
                }
                case 'Z' -> {
                    p.close();
                    x = startX;
                    y = startY;
                }
                default -> throw new IllegalArgumentException("unknown path command " + cmd);
            }
            last = op;
        }
        return p;
    }

    /** Skips separators; false at the end. */
    private boolean skip() {
        while (i < d.length() && (Character.isWhitespace(d.charAt(i)) || d.charAt(i) == ',')) i++;
        return i < d.length();
    }

    /** A number; SVG lets them run together ("-.65.01" is -0.65 and 0.01). */
    private float num() {
        skip();
        int from = i;
        if (i < d.length() && (d.charAt(i) == '-' || d.charAt(i) == '+')) i++;
        boolean dot = false;
        while (i < d.length() && (Character.isDigit(d.charAt(i)) || (d.charAt(i) == '.' && !dot))) {
            dot |= d.charAt(i++) == '.';
        }
        if (i < d.length() && (d.charAt(i) == 'e' || d.charAt(i) == 'E')) {
            i++;
            if (i < d.length() && (d.charAt(i) == '-' || d.charAt(i) == '+')) i++;
            while (i < d.length() && Character.isDigit(d.charAt(i))) i++;
        }
        if (from == i) throw new IllegalArgumentException("expected a number at " + from);
        return Float.parseFloat(d.substring(from, i));
    }

    /** An arc flag: a single 0 or 1, which may touch the next number. */
    private boolean flag() {
        skip();
        if (i >= d.length()) throw new IllegalArgumentException("expected an arc flag");
        return d.charAt(i++) == '1';
    }

    /** An elliptical arc as cubic Béziers of at most 90° each (SVG 1.1, appendix F.6.5). */
    private static void arc(Path p, float fromX, float fromY, float radiusX, float radiusY, float rotation,
            boolean large, boolean sweep, float toX, float toY) {
        if (fromX == toX && fromY == toY) return;
        if (radiusX == 0 || radiusY == 0) {
            p.lineTo(toX, toY);
            return;
        }
        double phi = Math.toRadians(rotation), cos = Math.cos(phi), sin = Math.sin(phi);
        double dx = (fromX - toX) / 2.0, dy = (fromY - toY) / 2.0;
        double x1 = cos * dx + sin * dy, y1 = -sin * dx + cos * dy;
        double rx = Math.abs(radiusX), ry = Math.abs(radiusY);
        double lambda = x1 * x1 / (rx * rx) + y1 * y1 / (ry * ry);
        if (lambda > 1) {
            rx *= Math.sqrt(lambda);
            ry *= Math.sqrt(lambda);
        }
        double over = rx * rx * ry * ry - rx * rx * y1 * y1 - ry * ry * x1 * x1;
        double under = rx * rx * y1 * y1 + ry * ry * x1 * x1;
        double coef = (large == sweep ? -1 : 1) * Math.sqrt(Math.max(0, over / under));
        double cx1 = coef * rx * y1 / ry, cy1 = -coef * ry * x1 / rx;
        double cx = cos * cx1 - sin * cy1 + (fromX + toX) / 2.0;
        double cy = sin * cx1 + cos * cy1 + (fromY + toY) / 2.0;
        double start = Math.atan2((y1 - cy1) / ry, (x1 - cx1) / rx);
        double delta = Math.atan2((-y1 - cy1) / ry, (-x1 - cx1) / rx) - start;
        if (sweep && delta < 0) delta += 2 * Math.PI;
        if (!sweep && delta > 0) delta -= 2 * Math.PI;

        int segments = (int) Math.ceil(Math.abs(delta) / (Math.PI / 2) - 1e-9);
        double step = delta / segments, k = 4.0 / 3 * Math.tan(step / 4);
        for (int s = 0; s < segments; s++) {
            double a = start + s * step, b = a + step;
            double ca = Math.cos(a), sa = Math.sin(a), cb = Math.cos(b), sb = Math.sin(b);
            // Control points on the unit circle, then onto the rotated ellipse.
            double[] u = {ca - k * sa, sa + k * ca, cb + k * sb, sb - k * cb, cb, sb};
            float[] e = new float[6];
            for (int j = 0; j < 6; j += 2) {
                e[j] = (float) (cx + rx * cos * u[j] - ry * sin * u[j + 1]);
                e[j + 1] = (float) (cy + rx * sin * u[j] + ry * cos * u[j + 1]);
            }
            p.cubicTo(e[0], e[1], e[2], e[3], e[4], e[5]);
        }
    }
}
