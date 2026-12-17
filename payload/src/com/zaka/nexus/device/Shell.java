package com.zaka.nexus.device;

import com.zaka.nexus.util.U;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Process helper: bounded output, hard timeout, optional live streaming. */
public final class Shell {

    public interface Sink {
        /** @param channel "out" or "err" */
        void chunk(String channel, byte[] data, int len);

        boolean alive();
    }

    public static final class Result {
        public final int code;
        public final String out;
        public final String err;
        public final boolean timedOut;

        Result(int code, String out, String err, boolean timedOut) {
            this.code = code;
            this.out = out;
            this.err = err;
            this.timedOut = timedOut;
        }
    }

    private Shell() {
    }

    public static String execSync(String cmd, int timeoutMs) {
        Result r = exec(cmd, timeoutMs, null, 512 * 1024);
        return r.out + (r.err.isEmpty() ? "" : "\n" + r.err);
    }

    public static Result exec(String cmd, int timeoutMs, Sink sink, int maxBytes) {
        Process p = null;
        final ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        final ByteArrayOutputStream err = new ByteArrayOutputStream(1024);
        final AtomicBoolean timedOut = new AtomicBoolean(false);

        try {
            List<String> argv = new ArrayList<>();
            argv.add("sh");
            argv.add("-c");
            argv.add(cmd);
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(false);
            p = pb.start();
            final Process proc = p;

            Thread watchdog = null;
            if (timeoutMs > 0) {
                watchdog = new Thread(() -> {
                    try {
                        Thread.sleep(timeoutMs);
                        if (proc.isAlive()) {
                            timedOut.set(true);
                            proc.destroy();
                        }
                    } catch (InterruptedException ignored) {
                    }
                }, "shell-timeout");
                watchdog.setDaemon(true);
                watchdog.start();
            }

            Thread errReader = pump(proc.getErrorStream(), err, "err", sink, maxBytes, null);
            pump(proc.getInputStream(), out, "out", sink, maxBytes, null).join(2000);
            errReader.join(2000);

            int code;
            try {
                code = proc.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                code = -1;
            }
            return new Result(code, U.utf8(out.toByteArray()), U.utf8(err.toByteArray()), timedOut.get());
        } catch (Throwable t) {
            return new Result(-1, "", String.valueOf(t.getMessage()), false);
        } finally {
            if (p != null) try {
                p.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Streams a command's output to a sink until it exits or the sink says stop. */
    public static int execStreaming(String cmd, Sink sink) {
        Process p = null;
        try {
            p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            InputStream in = p.getInputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (sink != null) {
                    if (!sink.alive()) {
                        sink.chunk("out", "[aborted]".getBytes(), 9);
                        break;
                    }
                    sink.chunk("out", buf, n);
                }
            }
            return p.waitFor();
        } catch (Throwable t) {
            return -1;
        } finally {
            if (p != null) try {
                p.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    private static Thread pump(final InputStream in, final ByteArrayOutputStream sink,
                               final String channel, final Sink stream,
                               final int maxBytes, Void unused) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            try {
                while ((n = in.read(buf)) != -1) {
                    if (total < maxBytes) {
                        int take = Math.min(n, maxBytes - total);
                        sink.write(buf, 0, take);
                        total += take;
                    }
                    if (stream != null) {
                        if (!stream.alive()) break;
                        stream.chunk(channel, buf, n);
                    }
                }
            } catch (IOException ignored) {
            } finally {
                U.closeQuietly(in);
            }
        }, "shell-" + channel);
        t.setDaemon(true);
        t.start();
        return t;
    }

    public static boolean hasRoot() {
        try {
            Process p = new ProcessBuilder("sh", "-c", "id").redirectErrorStream(true).start();
            String out = U.utf8(U.readAll(p.getInputStream(), 4096));
            p.waitFor();
            return out.contains("uid=0");
        } catch (Throwable t) {
            return false;
        }
    }
}
