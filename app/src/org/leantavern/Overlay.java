package org.leantavern;

import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ScrollView;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * The app's root: content plus a stack of layers above it for popups, lists and menus. Layers are
 * in-window views, so they share the window's FLAG_SECURE.
 */
final class Overlay extends FrameLayout {
    private record Layer(Frame frame, View content, boolean popup) {}

    /** A layer's frame; once closing it's still drawn while it animates out, but takes no more taps. */
    private static final class Frame extends FrameLayout {
        boolean closing;

        Frame(Context c) {
            super(c);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent e) {
            return closing;
        }
    }

    private final Deque<Layer> layers = new ArrayDeque<>();
    /** Kept above every layer (the toasts): what a popup's button reports isn't hidden under it. */
    private View pinned;

    Overlay(Context c) {
        super(c);
    }

    void pin(View v) {
        pinned = v;
    }

    static Overlay of(View v) {
        for (ViewParent p = v.getParent(); p != null; p = p.getParent()) {
            if (p instanceof Overlay o) return o;
        }
        return null;
    }

    /** A popup: centered over a dimmed screen, popping in; tapping outside closes it when allowed. */
    void show(View content, boolean dismissOutside) {
        int margin = Ui.dp(getContext(), 16);
        FrameLayout.LayoutParams lp = Ui.frame(-1, -2, Gravity.CENTER);
        lp.setMargins(margin, margin * 3, margin, margin * 3);
        Layer layer = push(content, lp, 0x99000000, dismissOutside, true);
        Anim.fadeIn(layer.frame(), Anim.POPUP);
        Anim.popIn(content);
    }

    /** The whole screen over a near-black scrim (the image viewer, the cropper); Back closes it. */
    void showFull(View content) {
        Anim.fadeIn(push(content, Ui.frame(-1, -1, Gravity.CENTER), 0xF2000000, false, true).frame(), Anim.POPUP);
    }

    private ScrollView scrollMenu(View content) {
        ScrollView scroll = new ScrollView(getContext());
        scroll.addView(content, new LayoutParams(-2, -2));
        return scroll;
    }

    /** A menu placed by {@code gravity} and margins in px, fading in without dimming. */
    void showAt(View content, int gravity, int x, int y) {
        FrameLayout.LayoutParams lp = Ui.frame(-2, -2, gravity);
        lp.setMargins(x, x, x, getHeight() == 0 ? y : Math.min(y, getHeight() / 2));
        Anim.fadeIn(push(scrollMenu(content), lp, 0, true, false).content(), Anim.FAST);
    }

    /** A menu with its right edge at {@code anchor}'s, under it (over it when there's more room above). */
    void showBeside(View content, View anchor) {
        int[] at = new int[2];
        int[] own = new int[2];
        anchor.getLocationInWindow(at);
        getLocationInWindow(own);
        int top = at[1] - own[1];
        int margin = Ui.dp(getContext(), 8);
        int width = Math.max(0, getWidth() - 2 * margin);
        content.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        int needed = content.getMeasuredHeight();
        int below = getHeight() - top - anchor.getHeight() - margin;
        int above = top - margin;
        boolean down = needed <= below || below >= above;
        int height = Math.max(0, Math.min(needed, down ? below : above));
        FrameLayout.LayoutParams lp = Ui.frame(-2, height, Gravity.TOP | Gravity.END);
        int right = getWidth() - (at[0] - own[0] + anchor.getWidth());
        lp.rightMargin = Math.max(margin, Math.min(right, getWidth() - margin - content.getMeasuredWidth()));
        lp.topMargin = Math.max(margin, down ? top + anchor.getHeight() : top - height);
        Anim.fadeIn(push(scrollMenu(content), lp, 0, true, false).content(), Anim.FAST);
    }

    /** A dropdown as wide as {@code anchor}, under it (over it when there's more room above), only as tall as it needs. */
    void showUnder(View content, View anchor) {
        int[] at = new int[2];
        int[] own = new int[2];
        anchor.getLocationInWindow(at);
        getLocationInWindow(own);
        int left = at[0] - own[0];
        int top = at[1] - own[1];
        int gap = Ui.dp(getContext(), 2);
        int margin = Ui.dp(getContext(), 8);
        content.measure(MeasureSpec.makeMeasureSpec(anchor.getWidth(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        int needed = content.getMeasuredHeight();
        int below = getHeight() - top - anchor.getHeight() - gap - margin;
        int above = top - gap - margin;
        boolean down = needed <= below || below >= above;
        int height = Math.max(0, Math.min(needed, down ? below : above));
        FrameLayout.LayoutParams lp = Ui.frame(anchor.getWidth(), height, Gravity.TOP | Gravity.START);
        lp.leftMargin = left;
        lp.topMargin = down ? top + anchor.getHeight() + gap : top - gap - height;
        View v = push(content, lp, 0, true, false).content();
        v.setPivotY(down ? 0 : height);
        Anim.fadeIn(v, Anim.FAST);
    }

    private Layer push(View content, FrameLayout.LayoutParams lp, int scrim, boolean dismissOutside, boolean popup) {
        Frame frame = new Frame(getContext());
        frame.setBackgroundColor(scrim);
        frame.setClickable(true);
        if (dismissOutside) frame.setOnClickListener(v -> dismiss());
        content.setClickable(true);
        frame.addView(content, lp);
        Layer layer = new Layer(frame, content, popup);
        layers.push(layer);
        addView(frame, new LayoutParams(-1, -1));
        if (pinned != null) pinned.bringToFront();
        return layer;
    }

    boolean isShowing() {
        return !layers.isEmpty();
    }

    /** Closes the top layer, animating it out. */
    void dismiss() {
        if (layers.isEmpty()) return;
        Layer layer = layers.pop();
        layer.frame().setOnClickListener(null);
        layer.frame().closing = true;
        Runnable remove = () -> removeView(layer.frame());
        if (layer.popup()) {
            Anim.fadeOut(layer.frame(), Anim.POPUP, remove);
            Anim.popOut(layer.content(), null);
        } else {
            Anim.fadeOut(layer.content(), Anim.FAST, remove);
        }
    }
}
