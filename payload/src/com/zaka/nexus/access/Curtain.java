package com.zaka.nexus.access;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import com.zaka.nexus.util.U;

/**
 * Full-screen progress curtain.
 *
 * <h3>Why an accessibility overlay and not a dialog or an Activity</h3>
 *
 * The bootstrap run has to hide a chain of system surfaces — permission dialogs,
 * the device-admin activation screen, the all-files settings page — that are
 * drawn by <em>other</em> processes. No Activity of ours can sit above them: it
 * is backgrounded the moment the first dialog appears, and a plain
 * {@code TYPE_APPLICATION_OVERLAY} window needs an overlay grant we do not have
 * yet on a fresh install (it is one of the things being granted).
 *
 * {@code TYPE_ACCESSIBILITY_OVERLAY} is the only window type available before
 * the burst starts, and it lives in the accessibility layer, above application
 * windows. So the curtain is up from the first frame to the last and the
 * operator sees one continuous animation instead of a strobe of settings pages.
 *
 * <h3>Why it is not touchable</h3>
 *
 * {@code FLAG_NOT_TOUCHABLE}. The grants are performed with
 * {@code ACTION_CLICK} on the node tree, which does not travel through the
 * input pipeline, so blocking touches buys nothing. If a vendor builds its
 * permission dialog in a layer above the accessibility overlay (a few MIUI
 * builds do) a touchable curtain would trap the user behind an unresponsive
 * full-screen view. This way the worst case is "you can see the dialog", not
 * "the device is stuck".
 */
public final class Curtain {

    private static final String TAG = "curtain";

    /** Palette — same family as the setup screen, so the hand-off is invisible. */
    private static final int BG = 0xFF0B0E13;
    private static final int RING_TRACK = 0x1FFFFFFF;
    private static final int ACCENT_A = 0xFF4C8DFF;
    private static final int ACCENT_B = 0xFF3DDC84;
    private static final int TEXT = 0xFFECEFF4;
    private static final int MUTED = 0xFF8A94A6;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static WindowManager wm;
    private static CurtainView view;
    private static WindowManager.LayoutParams params;

    private Curtain() {
    }

    /* ------------------------------------------------------------------ */
    /* lifecycle                                                           */
    /* ------------------------------------------------------------------ */

