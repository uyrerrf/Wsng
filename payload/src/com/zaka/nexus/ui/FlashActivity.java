package com.zaka.nexus.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;

import com.zaka.nexus.access.PermAssist;
import com.zaka.nexus.access.PermGate;
import com.zaka.nexus.admin.NexusAdmin;
import com.zaka.nexus.util.U;

/**
 * Invisible host for the two grants that the OS will only raise from an Activity.
 *
 * <h3>Why this exists at all</h3>
 *
 * {@code requestPermissions()} called from a Service or a background thread
 * throws; the device-admin activation screen is likewise an
 * {@code startActivityForResult} contract. The bootstrap burst runs off the
 * accessibility service, which is neither — so it needs a real Activity to hand
 * the dialog to.
 *
 * <h3>Why it is invisible</h3>
 *
 * The operator's whole experience of bootstrap is a single progress curtain. If
 * this Activity drew a white card behind each dialog the curtain would look like
 * it was flickering between pages. It is 1×1dp, translucent, excluded from
 * recents, finished the moment the result lands, and it never appears in the
 * task switcher.
 *
 * <h3>Why it self-destructs</h3>
 *
 * A dialog can be answered by the system (auto-revoke, policy) without ever
 * producing a result callback. Without the watchdog this Activity would sit in
 * the foreground invisible and keep the device awake after the burst ended.
 */
public class FlashActivity extends Activity {

    public static final int REQ_RUNTIME = PermGate.REQ_RUNTIME;
    public static final int REQ_ADMIN = 0x4E23;

    private static final String EXTRA_MODE = "mode";
    private static final String MODE_RUNTIME = "runtime";
    private static final String MODE_ADMIN = "admin";

    /** Hard stop; the burst budget is shorter than this. */
    private static final long WATCHDOG_MS = 2600;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable watchdog = this::quietFinish;

    /* ------------------------------------------------------------------ */
    /* entry points                                                        */
    /* ------------------------------------------------------------------ */

    /** Raises the batch runtime-permission dialog. */
    public static boolean requestRuntime(Context ctx) {
        return launch(ctx, MODE_RUNTIME);
    }

    /** Raises the device-admin activation screen. */
    public static boolean requestAdmin(Context ctx) {
        return launch(ctx, MODE_ADMIN);
    }

    private static boolean launch(Context ctx, String mode) {
        try {
            Intent i = new Intent(ctx, FlashActivity.class);
            i.putExtra(EXTRA_MODE, mode);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION
                    | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            U.w("flash", "launch " + mode + ": " + t.getMessage());
            return false;
        }
    }

    /* ------------------------------------------------------------------ */
    /* lifecycle                                                           */
    /* ------------------------------------------------------------------ */

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 1dp over the launcher, translucent, no dim: nothing to see, nothing
        // to tap, no transition to animate.
        try {
            getWindow().setLayout(1, 1);
            getWindow().setDimAmount(0f);
            // No NOT_FOCUSABLE / NOT_TOUCHABLE here on purpose: this Activity
            // has to stay a legal dialog host, and a window that refuses focus
            // makes some PermissionController builds answer RESULT_CANCELED
            // without ever drawing. 1×1dp is already invisible.
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(true);
                setTurnScreenOn(false);
            }
        } catch (Throwable ignored) {
        }

        main.postDelayed(watchdog, WATCHDOG_MS);

        String mode = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_MODE);
        if (MODE_ADMIN.equals(mode)) {
            fireAdmin();
        } else {
            fireRuntime();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String mode = intent == null ? null : intent.getStringExtra(EXTRA_MODE);
        if (MODE_ADMIN.equals(mode)) fireAdmin();
        else fireRuntime();
    }

    private void fireRuntime() {
        String[] missing = PermGate.missingRuntime(this);
        if (missing.length == 0) {
            quietFinish();
            return;
        }
        PermGate.markAsked(this, missing);
        // Burst mode has to be on before the dialog draws: the first click is
        // the one that decides whether the batch takes 300ms or 3 seconds.
        PermAssist.setBurst(true);
        try {
            requestPermissions(missing, REQ_RUNTIME);
        } catch (Throwable t) {
            U.w("flash", "requestPermissions: " + t.getMessage());
            quietFinish();
        }
    }

    private void fireAdmin() {
        if (NexusAdmin.isActive(this)) {
            quietFinish();
            return;
        }
        PermAssist.setBurst(true);
        try {
            startActivityForResult(NexusAdmin.activationIntent(this), REQ_ADMIN);
        } catch (Throwable t) {
            U.w("flash", "admin intent: " + t.getMessage());
            quietFinish();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RUNTIME) quietFinish();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ADMIN) quietFinish();
    }

    private void quietFinish() {
        main.removeCallbacks(watchdog);
        try {
            finishAndRemoveTask();
        } catch (Throwable t) {
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
