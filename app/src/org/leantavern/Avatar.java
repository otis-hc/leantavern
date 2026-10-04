package org.leantavern;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.View;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/** A round, center-cropped avatar with SillyTavern's thin dark border. */
final class Avatar extends View {
    private static final Map<String, Bitmap> CACHE = new HashMap<>();

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path clip = new Path();
    private final int size;
    private Bitmap bitmap;

    Avatar(Context c, String asset, int sizeDp) {
        super(c);
        size = Ui.dp(c, sizeDp);
        setImage(asset);
    }

    void setImage(String asset) {
        bitmap = load(getContext(), asset);
        invalidate();
    }

    static Bitmap load(Context c, String asset) {
        return CACHE.computeIfAbsent(asset, a -> {
            try (InputStream in = c.getAssets().open(a)) {
                return BitmapFactory.decodeStream(in);
            } catch (IOException e) {
                return null;
            }
        });
    }

    @Override
    protected void onMeasure(int w, int h) {
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float r = size / 2f;
        clip.reset();
        clip.addCircle(r, r, r, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);
        if (bitmap != null) {
            int side = Math.min(bitmap.getWidth(), bitmap.getHeight());
            int left = (bitmap.getWidth() - side) / 2;
            int top = (bitmap.getHeight() - side) / 2;
            canvas.drawBitmap(bitmap, new Rect(left, top, left + side, top + side), new RectF(0, 0, size, size), paint);
        } else {
            paint.setColor(0xFF444444);
            canvas.drawCircle(r, r, r, paint);
        }
        canvas.restore();
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1, Ui.dp(getContext(), 1)));
        paint.setColor(St.BORDER);
        canvas.drawCircle(r, r, r - paint.getStrokeWidth() / 2, paint);
        paint.setStyle(Paint.Style.FILL);
    }
}
