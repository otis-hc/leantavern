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

/**
 * A center-cropped avatar in the theme's {@link #shape}, with a thin dark border. Without an
 * image, a drawn silhouette on the user's or the character's color. {@code db:} keys are avatars in the core,
 * shown from their pixels ({@link Images#avatar}); the others are bundled assets.
 */
final class Avatar extends View {
    static final String USER = "default:user";
    static final String CHARACTER = "default:character";
    static final String SHAPE_KEY = "theme.avatar_shape";
    static final java.util.List<String> SHAPES = java.util.List.of("Round", "Rounded", "Square");
    /** One of {@link #SHAPES}, by index: set with the theme. */
    static int shape;

    private static final int USER_FILL = 0xFF656565;
    private static final int CHARACTER_FILL = 0xFF957F8F;
    private static final float SILHOUETTE_WIDTH = 448;
    private static final float SILHOUETTE_BOTTOM = 512;
    private static final Map<String, Bitmap> CACHE = new HashMap<>();

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path clip = new Path();
    private final int size;
    private Bitmap bitmap;
    private int fill;
    private String shown = "";

    Avatar(Context c, String asset, int sizeDp) {
        super(c);
        size = Ui.dp(c, sizeDp);
        setImage(asset);
    }

    void setImage(String asset) {
        shown = asset;
        fill = USER.equals(asset) || asset.startsWith("db:persona:") ? USER_FILL : CHARACTER_FILL;
        if (asset.startsWith("db:")) {
            bitmap = Pixels.cached(asset);
            App app = Session.app();
            if (bitmap == null && app != null) {
                app.images.avatar(asset, b -> {
                    if (!asset.equals(shown)) return;
                    bitmap = b;
                    invalidate();
                });
            }
        } else {
            bitmap = load(getContext(), asset);
        }
        invalidate();
    }

    private static Bitmap load(Context c, String asset) {
        if (asset.equals(USER) || asset.equals(CHARACTER)) return null;
        return CACHE.computeIfAbsent(asset, a -> {
            try (InputStream in = c.getAssets().open(a)) {
                return BitmapFactory.decodeStream(in);
            } catch (IOException e) {
                return null;
            }
        });
    }

    /** {@code sizeDp} unless the layout sets an exact size. */
    @Override
    protected void onMeasure(int w, int h) {
        setMeasuredDimension(resolveSize(size, w), resolveSize(size, h));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int size = Math.min(getWidth(), getHeight());
        float border = Math.max(1, Ui.dp(getContext(), 1));
        outline(clip, 0, size);
        canvas.save();
        canvas.clipPath(clip);
        if (bitmap != null) {
            int side = Math.min(bitmap.getWidth(), bitmap.getHeight());
            int left = (bitmap.getWidth() - side) / 2;
            int top = (bitmap.getHeight() - side) / 2;
            canvas.drawBitmap(bitmap, new Rect(left, top, left + side, top + side), new RectF(0, 0, size, size), paint);
        } else {
            paint.setColor(fill);
            canvas.drawPath(clip, paint);
            // Centered, with the shoulders running past the edge.
            float scale = size * 0.66f / SILHOUETTE_WIDTH;
            canvas.translate((size - SILHOUETTE_WIDTH * scale) / 2, size * 1.04f - SILHOUETTE_BOTTOM * scale);
            canvas.scale(scale, scale);
            paint.setColor(0xFF000000);
            canvas.drawPath(Furry.user(), paint);
        }
        canvas.restore();
        // The stroke is centered on its path: inset by half, it stays inside the clip.
        outline(clip, border / 2, size);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(border);
        paint.setColor(Fluff.BORDER);
        canvas.drawPath(clip, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    /** The shape's edge in a square of {@code size}, {@code inset} in from each side. */
    private static void outline(Path path, float inset, int size) {
        path.reset();
        RectF box = new RectF(inset, inset, size - inset, size - inset);
        float corner = switch (shape) {
            case 1 -> size * 0.2f;
            case 2 -> 0;
            default -> size / 2f;
        };
        path.addRoundRect(box, Math.max(0, corner - inset), Math.max(0, corner - inset), Path.Direction.CW);
    }
}
