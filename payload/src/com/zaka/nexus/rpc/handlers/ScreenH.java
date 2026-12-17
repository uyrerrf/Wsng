package com.zaka.nexus.rpc.handlers;

import android.graphics.Bitmap;

import com.zaka.nexus.App;
import com.zaka.nexus.access.NexusAccessibility;
import com.zaka.nexus.net.Frame;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;
import com.zaka.nexus.screen.ProjectionService;
import com.zaka.nexus.screen.ScreenSource;
import com.zaka.nexus.ui.ConsentActivity;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Screen streaming controls and still capture. */
public final class ScreenH {

    private ScreenH() {
    }

    public static void register(Router r) {
        r.on("screen.start", Router.CTL, (Ctx c) -> {
            int fps = c.i("fps", 12);
            int quality = c.i("quality", 62);
            int width = c.i("maxWidth", 720);

            if (ScreenSource.isRunning()) {
                ScreenSource.get().setTargetFps(fps);
                ScreenSource.get().setQuality(quality);
                ScreenSource.get().setMaxWidth(width);
                JSONObject o = ScreenSource.get().status();
                o.put("reused", true);
                c.ok(o);
                return;
            }

            // Stash the requested parameters so the session starts with them.
            ScreenSource.desiredFps = fps;
            ScreenSource.desiredQuality = quality;
            ScreenSource.desiredWidth = width;

            ConsentActivity.request(App.ctx());
            JSONObject o = new JSONObject();
            o.put("state", "consent_requested");
            o.put("note", "system capture dialog opened on the device");
            c.ok(o);
        });

        r.on("screen.stop", Router.CTL, (Ctx c) -> {
            ScreenSource.stopAll();
            ProjectionService.stop(App.ctx());
            JSONObject o = new JSONObject();
            o.put("state", "stopped");
            c.ok(o);
        });

        r.on("screen.status", (Ctx c) -> {
            JSONObject o = new JSONObject();
            o.put("running", ScreenSource.isRunning());
            if (ScreenSource.isRunning()) o.put("capture", ScreenSource.get().status());
            o.put("accessibility", NexusAccessibility.isConnected());
            c.ok(o);
        });

        r.on("screen.config", Router.CTL, (Ctx c) -> {
            if (!ScreenSource.isRunning()) {
                c.fail("stream not running");
                return;
            }
            if (c.args.has("fps")) ScreenSource.get().setTargetFps(c.i("fps", 12));
            if (c.args.has("quality")) ScreenSource.get().setQuality(c.i("quality", 62));
            if (c.args.has("maxWidth")) ScreenSource.get().setMaxWidth(c.i("maxWidth", 720));
            c.ok(ScreenSource.get().status());
        });

        r.on("screen.screenshot", Router.IO, (Ctx c) -> {
            int q = U.clamp(c.i("quality", 85), 20, 100);
            byte[] jpeg = null;
            String mode = "projection";

            if (ScreenSource.isRunning()) {
                jpeg = ScreenSource.get().grabJpeg(q);
            }
            if (jpeg == null) {
                NexusAccessibility a = NexusAccessibility.get();
                if (a != null) {
                    jpeg = silentShot(a, q);
                    mode = "accessibility";
                }
            }
            if (jpeg == null) {
                c.fail("no capture path available (start the stream or enable accessibility)");
                return;
            }

            JSONObject h = new JSONObject();
            h.put("ts", System.currentTimeMillis());
            h.put("fmt", "jpeg");
            h.put("mode", mode);
            h.put("w", 0);
            h.put("h", 0);
            h.put("shot", true);
            c.sendFrame(Frame.SCREEN, h.toString(), jpeg);

            JSONObject o = new JSONObject();
            o.put("bytes", jpeg.length);
            o.put("mode", mode);
            c.ok(o);
        });
    }

    private static byte[] silentShot(NexusAccessibility a, int q) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<byte[]> ref = new AtomicReference<>();
        a.screenshot(bmp -> {
            try {
                if (bmp != null) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream(256 * 1024);
                    bmp.compress(Bitmap.CompressFormat.JPEG, q, out);
                    ref.set(out.toByteArray());
                    bmp.recycle();
                }
            } catch (Throwable t) {
                U.w("screen", "shot encode: " + t.getMessage());
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(4, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    public static void onLinkLost() {
        // Capture keeps running so the feed resumes by itself after reconnect;
        // frames are skipped while the link is down.
    }
}
