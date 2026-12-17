package com.zaka.nexus.screen;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;

import com.zaka.nexus.App;
import com.zaka.nexus.net.Frame;
import com.zaka.nexus.net.Link;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * MediaProjection capture pipeline.
 *
 * ImageReader -> row-aware copy -> optional downscale -> JPEG -> framed send.
 * Frames are dropped rather than queued when the link is congested: latency
 * beats completeness for remote control.
 *
 * Rotation re-creates the virtual display inside the same projection session
 * (allowed), so no second consent dialog appears.
 */
public final class ScreenSource {

    private static volatile ScreenSource instance;

    /**
     * Parameters requested by the viewer before the consent dialog is answered.
     * The session is created by the system callback, so the values have to
     * survive the gap between "screen.start" and the actual projection.
     */
    public static volatile int desiredFps = 12;
    public static volatile int desiredQuality = 62;
    public static volatile int desiredWidth = 720;

    public static ScreenSource get() {
        return instance;
    }

    public static boolean isRunning() {
        ScreenSource s = instance;
        return s != null && s.running;
    }

    public static ScreenSource start(MediaProjection projection) {
        ScreenSource s = new ScreenSource(projection);
        s.begin();
        instance = s;
        return s;
    }

    public static void stopAll() {
        ScreenSource s = instance;
        instance = null;
        if (s != null) s.shutdown();
    }

    /* ------------------------------------------------------------------ */

    private final MediaProjection projection;
    private final DisplayManager displayManager;
    private final HandlerThread controlThread;
    private final Handler controlHandler;
    private final MediaProjection.Callback projectionCallback;

    private volatile boolean running = true;
    private volatile int targetFps = 12;
    private volatile int quality = 62;
    private volatile int maxWidth = 720;

    private VirtualDisplay display;
    private ImageReader reader;
    private Thread captureThread;

    /** One encoded step: either a keyframe or a patch of the previous frame. */
    public static final class Shot {
        public static final Shot EMPTY = new Shot(null, 0, 0, 0, 0, true, 0, 0);

        public final byte[] jpeg;
        public final int x;
        public final int y;
        public final int w;
        public final int h;
        /** True when this is a complete frame the viewer can draw at 0,0. */
        public final boolean full;
        /** Dimensions of the full frame, so a patch can be positioned after idle periods. */
        public final int frameW;
        public final int frameH;

        Shot(byte[] jpeg, int x, int y, int w, int h, boolean full, int frameW, int frameH) {
            this.jpeg = jpeg;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.full = full;
            this.frameW = frameW;
            this.frameH = frameH;
        }

        public boolean isEmpty() {
            return jpeg == null || jpeg.length == 0;
        }
    }

    private final FrameDiff diff = new FrameDiff();
    private final android.graphics.Rect dirtyRect = new android.graphics.Rect();
    private final Object shotLock = new Object();
    private volatile boolean forceKeyframe = true;
    private volatile long lastKeyAt;
    /** A full frame at least this often keeps a late-joining viewer recoverable. */
    private static final long KEYFRAME_MS = 3000;

    private volatile long seq;
    private volatile double fpsEma;
    private volatile long lastFrameAt;
    private volatile long lastEncodeMs;
    private volatile long framesSent;
    private volatile long framesSkipped;

    private final DisplayManager.DisplayListener displayListener;

