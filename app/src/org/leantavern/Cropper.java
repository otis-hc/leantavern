package org.leantavern;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.LinearLayout;

import java.util.List;
import java.util.function.Consumer;

/**
 * SillyTavern's avatar cropper: a 2:3 box dragged and pinched over a preview of the image. The core
 * cuts the box from the full image and scales it to 512×768.
 */
final class Cropper extends View {
    /** Width over height, as SillyTavern's 512×768 avatars. */
    private static final float ASPECT = 2f / 3f;
    private static final int AVATAR_WIDTH = 512;
    /** The smallest box, in preview pixels. */
    private static final float MIN = 48;

    private final Bitmap preview;
    /** The box, in the preview's pixels. */
    private final RectF box = new RectF();
    /** Where the preview is drawn. */
    private final RectF shown = new RectF();
    private final Paint image = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint dim = new Paint();
    private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ScaleGestureDetector pinch;
    private float lastX, lastY;

    private Cropper(Context c, Bitmap preview) {
        super(c);
        this.preview = preview;
        dim.setColor(0x99000000);
        frame.setStyle(Paint.Style.STROKE);
        frame.setStrokeWidth(Ui.dp(c, 2));
        frame.setColor(0xFFFFFFFF);
        box.set(0, 0, preview.getWidth(), preview.getHeight());
        fit();
        pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                float width = box.width() * d.getScaleFactor();
                float cx = box.centerX(), cy = box.centerY();
                box.set(cx - width / 2, cy - width / ASPECT / 2, cx + width / 2, cy + width / ASPECT / 2);
                fit();
                invalidate();
                return true;
            }
        });
    }

    /**
     * Crops {@code preview} (a scaled-down view of a {@code width}×{@code height} image); {@code done}
     * gets the box in the full image's pixels: x, y, width, height. An image that's already 2:3 and
     * large enough is taken whole.
     */
    static void show(Shell shell, Bitmap preview, int width, int height, Consumer<int[]> done) {
        if (width * 3 == height * 2 && width >= AVATAR_WIDTH) {
            Pixels.wipe(preview);
            done.accept(new int[] {0, 0, width, height});
            return;
        }
        var c = shell.c;
        Cropper cropper = new Cropper(c, preview);
        LinearLayout col = Ui.column(c);
        col.setPadding(Ui.dp(c, 12), Ui.dp(c, 12), Ui.dp(c, 12), Ui.dp(c, 12));
        col.addView(Ui.h3(c, "Crop the avatar"), Ui.fill());
        col.addView(Ui.small(c, "Drag the box, pinch to resize it."), Ui.fill());
        col.addView(cropper, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout buttons = Ui.row(c);
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, Icon.CROP, "Use", () -> {
            int[] crop = cropper.crop(width, height);
            shell.root.dismiss();
            done.accept(crop);
        }), Ui.buttonMargins(c));
        col.addView(buttons, Ui.wrap());
        shell.root.showFull(col);
    }

    /**
     * The avatar button of a character's or persona's editor: upload an image to crop, or take the
     * avatar away. {@code shown} gets the key the editor should show next.
     */
    static void avatarMenu(Shell shell, View anchor, String owner, long id, String current, Consumer<String> shown) {
        String key = "db:" + owner + ":" + id;
        String none = owner.equals("persona") ? Avatar.USER : Avatar.CHARACTER;
        Runnable upload = () -> ((MainActivity) shell.c).documents.open(
                new String[] {"image/png", "image/jpeg", "image/webp"}, picked ->
                        shell.app.images.upload(picked.data(), size -> shell.app.images.uploadPreview(preview ->
                                show(shell, preview, size[0], size[1], crop -> shell.app.images.setAvatar(
                                        owner, id, 0, crop, () -> shown.accept(key))))));
        if (!current.startsWith("db:")) {
            upload.run();
            return;
        }
        Popups.menu(shell, anchor, List.of(
                new Popups.Item(Icon.UPLOAD, "Upload a new one", upload),
                new Popups.Item(Icon.TRASH, "Remove the avatar",
                        () -> shell.app.images.removeAvatar(owner, id, () -> shown.accept(none)))));
    }

    /** Keeps the box 2:3, inside the image, and no smaller than {@link #MIN}. */
    private void fit() {
        float w = preview.getWidth(), h = preview.getHeight();
        float largest = Math.min(w, h * ASPECT);
        float width = Math.max(Math.min(box.width(), largest), Math.min(MIN, largest));
        float height = width / ASPECT;
        float left = Math.max(0, Math.min(box.centerX() - width / 2, w - width));
        float top = Math.max(0, Math.min(box.centerY() - height / 2, h - height));
        box.set(left, top, left + width, top + height);
    }

    private int[] crop(int width, int height) {
        float scale = (float) width / preview.getWidth();
        int x = Math.min(width - 1, Math.round(box.left * scale));
        int y = Math.min(height - 1, Math.round(box.top * scale));
        return new int[] {x, y, Math.max(1, Math.min(width - x, Math.round(box.width() * scale))),
                Math.max(1, Math.min(height - y, Math.round(box.height() * scale)))};
    }

    /** However the popup closes (Back too), the preview is blanked. */
    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        Pixels.wipe(preview);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        int pad = Ui.dp(getContext(), 8);
        float scale = Math.min((w - 2f * pad) / preview.getWidth(), (h - 2f * pad) / preview.getHeight());
        float sw = preview.getWidth() * scale, sh = preview.getHeight() * scale;
        shown.set((w - sw) / 2, (h - sh) / 2, (w + sw) / 2, (h + sh) / 2);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (preview.isRecycled() || shown.isEmpty()) return;
        canvas.drawBitmap(preview, null, shown, image);
        float scale = shown.width() / preview.getWidth();
        float l = shown.left + box.left * scale, t = shown.top + box.top * scale;
        float r = shown.left + box.right * scale, b = shown.top + box.bottom * scale;
        int w = getWidth(), h = getHeight();
        canvas.drawRect(0, 0, w, t, dim);
        canvas.drawRect(0, b, w, h, dim);
        canvas.drawRect(0, t, l, b, dim);
        canvas.drawRect(r, t, w, b, dim);
        canvas.drawRect(l, t, r, b, frame);
    }

    @Override
    @SuppressWarnings("ClickableViewAccessibility")
    public boolean onTouchEvent(MotionEvent e) {
        pinch.onTouchEvent(e);
        if (e.getActionMasked() == MotionEvent.ACTION_POINTER_UP) {
            // Follow the finger that stays, so the box doesn't jump when a pinch ends.
            int stays = e.getActionIndex() == 0 ? 1 : 0;
            lastX = e.getX(stays);
            lastY = e.getY(stays);
        } else if (e.getActionMasked() == MotionEvent.ACTION_DOWN || e.getPointerCount() > 1) {
            lastX = e.getX();
            lastY = e.getY();
        } else if (e.getActionMasked() == MotionEvent.ACTION_MOVE && !pinch.isInProgress()) {
            float scale = shown.width() / preview.getWidth();
            box.offset((e.getX() - lastX) / scale, (e.getY() - lastY) / scale);
            lastX = e.getX();
            lastY = e.getY();
            fit();
            invalidate();
        }
        return true;
    }
}
