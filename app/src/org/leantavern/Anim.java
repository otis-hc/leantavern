package org.leantavern;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.LinearInterpolator;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/** Animation timings: a base duration and its multiples. */
final class Anim {
    private Anim() {}

    static final long FAST = 125;
    static final long DRAWER = 250;
    /** Between fast (125ms) and slow (375ms) popups. */
    static final long POPUP = 200;
    /** A message swiped off the screen, or the next one sliding in. */
    static final long SWIPE = 200;
    /** jQuery's default for {@code slideToggle}. */
    static final long SLIDE = 400;

    /** A view's own height mode and vertical margins, which a slide takes from and gives back. */
    private record Height(ValueAnimator animator, int natural, int top, int bottom) {
        /** How much of its margins the view has now: 0 none, 1 all. */
        float share(ViewGroup.LayoutParams lp) {
            int all = top + bottom;
            if (all == 0 || !(lp instanceof ViewGroup.MarginLayoutParams m)) return 1;
            return (float) (m.topMargin + m.bottomMargin) / all;
        }

        void apply(ViewGroup.LayoutParams lp, int height, float share) {
            lp.height = height;
            if (lp instanceof ViewGroup.MarginLayoutParams m) {
                m.topMargin = Math.round(top * share);
                m.bottomMargin = Math.round(bottom * share);
            }
        }
    }

    /** Height animations in progress, at most one per view. */
    private static final Map<View, Height> HEIGHTS = new WeakHashMap<>();
    /** Pop-ins in progress, so a pop-out can take over from where one is. */
    private static final Map<View, ValueAnimator> POPS = new WeakHashMap<>();

    /** "Reduced Motion": everything happens at once. */
    static boolean reduced;

    static void fadeIn(View v, long ms) {
        v.setAlpha(0);
        v.animate().alpha(1).setDuration(reduced ? 0 : ms).setInterpolator(new LinearInterpolator()).start();
    }

    static void fadeOut(View v, long ms, Runnable end) {
        v.animate().alpha(0).setDuration(reduced ? 0 : ms).setInterpolator(new LinearInterpolator())
                .withEndAction(end).start();
    }

    /** {@code pop-in}: grows to full height in the first third while it fades in. */
    static void popIn(View v) {
        ValueAnimator a = run(POPUP, f -> {
            v.setScaleY(Math.min(1, f * 3));
            v.setAlpha(f);
        }, () -> POPS.remove(v));
        if (a != null) POPS.put(v, a);
    }

    /** {@code pop-out}: fades, and shrinks in the last third; from where a pop-in still running is. */
    static void popOut(View v, Runnable end) {
        ValueAnimator in = POPS.remove(v);
        if (in != null) {
            in.removeAllListeners();
            in.removeAllUpdateListeners();
            in.cancel();
        }
        float alpha = v.getAlpha(), scale = v.getScaleY();
        run(POPUP, f -> {
            v.setScaleY(f < 0.66f ? scale : scale * (1 - f) / 0.34f);
            v.setAlpha(alpha * (1 - f));
        }, end);
    }

    /** Height from where it is now to what the view needs (capped at {@code max} px when positive). */
    static void grow(View v, int width, int max, long ms) {
        grow(v, width, max, ms, false);
    }

    /** {@code follow}: measured again each frame, so content still arriving is followed, not cut off. */
    private static void grow(View v, int width, int max, long ms, boolean follow) {
        boolean shown = v.getVisibility() == View.VISIBLE;
        int from = shown ? v.getHeight() : 0;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        Height own = stop(v, lp);
        float share = shown ? own.share(lp) : 0;
        v.setVisibility(View.VISIBLE);
        if (width <= 0 || reduced) {
            own.apply(lp, own.natural(), 1);
            v.setLayoutParams(lp);
            return;
        }
        int widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY);
        int heightSpec = max > 0 ? View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST)
                : View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        IntSupplier target = () -> {
            if (own.natural() == ViewGroup.LayoutParams.MATCH_PARENT && max > 0) return max;
            v.measure(widthSpec, heightSpec);
            return v.getMeasuredHeight();
        };
        if (!follow) {
            int fixed = target.getAsInt();
            target = () -> fixed;
        }
        height(v, lp, own, from, target, share, 1, ms, null);
    }

    /** Height from where it is now to 0, then {@code end}. */
    static void shrink(View v, long ms, Runnable end) {
        int from = v.getHeight();
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        Height own = stop(v, lp);
        if (from == 0 || reduced) {
            own.apply(lp, own.natural(), 1);
            v.setLayoutParams(lp);
            end.run();
            return;
        }
        height(v, lp, own, from, () -> 0, own.share(lp), 0, ms, end);
    }

    /**
     * Animates the height, and the vertical margins with it as jQuery's slide does, so neither jumps
     * when the view appears or goes; at the end both are the view's own again and {@code end} runs.
     */
    private static void height(View v, ViewGroup.LayoutParams lp, Height own, int from, IntSupplier to,
            float fromShare, float toShare, long ms, Runnable end) {
        own.apply(lp, Math.max(1, from), fromShare);
        v.setLayoutParams(lp);
        ValueAnimator a = run(ms, f -> {
            if (f >= 1) {
                own.apply(lp, own.natural(), 1);
            } else {
                own.apply(lp, Math.max(1, Math.round(from + (to.getAsInt() - from) * f)),
                        fromShare + (toShare - fromShare) * f);
            }
            v.setLayoutParams(lp);
        }, () -> {
            HEIGHTS.remove(v);
            if (end != null) end.run();
        });
        if (a != null) HEIGHTS.put(v, new Height(a, own.natural(), own.top(), own.bottom()));
    }

    /** Cancels the view's slide without its ending; returns the view's own height and margins. */
    private static Height stop(View v, ViewGroup.LayoutParams lp) {
        Height running = HEIGHTS.remove(v);
        if (running == null) {
            return lp instanceof ViewGroup.MarginLayoutParams m
                    ? new Height(null, lp.height, m.topMargin, m.bottomMargin)
                    : new Height(null, lp.height, 0, 0);
        }
        running.animator().removeAllListeners();
        running.animator().removeAllUpdateListeners();
        running.animator().cancel();
        return running;
    }

    /** {@code slideToggle}: in or out of the layout, pushing what follows. */
    static void slide(View v, boolean show) {
        slide(v, show, SLIDE);
    }

    static void slide(View v, boolean show, long ms) {
        if (show) {
            View parent = (View) v.getParent();
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
            int width = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight() - lp.leftMargin
                    - lp.rightMargin;
            grow(v, width, 0, ms, true);
        } else {
            shrink(v, ms, () -> v.setVisibility(View.GONE));
        }
    }

    /** Animates 0..1 with ease-in-out; {@code step} always sees 1 last. Null when reduced (done at once). */
    private static ValueAnimator run(long ms, Consumer<Float> step, Runnable end) {
        if (reduced) {
            step.accept(1f);
            if (end != null) end.run();
            return null;
        }
        ValueAnimator a = ValueAnimator.ofFloat(0, 1);
        a.setDuration(ms);
        a.setInterpolator(new AccelerateDecelerateInterpolator());
        a.addUpdateListener(x -> step.accept((Float) x.getAnimatedValue()));
        a.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator x) {
                step.accept(1f);
                if (end != null) end.run();
            }
        });
        a.start();
        return a;
    }
}