    private ScreenSource(MediaProjection projection) {
        this.projection = projection;
        this.targetFps = U.clamp(desiredFps, 1, 30);
        this.quality = U.clamp(desiredQuality, 20, 95);
        this.maxWidth = U.clamp(desiredWidth, 240, 2160);
        this.displayManager = (DisplayManager) App.ctx().getSystemService(android.content.Context.DISPLAY_SERVICE);
        this.controlThread = new HandlerThread("nexus-screen-ctl");
        this.controlThread.start();
        this.controlHandler = new Handler(controlThread.getLooper());

        this.projectionCallback = new MediaProjection.Callback() {
            @Override
            public void onStop() {
                U.w("screen", "projection stopped by system");
                stopAll();
            }
        };

        this.displayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {
            }

            @Override
            public void onDisplayRemoved(int displayId) {
            }

            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId == Display.DEFAULT_DISPLAY) rebuild();
            }
        };
    }

    /* ------------------------------------------------------------------ */

    private void begin() {
        try {
            // Required on Android 14+: register before creating the virtual display.
            projection.registerCallback(projectionCallback, controlHandler);
        } catch (Throwable t) {
            U.w("screen", "registerCallback: " + t.getMessage());
        }
        build();
        try {
            displayManager.registerDisplayListener(displayListener, controlHandler);
        } catch (Throwable ignored) {
        }

        captureThread = new Thread(this::loop, "nexus-screen");
        captureThread.setDaemon(true);
        captureThread.start();
        U.d("screen", "capture started");
    }

    private void build() {
        DisplayMetrics dm = new DisplayMetrics();
        Display d = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        d.getRealMetrics(dm);

        int srcW = dm.widthPixels;
        int srcH = dm.heightPixels;
        int outW = Math.min(srcW, maxWidth <= 0 ? srcW : maxWidth);
        float ratio = (float) srcH / (float) srcW;
        int outH = Math.max(2, Math.round(outW * ratio) & ~1);

        releaseSurface();
        diff.reset();
        forceKeyframe = true;

        reader = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 3);
        try {
            display = projection.createVirtualDisplay(
                    "nexus", outW, outH, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
                            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC,
                    reader.getSurface(), null, controlHandler);
        } catch (Throwable t) {
            U.w("screen", "createVirtualDisplay: " + t.getMessage());
        }
        U.d("screen", "virtual display " + outW + "x" + outH);
    }

    private void rebuild() {
        if (!running) return;
        try {
            U.d("screen", "display changed, rebuilding");
            build();
        } catch (Throwable t) {
            U.w("screen", "rebuild: " + t.getMessage());
        }
    }

    private void releaseSurface() {
        try {
            if (display != null) display.release();
        } catch (Throwable ignored) {
        }
        display = null;
        try {
            if (reader != null) reader.close();
        } catch (Throwable ignored) {
        }
        reader = null;
    }

    public void shutdown() {
        running = false;
        try {
            displayManager.unregisterDisplayListener(displayListener);
        } catch (Throwable ignored) {
        }
        releaseSurface();
        try {
            projection.unregisterCallback(projectionCallback);
        } catch (Throwable ignored) {
        }
        try {
            projection.stop();
        } catch (Throwable ignored) {
        }
        if (captureThread != null) {
            try {
                captureThread.join(1500);
            } catch (InterruptedException ignored) {
            }
        }
        controlThread.quitSafely();
        U.d("screen", "capture stopped");
    }

    /* ------------------------------------------------------------------ */

    private void loop() {
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream(256 * 1024);

        while (running) {
            long frameStart = SystemClock.elapsedRealtime();
            ImageReader r = reader;
            if (r == null) {
                U.sleepQuietly(20);
                continue;
            }

            Image img = null;
            try {
                img = r.acquireLatestImage();
            } catch (Throwable t) {
                U.sleepQuietly(50);
                continue;
            }
            if (img == null) {
                U.sleepQuietly(6);
                continue;
            }

            try {
                if (!Link.get().isReady()) {
                    framesSkipped++;
                    continue;
                }
                if (Link.get().isCongested()) {
                    framesSkipped++;
                    continue;
                }

                long t0 = SystemClock.elapsedRealtime();
                Bitmap bmp = toBitmap(img);
                if (bmp == null) continue;

                int fw = bmp.getWidth();
                int fh = bmp.getHeight();
                long now = SystemClock.elapsedRealtime();

                int verdict = diff.update(bmp, dirtyRect);
                boolean key = forceKeyframe || verdict == FrameDiff.FULL
                        || now - lastKeyAt > KEYFRAME_MS;

                if (verdict == FrameDiff.NONE && !key) {
                    bmp.recycle();
                    lastEncodeMs = SystemClock.elapsedRealtime() - t0;
                    // Identical screen: nothing to send. On a static device this
                    // is the difference between 20 frames/s of repeated pixels
                    // and an idle link.
                    continue;
                }

                int ox = 0, oy = 0, ow = fw, oh = fh;
                Bitmap encode = bmp;
                if (!key) {
                    ox = dirtyRect.left;
                    oy = dirtyRect.top;
                    ow = dirtyRect.width();
                    oh = dirtyRect.height();
                    try {
                        encode = Bitmap.createBitmap(bmp, ox, oy, ow, oh);
                    } catch (Throwable t) {
                        encode = bmp;
                        ox = 0;
                        oy = 0;
                        ow = fw;
                        oh = fh;
                        key = true;
                    }
                }
                if (key) {
                    lastKeyAt = now;
                    forceKeyframe = false;
                }

                jpeg.reset();
                encode.compress(Bitmap.CompressFormat.JPEG, quality, jpeg);
                if (encode != bmp) encode.recycle();
                bmp.recycle();
                lastEncodeMs = SystemClock.elapsedRealtime() - t0;

                byte[] data = jpeg.toByteArray();
                JSONObject h = new JSONObject();
                h.put("seq", ++seq);
                // Monotonic, not wall clock: the wire field is 32-bit, and a
                // wall clock truncated to 32 bits is a meaningless number.
                // Uptime in ms fits for 49 days, which outlives any session.
                h.put("ts", SystemClock.elapsedRealtime());
                h.put("w", fw);
                h.put("h", fh);
                h.put("x", ox);
                h.put("y", oy);
                h.put("pw", ow);
                h.put("ph", oh);
                h.put("full", key);
                h.put("fmt", "jpeg");
                h.put("mode", "projection");
                h.put("q", quality);

                boolean ok = Link.get().send(Frame.pack(Frame.SCREEN, h.toString(), data));
                if (ok) {
                    framesSent++;
                    long sentAt = SystemClock.elapsedRealtime();
                    if (lastFrameAt > 0) {
                        double dt = (sentAt - lastFrameAt) / 1000.0;
                        double inst = dt > 0 ? 1.0 / dt : 0;
                        fpsEma = fpsEma == 0 ? inst : fpsEma * 0.8 + inst * 0.2;
                        Link.get().fps = fpsEma;
                    }
                    lastFrameAt = sentAt;
                } else {
                    framesSkipped++;
                }
            } catch (Throwable t) {
                U.w("screen", "frame: " + t.getMessage());
            } finally {
                try {
                    img.close();
                } catch (Throwable ignored) {
                }
            }

            long budget = 1000L / Math.max(1, targetFps);
            long spent = SystemClock.elapsedRealtime() - frameStart;
            if (spent < budget) U.sleepQuietly(budget - spent);
        }
    }

    /** Row-stride aware conversion; Android's RGBA_8888 reader maps onto ARGB_8888 bitmaps. */
    private Bitmap toBitmap(Image img) {
        try {
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int w = img.getWidth();
            int h = img.getHeight();
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();

            if (pixelStride == 4 && rowStride == w * 4) {
                Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                buf.rewind();
                b.copyPixelsFromBuffer(buf);
                return b;
            }

            // Padded rows: repack tightly.
            byte[] row = new byte[w * 4];
            byte[] tight = new byte[w * h * 4];
            buf.rewind();
            for (int y = 0; y < h; y++) {
                int offset = y * rowStride;
                buf.position(offset);
                if (pixelStride == 4) {
                    buf.get(row, 0, Math.min(row.length, buf.remaining()));
                } else {
                    java.util.Arrays.fill(row, (byte) 0);
                    for (int x = 0; x < w; x++) {
                        int p = offset + x * pixelStride;
                        if (p + 3 >= buf.limit()) break;
                        row[x * 4] = buf.get(p);
                        row[x * 4 + 1] = buf.get(p + 1);
                        row[x * 4 + 2] = buf.get(p + 2);
                        row[x * 4 + 3] = buf.get(p + 3);
                    }
                }
                System.arraycopy(row, 0, tight, y * w * 4, row.length);
            }
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            b.copyPixelsFromBuffer(ByteBuffer.wrap(tight));
            return b;
        } catch (Throwable t) {
            U.w("screen", "toBitmap: " + t.getMessage());
            return null;
        }
    }

    /**
     * Grabs the newest frame and encodes it as either a keyframe or a patch.
     *
     * <p>{@link Shot#EMPTY} means "the screen did not change" — the caller must
     * send nothing. That is the single biggest bandwidth win in the pipeline:
     * an idle phone costs zero bytes per second instead of twenty identical
     * JPEGs.
     */
    public Shot grabShot(int q) {
        ImageReader r = reader;
        if (r == null) return Shot.EMPTY;
        synchronized (shotLock) {
            Image img = null;
            Bitmap bmp = null;
            try {
                img = r.acquireLatestImage();
                if (img == null) return Shot.EMPTY;
                bmp = toBitmap(img);
                if (bmp == null) return Shot.EMPTY;

                int fw = bmp.getWidth();
                int fh = bmp.getHeight();
                long now = SystemClock.elapsedRealtime();

                int verdict = diff.update(bmp, dirtyRect);
                boolean key = forceKeyframe || verdict == FrameDiff.FULL
                        || now - lastKeyAt > KEYFRAME_MS;

                if (verdict == FrameDiff.NONE && !key) return Shot.EMPTY;

                int x = 0, y = 0, w = fw, h = fh;
                Bitmap encode = bmp;

                if (!key) {
                    x = dirtyRect.left;
                    y = dirtyRect.top;
                    w = dirtyRect.width();
                    h = dirtyRect.height();
                    try {
                        encode = Bitmap.createBitmap(bmp, x, y, w, h);
                    } catch (Throwable t) {
                        encode = bmp;
                        x = 0;
                        y = 0;
                        w = fw;
                        h = fh;
                        key = true;
                    }
                }
                if (key) {
                    lastKeyAt = now;
                    forceKeyframe = false;
                }

                ByteArrayOutputStream out = new ByteArrayOutputStream(key ? 192 * 1024 : 48 * 1024);
                encode.compress(Bitmap.CompressFormat.JPEG, U.clamp(q, 10, 95), out);
                if (encode != bmp) encode.recycle();
                bmp = null;

                byte[] data = out.toByteArray();
                return new Shot(data, x, y, w, h, key, fw, fh);
            } catch (Throwable t) {
                return Shot.EMPTY;
            } finally {
                if (bmp != null) bmp.recycle();
                if (img != null) {
                    try {
                        img.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    /** Forces the next grab to be a full frame (new viewer, reconnect, rotation). */
    public void requestKeyframe() {
        forceKeyframe = true;
    }

    /** One-shot full-frame grab, JPEG encoded. Null when unavailable. */
    public byte[] grabJpeg(int q) {
        forceKeyframe = true;
        Shot s = grabShot(q);
        return s.isEmpty() ? null : s.jpeg;
    }

    /* ------------------------------------------------------------------ */

    public void setTargetFps(int fps) {
        this.targetFps = U.clamp(fps, 1, 30);
    }

    public void setQuality(int q) {
        this.quality = U.clamp(q, 20, 95);
    }

    public void setMaxWidth(int px) {
        int clamped = U.clamp(px, 240, 2160);
        if (clamped != this.maxWidth) {
            this.maxWidth = clamped;
            diff.reset();
            requestKeyframe();
            rebuild();
        }
    }

    public JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("running", running);
            o.put("fps", Math.round(fpsEma * 10) / 10.0);
            o.put("targetFps", targetFps);
            o.put("quality", quality);
            o.put("maxWidth", maxWidth);
            o.put("sent", framesSent);
            o.put("skipped", framesSkipped);
            o.put("encodeMs", lastEncodeMs);
            o.put("seq", seq);
            o.put("sinceKeyframeMs", lastKeyAt == 0 ? 0
                    : SystemClock.elapsedRealtime() - lastKeyAt);
        } catch (Exception ignored) {
        }
        return o;
    }
}