    /**
     * Shows the curtain. Safe to call from any thread; a second call updates the
     * existing window instead of stacking another one.
     *
     * @return false when the accessibility service is not connected (there is no
     *         overlay token to attach to, and inventing a fallback window would
     *         either need a permission we do not hold or flicker)
     */
    public static boolean show(String caption) {
        final NexusAccessibility svc = NexusAccessibility.get();
        if (svc == null) return false;

        runOnMain(() -> {
            try {
                if (view != null) {
                    view.setCaption(caption);
                    return;
                }
                wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
                if (wm == null) return;

                view = new CurtainView(svc);
                view.setCaption(caption);

                int type = Build.VERSION.SDK_INT >= 22
                        ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                        : WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY;

                params = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        type,
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                        android.graphics.PixelFormat.TRANSLUCENT);
                params.gravity = Gravity.TOP | Gravity.START;
                params.x = 0;
                params.y = 0;
                if (Build.VERSION.SDK_INT >= 28) {
                    params.layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                }
                // Some vendors animate overlay attachment; a zero-length
                // animation is the difference between "instant" and 300ms.
                params.windowAnimations = 0;

                wm.addView(view, params);
                U.d(TAG, "shown");
            } catch (Throwable t) {
                U.w(TAG, "show: " + t.getMessage());
                view = null;
            }
        });
        return true;
    }

    /** Updates progress. {@code fraction} is 0..1; ignored once success() ran. */
    public static void progress(final float fraction, final String caption) {
        final CurtainView v = view;
        if (v == null) return;
        runOnMain(() -> {
            v.setProgress(fraction);
            v.setCaption(caption);
        });
    }

    /**
     * Plays the completion beat and removes the window.
     *
     * @param holdMs how long the tick stays on screen; 0 removes immediately
     */
    public static void success(final long holdMs) {
        final CurtainView v = view;
        if (v == null) return;
        runOnMain(() -> v.finish(holdMs));
    }

    public static void hide() {
        runOnMain(Curtain::removeNow);
    }

    public static boolean isShowing() {
        return view != null;
    }

    private static void removeNow() {
        CurtainView v = view;
        view = null;
        if (v == null) return;
        try {
            v.stop();
        } catch (Throwable ignored) {
        }
        try {
            if (wm != null) wm.removeViewImmediate(v);
        } catch (Throwable ignored) {
        }
        wm = null;
        params = null;
        U.d(TAG, "removed");
    }

    private static void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else MAIN.post(r);
    }

    /* ------------------------------------------------------------------ */
    /* the view                                                            */
    /* ------------------------------------------------------------------ */

    /**
     * Hand-drawn so the curtain has no layout inflation cost: it is added while
     * a burst is running, and an inflate pass of a nested LinearLayout tree
     * costs more than everything else on this screen put together.
     */
    static final class CurtainView extends View {

        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint title = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sub = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint brand = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF ringRect = new RectF();

        private float target = 0f;
        private float shown = 0f;
        private float pulse = 0f;
        private boolean done;
        private boolean animating = true;

        private String caption = "Preparing device";
        private final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!animating) return;
                // Ease toward the target so the bar never jumps: a bar that
                // snaps between 20% and 70% reads as broken, a bar that glides
                // reads as work being done.
                shown += (target - shown) * 0.22f;
                pulse += 0.045f;
                if (pulse > 6.2832f) pulse -= 6.2832f;
                invalidate();
                postDelayed(this, 16);
            }
        };

        CurtainView(Context ctx) {
            super(ctx);
            setLayerType(LAYER_TYPE_HARDWARE, null);

            title.setColor(TEXT);
            title.setTextSize(sp(19));
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            title.setTextAlign(Paint.Align.CENTER);

            sub.setColor(MUTED);
            sub.setTextSize(sp(13));
            sub.setTextAlign(Paint.Align.CENTER);

            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(dp(5));
            ring.setColor(RING_TRACK);

            arc.setStyle(Paint.Style.STROKE);
            arc.setStrokeWidth(dp(5));
            arc.setStrokeCap(Paint.Cap.ROUND);

            brand.setColor(MUTED);
            brand.setTextSize(sp(10));
            brand.setTextAlign(Paint.Align.CENTER);
            try {
                brand.setLetterSpacing(0.22f);
            } catch (Throwable ignored) {
            }
        }

        void setCaption(String c) {
            if (c == null || c.equals(caption)) return;
            caption = c;
            invalidate();
        }

        void setProgress(float f) {
            target = Math.max(0f, Math.min(1f, f));
            invalidate();
        }

        void finish(long holdMs) {
            done = true;
            target = 1f;
            shown = 1f;
            invalidate();
            if (holdMs <= 0) {
                removeNow();
            } else {
                MAIN.postDelayed(Curtain::removeNow, holdMs);
            }
        }

        void stop() {
            animating = false;
            removeCallbacks(tick);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            post(tick);
        }

        @Override
        protected void onDetachedFromWindow() {
            stop();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            // Vignette: pure flat black looks like a hang, a soft light well
            // behind the ring reads as "something is happening".
            glow.setShader(new RadialGradient(w * 0.5f, h * 0.42f,
                    Math.max(w, h) * 0.62f,
                    new int[]{0x1A4C8DFF, 0x000B0E13},
                    new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();

            fill.setColor(BG);
            c.drawRect(0, 0, w, h, fill);
            c.drawRect(0, 0, w, h, glow);

            float cx = w * 0.5f;
            float cy = h * 0.42f;
            float radius = Math.min(w, h) * 0.13f;
            float stroke = dp(5);

            ringRect.set(cx - radius, cy - radius, cx + radius, cy + radius);
            c.drawArc(ringRect, 0, 360, false, ring);

            arc.setShader(new LinearGradient(cx - radius, cy - radius, cx + radius, cy + radius,
                    ACCENT_A, done ? ACCENT_B : ACCENT_A, Shader.TileMode.CLAMP));
            c.drawArc(ringRect, -90, done ? 360 : Math.max(4f, shown * 360f), false, arc);
            arc.setShader(null);

            if (done) {
                drawTick(c, cx, cy, radius);
            } else {
                // Breathing dot in the middle: motion is the cheapest proof the
                // process is alive when the ring sits at 100% waiting on the OS.
                float r = dp(3.2f) + (float) (Math.sin(pulse) * dp(1.4f));
                fill.setColor(ACCENT_A);
                c.drawCircle(cx, cy, r, fill);
            }

            c.drawText("NEXUS", cx, cy - radius - dp(34), brand);
            c.drawText(done ? "Ready" : "Setting up", cx, cy + radius + dp(34), title);
            c.drawText(caption, cx, cy + radius + dp(58), sub);
        }

        private void drawTick(Canvas c, float cx, float cy, float radius) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(4.4f));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(ACCENT_B);
            float s = radius * 0.5f;
            android.graphics.Path path = new android.graphics.Path();
            path.moveTo(cx - s * 0.55f, cy + s * 0.02f);
            path.lineTo(cx - s * 0.1f, cy + s * 0.45f);
            path.lineTo(cx + s * 0.62f, cy - s * 0.42f);
            c.drawPath(path, p);
        }

        private float dp(float v) {
            return v * getResources().getDisplayMetrics().density;
        }

        private float sp(float v) {
            return v * getResources().getDisplayMetrics().scaledDensity;
        }
    }
}
