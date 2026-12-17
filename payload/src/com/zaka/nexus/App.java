package com.zaka.nexus;

import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Process;

import com.zaka.nexus.core.CoreService;
import com.zaka.nexus.util.U;

/**
 * Process entry point.
 *
 * Responsibilities:
 *  - load persisted configuration
 *  - install a terminal crash handler (so a dying process is replaced by a
 *    fresh one via the sticky service / watchdog instead of lingering half dead)
 *  - make sure the core service is running
 */
public class App extends Application {

    private static Context appCtx;

    public static Context ctx() {
        return appCtx;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        appCtx = getApplicationContext();
        Config.load(appCtx);
        installCrashHandler();

        // Starting the service from a background process is legal here because the
        // process itself was started by a component (boot receiver / service restart).
        CoreService.ensureRunning(appCtx);
    }

    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            U.e("fatal", "uncaught in " + t.getName() + ": " + e, e);
            try {
                CoreService.onProcessCrash(appCtx);
            } catch (Throwable ignored) {
                // never mask the original failure
            }
            if (prev != null) {
                prev.uncaughtException(t, e);
            } else {
                // Hard exit: a zombie process with a dead main looper keeps the
                // service "alive" from the system's point of view, which blocks
                // every restart strategy we have.
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        });
    }

    /** True on API levels where a foreground service may be started from background. */
    public static boolean canStartFgsFromBackground() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S;
    }
}
