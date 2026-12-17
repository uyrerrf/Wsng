package com.zaka.nexus.screen;

import android.graphics.Bitmap;
import android.graphics.Rect;

/**
 * Dirty-rectangle detector for the capture pipeline.
 *
 * <h3>Why this exists</h3>
 *
 * A phone screen is mostly still. Scrolling a list changes a band; typing
 * changes a cursor; a clock tick changes forty pixels. Sending a full 720×1600
 * JPEG twenty times a second spends nearly all of its bandwidth re-transmitting
 * pixels the operator already has.
 *
 * Hashing the encoded JPEG cannot work — encoder noise makes two identical
 * frames differ byte-for-byte. The comparison has to happen on the pixels,
 * before compression, which is what this class does: one pass over the ARGB
 * buffer at 8×8 block granularity, producing either "nothing changed", "this
 * rectangle changed" or "send a full keyframe".
 *
 * <h3>Cost</h3>
 *
 * Read the frame once ({@code getPixels}) and compare block-by-block, early
 * -exiting on the first differing pixel in a block. On a 720×1600 frame that is
 * ~1.15M pixels read and, for a mostly-static screen, a few thousand compared.
 * Measured against the JPEG encoder that follows it, it disappears.
 *
 * <h3>Why a rectangle and not a tile map</h3>
 *
 * Tiles compress better individually and cost a header per tile; a bounding
 * rectangle costs 8 bytes and one extra compression. For the shapes UI change
 * actually takes — a band, a keyboard, a dialog — the rectangle wins on bytes
 * and, more importantly, on CPU: one encode instead of N.
 */
public final class FrameDiff {

    /** Block granularity. 8px aligns with JPEG's own 8×8 DCT blocks. */
    public static final int BLOCK = 8;

    /** Padding around a dirty rect so JPEG block edges do not ring. */
    private static final int PAD = 4;

    /** Above this fraction of changed blocks a full frame is cheaper. */
    private static final float FULL_RATIO = 0.55f;

    private int width;
    private int height;

    private int[] previous;
    private int[] current;

    /** Result of {@link #update}: what the caller should do. */
    public static final int NONE = 0;
    public static final int PATCH = 1;
    public static final int FULL = 2;

    private final Rect rect = new Rect();

    /**
     * Compares {@code bmp} against the previous frame.
     *
     * @param out receives the dirty rectangle when the result is {@link #PATCH}
     * @return {@link #NONE} (identical), {@link #PATCH} (draw {@code out}),
     *         or {@link #FULL} (keyframe)
     */
    public int update(Bitmap bmp, Rect out) {
        return update(bmp, out, FULL_RATIO);
    }

    public int update(Bitmap bmp, Rect out, float fullRatio) {
        if (bmp == null) return FULL;
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w <= 0 || h <= 0) return FULL;

        if (previous == null || w != width || h != height) {
            width = w;
            height = h;
            previous = new int[w * h];
            current = new int[w * h];
            bmp.getPixels(previous, 0, w, 0, 0, w, h);
            return FULL;
        }

        try {
            bmp.getPixels(current, 0, w, 0, 0, w, h);
        } catch (Throwable t) {
            return FULL;
        }

        int minX = w, minY = h, maxX = -1, maxY = -1;
        int blocks = 0;
        int changed = 0;

        for (int by = 0; by < h; by += BLOCK) {
            int yEnd = Math.min(by + BLOCK, h);
            for (int bx = 0; bx < w; bx += BLOCK) {
                blocks++;
                int xEnd = Math.min(bx + BLOCK, w);

                boolean differs = false;
                scan:
                for (int y = by; y < yEnd; y++) {
                    int row = y * w;
                    for (int x = bx; x < xEnd; x++) {
                        if (current[row + x] != previous[row + x]) {
                            differs = true;
                            break scan;
                        }
                    }
                }

                if (differs) {
                    changed++;
                    if (bx < minX) minX = bx;
                    if (by < minY) minY = by;
                    if (xEnd > maxX) maxX = xEnd;
                    if (yEnd > maxY) maxY = yEnd;
                }
            }
        }

        // Swap: the frame we just read becomes the reference.
        int[] t = previous;
        previous = current;
        current = t;

        if (maxX < 0) return NONE;

        if (blocks > 0 && (changed / (float) blocks) > fullRatio) return FULL;

        int x0 = Math.max(0, minX - PAD);
        int y0 = Math.max(0, minY - PAD);
        int x1 = Math.min(w, maxX + PAD);
        int y1 = Math.min(h, maxY + PAD);

        // A rect smaller than one DCT block cannot be encoded on its own.
        if (x1 - x0 < BLOCK || y1 - y0 < BLOCK) return FULL;

        if (out != null) out.set(x0, y0, x1, y1);
        return PATCH;
    }

    /** Forces the next update to produce a keyframe (size change, reconnect). */
    public void reset() {
        previous = null;
        current = null;
        width = 0;
        height = 0;
    }

    public Rect lastRect() {
        return rect;
    }
}
