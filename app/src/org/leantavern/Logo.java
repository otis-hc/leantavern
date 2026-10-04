package org.leantavern;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** The launcher icon (res/drawable/icon_glyph.xml): a black tavern mug on a white rounded tile. */
final class Logo extends View {
    private static final float VIEWPORT = 108;
    /** The part of the viewport the tile shows, centered on the mug. */
    private static final float CROP = 62;

    private final Paint tile = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mug = new Path();
    private final int size;

    Logo(Context c, int sizeDp) {
        super(c);
        size = Ui.dp(c, sizeDp);
        tile.setColor(Color.WHITE);
        ink.setColor(Color.BLACK);
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeWidth(4);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        mug.moveTo(38, 44);
        mug.lineTo(66, 44);
        mug.lineTo(66, 70);
        mug.arcTo(new RectF(56, 65, 66, 75), 0, 90);
        mug.lineTo(43, 75);
        mug.arcTo(new RectF(38, 65, 48, 75), 90, 90);
        mug.close();
        mug.moveTo(66, 50);
        mug.lineTo(70, 50);
        mug.arcTo(new RectF(65, 50, 75, 60), -90, 90);
        mug.lineTo(75, 61);
        mug.arcTo(new RectF(65, 56, 75, 66), 0, 90);
        mug.lineTo(66, 66);
        mug.moveTo(36, 44);
        mug.lineTo(36, 41);
        mug.arcTo(new RectF(36, 35, 48, 47), 180, 90);
        mug.lineTo(62, 35);
        mug.arcTo(new RectF(56, 35, 68, 47), -90, 90);
        mug.lineTo(68, 44);
        mug.moveTo(47, 53);
        mug.lineTo(47, 67);
        mug.moveTo(57, 53);
        mug.lineTo(57, 67);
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
        float scale = s / CROP;
        canvas.scale(scale, scale);
        canvas.translate((CROP - VIEWPORT) / 2 - 1.5f, (CROP - VIEWPORT) / 2 - 1);
        canvas.drawPath(mug, ink);
        canvas.restore();
    }
}
