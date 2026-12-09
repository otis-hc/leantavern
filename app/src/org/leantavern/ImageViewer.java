package org.leantavern;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * The gallery's full-screen view: one image at a time, pinched or double-tapped to zoom and swiped
 * to the next, with its prompt and actions under it. Only the image on screen is held, and it's
 * blanked when it goes.
 */
final class ImageViewer {
    private final Shell shell;
    private final List<Model.Image> images;
    private final Runnable changed;
    private final Consumer<String> reuse;
    private final Zoom zoom;
    private final TextView counter, prompt, meta, star;
    private int at;
    /** Counts loads, so a slow one for an image swiped past is dropped. */
    private int loading;

    /**
     * {@code images} is the gallery's list, kept in step as images are starred or deleted;
     * {@code changed} runs after that. {@code reuse} takes a prompt to generate from again.
     */
    static void open(Shell shell, List<Model.Image> images, int at, Runnable changed, Consumer<String> reuse) {
        new ImageViewer(shell, images, changed, reuse).show(at);
    }

    private ImageViewer(Shell shell, List<Model.Image> images, Runnable changed, Consumer<String> reuse) {
        this.shell = shell;
        this.images = images;
        this.changed = changed;
        this.reuse = reuse;
        var c = shell.c;
        LinearLayout col = Ui.column(c);

        LinearLayout top = Ui.row(c);
        top.setPadding(Ui.dp(c, 12), Ui.dp(c, 6), Ui.dp(c, 6), 0);
        counter = Ui.small(c, "");
        top.addView(counter, Ui.weight(1));
        top.addView(Ui.roomy(Ui.iconButton(c, Icon.CIRCLE_XMARK, 24, "Close", shell.root::dismiss)));
        col.addView(top, Ui.fill());

        zoom = new Zoom(c, step -> {
            int next = at + step;
            if (next >= 0 && next < images.size()) show(next);
        });
        col.addView(zoom, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout info = Ui.column(c);
        info.setPadding(Ui.dp(c, 12), Ui.dp(c, 6), Ui.dp(c, 12), Ui.dp(c, 10));
        prompt = Ui.body(c, "");
        prompt.setMaxLines(3);
        prompt.setEllipsize(android.text.TextUtils.TruncateAt.END);
        Ui.clickable(prompt, () -> prompt.setMaxLines(prompt.getMaxLines() == 3 ? 30 : 3));
        info.addView(prompt, Ui.fill());
        meta = Ui.small(c, "");
        meta.setTextColor(Fluff.EM);
        info.addView(meta, Ui.margins(c, Ui.fill(), 0, 2, 0, 6));
        Flow actions = new Flow(c, false);
        star = action(actions, Icon.STAR, null, this::toggleFav);
        action(actions, Icon.REPEAT, "Reuse", () -> {
            reuse.accept(current().prompt());
            shell.root.dismiss();
        });
        action(actions, Icon.COPY, null, () -> {
            Ui.copy(c, current().prompt());
            shell.info("Prompt copied.");
        });
        TextView avatar = action(actions, Icon.USER, "Avatar", null);
        Ui.clickable(avatar, () -> avatar(avatar));
        action(actions, Icon.DOWNLOAD, null, () -> shell.app.images.png(current().id(),
                png -> ((MainActivity) c).documents.saveImage(png)));
        action(actions, Icon.TRASH, null, this::delete).setBackground(Ui.box(c, Fluff.CRIMSON70, 5));
        info.addView(actions, Ui.fill());
        col.addView(info, Ui.fill());
        shell.root.showFull(col);
    }

    private TextView action(Flow row, char icon, String label, Runnable onClick) {
        TextView b = Ui.menuButton(shell.c, icon, label, onClick);
        row.addView(b, Ui.buttonMargins(shell.c));
        return b;
    }

    private Model.Image current() {
        return images.get(at);
    }

    private void show(int index) {
        at = index;
        Model.Image image = current();
        counter.setText((index + 1) + " / " + images.size());
        prompt.setText(image.prompt());
        String details = (image.model().isEmpty() ? "" : image.model() + " · ") + image.width() + "×" + image.height();
        if (!image.revisedPrompt().isEmpty() && !image.revisedPrompt().equals(image.prompt())) {
            details += "\nAs the server rewrote it: " + image.revisedPrompt();
        }
        meta.setText(details);
        star.setTextColor(image.fav() ? Fluff.GOLDEN : Fluff.BODY);
        int load = ++loading;
        zoom.setImage(null);
        shell.app.images.full(image.id(), b -> {
            if (load != loading || !zoom.isAttachedToWindow()) {
                Pixels.wipe(b);
                return;
            }
            zoom.setImage(b);
        });
    }

    private void toggleFav() {
        Model.Image image = current().withFav(!current().fav());
        images.set(at, image);
        shell.app.images.fav(image.id(), image.fav());
        star.setTextColor(image.fav() ? Fluff.GOLDEN : Fluff.BODY);
        changed.run();
    }

    private void delete() {
        long id = current().id();
        Popups.confirm(shell, "Delete this image?", "Delete", () -> {
            // Gone at once, so it can't be deleted twice while the core is at it.
            images.removeIf(i -> i.id() == id);
            if (images.isEmpty()) {
                shell.root.dismiss();
            } else {
                show(Math.min(at, images.size() - 1));
            }
            shell.app.images.delete(List.of(id), changed);
        });
    }

    /** The open character's or the current persona's avatar, cropped from this image. */
    private void avatar(View anchor) {
        App app = shell.app;
        Model.Image image = current();
        List<Popups.Item> items = new ArrayList<>();
        if (app.character != null) {
            long id = app.character.id();
            items.add(new Popups.Item(Icon.ADDRESS_CARD, app.character.name(), () -> crop(image, "character", id)));
        }
        Model.Persona persona = app.persona();
        if (persona != null) {
            items.add(new Popups.Item(Icon.FACE_SMILE, persona.name(), () -> crop(image, "persona", persona.id())));
        }
        if (items.isEmpty()) {
            shell.error("Open a chat or pick a persona first.");
            return;
        }
        Popups.menu(shell, anchor, items);
    }

    private void crop(Model.Image image, String owner, long id) {
        Bitmap shown = zoom.bitmap;
        if (shown == null) return;
        // The cropper blanks its preview when it closes; the viewer keeps showing its own.
        Cropper.show(shell, shown.copy(Bitmap.Config.ARGB_8888, true), image.width(), image.height(),
                crop -> shell.app.images.setAvatar(owner, id, image.id(), crop,
                        () -> shell.info("Avatar set.")));
    }

    /** An image fitted to the view, zoomed and panned by touch; a horizontal fling at fit size steps. */
    private static final class Zoom extends View {
        private static final float MAX_ZOOM = 5;
        private static final float DOUBLE_TAP_ZOOM = 2.5f;

        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Matrix matrix = new Matrix();
        private final ScaleGestureDetector pinch;
        private final GestureDetector gestures;
        Bitmap bitmap;
        private float fit = 1, scale = 1, x, y;

        Zoom(Context c, IntConsumer step) {
            super(c);
            pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector d) {
                    zoomBy(d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                    return true;
                }
            });
            gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) {
                    return true;
                }

