package org.leantavern;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.view.View;

final class Logo extends View {
    private static final int VIEWPORT = 108;
    private static final int CROP = 68;

    private final Paint tile = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Drawable glyph;
    private final int size;

    Logo(Context c, int sizeDp) {
        super(c);
        size = Ui.dp(c, sizeDp);
        tile.setColor(Color.WHITE);
        glyph = c.getDrawable(R.drawable.icon_glyph);
        int inset = (CROP - VIEWPORT) / 2;
        glyph.setBounds(inset, inset, inset + VIEWPORT, inset + VIEWPORT);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float s = getWidth();
        canvas.drawRoundRect(0, 0, s, s, s * 0.22f, s * 0.22f, tile);
        canvas.save();
        canvas.scale(s / CROP, s / CROP);
        glyph.draw(canvas);
        canvas.restore();
    }
}
