package com.zaka.nexus.access;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import com.zaka.nexus.util.U;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Structural overlay ("radar").
 *
 * Draws the accessibility node map on top of whatever is in front — including
 * apps that black out their own content for screen capture. Text is rendered
 * with a contrasting halo so it stays readable over arbitrary backgrounds.
 */
public final class RadarOverlay {

    private static final int COLOR_CLICK = 0xFF35D0FF;
    private static final int COLOR_EDIT = 0xFFFFC24B;
    private static final int COLOR_SCROLL = 0xFFB07CFF;
    private static final int COLOR_PLAIN = 0xFF7CE38B;

    private static RadarOverlay instance;

    private final Context ctx;
    private final WindowManager wm;
    private final RadarView view;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean attached;

    private RadarOverlay(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.wm = (WindowManager) this.ctx.getSystemService(Context.WINDOW_SERVICE);
        this.view = new RadarView(this.ctx);
    }

    public static synchronized RadarOverlay get(Context ctx) {
        if (instance == null) instance = new RadarOverlay(ctx);
        return instance;
    }

    public static synchronized boolean isShown() {
        return instance != null && instance.attached;
    }

    public void setStyle(float alpha, int textSizeSp, boolean showText, boolean showBoxes) {
        view.alpha = U.clamp(alpha, 0.05f, 1f);
        view.textSize = U.clamp(textSizeSp, 6, 24);
        view.showText = showText;
        view.showBoxes = showBoxes;
    }

    public boolean show() {
        if (attached) return true;
        final boolean fromService = NexusAccessibility.isConnected();
        if (!fromService && Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx)) {
            U.w("radar", "no overlay route: neither accessibility nor SYSTEM_ALERT_WINDOW");
            return false;
        }
        try {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    fromService && Build.VERSION.SDK_INT >= 22
                            ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                            : WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            wm.addView(view, lp);
            attached = true;
            return true;
        } catch (Throwable t) {
            U.w("radar", "attach: " + t.getMessage());
            return false;
        }
    }

    public void hide() {
        if (!attached) return;
        try {
            wm.removeView(view);
        } catch (Throwable ignored) {
        }
        attached = false;
        view.setNodes(new ArrayList<>());
    }

    /** Replace the painted structure. Safe from any thread. */
    public void update(JSONArray nodes) {
        final List<Box> boxes = new ArrayList<>();
        if (nodes != null) {
            for (int i = 0; i < nodes.length(); i++) {
                JSONObject n = nodes.optJSONObject(i);
                if (n == null) continue;
                JSONArray b = n.optJSONArray("b");
                if (b == null || b.length() < 4) continue;
                Box x = new Box();
                x.left = b.optInt(0);
                x.top = b.optInt(1);
                x.right = b.optInt(2);
                x.bottom = b.optInt(3);
                x.flags = n.optInt("f", 0);
                String t = n.optString("t", "");
                if (t.isEmpty()) t = n.optString("d", "");
                x.label = t;
                boxes.add(x);
                if (boxes.size() > 800) break;
            }
        }
        main.post(() -> {
            view.setNodes(boxes);
            if (attached) view.invalidate();
        });
    }

    /* ------------------------------------------------------------------ */

    private static final class Box {
        int left, top, right, bottom, flags;
        String label = "";
    }

    private static final class RadarView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Rect r = new Rect();

        private List<Box> nodes = new ArrayList<>();
        float alpha = 0.85f;
        float textSize = 10f;
        boolean showText = true;
        boolean showBoxes = true;

        RadarView(Context c) {
            super(c);
            setLayerType(LAYER_TYPE_HARDWARE, null);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(2f);
            text.setTypeface(Typeface.MONOSPACE);
            text.setColor(Color.WHITE);
            halo.setStyle(Paint.Style.STROKE);
            halo.setStrokeWidth(3f);
            halo.setColor(Color.BLACK);
            text.setShadowLayer(3f, 0f, 0f, Color.BLACK);
        }

        void setNodes(List<Box> n) {
            this.nodes = n;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (nodes.isEmpty()) return;

            text.setTextSize(textSize * getResources().getDisplayMetrics().scaledDensity);
            for (Box b : nodes) {
                r.set(b.left, b.top, b.right, b.bottom);
                if (r.isEmpty()) continue;

                int color = colorFor(b.flags);
                if (showBoxes) {
                    stroke.setColor(color);
                    stroke.setAlpha((int) (alpha * 190));
                    canvas.drawRect(r, stroke);
                    // corner ticks so overlapping boxes stay legible
                    float tick = Math.min(12f, Math.min(r.width(), r.height()) / 4f);
                    fill.setColor(color);
                    fill.setAlpha((int) (alpha * 90));
                    canvas.drawRect(r.left, r.top, r.left + tick, r.top + 2f, fill);
                    canvas.drawRect(r.left, r.top, r.left + 2f, r.top + tick, fill);
                }

                if (showText && !b.label.isEmpty()) {
                    String label = b.label.length() > 48 ? b.label.substring(0, 48) + "…" : b.label;
                    float x = r.left + 4f;
                    float y = r.top - 3f < textSize ? r.top + textSize + 2f : r.top - 3f;
                    halos(canvas, label, x, y);
                }
            }
        }

        private void halos(Canvas canvas, String label, float x, float y) {
            canvas.drawText(label, x, y, halo);
            canvas.drawText(label, x, y, text);
        }

        private int colorFor(int f) {
            if ((f & 4) != 0) return COLOR_EDIT;
            if ((f & 1) != 0) return COLOR_CLICK;
            if ((f & 2) != 0) return COLOR_SCROLL;
            return COLOR_PLAIN;
        }
    }
}