                @Override
                public boolean onScroll(MotionEvent from, MotionEvent e, float dx, float dy) {
                    if (!zoomed()) return false;
                    x -= dx;
                    y -= dy;
                    settle();
                    return true;
                }

                @Override
                public boolean onDoubleTap(MotionEvent e) {
                    zoomBy((zoomed() ? fit : fit * DOUBLE_TAP_ZOOM) / scale, e.getX(), e.getY());
                    return true;
                }

                @Override
                public boolean onFling(MotionEvent from, MotionEvent e, float vx, float vy) {
                    if (zoomed() || Math.abs(vx) < Math.abs(vy) * 1.5f) return false;
                    step.accept(vx < 0 ? 1 : -1);
                    return true;
                }
            });
        }

        void setImage(Bitmap b) {
            Bitmap old = bitmap;
            bitmap = b;
            if (old != b) Pixels.wipe(old);
            reset();
        }

        private boolean zoomed() {
            return scale > fit * 1.01f;
        }

        private void reset() {
            if (bitmap == null || getWidth() == 0) {
                invalidate();
                return;
            }
            fit = scale = Math.min((float) getWidth() / bitmap.getWidth(), (float) getHeight() / bitmap.getHeight());
            settle();
        }

        private void zoomBy(float factor, float fx, float fy) {
            if (bitmap == null) return;
            float next = Math.max(fit, Math.min(scale * factor, fit * MAX_ZOOM));
            x = fx - (fx - x) * next / scale;
            y = fy - (fy - y) * next / scale;
            scale = next;
            settle();
        }

        /** Centered where the image is smaller than the view; no gap at the edges where it's larger. */
        private void settle() {
            if (bitmap == null) return;
            float w = bitmap.getWidth() * scale, h = bitmap.getHeight() * scale;
            x = w <= getWidth() ? (getWidth() - w) / 2 : Math.max(getWidth() - w, Math.min(0, x));
            y = h <= getHeight() ? (getHeight() - h) / 2 : Math.max(getHeight() - h, Math.min(0, y));
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            reset();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            setImage(null);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (bitmap == null || bitmap.isRecycled()) return;
            matrix.setScale(scale, scale);
            matrix.postTranslate(x, y);
            canvas.drawBitmap(bitmap, matrix, paint);
        }

        @Override
        @SuppressWarnings("ClickableViewAccessibility")
        public boolean onTouchEvent(MotionEvent e) {
            pinch.onTouchEvent(e);
            if (!pinch.isInProgress()) gestures.onTouchEvent(e);
            return true;
        }
    }
}
